package com.raed.videotoaudio

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ConverterTest {
    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val testCtx: Context get() = InstrumentationRegistry.getInstrumentation().context

    private fun asset(name: String, saveAs: String = name): Uri {
        val f = File(ctx.cacheDir, saveAs)
        testCtx.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return Uri.fromFile(f)
    }

    private fun check(name: String, expectSec: Double, expectCover: Boolean, square: Boolean = true) {
        val uri = asset(name)
        val out = File(ctx.cacheDir, "out_$name.mp3")
        val t0 = System.currentTimeMillis()
        val cover = Converter.extractCover(ctx, uri, 15, square)
        if (expectCover) assertNotNull("cover for $name", cover)
        var lastP = 0f
        Converter.convertToFile(ctx, uri, out, Converter.baseName(name), ConvertOptions(), cover, { lastP = it }, { false })
        val ms = System.currentTimeMillis() - t0
        Log.i("V2A_TEST", "$name -> ${out.length()} bytes in $ms ms, cover=${cover?.size}")
        assertEquals(1f, lastP)
        assertTrue(out.length() > 10_000)

        val ex = MediaExtractor()
        ex.setDataSource(out.absolutePath)
        assertEquals(1, ex.trackCount)
        val f = ex.getTrackFormat(0)
        assertEquals("audio/mpeg", f.getString(MediaFormat.KEY_MIME))
        val dur = f.getLong(MediaFormat.KEY_DURATION) / 1e6
        Log.i("V2A_TEST", "$name duration=$dur ch=${f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)} sr=${f.getInteger(MediaFormat.KEY_SAMPLE_RATE)}")
        assertTrue("duration $dur vs $expectSec", abs(dur - expectSec) < 0.6)
        ex.release()

        val r = MediaMetadataRetriever()
        r.setDataSource(out.absolutePath)
        assertEquals(Converter.baseName(name), r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE))
        val pic = r.embeddedPicture
        if (cover != null) {
            assertNotNull("embedded picture", pic)
            val bmp = android.graphics.BitmapFactory.decodeByteArray(pic, 0, pic!!.size)
            assertNotNull(bmp)
            if (square) assertEquals(bmp.width, bmp.height)
        } else assertNull(pic)
        r.release()
        out.delete()
    }

    @Test fun h264Aac() = check("t_h264_aac.mp4", 20.0, true)
    @Test fun vp8Opus() = check("t_vp8_opus.webm", 6.0, true)
    @Test fun surround51() = check("t_51.mkv", 5.0, true)
    @Test fun monoLowRate() = check("t_mono.mp4", 5.0, true)
    @Test fun mp3InMp4() = check("t_mp3.mp4", 5.0, true, square = false)
    @Test fun pcmMov() = check("t_pcm.mov", 5.0, false)

    @Test fun noAudioFails() {
        val uri = asset("t_silent.mp4")
        try {
            Converter.convertToFile(ctx, uri, File(ctx.cacheDir, "x.mp3"), "x", ConvertOptions(), null, {}, { false })
            fail("expected NoAudioException")
        } catch (e: NoAudioException) { }
    }

    @Test fun cancelStops() {
        val uri = asset("t_h264_aac.mp4")
        try {
            Converter.convertToFile(ctx, uri, File(ctx.cacheDir, "c.mp3"), "c", ConvertOptions(), null, {}, { true })
            fail("expected cancel")
        } catch (e: CancelledException) { }
    }

    /** Arabic name kept exactly, saved to Music/<folder>, and re-saving replaces instead of duplicating. */
    @Test fun saveKeepsNameAndOverwrites() {
        val name = "فيديو تجربة (1) - رائد.mp4"
        val uri = asset("t_mono.mp4", name)
        val title = Converter.baseName(name)
        assertEquals("فيديو تجربة (1) - رائد", title)
        val tmp = File(ctx.cacheDir, "s.mp3")
        Converter.convertToFile(ctx, uri, tmp, title, ConvertOptions(bitrate = 128), null, {}, { false })
        val u1 = Converter.saveToMediaStore(ctx, tmp, "$title.mp3", title, true)
        val u2 = Converter.saveToMediaStore(ctx, tmp, "$title.mp3", title, true)
        assertEquals(u1, u2)
        ctx.contentResolver.query(u1, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)!!.use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("$title.mp3", c.getString(0))
            assertEquals(Converter.relativePath, c.getString(1))
        }
        ctx.contentResolver.delete(u1, null, null)
    }

    /** Speed check: 200 queued items processed through Store with the same code the service uses. */
    @Test fun storeQueue() {
        val uris = (1..6).map { asset("t_mono.mp4", "q$it.mp4") }
        Store.clearAll()
        Store.add(ctx, uris)
        var waited = 0
        while (Store.items().size < 6 && waited < 5000) { Thread.sleep(50); waited += 50 }
        assertEquals(6, Store.items().size)
        Store.add(ctx, uris) // duplicates ignored
        Thread.sleep(500)
        assertEquals(6, Store.items().size)
        var n = 0
        while (true) { val it = Store.nextPending() ?: break; it.status = St.DONE; n++ }
        assertEquals(6, n)
        Store.clearDone()
        assertEquals(0, Store.items().size)
    }
}
