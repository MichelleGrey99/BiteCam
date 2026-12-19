package com.michelle.bitecam

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue

/**
 * Writes clips to Movies/BiteCam on its own thread, so saving never
 * slows down the camera.
 */
class ClipWriter(
    private val context: Context,
    private val onSaved: (name: String, durationUs: Long) -> Unit,
    private val onError: (String) -> Unit,
) {
    private sealed class Job {
        class Start(val video: MediaFormat, val audio: MediaFormat?, val hint: Int) : Job()
        class Data(val isVideo: Boolean, val sample: Sample) : Job()
        object Stop : Job()
        object Quit : Job()
    }

    private val queue = LinkedBlockingQueue<Job>()

    @Volatile var busy = false
        private set

    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var name = ""
    private var vTrack = -1
    private var aTrack = -1
    private var firstVideoPts = -1L
    private var lastVideoPts = 0L
    private var videoCount = 0
    private var audioOffsetUs = 0L
    private var audioChecked = false

    private val thread = Thread({ loop() }, "ClipWriter").apply { start() }

    fun start(video: MediaFormat, audio: MediaFormat?, hint: Int) {
        busy = true
        queue.put(Job.Start(video, audio, hint))
    }
    fun video(s: Sample) = queue.put(Job.Data(true, s))
    fun audio(s: Sample) = queue.put(Job.Data(false, s))
    fun stop() = queue.put(Job.Stop)
    fun quit() = queue.put(Job.Quit)

    private fun loop() {
        while (true) {
            val job = try { queue.take() } catch (e: InterruptedException) { return }
            when (job) {
                is Job.Start -> begin(job)
                is Job.Data -> write(job)
                is Job.Stop -> finish()
                is Job.Quit -> { finish(); return }
            }
            if (muxer == null && queue.isEmpty()) busy = false
        }
    }

    private fun begin(job: Job.Start) {
        if (muxer != null) finish()
        busy = true
        try {
            name = "BiteCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camera")
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val u = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("could not create the video file")
            uri = u
            val fd = context.contentResolver.openFileDescriptor(u, "rw")
                ?: throw IllegalStateException("could not open the video file")
            pfd = fd
            val m = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            vTrack = m.addTrack(job.video)
            aTrack = if (job.audio != null) m.addTrack(job.audio) else -1
            m.setOrientationHint(job.hint)
            m.start()
            muxer = m
            firstVideoPts = -1L
            lastVideoPts = 0L
            videoCount = 0
            audioOffsetUs = 0L
            audioChecked = false
        } catch (e: Exception) {
            Log.e(TAG, "begin failed", e)
            onError("Couldn't save the clip: ${e.message}")
            cleanup(false)
        }
    }

    private fun write(job: Job.Data) {
        val m = muxer ?: return
        val track = if (job.isVideo) vTrack else aTrack
        if (track < 0) return
        val s = job.sample
        var pts = s.ptsUs
        if (!job.isVideo) {
            // Safety net: if sound and picture are on different clocks, line the sound up with the picture.
            if (!audioChecked && firstVideoPts >= 0) {
                audioChecked = true
                if (kotlin.math.abs(pts - lastVideoPts) > 3_000_000L) audioOffsetUs = lastVideoPts - pts
            }
            if (!audioChecked) return
            pts += audioOffsetUs
            if (pts < firstVideoPts) return
        }
        val info = MediaCodec.BufferInfo()
        info.set(0, s.data.size, pts, s.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
        try {
            m.writeSampleData(track, ByteBuffer.wrap(s.data), info)
            if (job.isVideo) {
                if (firstVideoPts < 0) firstVideoPts = s.ptsUs
                lastVideoPts = s.ptsUs
                videoCount++
            }
        } catch (e: Exception) {
            Log.w(TAG, "write failed", e)
        }
    }

    private fun finish() {
        if (muxer == null) return
        var ok = videoCount > 0
        try { muxer?.stop() } catch (e: Exception) { Log.e(TAG, "stop failed", e); ok = false }
        cleanup(ok)
        if (ok) onSaved(name, lastVideoPts - firstVideoPts)
        else onError("That clip was too short to save")
    }

    private fun cleanup(keep: Boolean) {
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        val u = uri
        uri = null
        if (u != null) {
            try {
                if (keep) {
                    val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    context.contentResolver.update(u, v, null, null)
                } else {
                    context.contentResolver.delete(u, null, null)
                }
            } catch (e: Exception) {
                Log.w(TAG, "finalise failed", e)
            }
        }
    }

    companion object { private const val TAG = "ClipWriter" }
}
