package com.jishang.helper.util

import android.content.Context
import com.jishang.helper.data.Prefs
import java.time.LocalTime
import java.time.format.DateTimeFormatter

object Logs {
    private val FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun i(ctx: Context, msg: String) {
        val line = "${LocalTime.now().format(FMT)}  $msg"
        Prefs.appendLog(ctx.applicationContext, line)
    }
}
