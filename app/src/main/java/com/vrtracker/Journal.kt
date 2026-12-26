package com.vrtracker

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Короткий журнал сбоев, переживает перезапуск приложения. */
object Journal {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("s", Context.MODE_PRIVATE)

    @Synchronized
    fun add(ctx: Context, text: String) {
        val line = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + " " + text
        val all = (read(ctx).lines() + line).filter { it.isNotEmpty() }.takeLast(12)
        prefs(ctx).edit().putString("log", all.joinToString("\n")).apply()
    }

    fun read(ctx: Context): String = prefs(ctx).getString("log", "") ?: ""
}
