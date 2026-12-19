package com.michelle.bitecam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.drawable.Icon
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.ToneGenerator
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.KeyEvent
import android.view.Surface

/**
 * Runs the camera in the background.
 *
 * READY   – app open, camera preview on screen.
 * ARMED   – listens for the remote button even with the screen off.
 *           With pre-roll on, the camera keeps the last 10 s in memory.
 * RECORDING – saving a clip to Movies/BiteCam.
 */
class CameraService : Service() {

    companion object {
        const val ACTION_START = "com.michelle.bitecam.START"
        const val ACTION_DISARM = "com.michelle.bitecam.DISARM"
        const val PRE_ROLL_US = 10_000_000L
        private const val NOTIF_ID = 7
        private const val CHANNEL = "bitecam"
        private const val TAG = "CameraService"
        private const val CAL_FRAMES = 20

        @Volatile var instance: CameraService? = null
            private set

        /** Lives for the whole app process, so the screen can come and go freely. */
        val previewTexture: SurfaceTexture by lazy { SurfaceTexture(false) }
        val previewSurface: Surface by lazy { Surface(previewTexture) }

        fun start(ctx: android.content.Context) {
            ctx.startForegroundService(Intent(ctx, CameraService::class.java).setAction(ACTION_START))
        }
    }

    private lateinit var prefs: Prefs
    private lateinit var writer: ClipWriter
    private lateinit var mediaSession: MediaSession

    private val main = Handler(Looper.getMainLooper())
    private val camThread = HandlerThread("Camera").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val codecThread = HandlerThread("VideoCodec").apply { start() }
    private val codecHandler = Handler(codecThread.looper)

    // ---- recording state (guarded by lock) ----
    private val lock = Any()
    private val videoRing = SampleRing()
    private val audioRing = SampleRing()
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    @Volatile private var audioFailed = false
    @Volatile private var wantRecord = false
    @Volatile private var muxing = false
    @Volatile private var preRollOn = true

    // ---- state the screen reads ----
    @Volatile var armed = false
        private set
    val isRecording: Boolean get() = wantRecord || muxing
    @Volatile var recordStartedAt = 0L
        private set
    @Volatile var uiVisible = false
        private set
    @Volatile var previewSize: Size? = null
        private set
    @Volatile var videoSize: Size? = null
        private set
    @Volatile var zoomMin = 1f
        private set
    @Volatile var zoomMax = 1f
        private set
    @Volatile var zoom = 1f
        private set
    @Volatile var torch = false
        private set
    @Volatile var hasFlash = false
        private set
    @Volatile var micLabel = "Phone mic"
        private set
    @Volatile var externalMic = false
        private set
    @Volatile var cameraReady = false
        private set
    /** One-off message for the screen to show, e.g. "Clip saved". */
    @Volatile var notice: String? = null
    /** Increases each time a start/stop signal fires, so the screen can flash too. */
    @Volatile var signalSeq = 0
        private set
    @Volatile var signalTimes = 1
        private set

