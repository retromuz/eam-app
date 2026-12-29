package com.karunadheera.e46nav

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Dashboard firmware: what the connected dashboard runs (BleLink reads it from INFO), the
 * latest release on cnest.io (FirmwareDownloader), and an update in progress. Listeners
 * are called on the main thread.
 */
object FirmwareRepository {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** The connected dashboard's firmware, or null (not connected, or too old to say). */
    @Volatile var dashboard: FirmwarePackage.DashboardFirmware? = null
        private set

    /** True once a dashboard was read whose firmware can't be updated over Bluetooth. */
    @Volatile var dashboardTooOld = false
        private set

    /** The latest release on cnest.io, once checked. */
    @Volatile var latest: FirmwareDownloader.Latest? = null
        private set

    /** What's happening, for the screen ("" = nothing to say). */
    @Volatile var status: String = ""
        private set

    /** 0..100 while an update is sent, else -1. */
    @Volatile var progress: Int = -1
        private set

    /** Checking, downloading or sending. */
    @Volatile var busy = false
        private set

    val updateAvailable: Boolean
        get() {
            val d = dashboard ?: return false
            val l = latest ?: return false
            return d.updatable && l.number > d.number
        }

    fun setDashboard(fw: FirmwarePackage.DashboardFirmware?, tooOld: Boolean = false) {
        dashboard = fw
        dashboardTooOld = tooOld
        changed()
    }

    fun setLatest(l: FirmwareDownloader.Latest?) {
        latest = l
        changed()
    }

    fun setStatus(text: String, busy: Boolean, progress: Int = -1) {
        status = text
        this.busy = busy
        this.progress = progress
        changed()
    }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    private fun changed() {
        main.post { listeners.forEach { it() } }
    }
}
