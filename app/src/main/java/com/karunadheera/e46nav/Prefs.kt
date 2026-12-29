package com.karunadheera.e46nav

import android.content.Context

object Prefs {
    private const val FILE = "e46nav"
    private const val KEY_ADDRESS = "dashboardAddress"

    private fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The dashboard found by the last scan, reconnected to directly from then on. */
    fun dashboardAddress(c: Context): String? = prefs(c).getString(KEY_ADDRESS, null)
    fun setDashboardAddress(c: Context, address: String?) =
        prefs(c).edit().putString(KEY_ADDRESS, address).apply()
}
