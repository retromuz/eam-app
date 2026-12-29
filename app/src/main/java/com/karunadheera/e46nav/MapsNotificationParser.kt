package com.karunadheera.e46nav

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView

/**
 * Reads Google Maps' turn-by-turn notification. Google has no API for this, so it is
 * best-effort and may need adjusting when Maps changes:
 *
 * 1. The standard notification fields: title / text / sub text / large icon. Current
 *    versions of Maps fill these in.
 * 2. If they are empty, the notification's custom layout (RemoteViews) is inflated and its
 *    views are found by Maps' resource names (nav_title, nav_description, nav_time,
 *    nav_notification_icon) - the approach of 3v1n0/GMapsParser, reimplemented here.
 *
 * Which part is the distance, the instruction and the trip line: NavText.split().
 */
object MapsNotificationParser {
    const val MAPS_PACKAGE = "com.google.android.apps.maps"
    private const val TAG = "E46Nav"

    class Result(val info: NavInfo, val raw: String)

    /** True for Maps' navigation notification (not its other ongoing ones). */
    fun isNavigation(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName != MAPS_PACKAGE) return false
        val n = sbn.notification
        if (n.category == Notification.CATEGORY_NAVIGATION) return true
        val ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val channel = if (Build.VERSION.SDK_INT >= 26) n.channelId ?: "" else ""
        return ongoing && channel.contains("nav", ignoreCase = true)
    }

    fun parse(context: Context, sbn: StatusBarNotification): Result {
        val n = sbn.notification
        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val infoText = extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()?.trim().orEmpty()

        val raw = StringBuilder()
        raw.append("category=").append(n.category)
        if (Build.VERSION.SDK_INT >= 26) raw.append(" channel=").append(n.channelId)
        raw.append("\ntitle=").append(title)
            .append("\ntext=").append(text)
            .append("\nbigText=").append(bigText)
            .append("\nsubText=").append(subText)
            .append("\ninfoText=").append(infoText)

        var distance = ""
        var instruction = ""
        var trip = ""
        var icon: ByteArray? = null

        // Distance / instruction / trip from the text lines (NavText has the cases).
        val parts = NavText.split(title, text.ifEmpty { bigText }, subText, infoText)
        distance = parts.distance
        instruction = parts.instruction
        trip = parts.trip

        icon = largeIcon(context, n)
        val routeRead = routeBar(context, n, raw)
        val route = routeRead.bar

        if (instruction.isEmpty() || icon == null) {
            val views = remoteViewTexts(context, n, raw)
            if (instruction.isEmpty()) {
                // Maps' own layout: nav_title / nav_description / nav_time, same rules.
                val vParts = NavText.split(views.title.orEmpty(), views.description.orEmpty(), views.time.orEmpty())
                distance = vParts.distance
                instruction = vParts.instruction
                if (trip.isEmpty()) trip = vParts.trip
            }
            if (icon == null) icon = views.icon
        }

        // Time and distance left: Android 16's notification only has the arrival time.
        val now = java.time.ZonedDateTime.now()
        val twelveHour = !android.text.format.DateFormat.is24HourFormat(context)
        val imperial = Regex("""\b(mi|ft|yd)\b""", RegexOption.IGNORE_CASE).containsMatchIn(distance)
        val tripFromMaps = trip
        trip = NavText.withTimeAndDistanceLeft(trip, now, twelveHour, routeRead.remaining, imperial)
        val clock = "%02d:%02d:%02d".format(now.hour, now.minute, now.second)
        Log.d(TAG, "Trip: \"$tripFromMaps\" at $clock -> \"$trip\"")

        raw.append("\n-> distance=").append(distance)
            .append("\n-> instruction=").append(instruction)
            .append("\n-> trip=").append(trip)
            .append("\n-> icon=").append(if (icon != null) "yes" else "none")
            .append("\n-> route=").append(route?.let { "${it.progress}/1000, ${it.segments.size} segments" } ?: "none")

        val info = NavInfo(
            active = true,
            distance = NavProtocol.toAscii(distance),
            instruction = NavProtocol.toAscii(instruction),
            trip = NavProtocol.toAscii(trip),
            icon = icon,
            route = route,
        )
        return Result(info, raw.toString())
    }

    /**
     * The route bar. Android 16 (API 36) added Notification.ProgressStyle, which Google
     * Maps uses for the trip: the progress, coloured segments (traffic) and points. Read
     * through its public getters by name, so the app still builds against API 35. Older
     * notifications may still have a plain progress value, drawn as one blue segment.
     */
    /**
     * [remaining]: what is left of the route in Maps' own units (the segments' total minus
     * the progress) - metres, as far as we know; null without a route bar.
     */
    private class RouteRead(val bar: NavProtocol.RouteBar?, val remaining: Long?)

    private fun routeBar(context: Context, n: Notification, raw: StringBuilder): RouteRead {
        if (Build.VERSION.SDK_INT >= 36) {
            val style = runCatching { Notification.Builder.recoverBuilder(context, n).style }.getOrNull()
            if (style != null && style.javaClass.name == "android.app.Notification\$ProgressStyle") {
                val result = runCatching {
                    val progress = call(style, "getProgress") as Int
                    val segs = (call(style, "getProgressSegments") as List<*>).filterNotNull()
                        .map { (call(it, "getLength") as Int) to (call(it, "getColor") as Int) }
                    val points = (call(style, "getProgressPoints") as List<*>).filterNotNull()
                        .map { (call(it, "getPosition") as Int) to (call(it, "getColor") as Int) }
                    val max = runCatching { call(style, "getProgressMax") as Int }.getOrDefault(0)
                    raw.append("\nprogress=").append(progress).append('/').append(max)
                        .append(" segments=")
                        .append(segs.joinToString(" ") { "%d:#%06X".format(it.first, it.second and 0xFFFFFF) })
                        .append(" points=")
                        .append(points.joinToString(" ") { "%d:#%06X".format(it.first, it.second and 0xFFFFFF) })
                    // The stretch driven: the progress, or Maps' grey first segment if that's longer.
                    val total = if (segs.isNotEmpty()) segs.sumOf { it.first.toLong() } else max.toLong()
                    val greyFirst = segs.firstOrNull()?.let { (len, color) -> if (isGrey(color)) len.toLong() else 0L } ?: 0L
                    val remaining = (total - maxOf(progress.toLong(), greyFirst)).coerceAtLeast(0)
                    raw.append("\nroute total=").append(total).append(" remaining=").append(remaining)
                        .append(" (shown as metres)")
                    // For checking the distance left against Maps' own screen: every raw number
                    // (logcat's timestamp says when this update came).
                    Log.d(TAG, "Route raw: progress=$progress max=$max total=$total greyFirst=$greyFirst " +
                        "remaining=$remaining -> \"${NavText.formatDistance(remaining, false)}\" segments=" +
                        segs.joinToString(" ") { "%d:#%06X".format(it.first, it.second and 0xFFFFFF) })
                    RouteRead(NavProtocol.routeBar(progress, max, segs, points), remaining)
                }
                result.onFailure { raw.append("\nprogress style unreadable: ").append(it) }
                if (result.isSuccess) return result.getOrNull() ?: RouteRead(null, null)
            }
        }
        val max = n.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        if (max <= 0) return RouteRead(null, null)
        val progress = n.extras.getInt(Notification.EXTRA_PROGRESS, 0)
        raw.append("\nprogress=").append(progress).append('/').append(max).append(" (plain)")
        // A plain progress bar's units are unknown (often percent): no distance from it.
        return RouteRead(NavProtocol.routeBar(progress, max, emptyList(), emptyList()), null)
    }

    /** Maps paints the stretch already driven light grey (#C9C9D8). */
    private fun isGrey(color: Int): Boolean {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return minOf(r, g, b) >= 0xA0 && maxOf(r, g, b) - minOf(r, g, b) <= 0x30
    }

    private fun call(o: Any, method: String): Any? = o.javaClass.getMethod(method).invoke(o)

    private fun largeIcon(context: Context, n: Notification): ByteArray? {
        val large: Icon? = n.getLargeIcon()
        val fromLarge = IconConverter.fromIcon(context, large)
        if (fromLarge != null) return fromLarge
        @Suppress("DEPRECATION")
        val extra = n.extras.get(Notification.EXTRA_LARGE_ICON)
        return when (extra) {
            is Bitmap -> IconConverter.fromBitmap(extra)
            is Icon -> IconConverter.fromIcon(context, extra)
            else -> null
        }
    }

    private class ViewTexts {
        var title: String? = null
        var description: String? = null
        var time: String? = null
        var icon: ByteArray? = null
    }

    private fun remoteViewTexts(context: Context, n: Notification, raw: StringBuilder): ViewTexts {
        val found = ViewTexts()
        @Suppress("DEPRECATION")
        val candidates = mutableListOf<RemoteViews?>(n.bigContentView, n.contentView)
        if (candidates.all { it == null }) {
            runCatching {
                val builder = Notification.Builder.recoverBuilder(context, n)
                candidates.add(builder.createBigContentView())
                candidates.add(builder.createContentView())
            }
        }
        for (rv in candidates.filterNotNull()) {
            val view = runCatching { rv.apply(context, FrameLayout(context)) }.getOrNull() ?: continue
            walk(view, found, raw)
            if (found.title != null || found.description != null) break
        }
        return found
    }

    private fun walk(view: View, found: ViewTexts, raw: StringBuilder) {
        val name = if (view.id != View.NO_ID) {
            runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
        } else null
        when (view) {
            is TextView -> {
                val t = view.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty()) {
                    raw.append("\nview ").append(name).append('=').append(t)
                    when (name) {
                        "nav_title" -> found.title = t
                        "nav_description" -> found.description = t
                        "nav_time" -> found.time = t
                        "title", "lockscreen_directions" -> if (found.title == null) found.title = t
                        "text", "lockscreen_eta" -> if (found.time == null) found.time = t
                    }
                }
            }
            is ImageView -> {
                if (found.icon == null && (name == "nav_notification_icon" || name == "right_icon" ||
                        name == "lockscreen_notification_icon")) {
                    val d = view.drawable
                    found.icon = if (d is BitmapDrawable) {
                        d.bitmap?.let { IconConverter.fromBitmap(it) }
                    } else {
                        d?.let { IconConverter.fromDrawable(it) }
                    }
                }
            }
            is ViewGroup -> for (i in 0 until view.childCount) walk(view.getChildAt(i), found, raw)
        }
    }
}
