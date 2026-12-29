package com.karunadheera.e46nav

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Watches Google Maps' notifications. While Maps navigates, its ongoing notification is
 * updated every few seconds (distance counting down, the next turn); each update goes to
 * NavRepository, and from there over BLE to the dashboard (LinkService).
 */
class NavNotificationListener : NotificationListenerService() {

    private var navKey: String? = null

    override fun onListenerConnected() {
        // Android binds the listener at boot and whenever the app's process comes back:
        // bring the link up if it isn't running.
        if (!LinkService.running && MainActivity.hasBluetoothPermission(this)) LinkService.start(this)
        // Navigation already running when the listener (re)binds.
        runCatching { activeNotifications }.getOrNull()
            ?.firstOrNull { MapsNotificationParser.isNavigation(it) }
            ?.let { handle(it) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!MapsNotificationParser.isNavigation(sbn)) return
        handle(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName != MapsNotificationParser.MAPS_PACKAGE) return
        if (navKey != null && sbn.key != navKey) return
        navKey = null
        Log.i(TAG, "Google Maps navigation ended")
        NavRepository.mapsEnded()
    }

    override fun onListenerDisconnected() {
        navKey = null
        NavRepository.mapsEnded()
    }

    private fun handle(sbn: StatusBarNotification) {
        val result = try {
            MapsNotificationParser.parse(this, sbn)
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the Google Maps notification", e)
            return
        }
        val starting = navKey == null
        navKey = sbn.key
        if (starting) Log.i(TAG, "Google Maps navigation started")
        val i = result.info
        Log.d(TAG, "Maps: ${i.distance} | ${i.instruction} | ${i.trip} | arrow ${if (i.icon != null) "yes" else "no"}" +
            (i.route?.let { " | route ${it.progress}/1000" } ?: ""))
        NavRepository.updateFromMaps(result.info)
        // The link should always run; bring it back if it isn't.
        if (!LinkService.running && MainActivity.hasBluetoothPermission(this)) LinkService.start(this)
    }

    companion object {
        private const val TAG = "E46Nav"
    }
}
