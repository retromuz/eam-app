package com.karunadheera.e46nav

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/** One navigation update, as the dashboard will show it. */
data class NavInfo(
    val active: Boolean,
    val distance: String = "",
    val instruction: String = "",
    val trip: String = "",
    /** The arrow as a 96x96 4-bit alpha mask (NavProtocol.ICON_BYTES), or null. */
    val icon: ByteArray? = null,
    /** Google Maps' route bar with traffic colours (Android 16+), or null. */
    val route: NavProtocol.RouteBar? = null,
    val receivedAt: Long = System.currentTimeMillis(),
) {
    // Arrays compare by content, so an unchanged notification isn't sent twice.
    override fun equals(other: Any?): Boolean =
        other is NavInfo && active == other.active && distance == other.distance &&
            instruction == other.instruction && trip == other.trip && route == other.route &&
            (icon?.contentEquals(other.icon) ?: (other.icon == null))

    override fun hashCode(): Int =
        listOf(active, distance, instruction, trip, route).hashCode() * 31 + (icon?.contentHashCode() ?: 0)

    companion object {
        val NONE = NavInfo(active = false)
    }
}

/**
 * Shared state between the notification listener (writes the navigation), the BLE link
 * (writes its status, reads the navigation) and the screen. Listeners are called on the
 * main thread.
 */
object NavRepository {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var nav: NavInfo = NavInfo.NONE
        private set

    @Volatile var linkStatus: String = "Link off"
        private set

    @Volatile var linkConnected: Boolean = false
        private set

    /** Connected (or found) but this phone isn't paired with the dashboard. */
    @Volatile var needsPairing: Boolean = false
        private set

    fun updateFromMaps(info: NavInfo) {
        setNav(info)
    }

    fun mapsEnded() {
        setNav(NavInfo.NONE)
    }

    private fun setNav(info: NavInfo) {
        if (info == nav) return
        nav = info
        notifyListeners()
    }

    fun setLink(status: String, connected: Boolean, needsPairing: Boolean = false) {
        linkStatus = status
        linkConnected = connected
        this.needsPairing = needsPairing
        notifyListeners()
    }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    private fun notifyListeners() {
        main.post { listeners.forEach { it() } }
    }
}
