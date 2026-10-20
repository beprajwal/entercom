package com.beprajwal.entercom

import android.app.Application
import com.beprajwal.entercom.core.EntercomLog

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        EntercomLog.sink = AndroidLogSink
    }
}
