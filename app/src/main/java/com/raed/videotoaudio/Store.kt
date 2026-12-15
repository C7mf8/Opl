package com.raed.videotoaudio

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

enum class St { PENDING, CONVERTING, DONE, ERROR }

class Item(val id: Int, val uri: Uri, var name: String, var size: Long, var durationMs: Long) {
    @Volatile var status = St.PENDING
    @Volatile var progress = 0f
    @Volatile var error: String? = null
    @Volatile var outUri: Uri? = null
    @Volatile var outName: String? = null
}

/** In-memory conversion queue shared by the screen and the background service. */
object Store {
    private val list = ArrayList<Item>()
    private var nextId = 1
    @Volatile var running = false
    @Volatile var cancelRequested = false
    private val addingCount = java.util.concurrent.atomic.AtomicInteger(0)
    val adding: Int get() = addingCount.get()
    private val probe = Executors.newFixedThreadPool(3)
    private val listeners = ArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) = synchronized(listeners) { listeners.add(l) }
    fun removeListener(l: () -> Unit) = synchronized(listeners) { listeners.remove(l) }
    fun changed() { val ls = synchronized(listeners) { listeners.toList() }; ls.forEach { it() } }

    fun items(): List<Item> = synchronized(list) { list.toList() }
    fun find(id: Int): Item? = synchronized(list) { list.firstOrNull { it.id == id } }

    fun add(ctx: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = ctx.applicationContext
        addingCount.incrementAndGet()
        changed()
        probe.execute {
            val existing = synchronized(list) { list.map { it.uri.toString() }.toHashSet() }
            val newItems = ArrayList<Item>()
            for (u in uris) {
                if (!existing.add(u.toString())) continue
                val (name, size, dur) = probeBasic(app, u)
                newItems.add(Item(0, u, name, size, dur))
            }
            synchronized(list) { newItems.forEach { list.add(Item(nextId++, it.uri, it.name, it.size, it.durationMs)) } }
            addingCount.decrementAndGet()
            changed()
            // fill missing durations in the background
            items().filter { it.durationMs <= 0 }.forEach { item ->
                probe.execute {
                    item.durationMs = probeDuration(app, item.uri)
                    if (item.durationMs > 0) changed()
                }
            }
        }
    }

    fun remove(id: Int) { synchronized(list) { list.removeAll { it.id == id && it.status != St.CONVERTING } }; changed() }
    fun clearAll() { synchronized(list) { list.removeAll { it.status != St.CONVERTING } }; changed() }
    fun clearDone() { synchronized(list) { list.removeAll { it.status == St.DONE } }; changed() }
    fun retryFailed() {
        synchronized(list) { list.filter { it.status == St.ERROR }.forEach { it.status = St.PENDING; it.error = null; it.progress = 0f } }
        changed()
    }

    /** Atomically takes the next waiting item and marks it as converting. */
    fun nextPending(): Item? = synchronized(list) {
        list.firstOrNull { it.status == St.PENDING }?.also { it.status = St.CONVERTING; it.progress = 0f; it.error = null }
    }

    fun counts(): IntArray = synchronized(list) {
        intArrayOf(list.size, list.count { it.status == St.DONE }, list.count { it.status == St.ERROR },
            list.count { it.status == St.PENDING }, list.count { it.status == St.CONVERTING })
    }

    fun toJson(): String {
        val arr = JSONArray()
        for (it in items()) {
            arr.put(JSONObject().apply {
                put("id", it.id); put("name", it.name); put("size", it.size); put("dur", it.durationMs)
                put("st", it.status.name.lowercase()); put("p", (it.progress * 1000).toInt() / 1000.0)
                if (it.error != null) put("err", it.error)
                if (it.outName != null) put("out", it.outName)
            })
        }
        return JSONObject().apply {
            put("running", running); put("cancelling", cancelRequested && running)
            put("adding", adding > 0); put("items", arr)
            put("folder", "Music/" + Converter.FOLDER)
        }.toString()
    }

    private fun probeBasic(ctx: Context, uri: Uri): Triple<String, Long, Long> {
        var name: String? = null; var size = 0L; var dur = 0L
        try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { if (!c.isNull(it)) size = c.getLong(it) }
                    c.getColumnIndex(MediaStore.Video.VideoColumns.DURATION).takeIf { it >= 0 }?.let { if (!c.isNull(it)) dur = c.getLong(it) }
                }
            }
        } catch (_: Exception) {}
        if (name.isNullOrBlank()) name = uri.lastPathSegment?.substringAfterLast('/') ?: "video"
        return Triple(name!!, size, dur)
    }

    fun probeDuration(ctx: Context, uri: Uri): Long {
        val r = MediaMetadataRetriever()
        return try { r.setDataSource(ctx, uri); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L }
        catch (_: Exception) { 0L } finally { try { r.release() } catch (_: Exception) {} }
    }
}
