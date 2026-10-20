package com.beprajwal.entercom

import android.util.Log
import com.beprajwal.entercom.core.LogSink

object AndroidLogSink : LogSink {
    override fun log(category: String, message: String) {
        Log.i("Entercom.$category", message)
    }
}
