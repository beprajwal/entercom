package com.beprajwal.entercom

import android.app.Service
import android.content.Intent
import android.os.IBinder

/** Task 15 adds foreground lifecycle and the owned radio stack. */
class OnAirService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
