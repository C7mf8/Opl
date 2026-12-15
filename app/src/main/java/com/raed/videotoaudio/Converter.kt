package com.raed.videotoaudio

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ConvertOptions(
    val bitrate: Int = 192,
    val cover: Boolean = true,
    val coverSecond: Int = 15,
    val squareCover: Boolean = true,
    val overwrite: Boolean = true,
)

class NoAudioException : Exception("هذا الفيديو لا يحتوي على صوت")
class CancelledException : Exception("أُلغي")

object Converter {
    const val FOLDER = "محول الفيديو إلى صوت"
    val relativePath: String get() = Environment.DIRECTORY_MUSIC + "/" + FOLDER + "/"

    /** Grabs the frame at [second] (or the middle if the video is shorter) as a JPEG for album art. */
    fun extractCover(ctx: Context, uri: Uri, second: Int, square: Boolean): ByteArray? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            if (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == null &&
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) == null) return null
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            var tUs = second.toLong() * 1_000_000L
            if (durMs > 0 && tUs >= durMs * 1000L) tUs = durMs * 1000L / 2
            var bmp: Bitmap? = try {
                if (Build.VERSION.SDK_INT >= 27)
                    r.getScaledFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST, 1280, 1280)
                else r.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST)
            } catch (e: Exception) { null }
            if (bmp == null) bmp = try { r.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) } catch (e: Exception) { null }
            if (bmp == null) bmp = try { r.frameAtTime } catch (e: Exception) { null }
            if (bmp == null) return null
            val out = prepareCover(bmp, square)
            val bos = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, 90, bos)
            if (out !== bmp) out.recycle()
            bmp.recycle()
            return bos.toByteArray()
        } catch (e: Exception) {
            return null
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    private fun prepareCover(src: Bitmap, square: Boolean): Bitmap {
        val maxSide = 800
        var b = src
        if (square) {
            val side = min(b.width, b.height)
            b = Bitmap.createBitmap(b, (b.width - side) / 2, (b.height - side) / 2, side, side)
        }
        val big = max(b.width, b.height)
        if (big > maxSide) {
            val s = maxSide.toFloat() / big
            val scaled = Bitmap.createScaledBitmap(b, max(1, (b.width * s).roundToInt()), max(1, (b.height * s).roundToInt()), true)
            if (b !== src) b.recycle()
            b = scaled
        }
        return b
    }

    /**
     * Decodes the first audio track of [uri] and writes an MP3 (with ID3 tag) to [outFile].
     */
    fun convertToFile(
        ctx: Context, uri: Uri, outFile: File, title: String, opts: ConvertOptions,
        cover: ByteArray?, progress: (Float) -> Unit, isCancelled: () -> Boolean,
    ) {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        var enc: LameEncoder? = null
        try {
            ex.setDataSource(ctx, uri, null)
            var track = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; fmt = f; break }
            }
            if (track < 0 || fmt == null) throw NoAudioException()
            ex.selectTrack(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L

            val dec: MediaCodec = try { MediaCodec.createDecoderByType(mime) } catch (e: Exception) {
                throw Exception("صيغة الصوت غير مدعومة ($mime)")
            }
            codec = dec
            dec.configure(fmt, null, null, 0)
            dec.start()

            BufferedOutputStream(FileOutputStream(outFile), 256 * 1024).use { os ->
                os.write(Id3.build(title, title, cover))
                val info = MediaCodec.BufferInfo()
                var inEos = false
                var outEos = false
                var srcCh = 0
                var srcEnc = AudioFormat.ENCODING_PCM_16BIT
                var outCh = 0
                var inBuf = ShortArray(0)
                var outBuf = ShortArray(0)
                var wrote = 0L
                var lastOut = System.currentTimeMillis()
                var lastProg = 0L

                fun setup(f: MediaFormat) {
                    val sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    srcCh = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    srcEnc = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    val newOut = if (srcCh >= 2) 2 else 1
                    if (enc == null) {
                        outCh = newOut
                        enc = LameEncoder(sr, outCh, opts.bitrate)
                    }
                }

                while (!outEos) {
                    if (isCancelled()) throw CancelledException()
                    if (!inEos) {
                        val ii = dec.dequeueInputBuffer(5_000)
                        if (ii >= 0) {
                            val buf = dec.getInputBuffer(ii)!!
                            val n = ex.readSampleData(buf, 0)
                            if (n < 0) {
                                dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inEos = true
                            } else {
                                dec.queueInputBuffer(ii, 0, n, max(0L, ex.sampleTime), 0)
                                ex.advance()
                            }
                        }
                    }
                    val oi = dec.dequeueOutputBuffer(info, 5_000)
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        setup(dec.outputFormat)
                    } else if (oi >= 0) {
                        lastOut = System.currentTimeMillis()
                        if (info.size > 0) {
                            if (enc == null || srcCh == 0) setup(dec.outputFormat)
                            val ob = dec.getOutputBuffer(oi)!!
                            ob.position(info.offset); ob.limit(info.offset + info.size)
                            val needed = info.size / bytesPerSample(srcEnc)
                            if (inBuf.size < needed) inBuf = ShortArray(needed)
                            val frames = readPcm(ob.slice().order(ByteOrder.nativeOrder()), srcEnc, srcCh, inBuf)
                            if (frames > 0) {
                                val pcm: ShortArray
                                if (srcCh == outCh) pcm = inBuf else {
                                    if (outBuf.size < frames * outCh) outBuf = ShortArray(frames * outCh)
                                    when {
                                        outCh == 2 && srcCh > 2 -> downmix(inBuf, frames, srcCh, outBuf)
                                        outCh == 2 -> for (f in 0 until frames) { outBuf[2 * f] = inBuf[f]; outBuf[2 * f + 1] = inBuf[f] }
                                        else -> for (f in 0 until frames) outBuf[f] = inBuf[f * srcCh]
                                    }
                                    pcm = outBuf
                                }
                                val (bytes, len) = enc!!.encode(pcm, frames)
                                if (len > 0) { os.write(bytes, 0, len); wrote += len }
                            }
                            if (durUs > 0) {
                                val now = System.currentTimeMillis()
                                if (now - lastProg > 150) {
                                    lastProg = now
                                    progress((info.presentationTimeUs.toFloat() / durUs).coerceIn(0f, 0.99f))
                                }
                            }
                        }
                        dec.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
                    } else if (inEos && System.currentTimeMillis() - lastOut > 8_000) {
                        break // decoder stalled after end of input; keep what we have
                    }
                }
                enc?.let { e ->
                    val (bytes, len) = e.flush()
                    if (len > 0) { os.write(bytes, 0, len); wrote += len }
                }
                if (wrote == 0L) throw Exception("لم يُستخرج أي صوت من الفيديو")
            }
            progress(1f)
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { enc?.close() } catch (_: Exception) {}
            try { ex.release() } catch (_: Exception) {}
        }
    }

    private fun bytesPerSample(enc: Int) = when (enc) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        else -> 2
    }

    /** Converts decoder output to interleaved 16-bit; returns frames (samples per channel). */
    private fun readPcm(b: ByteBuffer, enc: Int, ch: Int, dst: ShortArray): Int {
        val samples: Int
        when (enc) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val fb = b.asFloatBuffer(); samples = fb.remaining()
                for (i in 0 until samples) dst[i] = (fb.get(i).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                val ib = b.asIntBuffer(); samples = ib.remaining()
                for (i in 0 until samples) dst[i] = (ib.get(i) shr 16).toShort()
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                samples = b.remaining() / 3
                for (i in 0 until samples) {
                    val p = b.position() + i * 3
                    dst[i] = ((b.get(p + 2).toInt() shl 8) or (b.get(p + 1).toInt() and 0xFF)).toShort()
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                samples = b.remaining()
                for (i in 0 until samples) dst[i] = (((b.get(b.position() + i).toInt() and 0xFF) - 128) shl 8).toShort()
            }
            else -> {
                val sb = b.asShortBuffer(); samples = sb.remaining(); sb.get(dst, 0, samples)
            }
        }
        return if (ch > 0) samples / ch else 0
    }

    private fun clamp(v: Float): Short = v.coerceIn(-32768f, 32767f).toInt().toShort()

    /** Multichannel (e.g. 5.1) to stereo. */
    private fun downmix(src: ShortArray, frames: Int, ch: Int, dst: ShortArray) {
        for (f in 0 until frames) {
            val o = f * ch
            val l: Float; val r: Float
            if (ch >= 6) { // FL FR FC LFE BL BR ...
                val c = src[o + 2] * 0.707f
                l = (src[o] + c + src[o + 4] * 0.707f) * 0.6f
                r = (src[o + 1] + c + src[o + 5] * 0.707f) * 0.6f
            } else { l = src[o].toFloat(); r = src[o + 1].toFloat() }
            dst[f * 2] = clamp(l); dst[f * 2 + 1] = clamp(r)
        }
    }

    /** Copies [tmp] into Music/<FOLDER>/<fileName>. Replaces an existing file of ours with the same name if [overwrite]. */
    fun saveToMediaStore(ctx: Context, tmp: File, fileName: String, title: String, overwrite: Boolean): Uri {
        val cr = ctx.contentResolver
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        if (overwrite) {
            val existing = findExisting(ctx, fileName)
            if (existing != null) {
                try {
                    cr.update(existing, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }, null, null)
                    cr.openOutputStream(existing, "wt")!!.use { os -> FileInputStream(tmp).use { it.copyTo(os, 256 * 1024) } }
                    cr.update(existing, ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                        put(MediaStore.MediaColumns.TITLE, title)
                    }, null, null)
                    return existing
                } catch (e: Exception) {
                    // not ours (e.g. after reinstall) – fall through and create a new file
                }
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/mpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.TITLE, title)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = cr.insert(collection, values) ?: throw Exception("تعذر إنشاء ملف الصوت")
        try {
            cr.openOutputStream(uri, "w")!!.use { os -> FileInputStream(tmp).use { it.copyTo(os, 256 * 1024) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            try { cr.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
        return uri
    }

    private fun findExisting(ctx: Context, fileName: String): Uri? {
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return try {
            ctx.contentResolver.query(
                collection, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                arrayOf(fileName, relativePath), null
            )?.use { c -> if (c.moveToFirst()) android.content.ContentUris.withAppendedId(collection, c.getLong(0)) else null }
        } catch (e: Exception) { null }
    }

    /** Name without extension, kept exactly as the original video name. */
    fun baseName(displayName: String): String {
        val dot = displayName.lastIndexOf('.')
        return if (dot > 0) displayName.substring(0, dot) else displayName
    }
}
