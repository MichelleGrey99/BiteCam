package com.michelle.bitecam

import android.media.MediaCodec

/** One encoded video frame or audio packet. */
class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int) {
    val isKey: Boolean get() = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
}

/** Rolling memory of the last few seconds of encoded samples (the pre-roll). */
class SampleRing {
    private val items = ArrayDeque<Sample>()

    fun add(s: Sample) = items.addLast(s)
    fun clear() = items.clear()
    fun isEmpty() = items.isEmpty()
    fun snapshot(): List<Sample> = items.toList()
    fun firstPts(): Long? = items.firstOrNull()?.ptsUs

    /**
     * Keep video from the newest key frame that is at least [windowUs] old.
     * Starting on a key frame means the saved clip always plays cleanly.
     */
    fun trimVideo(windowUs: Long) {
        val newest = items.lastOrNull()?.ptsUs ?: return
        val cutoff = newest - windowUs
        var keep = -1
        var i = 0
        for (s in items) {
            if (s.ptsUs > cutoff) break
            if (s.isKey) keep = i
            i++
        }
        if (keep > 0) repeat(keep) { items.removeFirst() }
        while (items.isNotEmpty() && !items.first().isKey) items.removeFirst()
    }

    fun trimBefore(ptsUs: Long) {
        while (items.isNotEmpty() && items.first().ptsUs < ptsUs) items.removeFirst()
    }
}
