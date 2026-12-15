package com.raed.videotoaudio

/** Thin wrapper around the native LAME MP3 encoder. Not thread-safe; one instance per file. */
class LameEncoder(sampleRate: Int, val channels: Int, bitrate: Int, quality: Int = 3) : AutoCloseable {
    private var handle: Long = nativeInit(sampleRate, channels, bitrate, quality)
    private var out = ByteArray(16 * 1024)

    init {
        if (handle == 0L) throw IllegalStateException("تعذر تهيئة مشفّر MP3 (تردد $sampleRate)")
    }

    /** pcm holds [frames * channels] interleaved samples. Returns encoded bytes view (buffer, length). */
    fun encode(pcm: ShortArray, frames: Int): Pair<ByteArray, Int> {
        val need = (1.25 * frames + 7200).toInt()
        if (out.size < need) out = ByteArray(need)
        val n = nativeEncode(handle, pcm, frames, channels, out)
        if (n < 0) throw IllegalStateException("خطأ في التشفير ($n)")
        return out to n
    }

    fun flush(): Pair<ByteArray, Int> {
        if (out.size < 7200) out = ByteArray(7200)
        val n = nativeFlush(handle, out)
        return out to maxOf(n, 0)
    }

    override fun close() {
        if (handle != 0L) { nativeClose(handle); handle = 0L }
    }

    companion object {
        init { System.loadLibrary("mp3lame_jni") }
        @JvmStatic private external fun nativeInit(sampleRate: Int, channels: Int, bitrate: Int, quality: Int): Long
        @JvmStatic private external fun nativeEncode(h: Long, pcm: ShortArray, frames: Int, channels: Int, out: ByteArray): Int
        @JvmStatic private external fun nativeFlush(h: Long, out: ByteArray): Int
        @JvmStatic private external fun nativeClose(h: Long)
    }
}
