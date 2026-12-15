package com.raed.videotoaudio

import java.io.ByteArrayOutputStream

/** Builds an ID3v2.3 tag (title, album, optional front-cover JPEG). */
object Id3 {
    fun build(title: String, album: String?, coverJpeg: ByteArray?): ByteArray {
        val frames = ByteArrayOutputStream()
        frames.write(textFrame("TIT2", title))
        if (!album.isNullOrBlank()) frames.write(textFrame("TALB", album))
        frames.write(textFrame("TSSE", "Video to MP3 (LAME 3.99.5)"))
        if (coverJpeg != null && coverJpeg.isNotEmpty()) {
            val body = ByteArrayOutputStream()
            body.write(0) // ISO-8859-1 for mime/description
            body.write("image/jpeg".toByteArray(Charsets.ISO_8859_1)); body.write(0)
            body.write(3) // front cover
            body.write(0) // empty description
            body.write(coverJpeg)
            frames.write(frame("APIC", body.toByteArray()))
        }
        val data = frames.toByteArray()
        val out = ByteArrayOutputStream(data.size + 10)
        out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0))
        val s = data.size
        out.write((s shr 21) and 0x7F); out.write((s shr 14) and 0x7F)
        out.write((s shr 7) and 0x7F); out.write(s and 0x7F)
        out.write(data)
        return out.toByteArray()
    }

    private fun textFrame(id: String, text: String): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(1) // UTF-16 with BOM
        body.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        body.write(text.toByteArray(Charsets.UTF_16LE))
        body.write(0); body.write(0)
        return frame(id, body.toByteArray())
    }

    private fun frame(id: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(body.size + 10)
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        val s = body.size
        out.write((s ushr 24) and 0xFF); out.write((s ushr 16) and 0xFF)
        out.write((s ushr 8) and 0xFF); out.write(s and 0xFF)
        out.write(0); out.write(0)
        out.write(body)
        return out.toByteArray()
    }
}
