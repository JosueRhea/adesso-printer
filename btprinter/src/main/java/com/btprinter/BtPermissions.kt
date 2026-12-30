package com.btprinter

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

object BtPermissions {
    /** Ask for these at runtime before scanning or connecting. */
    val required: Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun granted(context: Context): Boolean =
        required.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
}
