package com.joy.lightrec

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.nio.ByteBuffer

/** ভিডিও ও অডিও দুটো ট্র্যাক নিরাপদে একই MP4 ফাইলে লেখে। */
class Mux(
    private val m: MediaMuxer,
    private val expected: Int,
    private val onFinish: () -> Unit
) {
    private class Pending(val track: Int, val data: ByteArray, val info: MediaCodec.BufferInfo)

    private val pending = ArrayList<Pending>()
    private var added = 0
    private var started = false
    private var done = 0

    @Synchronized
    fun addTrack(f: MediaFormat): Int {
        val t = m.addTrack(f)
        added++
        if (added == expected) {
            m.start()
            started = true
            for (p in pending) write0(p.track, ByteBuffer.wrap(p.data), p.info)
            pending.clear()
        }
        return t
    }

    @Synchronized
    fun write(t: Int, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (started) {
            write0(t, buf, info)
        } else {
            val b = ByteArray(info.size)
            buf.get(b)
            val i = MediaCodec.BufferInfo()
            i.set(0, info.size, info.presentationTimeUs, info.flags)
            pending.add(Pending(t, b, i))
        }
    }

    private fun write0(t: Int, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        try { m.writeSampleData(t, buf, info) } catch (_: Exception) { }
    }

    @Synchronized
    fun trackDone() {
        done++
        if (done == expected) {
            try { if (started) m.stop() } catch (_: Exception) { }
            try { m.release() } catch (_: Exception) { }
            onFinish()
        }
    }
}
