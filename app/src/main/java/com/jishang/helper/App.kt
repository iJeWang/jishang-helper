package com.jishang.helper

import android.app.Application
import com.jishang.helper.util.Notifier

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannel(this)
    }
}
