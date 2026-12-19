package com.michelle.bitecam

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log

/**
 * Records sound (phone mic, or an external mic such as the DJI Mic Mini 2
 * receiver) and encodes it to AAC. Timestamps use the same clock as the camera
 * so picture and sound stay in sync, even over long sessions.
 */
class AudioCapture(
    initialBootClock: Boolean,
    private val onFormat: (MediaFormat) -> Unit,
    private val onSample: (Sample) -> Unit,
    private val onFailed: () -> Unit,
) {
    @Volatile private var running = false
    /** Which clock to stamp audio with; the camera may use either. Can change while running. */
    @Volatile var bootTimeClock: Boolean = initialBootClock
        set(value) {
            if (field != value) { field = value; clockChanged = true }
        }
    @Volatile private var clockChanged = false
    @Volatile private var record: AudioRecord? = null
    private var thread: Thread? = null

    @Volatile var preferredDevice: AudioDeviceInfo? = null
        set(value) {
            field = value
            try { record?.setPreferredDevice(value) } catch (_: Exception) {}
        }

    fun start() {
        running = true
        thread = Thread({ runLoop() }, "Audio").apply { start() }
    }

    fun stop() {
        running = false
        try { thread?.join(2000) } catch (_: InterruptedException) {}
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun runLoop() {
        val rate = 48000
        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val bytesPerFrame = 4
        val minBuf = AudioRecord.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val dev = preferredDevice
        val source = if (dev != null) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.CAMCORDER

        val rec: AudioRecord
        try {
            rec = AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(channelMask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 4, 65536))
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord failed", e)
            onFailed(); return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release(); onFailed(); return
        }
        rec.setPreferredDevice(dev)
        record = rec

        val codec: MediaCodec
        try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            Log.e(TAG, "AAC encoder failed", e)
            record = null; rec.release(); onFailed(); return
        }

        val ts = AudioTimestamp()
        val info = MediaCodec.BufferInfo()
        var framesRead = 0L
        var lastPts = -1L

        try {
            rec.startRecording()
            while (running) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)
                    if (buf == null) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, 0)
                    } else {
                        buf.clear()
                        val want = (minOf(4096, buf.capacity()) / bytesPerFrame) * bytesPerFrame
                        val n = rec.read(buf, want)
                        if (n > 0) {
                            if (clockChanged) { clockChanged = false; lastPts = -1L }
                            val timebase = if (bootTimeClock) AudioTimestamp.TIMEBASE_BOOTTIME else AudioTimestamp.TIMEBASE_MONOTONIC
                            var pts = ptsFor(rec, ts, timebase, framesRead, rate, n / bytesPerFrame)
                            if (pts <= lastPts) pts = lastPts + 1
                            lastPts = pts
                            framesRead += n / bytesPerFrame
                            codec.queueInputBuffer(inIdx, 0, n, pts, 0)
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, 0)
                            Thread.sleep(20)
                        }
                    }
                }
                drain(codec, info)
            }
        } catch (e: Exception) {
            Log.e(TAG, "audio loop", e)
            if (running) onFailed()
        } finally {
            record = null
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
        }
    }

    private fun ptsFor(rec: AudioRecord, ts: AudioTimestamp, timebase: Int, framesBefore: Long, rate: Int, frames: Int): Long {
        return if (rec.getTimestamp(ts, timebase) == AudioRecord.SUCCESS) {
            (ts.nanoTime + (framesBefore - ts.framePosition) * 1_000_000_000L / rate) / 1000L
        } else {
            val nowNs = if (bootTimeClock) SystemClock.elapsedRealtimeNanos() else System.nanoTime()
            nowNs / 1000L - frames * 1_000_000L / rate
        }
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, 0)
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                onFormat(codec.outputFormat)
            } else if (idx >= 0) {
                val out = codec.getOutputBuffer(idx)
                if (out != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    val arr = ByteArray(info.size)
                    out.get(arr)
                    onSample(Sample(arr, info.presentationTimeUs, info.flags))
                }
                codec.releaseOutputBuffer(idx, false)
            } else {
                break
            }
        }
    }

    companion object { private const val TAG = "AudioCapture" }
}
