package com.karunadheera.e46nav

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts the link after the phone boots and after the app is updated. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if ((intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) &&
            MainActivity.hasBluetoothPermission(context)
        ) {
            LinkService.start(context)
        }
    }
}