    // ---- camera objects (camera thread only) ----
    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    @Volatile private var encoderSurface: Surface? = null
    @Volatile private var audio: AudioCapture? = null
    private var pipelineOn = false
    private var sensorOrientation = 90
    private var fpsRange: Range<Int>? = null
    private var hasOis = false
    private var afVideo = false
    private var zoomRatioApi = true
    private var activeArray: Rect? = null
    private var forceHd = false
    @Volatile private var blinkInvert = false
    @Volatile private var deviceRotation = -1
    /** How the phone is physically held (0/90/180/270, clockwise), from the motion sensor. -1 = unknown. */
    @Volatile private var physicalOrientation = -1
    @Volatile private var videoOffsetUs = Long.MIN_VALUE
    /** When record was pressed, on the same clock as the stored samples. */
    @Volatile private var pressPtsUs = 0L
    /** Ask the encoder for a key frame (a frame a clip can start on) as soon as possible. */
    @Volatile private var needKeyFrame = false
    private var lastKeyPtsUs = Long.MIN_VALUE
    @Volatile private var calFrames = 0
    private var orientationListener: OrientationEventListener? = null
    private var lastPress = 0L

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    @Volatile private var currentMic: AudioDeviceInfo? = null
    private var usingSco = false

    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BiteCam:armed")
            .apply { setReferenceCounted(false) }
    }

    // ================= lifecycle =================

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        zoom = prefs.zoom
        torch = prefs.torch
        preRollOn = prefs.preRoll
        createChannel()
        writer = ClipWriter(
            this,
            onSaved = { _, durUs -> main.post { notice = "Clip saved (${fmtDur(durUs)}) to Camera"; maybeShutdown() } },
            onError = { msg -> main.post { notice = msg; maybeShutdown() } },
        )
        setupMediaSession()
        audioManager.registerAudioDeviceCallback(deviceCallback, main)
        refreshMic()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            ACTION_DISARM -> disarm()
            else -> setUiVisible(true)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        instance = null
        armed = false
        try { mediaSession.isActive = false; mediaSession.release() } catch (_: Exception) {}
        try { audioManager.unregisterAudioDeviceCallback(deviceCallback) } catch (_: Exception) {}
        clearSco()
        stopOrientationSensor()
        camHandler.post {
            stopPipeline()
            codecThread.quitSafely()
            camThread.quitSafely()
        }
        writer.quit()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun goForeground() {
        try {
            startForeground(
                NOTIF_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
        }
    }

    // ================= public controls =================

    fun setUiVisible(v: Boolean) {
        uiVisible = v
        if (v) ensurePipeline()
        camHandler.post { applyRepeating() }
        if (!v) maybeShutdown()
    }

    /** rotationDeg = how the phone is turned (0, 90, 180, 270) when arming. */
    fun arm(rotationDeg: Int) {
        if (armed) return
        deviceRotation = rotationDeg
        armed = true
        preRollOn = prefs.preRoll
        updateWakeLock()
        mediaSession.isActive = true
        ensurePipeline()
        updateNotification()
    }

    fun disarm() {
        if (isRecording) stopRecording()
        armed = false
        updateWakeLock()
        try { mediaSession.isActive = false } catch (_: Exception) {}
        updateNotification()
        maybeShutdown()
    }

    fun setDeviceRotation(deg: Int) { deviceRotation = deg }

    /** Called for every remote press (any volume button / media button). */
    fun onRemotePress() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPress < 800) return   // remotes often send two events per press
        lastPress = now
        if (!armed) return
        toggleRecording()
    }

    fun toggleRecording() {
        if (isRecording) stopRecording() else startRecording()
    }

    fun startRecording() {
        if (isRecording) return
        recordStartedAt = SystemClock.elapsedRealtime()
        pressPtsUs = System.nanoTime() / 1000L
        needKeyFrame = true
        wantRecord = true
        updateWakeLock()
        ensurePipeline()
        signal(1)
        updateNotification()
    }

    fun stopRecording() {
        synchronized(lock) {
            if (muxing) writer.stop()
            muxing = false
            wantRecord = false
        }
        updateWakeLock()
        signal(2)
        updateNotification()
        main.postDelayed({ maybeShutdown() }, 1500) // let the double flash finish first
    }

    fun setZoom(z: Float) {
        zoom = z.coerceIn(zoomMin, maxOf(zoomMin, zoomMax))
        prefs.zoom = zoom
        camHandler.post { applyRepeating() }
    }

    fun setTorch(on: Boolean) {
        torch = on
        prefs.torch = on
        camHandler.post { applyRepeating() }
    }

    /** Settings changed: restart the camera so the new setup applies. */
    fun reloadSettings() {
        camHandler.post {
            preRollOn = prefs.preRoll
            forceHd = false
            if (pipelineOn && !isRecording) {
                stopPipeline()
                if (needPipeline()) startPipeline()
            }
        }
        updateWakeLock()
    }

    // ================= pipeline =================

    private fun needPipeline() = uiVisible || (armed && preRollOn) || wantRecord || muxing

    private fun ensurePipeline() {
        camHandler.post { if (!pipelineOn) startPipeline() }
    }

    private fun maybeShutdown() {
        camHandler.post {
            if (pipelineOn && !needPipeline()) stopPipeline()
            main.post {
                if (instance === this && !uiVisible && !armed && !isRecording) {
                    if (writer.busy) {
                        main.postDelayed({ maybeShutdown() }, 1000)
                    } else {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun updateWakeLock() {
        if (armed || isRecording) {
            if (!wakeLock.isHeld) wakeLock.acquire()
        } else if (wakeLock.isHeld) {
            wakeLock.release()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPipeline() {
        if (pipelineOn) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            notice = "BiteCam needs camera permission"
            return
        }
        pipelineOn = true
        cameraReady = false
        videoOffsetUs = Long.MIN_VALUE
        calFrames = 0
        lastKeyPtsUs = Long.MIN_VALUE
        main.post { startOrientationSensor() }
        try {
            val cm = getSystemService(CameraManager::class.java)
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.first()
            val ch = cm.getCameraCharacteristics(id)

            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val bootClock = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            hasFlash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            activeArray = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val ratioRange = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (ratioRange != null) {
                zoomRatioApi = true
                zoomMin = ratioRange.lower
                zoomMax = ratioRange.upper
            } else {
                zoomRatioApi = false
                zoomMin = 1f
                zoomMax = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            }
            zoom = zoom.coerceIn(zoomMin, maxOf(zoomMin, zoomMax))
            hasOis = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
            afVideo = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                ?.contains(CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true
            fpsRange = pickFps(ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))

            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: throw IllegalStateException("no camera sizes")
            val vs = pickVideoSize(map, prefs.uhd && !forceHd)
            videoSize = vs
            val ps = pickPreviewSize(map)
            previewSize = ps
            previewTexture.setDefaultBufferSize(ps.width, ps.height)

            synchronized(lock) {
                videoRing.clear(); audioRing.clear()
                videoFormat = null; audioFormat = null
            }
            startEncoder(vs)
            startAudio(false)
            cm.openCamera(id, stateCallback, camHandler)
        } catch (e: Exception) {
            Log.e(TAG, "startPipeline", e)
            notice = "Camera couldn't start. Retrying…"
            stopPipeline()
            scheduleRetry()
        }
    }

    private fun stopPipeline() {
        pipelineOn = false
        main.post { stopOrientationSensor() }
        cameraReady = false
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        audio?.stop()
        audio = null
        val enc = encoder
        encoder = null
        if (enc != null) {
            try { enc.stop() } catch (_: Exception) {}
            try { enc.release() } catch (_: Exception) {}
        }
        try { encoderSurface?.release() } catch (_: Exception) {}
        encoderSurface = null
        synchronized(lock) {
            if (muxing) { writer.stop(); muxing = false } // wantRecord stays: recording resumes if the camera comes back
            videoRing.clear(); audioRing.clear()
            videoFormat = null; audioFormat = null
        }
    }

    private fun scheduleRetry() {
        camHandler.postDelayed({ if (!pipelineOn && needPipeline()) startPipeline() }, 3000)
    }

    private fun onCameraLost(msg: String) {
        notice = msg
        stopPipeline()
        scheduleRetry()
    }

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(cam: CameraDevice) {
            if (!pipelineOn) { cam.close(); return }
            device = cam
            createSession(cam)
        }
        override fun onDisconnected(cam: CameraDevice) {
            cam.close()
            if (device === cam) device = null
            if (pipelineOn) onCameraLost("Another app took the camera. Retrying…")
        }
        override fun onError(cam: CameraDevice, error: Int) {
            cam.close()
            if (device === cam) device = null
            if (pipelineOn) onCameraLost("Camera error ($error). Retrying…")
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(cam: CameraDevice) {
        val enc = encoderSurface ?: return
        try {
            cam.createCaptureSession(listOf(enc, previewSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== cam || !pipelineOn) { s.close(); return }
                    session = s
                    cameraReady = true
                    applyRepeating()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if ((videoSize?.width ?: 0) >= 3840 && !forceHd) {
                        forceHd = true
                        onCameraLost("4K couldn't start with preview, using 1080p")
                    } else {
                        onCameraLost("Camera setup failed. Retrying…")
                    }
                }
            }, camHandler)
        } catch (e: Exception) {
            onCameraLost("Camera setup failed. Retrying…")
        }
    }

    /** Re-sends the camera settings (zoom, torch, preview on/off). Camera thread only. */
    private fun applyRepeating() {
        val s = session ?: return
        val d = device ?: return
        val enc = encoderSurface ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            b.addTarget(enc)
            if (uiVisible) b.addTarget(previewSurface)
            fpsRange?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            if (afVideo) b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            if (hasOis) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            if (zoomRatioApi) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            } else {
                activeArray?.let { a ->
                    val w = (a.width() / zoom).toInt()
                    val h = (a.height() / zoom).toInt()
                    val l = a.left + (a.width() - w) / 2
                    val t = a.top + (a.height() - h) / 2
                    b.set(CaptureRequest.SCALER_CROP_REGION, Rect(l, t, l + w, t + h))
                }
            }
            val light = hasFlash && (torch xor blinkInvert)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.FLASH_MODE, if (light) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            s.setRepeatingRequest(b.build(), null, camHandler)
        } catch (e: Exception) {
            Log.w(TAG, "applyRepeating", e)
        }
    }

    // ---------- sizes ----------

    private fun pickFps(ranges: Array<Range<Int>>?): Range<Int>? {
        if (ranges == null) return null
        return ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
            ?: ranges.filter { it.upper == 30 }.maxByOrNull { it.lower }
    }

    private fun encoderName(size: Size): String? {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height)
        return try { MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(f) } catch (_: Exception) { null }
    }

    private fun pickVideoSize(map: StreamConfigurationMap, uhd: Boolean): Size {
        val sizes = map.getOutputSizes(MediaCodec::class.java)?.toList() ?: emptyList()
        val uhdSize = Size(3840, 2160)
        val hdSize = Size(1920, 1080)
        if (uhd) {
            if (sizes.contains(uhdSize) && encoderName(uhdSize) != null) return uhdSize
            notice = "4K isn't available here, recording in 1080p"
        }
        if (sizes.contains(hdSize) && encoderName(hdSize) != null) return hdSize
        return sizes.filter { it.width * 9 == it.height * 16 && it.width <= 1920 && encoderName(it) != null }
            .maxByOrNull { it.width } ?: Size(1280, 720)
    }

    private fun pickPreviewSize(map: StreamConfigurationMap): Size {
        val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1280, 720)
        return sizes.filter { it.width * 9 == it.height * 16 && it.width <= 1920 }
            .maxByOrNull { it.width.toLong() * it.height } ?: Size(1280, 720)
    }

    // ---------- video encoder ----------

    private fun startEncoder(size: Size) {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (size.width >= 3840) 40_000_000 else 16_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // a key frame every second keeps pre-roll accurate
        }
        val name = encoderName(size)
        val codec = if (name != null) MediaCodec.createByCodecName(name)
        else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.setCallback(videoCallback, codecHandler)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoderSurface = codec.createInputSurface()
        codec.start()
        encoder = codec
    }

    private val videoCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val arr = ByteArray(info.size)
                        buf.get(arr)
                        onVideoSample(Sample(arr, info.presentationTimeUs, info.flags))
                    }
                    // Don't trust the phone to make a key frame every second: ask for one.
                    if ((info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                        lastKeyPtsUs = info.presentationTimeUs
                    } else if (lastKeyPtsUs == Long.MIN_VALUE || info.presentationTimeUs - lastKeyPtsUs > 1_000_000L) {
                        needKeyFrame = true
                        lastKeyPtsUs = info.presentationTimeUs // don't ask again until next second
                    }
                }
                codec.releaseOutputBuffer(index, false)
                if (needKeyFrame) {
                    needKeyFrame = false
                    codec.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                }
            } catch (e: IllegalStateException) {
                // encoder is being shut down
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "video encoder", e)
            camHandler.post { if (pipelineOn) onCameraLost("Video encoder error. Retrying…") }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            synchronized(lock) { videoFormat = format }
        }
    }

    private fun onVideoSample(raw: Sample) {
        val s = retime(raw) ?: return
        synchronized(lock) {
            videoRing.add(s)
            videoRing.trimVideo(if (preRollOn) PRE_ROLL_US else 0L)
            videoRing.firstPts()?.let { audioRing.trimBefore(it - 500_000) }
            if (muxing) writer.video(s)
            else if (wantRecord) tryBeginMux()
        }
    }

    /**
     * Sound is always stamped with the phone's monotonic clock. Camera frames can be stamped
     * with a different clock (it varies by phone), so every frame is moved onto the sound's
     * clock before it is stored. That keeps picture and sound in sync on any phone.
     */
    private fun retime(raw: Sample): Sample? {
        if (videoOffsetUs == Long.MIN_VALUE || calFrames < CAL_FRAMES) {
            val mono = System.nanoTime() / 1000L
            val boot = SystemClock.elapsedRealtimeNanos() / 1000L
            if (videoOffsetUs == Long.MIN_VALUE && calFrames == 0) {
                val behindBoot = boot - raw.ptsUs
                val behindMono = mono - raw.ptsUs
                when {
                    behindMono in 0..1_000_000L -> { videoOffsetUs = 0L; calFrames = CAL_FRAMES; Log.i(TAG, "camera clock: monotonic") }
                    behindBoot in 0..1_000_000L -> { videoOffsetUs = mono - boot; calFrames = CAL_FRAMES; Log.i(TAG, "camera clock: boot") }
                }
            }
            if (calFrames < CAL_FRAMES) {
                // Unknown clock: measure. The smallest gap seen is the true offset plus a few ms.
                val off = mono - raw.ptsUs
                if (videoOffsetUs == Long.MIN_VALUE || off < videoOffsetUs) videoOffsetUs = off
                calFrames++
                if (calFrames == CAL_FRAMES) Log.i(TAG, "camera clock: measured offset ${videoOffsetUs}us")
                return null // frames used for measuring are not kept
            }
        }
        return Sample(raw.data, raw.ptsUs + videoOffsetUs, raw.flags)
    }

    private fun onAudioSample(s: Sample) {
        synchronized(lock) {
            audioRing.add(s)
            if (videoRing.isEmpty()) audioRing.trimBefore(s.ptsUs - 2_000_000)
            if (muxing) writer.audio(s)
        }
    }

    /** Starts the file: first the remembered pre-roll, then live footage. Lock held. */
    private fun tryBeginMux() {
        val vf = videoFormat ?: return
        val af = audioFormat
        if (af == null && !audioFailed) return
        var vids = videoRing.snapshot()
        if (!preRollOn) {
            // No pre-roll: begin on the first key frame from the moment of the press.
            val i = vids.indexOfFirst { it.isKey && it.ptsUs >= pressPtsUs - 150_000L }
            if (i < 0) return
            vids = vids.subList(i, vids.size)
        }
        if (vids.isEmpty() || !vids[0].isKey) return
        val start = vids[0].ptsUs
        val auds = if (af != null) audioRing.snapshot().filter { it.ptsUs >= start } else emptyList()
        writer.start(vf, af, orientationHint())
        var i = 0
        var j = 0
        while (i < vids.size || j < auds.size) {
            if (j >= auds.size || (i < vids.size && vids[i].ptsUs <= auds[j].ptsUs)) writer.video(vids[i++])
            else writer.audio(auds[j++])
        }
        muxing = true
    }

    private fun startOrientationSensor() {
        if (orientationListener != null) return
        val l = object : OrientationEventListener(this, android.hardware.SensorManager.SENSOR_DELAY_NORMAL) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return // lying flat: keep the last good reading
                physicalOrientation = ((o + 45) / 90 % 4) * 90
            }
        }
        if (l.canDetectOrientation()) { l.enable(); orientationListener = l }
    }

    private fun stopOrientationSensor() {
        orientationListener?.disable()
        orientationListener = null
    }

    private fun orientationHint(): Int {
        // Best: how the phone is actually held right now, from the motion sensor.
        val phys = physicalOrientation
        if (phys >= 0) return (sensorOrientation + phys) % 360
        // Fallback: the screen's rotation, matched to the chosen setup.
        var r = deviceRotation
        if (prefs.landscape) {
            if (r != 90 && r != 270) r = 90
        } else {
            if (r != 0 && r != 180) r = 0
        }
        return ((sensorOrientation - r) % 360 + 360) % 360
    }

    // ---------- audio ----------

    private fun startAudio(bootClock: Boolean) {
        audioFailed = false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            audioFailed = true
            return
        }
        audio = AudioCapture(
            bootClock,
            onFormat = { f -> synchronized(lock) { audioFormat = f } },
            onSample = { s -> onAudioSample(s) },
            onFailed = { audioFailed = true },
        ).also {
            it.preferredDevice = currentMic
            it.start()
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshMic()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshMic()
    }

    private fun micPriority(type: Int): Int = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> 0 // DJI receiver in the USB-C port
        AudioDeviceInfo.TYPE_BLE_HEADSET -> 1
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> 2
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> 3
        else -> 99
    }

    /** Finds an external mic (e.g. DJI Mic Mini 2) and records from it instead of the phone mic. */
    private fun refreshMic() {
        val inputs = try { audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS) } catch (_: Exception) { emptyArray() }
        val ext = inputs.filter { micPriority(it.type) < 99 }.minByOrNull { micPriority(it.type) }
        currentMic = ext
        externalMic = ext != null
        val product = ext?.productName?.toString()?.trim().orEmpty()
        micLabel = when {
            ext == null -> "Phone mic"
            product.contains("DJI", ignoreCase = true) -> "DJI mic"
            product.isNotEmpty() -> product
            else -> "External mic"
        }
        audio?.preferredDevice = ext
        if (ext?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && Build.VERSION.SDK_INT >= 31) {
            try {
                audioManager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    ?.let { usingSco = audioManager.setCommunicationDevice(it) }
            } catch (_: Exception) {}
        } else {
            clearSco()
        }
    }

    private fun clearSco() {
        if (usingSco && Build.VERSION.SDK_INT >= 31) {
            try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
        }
        usingSco = false
    }

    // ================= remote button (works with screen off) =================

    private fun setupMediaSession() {
        mediaSession = MediaSession(this, "BiteCamRemote")
        // Taking over volume control means volume-button remotes reach us even when the screen is off.
        mediaSession.setPlaybackToRemote(object : VolumeProvider(VolumeProvider.VOLUME_CONTROL_RELATIVE, 100, 50) {
            override fun onAdjustVolume(direction: Int) {
                if (direction != 0) main.post { onRemotePress() }
            }
        })
        mediaSession.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val ev: KeyEvent? = if (Build.VERSION.SDK_INT >= 33) {
                    mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                }
                if (ev != null && ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) main.post { onRemotePress() }
                return true
            }
        }, main)
        mediaSession.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                .build()
        )
    }

    // ================= beep + flash signals =================

    private fun signal(times: Int) {
        signalTimes = times
        signalSeq++
        if (prefs.beep) beep(times)
        if (prefs.flashSignal) blink(times)
    }

    private fun beep(times: Int) {
        Thread {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                repeat(times) {
                    tg.startTone(ToneGenerator.TONE_PROP_BEEP, 160)
                    Thread.sleep(330)
                }
                Thread.sleep(200)
                tg.release()
            } catch (e: Exception) {
                Log.w(TAG, "beep", e)
            }
        }.start()
    }

    private fun blink(times: Int) {
        Thread {
            var waited = 0
            while (session == null && waited < 4000) { Thread.sleep(100); waited += 100 }
            if (session == null || !hasFlash) return@Thread
            repeat(times) {
                blinkInvert = true
                camHandler.post { applyRepeating() }
                Thread.sleep(200)
                blinkInvert = false
                camHandler.post { applyRepeating() }
                Thread.sleep(250)
            }
        }.start()
    }

    // ================= notification =================

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL, "BiteCam status", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = when {
            isRecording -> "Recording. Press the remote to stop"
            armed -> "Armed. Press the remote to record"
            else -> "Ready"
        }
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("BiteCam")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (armed) {
            val pi = PendingIntent.getService(
                this, 1,
                Intent(this, CameraService::class.java).setAction(ACTION_DISARM),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            b.addAction(Notification.Action.Builder(null as Icon?, "Disarm", pi).build())
        }
        return b.build()
    }

    private fun updateNotification() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {}
    }

    private fun fmtDur(us: Long): String {
        val s = (us / 1_000_000L).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }
}
