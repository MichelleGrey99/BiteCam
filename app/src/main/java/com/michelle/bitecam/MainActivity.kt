package com.michelle.bitecam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.util.Size
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.min

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private val ui = Handler(Looper.getMainLooper())

    // views (re-bound when the layout is swapped)
    private lateinit var root: FrameLayout
    private lateinit var chrome: FrameLayout
    private lateinit var preview: TextureView
    private lateinit var flashOverlay: View
    private lateinit var status: TextView
    private lateinit var info: TextView
    private lateinit var micView: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var zoomBar: SeekBar
    private lateinit var btnFlash: ImageButton
    private lateinit var btnRec: View
    private lateinit var recDot: View
    private lateinit var btnZoomReset: TextView
    private lateinit var btnArm: TextView
    private lateinit var hint: TextView
    private lateinit var blackOverlay: View
    private lateinit var blackText: TextView

    private var layoutIsLand: Boolean? = null
    private var visible = false
    private var userZooming = false
    private var lastSignalSeq = -1
    private var lastTouch = 0L
    private var blackShown = false
    private var lastPreviewSize: Size? = null
    private var lastInfoAt = 0L
    private var infoText = ""
    private var showingOverLock = false
    private lateinit var scaleDetector: ScaleGestureDetector

    private val accent = Color.parseColor("#2ED3B7")
    private val red = Color.parseColor("#FF3B30")
    private val idle = Color.parseColor("#40FFFFFF")

    private val requiredPerms = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    // ================= lifecycle =================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        applyOrientation()
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val s = CameraService.instance ?: return false
                s.setZoom(s.zoom * d.scaleFactor)
                return true
            }
        })
        inflateUi()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, ui)

        if (!prefs.profileChosen) askProfile()
        if (!hasPerms()) {
            val perms = requiredPerms + Manifest.permission.POST_NOTIFICATIONS
            requestPermissions(perms, 1)
        }
        if (savedInstanceState == null) UpdateChecker.check(this, silent = true)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        lastTouch = SystemClock.elapsedRealtime()
        if (hasPerms()) startCamera()
        ui.post(tick)
    }

    override fun onStop() {
        visible = false
        ui.removeCallbacks(tick)
        if (blackShown) hideBlack()
        CameraService.instance?.setUiVisible(false)
        super.onStop()
    }

    override fun onDestroy() {
        try { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val land = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (land != layoutIsLand) inflateUi() else configureTransform()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasPerms()) {
            if (visible) startCamera()
        } else {
            AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Camera and microphone needed")
                .setMessage("BiteCam needs the camera and microphone to record. Please allow them in Settings.")
                .setPositiveButton("Open Settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun hasPerms() = requiredPerms.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun startCamera() {
        val s = CameraService.instance
        if (s == null) CameraService.start(this) else s.setUiVisible(true)
    }

    private fun applyOrientation() {
        requestedOrientation = if (prefs.landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    // ================= layout =================

    private fun inflateUi() {
        layoutIsLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        setContentView(R.layout.activity_main)
        root = findViewById(R.id.root)
        chrome = findViewById(R.id.chrome)
        preview = findViewById(R.id.preview)
        flashOverlay = findViewById(R.id.flashOverlay)
        status = findViewById(R.id.status)
        info = findViewById(R.id.info)
        micView = findViewById(R.id.mic)
        zoomLabel = findViewById(R.id.zoomLabel)
        zoomBar = findViewById(R.id.zoomBar)
        btnFlash = findViewById(R.id.btnFlash)
        btnRec = findViewById(R.id.btnRec)
        recDot = findViewById(R.id.recDot)
        btnZoomReset = findViewById(R.id.btnZoomReset)
        btnArm = findViewById(R.id.btnArm)
        hint = findViewById(R.id.hint)
        blackOverlay = findViewById(R.id.blackOverlay)
        blackText = findViewById(R.id.blackText)

        micView.background = pill(Color.parseColor("#66000000"))
        info.text = infoText

        root.setOnApplyWindowInsetsListener { _, insets ->
            val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            chrome.setPadding(i.left, i.top, i.right, i.bottom)
            insets
        }

        preview.surfaceTextureListener = textureListener
        preview.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> configureTransform() }
        preview.setOnTouchListener { _, e -> scaleDetector.onTouchEvent(e); true }

        btnArm.setOnClickListener { toggleArm() }
        btnRec.setOnClickListener { CameraService.instance?.toggleRecording() }
        btnFlash.setOnClickListener { CameraService.instance?.let { it.setTorch(!it.torch) } }
        btnZoomReset.setOnClickListener { CameraService.instance?.setZoom(1f) }
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<View>(R.id.btnUpdate).setOnClickListener { UpdateChecker.check(this, silent = false) }
        blackOverlay.setOnClickListener { hideBlack() }

        zoomBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val s = CameraService.instance ?: return
                s.setZoom(s.zoomMin + (s.zoomMax - s.zoomMin) * p / 1000f)
            }
            override fun onStartTrackingTouch(sb: SeekBar) { userZooming = true }
            override fun onStopTrackingTouch(sb: SeekBar) { userZooming = false }
        })

        lastPreviewSize = null
        root.requestApplyInsets()
        refresh()
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        cornerRadius = 999f
        setColor(color)
    }

    // ================= preview =================

    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { ui.post { attachPreview() } }
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = configureTransform()
        // Never let the view destroy our shared camera texture.
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = st !== CameraService.previewTexture
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    }

    private fun attachPreview() {
        val tex = CameraService.previewTexture
        if (preview.surfaceTexture !== tex) {
            try { preview.setSurfaceTexture(tex) } catch (_: Exception) {}
        }
        configureTransform()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            configureTransform()
            CameraService.instance?.setDeviceRotation(rotationDeg())
        }
    }

    private fun rotationDeg(): Int = when (display?.rotation ?: Surface.ROTATION_0) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    /** Rotates and fits the camera image to the screen without stretching. */
    private fun configureTransform() {
        if (!::preview.isInitialized) return
        val ps = CameraService.instance?.previewSize ?: Size(1920, 1080)
        val vw = preview.width.toFloat()
        val vh = preview.height.toFloat()
        if (vw == 0f || vh == 0f) return
        val rotation = display?.rotation ?: Surface.ROTATION_0
        val matrix = Matrix()
        val cx = vw / 2f
        val cy = vh / 2f
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val viewRect = RectF(0f, 0f, vw, vh)
            val bufferRect = RectF(0f, 0f, ps.height.toFloat(), ps.width.toFloat())
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = min(vh / ps.height, vw / ps.width)
            matrix.postScale(scale, scale, cx, cy)
            matrix.postRotate(90f * (rotation - 2), cx, cy)
        } else {
            val contentW = ps.height.toFloat()
            val contentH = ps.width.toFloat()
            val scale = min(vw / contentW, vh / contentH)
            matrix.setScale(contentW * scale / vw, contentH * scale / vh, cx, cy)
            if (rotation == Surface.ROTATION_180) matrix.postRotate(180f, cx, cy)
        }
        preview.setTransform(matrix)
    }

    // ================= screen refresh (4× per second) =================

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 250)
        }
    }

    private fun refresh() {
        if (!::btnArm.isInitialized) return
        val s = CameraService.instance

        if (s != null && preview.surfaceTexture !== CameraService.previewTexture) attachPreview()
        if (s?.previewSize != null && s.previewSize != lastPreviewSize) {
            lastPreviewSize = s.previewSize
            configureTransform()
        }

        val armed = s?.armed == true
        val rec = s?.isRecording == true

        // status pill
        when {
            s == null -> { status.text = "STARTING"; status.background = pill(idle) }
            rec -> {
                val secs = (SystemClock.elapsedRealtime() - s.recordStartedAt) / 1000
                status.text = "● REC  %d:%02d".format(secs / 60, secs % 60)
                status.background = pill(red)
            }
            armed -> { status.text = "ARMED"; status.background = pill(accent) }
            else -> { status.text = "READY"; status.background = pill(idle) }
        }

        // arm button
        btnArm.text = if (armed) "DISARM" else "ARM"
        btnArm.background = if (armed) pill(Color.parseColor("#33FFFFFF")).apply { setStroke(3, accent) } else pill(accent)
        btnArm.setTextColor(if (armed) accent else Color.parseColor("#06231E"))

        // record button: circle → rounded square while recording
        recDot.setBackgroundResource(if (rec) R.drawable.bg_rec_square else R.drawable.bg_rec_dot)
        recDot.scaleX = if (rec) 0.55f else 1f
        recDot.scaleY = if (rec) 0.55f else 1f

        // flash
        btnFlash.visibility = if (s != null && !s.hasFlash && s.cameraReady) View.INVISIBLE else View.VISIBLE
        btnFlash.setImageResource(if (s?.torch == true) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
        btnFlash.imageTintList = android.content.res.ColorStateList.valueOf(if (s?.torch == true) Color.parseColor("#FFD54F") else Color.WHITE)

        // zoom
        if (s != null) {
            zoomLabel.text = "%.1f×".format(s.zoom)
            if (!userZooming && s.zoomMax > s.zoomMin) {
                zoomBar.progress = (((s.zoom - s.zoomMin) / (s.zoomMax - s.zoomMin)) * 1000).toInt()
            }
            zoomBar.isEnabled = s.zoomMax > s.zoomMin
        }

        // mic
        micView.text = s?.micLabel ?: "Phone mic"
        micView.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(if (s?.externalMic == true) accent else Color.WHITE)

        // hint
        val res = s?.videoSize?.let { if (it.width >= 3840) "4K" else "${it.height}p" } ?: if (prefs.uhd) "4K" else "1080p"
        val pre = if (prefs.preRoll) "Pre-roll 10 s" else "Pre-roll off"
        hint.text = when {
            rec -> "Recording · press the remote again to stop"
            armed -> "Armed · press the remote to record · $pre"
            else -> "$res · $pre · Tap ARM, then use your remote"
        }

        // battery + space, every 10 s
        val now = SystemClock.elapsedRealtime()
        if (now - lastInfoAt > 10_000) {
            lastInfoAt = now
            infoText = batteryAndSpace(s)
            info.text = infoText
        }

        // start/stop flash on screen
        if (s != null && s.signalSeq != lastSignalSeq) {
            if (lastSignalSeq != -1) flashScreen(s.signalTimes)
            lastSignalSeq = s.signalSeq
        }

        // messages from the camera
        s?.notice?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show(); s.notice = null }

        // over the lock screen only while armed
        if (armed != showingOverLock) { showingOverLock = armed; setShowWhenLocked(armed) }

        if (s != null && visible) s.setDeviceRotation(rotationDeg())

        // black-screen mode
        if (armed && prefs.blackScreen) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (!blackShown && now - lastTouch > 15_000) showBlack()
            if (blackShown) {
                blackText.text = if (rec) "● REC" else "ARMED · tap to wake"
                blackText.setTextColor(if (rec) Color.parseColor("#3A0F0C") else Color.parseColor("#2A2A2A"))
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (blackShown) hideBlack()
        }
    }

    private fun batteryAndSpace(s: CameraService?): String {
        val bat = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bat?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val free = try { StatFs(Environment.getExternalStorageDirectory().path).availableBytes } catch (_: Exception) { -1L }
        val bytesPerHour = if ((s?.videoSize?.width ?: if (prefs.uhd) 3840 else 1920) >= 3840) 18_100_000_000L else 7_300_000_000L
        val parts = mutableListOf<String>()
        if (pct >= 0) parts += "Battery $pct%"
        if (free >= 0) {
            val gb = free / 1_000_000_000.0
            parts += "%.0f GB free (≈%.0f h)".format(gb, free.toDouble() / bytesPerHour)
        }
        return parts.joinToString("  ·  ")
    }

    private fun flashScreen(times: Int) {
        for (i in 0 until times) {
            ui.postDelayed({
                flashOverlay.alpha = 0.8f
                flashOverlay.animate().alpha(0f).setDuration(220).start()
            }, i * 420L)
        }
    }

    // ================= arm / remote =================

    private fun toggleArm() {
        val s = CameraService.instance ?: return
        if (s.armed) {
            s.disarm()
        } else {
            s.arm(rotationDeg())
            lastTouch = SystemClock.elapsedRealtime()
            maybeAskBattery()
        }
    }

    private fun isRemoteKey(code: Int) = code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN ||
        code == KeyEvent.KEYCODE_CAMERA || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
        code == KeyEvent.KEYCODE_HEADSETHOOK || code == KeyEvent.KEYCODE_ENTER

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val s = CameraService.instance
        if (s != null && s.armed && isRemoteKey(keyCode)) {
            if (event.repeatCount == 0) s.onRemotePress()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val s = CameraService.instance
        if (s != null && s.armed && isRemoteKey(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        lastTouch = SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(ev)
    }

    private fun showBlack() {
        blackShown = true
        blackOverlay.visibility = View.VISIBLE
        window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF }
        CameraService.instance?.setUiVisible(false) // no preview = less power
    }

    private fun hideBlack() {
        blackShown = false
        lastTouch = SystemClock.elapsedRealtime()
        blackOverlay.visibility = View.GONE
        window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        if (visible) CameraService.instance?.setUiVisible(true)
    }

    // ================= dialogs =================

    private fun maybeAskBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName) || prefs.batteryAsked) return
        prefs.batteryAsked = true
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Keep BiteCam running all day")
            .setMessage("So your phone doesn't put BiteCam to sleep during a long session, allow it to run without battery restrictions.")
            .setPositiveButton("Allow") { _, _ -> openBatterySettings() }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun openBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
        }
    }

    private fun askProfile() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("How does this phone record?")
            .setItems(arrayOf("Landscape · 4K", "Portrait · 1080p")) { _, which ->
                prefs.profileChosen = true
                setProfile(which)
            }
            .setCancelable(false)
            .show()
    }

    private fun setProfile(p: Int) {
        if (prefs.profile == p) return
        prefs.profile = p
        applyOrientation()
        CameraService.instance?.reloadSettings()
    }

    private fun showSettings() {
        val s = CameraService.instance
        val v = layoutInflater.inflate(R.layout.settings, null)
        val group = v.findViewById<RadioGroup>(R.id.profileGroup)
        val land = v.findViewById<RadioButton>(R.id.profLand)
        val port = v.findViewById<RadioButton>(R.id.profPort)
        val swPre = v.findViewById<Switch>(R.id.swPreroll)
        val swBeep = v.findViewById<Switch>(R.id.swBeep)
        val swFlash = v.findViewById<Switch>(R.id.swFlash)
        val swBlack = v.findViewById<Switch>(R.id.swBlack)
        val pm = getSystemService(PowerManager::class.java)

        (if (prefs.profile == 0) land else port).isChecked = true
        swPre.isChecked = prefs.preRoll
        swBeep.isChecked = prefs.beep
        swFlash.isChecked = prefs.flashSignal
        swBlack.isChecked = prefs.blackScreen
        val locked = s?.isRecording == true
        land.isEnabled = !locked
        port.isEnabled = !locked
        swPre.isEnabled = !locked

        v.findViewById<Button>(R.id.btnBattery).apply {
            text = if (pm.isIgnoringBatteryOptimizations(packageName)) "All-day running: allowed ✓" else "Allow all-day running"
            setOnClickListener { openBatterySettings() }
        }
        v.findViewById<Button>(R.id.btnCheckUpdate).setOnClickListener { UpdateChecker.check(this, silent = false) }
        v.findViewById<TextView>(R.id.version).text = "BiteCam v${BuildConfig.VERSION_NAME}"

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Settings")
            .setView(v)
            .setPositiveButton("Done") { _, _ ->
                val newProfile = if (group.checkedRadioButtonId == R.id.profPort) 1 else 0
                val preChanged = swPre.isChecked != prefs.preRoll
                prefs.beep = swBeep.isChecked
                prefs.flashSignal = swFlash.isChecked
                prefs.blackScreen = swBlack.isChecked
                prefs.preRoll = swPre.isChecked
                if (newProfile != prefs.profile) setProfile(newProfile)
                else if (preChanged) CameraService.instance?.reloadSettings()
                lastTouch = SystemClock.elapsedRealtime()
            }
            .show()
    }
}
