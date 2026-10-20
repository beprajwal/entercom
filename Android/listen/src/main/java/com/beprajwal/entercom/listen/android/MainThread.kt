package com.beprajwal.entercom.listen.android
import android.os.Handler
import android.os.Looper
internal fun onMain(action: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) action()
    else Handler(Looper.getMainLooper()).post { action() }
}
