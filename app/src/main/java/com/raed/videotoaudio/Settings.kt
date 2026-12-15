package com.raed.videotoaudio

import android.content.Context
import org.json.JSONObject

object Settings {
    private fun p(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load(ctx: Context): ConvertOptions {
        val s = p(ctx)
        return ConvertOptions(
            bitrate = s.getInt("bitrate", 192),
            cover = s.getBoolean("cover", true),
            coverSecond = s.getInt("coverSecond", 15),
            squareCover = s.getBoolean("square", true),
            overwrite = s.getBoolean("overwrite", true),
        )
    }

    fun toJson(o: ConvertOptions): String = JSONObject().apply {
        put("bitrate", o.bitrate); put("cover", o.cover); put("coverSecond", o.coverSecond)
        put("square", o.squareCover); put("overwrite", o.overwrite)
    }.toString()

    fun save(ctx: Context, json: String) {
        val j = JSONObject(json)
        val allowed = listOf(128, 192, 256, 320)
        p(ctx).edit()
            .putInt("bitrate", j.optInt("bitrate", 192).let { if (it in allowed) it else 192 })
            .putBoolean("cover", j.optBoolean("cover", true))
            .putInt("coverSecond", j.optInt("coverSecond", 15).coerceIn(0, 3600))
            .putBoolean("square", j.optBoolean("square", true))
            .putBoolean("overwrite", j.optBoolean("overwrite", true))
            .apply()
    }
}
