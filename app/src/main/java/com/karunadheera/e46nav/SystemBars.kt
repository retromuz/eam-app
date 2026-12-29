package com.karunadheera.e46nav

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.WindowInsets

/**
 * Android 15+ draws an app targeting it edge to edge: the content starts under the status
 * bar and the title bar, and runs under the navigation bar. [pad] moves a screen's content
 * clear of them (on older versions Android already does).
 */
object SystemBars {
    fun pad(activity: Activity, view: View) {
        if (Build.VERSION.SDK_INT < 35) return
        val l = view.paddingLeft
        val t = view.paddingTop
        val r = view.paddingRight
        val b = view.paddingBottom
        view.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(l + bars.left, t + bars.top, r + bars.right, b + bars.bottom)
            insets
        }
        view.requestApplyInsets()
    }
}
