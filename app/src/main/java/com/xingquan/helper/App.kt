package com.xingquan.helper

import android.app.Application
import com.xingquan.helper.util.Notifier

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannel(this)
    }
}
