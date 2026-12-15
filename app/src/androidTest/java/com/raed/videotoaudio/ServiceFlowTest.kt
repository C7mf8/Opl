package com.raed.videotoaudio

import android.net.Uri
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Same path as pressing «تحويل الكل»: activity open, items queued, foreground service converts them. */
@RunWith(AndroidJUnit4::class)
class ServiceFlowTest {
    @Test fun convertThroughService() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        inst.uiAutomation.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS").close()
        val names = listOf("t_h264_aac.mp4" to "مقطع عربي 1.mp4", "t_vp8_opus.webm" to "clip two.webm",
            "t_51.mkv" to "surround.mkv", "t_silent.mp4" to "بدون صوت.mp4", "t_mono.mp4" to "mono.mp4")
        val uris = names.map { (a, n) ->
            val f = File(ctx.cacheDir, n)
            inst.context.assets.open(a).use { i -> f.outputStream().use { i.copyTo(it) } }
            Uri.fromFile(f)
        }
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            Store.clearAll()
            Store.add(ctx, uris)
            var w = 0
            while (Store.items().size < names.size && w < 10000) { Thread.sleep(100); w += 100 }
            assertEquals(names.size, Store.items().size)
            sc.onActivity { ConvertService.start(it) }
            Thread.sleep(1500)
            w = 0
            while ((Store.running || Store.items().any { it.status == St.PENDING || it.status == St.CONVERTING }) && w < 120000) {
                Thread.sleep(500); w += 500
            }
            Store.items().forEach { Log.i("V2A_TEST", "flow ${it.name} -> ${it.status} ${it.outName} ${it.error}") }
            val byName = Store.items().associateBy { it.name }
            assertEquals(St.ERROR, byName["بدون صوت.mp4"]!!.status)
            for (n in listOf("مقطع عربي 1.mp4", "clip two.webm", "surround.mkv", "mono.mp4")) {
                val it = byName[n]!!
                assertEquals("status of $n: ${it.error}", St.DONE, it.status)
                assertEquals(Converter.baseName(n) + ".mp3", it.outName)
                assertNotNull(it.outUri)
                ctx.contentResolver.delete(it.outUri!!, null, null)
            }
            // a second run must also work (service restarted)
            Store.retryFailed()
            sc.onActivity { ConvertService.start(it) }
            Thread.sleep(3000)
            w = 0
            while (Store.running && w < 30000) { Thread.sleep(300); w += 300 }
            assertEquals(St.ERROR, Store.items().first { it.name == "بدون صوت.mp4" }.status)
        }
    }
}
