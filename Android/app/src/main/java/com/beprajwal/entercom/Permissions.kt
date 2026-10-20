package com.beprajwal.entercom

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager

object Permissions {
    val required = listOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    fun missing(context: Context): List<String> = required.filter {
        context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }
}
