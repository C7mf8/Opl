package com.raed.videotoaudio

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class MainActivity : Activity() {
    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())
    private var pageReady = false
    private var pushScheduled = false
    private var lastPush = 0L
    private val thumbs = object : LruCache<Int, ByteArray>(24 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: ByteArray) = value.size
    }
    private val listener: () -> Unit = { schedulePush() }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0B0B10"))
        setContentView(web)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/thumb/") { path -> thumbResponse(path) }
            .build()
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            textZoom = 100
        }
        web.isVerticalScrollBarEnabled = false
        web.overScrollMode = WebView.OVER_SCROLL_NEVER
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
            override fun onPageFinished(view: WebView, url: String) {
                pageReady = true
                pushInsets()
                schedulePush()
                Thread {
                    val report = App.takeCrashReport(this@MainActivity) ?: return@Thread
                    main.post { web.evaluateJavascript("window.showCrash&&showCrash(" + org.json.JSONObject.quote(report) + ")", null) }
                }.start()
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        ViewCompat.setOnApplyWindowInsetsListener(web) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            insetTop = bars.top; insetBottom = bars.bottom
            pushInsets()
            insets
        }
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        Store.addListener(listener)
        requestStartupPermissions()
        handleShareIntent(intent)
    }

    private var insetTop = 0
    private var insetBottom = 0
    private fun pushInsets() {
        if (!pageReady) return
        val d = resources.displayMetrics.density
        web.evaluateJavascript("window.setInsets&&setInsets(${insetTop / d},${insetBottom / d})", null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        Store.removeListener(listener)
        super.onDestroy()
    }

    private fun schedulePush() {
        main.post {
            if (!pageReady || pushScheduled) return@post
            val wait = (200 - (System.currentTimeMillis() - lastPush)).coerceAtLeast(0)
            pushScheduled = true
            main.postDelayed({
                pushScheduled = false
                lastPush = System.currentTimeMillis()
                web.evaluateJavascript("window.onState&&onState(${Store.toJson()})", null)
            }, wait)
        }
    }

    // ---------- picking ----------
    private fun pickFromGallery() {
        val base = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "video/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            putExtra("pick-max-item", 1000)
            putExtra("multi-pick", true)
        }
        for (pkg in listOf(SAMSUNG_GALLERY, "com.google.android.apps.photos")) {
            val i = Intent(base).setPackage(pkg)
            if (i.resolveActivity(packageManager) != null) {
                try { startActivityForResult(i, REQ_PICK); return } catch (_: Exception) {}
            }
        }
        try { startActivityForResult(Intent.createChooser(base, "اختر الفيديوهات"), REQ_PICK) }
        catch (e: ActivityNotFoundException) { pickFromFiles() }
    }

    private fun pickFromFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try { startActivityForResult(i, REQ_PICK) } catch (e: Exception) { toast("لا يوجد تطبيق لاختيار الملفات") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { cd -> for (i in 0 until cd.itemCount) cd.getItemAt(i).uri?.let { uris.add(it) } }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        for (u in uris) {
            try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        }
        Store.add(this, uris)
    }

    private fun handleShareIntent(intent: Intent?) {
        intent ?: return
        val uris = ArrayList<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                                   else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM))?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                                   else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM))?.let { uris.addAll(it) }
        }
        if (uris.isNotEmpty()) { Store.add(this, uris); intent.action = null }
    }

    // ---------- permissions ----------
    private fun requestStartupPermissions() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            need += Manifest.permission.READ_MEDIA_VIDEO
            need += Manifest.permission.POST_NOTIFICATIONS
        } else need += Manifest.permission.READ_EXTERNAL_STORAGE
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    // ---------- thumbnails ----------
    private fun thumbResponse(path: String): WebResourceResponse? {
        val id = path.substringBefore('?').substringBefore('/').toIntOrNull() ?: return null
        val bytes = thumbs.get(id) ?: makeThumb(id)?.also { thumbs.put(id, it) }
            ?: return WebResourceResponse("text/plain", null, 404, "Not Found", null, ByteArrayInputStream(ByteArray(0)))
        return WebResourceResponse("image/jpeg", null, 200, "OK",
            mapOf("Cache-Control" to "max-age=86400"), ByteArrayInputStream(bytes))
    }

    private fun makeThumb(id: Int): ByteArray? {
        val item = Store.find(id) ?: return null
        var bmp: Bitmap? = try { contentResolver.loadThumbnail(item.uri, Size(256, 256), null) } catch (_: Exception) { null }
        if (bmp == null) {
            val r = android.media.MediaMetadataRetriever()
            bmp = try { r.setDataSource(this, item.uri); r.getScaledFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 256) }
                  catch (_: Exception) { null } finally { try { r.release() } catch (_: Exception) {} }
        }
        bmp ?: return null
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos)
        bmp.recycle()
        return bos.toByteArray()
    }

    // ---------- back ----------
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.handleBack?handleBack():false") { r ->
            if (r != "true") {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }

    private fun toast(s: String) = main.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    inner class Bridge {
        @JavascriptInterface fun pickGallery() = main.post { pickFromGallery() }.let { }
        @JavascriptInterface fun pickFiles() = main.post { pickFromFiles() }.let { }
        @JavascriptInterface fun getState(): String = Store.toJson()
        @JavascriptInterface fun getSettings(): String = Settings.toJson(Settings.load(this@MainActivity))
        @JavascriptInterface fun saveSettings(json: String) { try { Settings.save(this@MainActivity, json) } catch (_: Exception) {} }
        @JavascriptInterface fun remove(id: Int) { Store.remove(id); thumbs.remove(id) }
        @JavascriptInterface fun clearAll() { Store.clearAll() }
        @JavascriptInterface fun clearDone() { Store.clearDone() }
        @JavascriptInterface fun retryFailed() { Store.retryFailed(); if (!Store.running) ConvertService.start(this@MainActivity) }
        @JavascriptInterface fun start() {
            if (Store.items().none { it.status == St.PENDING }) return
            main.post {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
                ConvertService.start(this@MainActivity)
            }
        }
        @JavascriptInterface fun cancel() { ConvertService.cancel(this@MainActivity) }
        @JavascriptInterface fun haptic() = main.post { web.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }.let { }
        @JavascriptInterface fun play(id: Int) {
            val uri = Store.find(id)?.outUri ?: return
            main.post {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "audio/mpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (e: Exception) { toast("لا يوجد مشغل صوت") }
            }
        }
        @JavascriptInterface fun share(id: Int) {
            val uri = Store.find(id)?.outUri ?: return
            main.post { shareUris(arrayListOf(uri)) }
        }
        @JavascriptInterface fun copy(text: String) {
            main.post {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("crash", text))
                toast("تم النسخ")
            }
        }
        @JavascriptInterface fun shareAll() {
            val uris = ArrayList(Store.items().mapNotNull { it.outUri })
            if (uris.isNotEmpty()) main.post { shareUris(uris) }
        }
    }

    private fun shareUris(uris: ArrayList<Uri>) {
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
                else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        i.type = "audio/mpeg"
        i.clipData = ClipData.newRawUri("", uris[0]).also { cd -> uris.drop(1).forEach { cd.addItem(ClipData.Item(it)) } }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, "مشاركة")) } catch (_: Exception) {}
    }

    companion object {
        const val REQ_PICK = 10
        const val SAMSUNG_GALLERY = "com.sec.android.gallery3d"
    }
}
