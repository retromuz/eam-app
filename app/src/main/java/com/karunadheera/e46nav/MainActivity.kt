package com.karunadheera.e46nav

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView

/**
 * Setup and status: notification access, Bluetooth permission, the link, what is being
 * sent and the dashboard's firmware.
 */
class MainActivity : Activity() {
    private lateinit var accessStatus: TextView
    private lateinit var accessButton: Button
    private lateinit var btStatus: TextView
    private lateinit var btButton: Button
    private lateinit var linkStatus: TextView
    private lateinit var pairButton: Button
    private lateinit var pairHint: TextView
    private lateinit var iconPreview: ImageView
    private lateinit var navDistance: TextView
    private lateinit var navInstruction: TextView
    private lateinit var navTrip: TextView
    private lateinit var fwInfo: TextView
    private lateinit var fwStatus: TextView
    private lateinit var fwProgress: ProgressBar
    private lateinit var fwCheckButton: Button
    private lateinit var fwUpdateButton: Button

    private val repoListener: () -> Unit = { refresh() }
    private var checkedThisVisit = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        SystemBars.pad(this, findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0))
        accessStatus = findViewById(R.id.accessStatus)
        btStatus = findViewById(R.id.btStatus)
        linkStatus = findViewById(R.id.linkStatus)
        pairButton = findViewById(R.id.pairButton)
        pairHint = findViewById(R.id.pairHint)
        iconPreview = findViewById(R.id.iconPreview)
        navDistance = findViewById(R.id.navDistance)
        navInstruction = findViewById(R.id.navInstruction)
        navTrip = findViewById(R.id.navTrip)
        fwInfo = findViewById(R.id.fwInfo)
        fwStatus = findViewById(R.id.fwStatus)
        fwProgress = findViewById(R.id.fwProgress)
        fwCheckButton = findViewById(R.id.fwCheckButton)
        fwUpdateButton = findViewById(R.id.fwUpdateButton)
        fwCheckButton.setOnClickListener { checkForFirmware() }
        fwUpdateButton.setOnClickListener {
            if (FirmwareRepository.busy && FirmwareRepository.progress >= 0) {
                LinkService.cancelFirmwareUpdate(this)
            } else {
                confirmFirmwareUpdate()
            }
        }

        accessButton = findViewById(R.id.accessButton)
        accessButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        btButton = findViewById(R.id.btButton)
        btButton.setOnClickListener { askPermissions() }
        pairButton.setOnClickListener { LinkService.pair(this) }
        findViewById<Button>(R.id.diagButton).setOnClickListener {
            startActivity(Intent(this, DiagActivity::class.java))
        }
        findViewById<Button>(R.id.privacyButton).setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(PRIVACY_POLICY_URL))) }
        }
        // Version in the title bar, e.g. "E46 Nav 1.0.0 (3)".
        runCatching {
            val info = packageManager.getPackageInfo(packageName, 0)
            @Suppress("DEPRECATION")
            title = "${getString(R.string.app_name)} ${info.versionName} (${info.versionCode})"
        }
        findViewById<Button>(R.id.rescanButton).setOnClickListener {
            if (LinkService.running) {
                LinkService.rescan(this)  // unpairs, forgets the address, scans
            } else {
                Prefs.setDashboardAddress(this, null)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        NavRepository.addListener(repoListener)
        FirmwareRepository.addListener(repoListener)
        startLink()
        refresh()
        // Once per visit, look for new dashboard firmware (one small request to cnest.io).
        if (!checkedThisVisit && FirmwareRepository.latest == null && !FirmwareRepository.busy) {
            checkedThisVisit = true
            checkForFirmware(quiet = true)
        }
    }

    override fun onPause() {
        NavRepository.removeListener(repoListener)
        FirmwareRepository.removeListener(repoListener)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        startLink()
        refresh()
    }

    /** The link always runs once Bluetooth is allowed (also started at boot and by Google Maps). */
    private fun startLink() {
        if (!LinkService.running && hasBluetoothPermission(this)) LinkService.start(this)
    }

    private fun askPermissions() {
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            wanted += Manifest.permission.BLUETOOTH_SCAN
            wanted += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            wanted += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(wanted.toTypedArray(), 1)
    }

    private fun refresh() {
        val access = hasNotificationAccess()
        accessStatus.text = if (access) {
            "Notification access: granted"
        } else {
            "Notification access: needed to read Google Maps' turns. If Android says the " +
                "setting is restricted: App info > ⋮ > Allow restricted settings, then try again."
        }
        // Only needed until it's granted (it can be taken back in Android's settings).
        accessButton.visibility = if (access) android.view.View.GONE else android.view.View.VISIBLE
        val btAllowed = hasBluetoothPermission(this)
        btStatus.text = if (btAllowed) "Bluetooth: allowed" else "Bluetooth: permission needed"
        // Only needed until it's allowed (it can be taken back in Android's app settings).
        btButton.visibility = if (btAllowed) android.view.View.GONE else android.view.View.VISIBLE
        linkStatus.text = NavRepository.linkStatus
        pairButton.isEnabled = LinkService.running && NavRepository.needsPairing
        pairHint.visibility = if (NavRepository.needsPairing) android.view.View.VISIBLE else android.view.View.GONE

        val nav = NavRepository.nav
        if (nav.active) {
            navDistance.text = nav.distance
            navInstruction.text = nav.instruction
            navTrip.text = nav.trip
        } else {
            navDistance.text = ""
            navInstruction.text = "No route"
            navTrip.text = "Start navigation in Google Maps"
        }
        val icon = nav.icon
        if (nav.active && icon != null) {
            iconPreview.setImageBitmap(IconConverter.preview(icon))
        } else {
            iconPreview.setImageDrawable(null)
        }
        refreshFirmware()
    }

    // --- Dashboard firmware ---------------------------------------------------------

    private fun refreshFirmware() {
        val dash = FirmwareRepository.dashboard
        val latest = FirmwareRepository.latest
        val lines = mutableListOf<String>()
        lines += when {
            dash != null && dash.custom ->
                "Dashboard: ${dash.version}, custom firmware (${FirmwarePackage.describeDisplay(dash)})"
            dash != null -> "Dashboard: ${dash.version} (${FirmwarePackage.describeDisplay(dash)})"
            FirmwareRepository.dashboardTooOld ->
                "Dashboard: firmware too old for updates from the phone - install the latest from the microSD card once (cnest.io/firmware)"
            else -> "Dashboard: not connected"
        }
        if (latest != null) {
            lines += "Latest on cnest.io: ${latest.version}" + when {
                dash == null -> ""
                dash.custom -> " - not installed on custom firmware"
                latest.number > dash.number -> " - update available"
                else -> " - up to date"
            }
        }
        fwInfo.text = lines.joinToString("\n")
        fwStatus.text = FirmwareRepository.status
        val p = FirmwareRepository.progress
        fwProgress.visibility = if (p >= 0) android.view.View.VISIBLE else android.view.View.GONE
        if (p >= 0) fwProgress.progress = p
        val sending = FirmwareRepository.busy && p >= 0
        fwCheckButton.isEnabled = !FirmwareRepository.busy
        fwUpdateButton.text = if (sending) "Cancel update" else "Update dashboard"
        // Always pressable (except while downloading): a press that can't update says why.
        fwUpdateButton.isEnabled = sending || !FirmwareRepository.busy
    }

    private fun checkForFirmware(quiet: Boolean = false) {
        if (FirmwareRepository.busy) return
        if (!quiet) FirmwareRepository.setStatus("Checking cnest.io...", true)
        Thread {
            try {
                val latest = FirmwareDownloader.fetchLatest()
                FirmwareRepository.setLatest(latest)
                FirmwareRepository.setStatus("", false)
            } catch (e: Exception) {
                android.util.Log.w("E46Nav", "Firmware check failed", e)
                FirmwareRepository.setStatus(if (quiet) "" else "Couldn't reach cnest.io (${e.message ?: e.javaClass.simpleName})", false)
            }
        }.start()
    }

    private fun confirmFirmwareUpdate() {
        val latest = FirmwareRepository.latest
        val dash = FirmwareRepository.dashboard
        val why = when {
            !LinkService.running -> "Allow Bluetooth above first, with the dashboard on"
            dash == null && FirmwareRepository.dashboardTooOld ->
                "The dashboard's firmware is too old for updates from the phone - install the latest from the microSD card once (cnest.io/firmware)"
            dash == null || !NavRepository.linkConnected -> "Wait until the app is connected to the dashboard"
            dash.custom ->
                "This dashboard runs custom firmware, so the app doesn't update it. To go back to CNEST's firmware: cnest.io/firmware"
            !dash.updatable -> "This dashboard can't take updates from the phone - use the microSD card"
            latest == null -> "Haven't heard from cnest.io yet - tap Check for update"
            latest.number <= dash.number ->
                "The dashboard is up to date: it runs ${dash.version}, the latest is ${latest.version}"
            else -> null
        }
        if (why != null || latest == null || dash == null) {
            FirmwareRepository.setStatus(why ?: "Nothing to update", false)
            if (why == "Haven't heard from cnest.io yet - tap Check for update") checkForFirmware()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Update the dashboard to ${latest.version}?")
            .setMessage(
                "The app downloads the firmware from cnest.io and sends it to the dashboard over " +
                    "Bluetooth (it runs ${dash.version} now). This takes a few minutes: park, keep the " +
                    "ignition on and the phone in the car. The dashboard shows its progress, checks the " +
                    "firmware's signature and restarts when done. If anything goes wrong it keeps the " +
                    "firmware it has.",
            )
            .setPositiveButton("Update") { _, _ -> downloadAndSend(latest) }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun downloadAndSend(latest: FirmwareDownloader.Latest) {
        android.util.Log.i("E46Nav", "Firmware: update to ${latest.version} chosen - downloading")
        FirmwareRepository.setStatus("Downloading firmware ${latest.version}...", true)
        val app = applicationContext
        Thread {
            try {
                var shown = -1
                val file = FirmwareDownloader.download(app, latest) { pct ->
                    if (pct / 5 != shown / 5) {
                        shown = pct
                        FirmwareRepository.setStatus("Downloading firmware ${latest.version}: $pct %", true)
                    }
                }
                android.util.Log.i("E46Nav", "Firmware: downloaded ${file.length()} bytes - handing to the link")
                // Still busy: the link takes over from here and reports how it goes.
                FirmwareRepository.setStatus(HANDOFF_TEXT, true)
                runOnUiThread {
                    if (!LinkService.running) {
                        FirmwareRepository.setStatus("The link isn't running - allow Bluetooth above, then Update dashboard again", false)
                        return@runOnUiThread
                    }
                    LinkService.updateFirmware(app, file)
                    // Nothing from the link: say so rather than sit there.
                    fwUpdateButton.postDelayed({
                        if (FirmwareRepository.status == HANDOFF_TEXT) {
                            android.util.Log.w("E46Nav", "Firmware: the link didn't pick up the update")
                            LinkService.reconnect(app)
                            FirmwareRepository.setStatus("The link didn't start the update - reconnecting; try again in a few seconds", false)
                        }
                    }, 5000)
                }
            } catch (e: Exception) {
                android.util.Log.w("E46Nav", "Firmware download failed", e)
                FirmwareRepository.setStatus("Download failed: ${e.message ?: e.javaClass.simpleName}", false)
            }
        }.start()
    }

    private fun hasNotificationAccess(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        val me = ComponentName(this, NavNotificationListener::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    companion object {
        private const val HANDOFF_TEXT = "Downloaded - sending to the dashboard..."

        /** docs/privacy.html, published from the public repo retromuz/e46nav by GitHub
         *  Pages; the same address is entered in Play Console. */
        const val PRIVACY_POLICY_URL = "https://retromuz.github.io/e46nav/privacy.html"

        fun hasBluetoothPermission(context: Context): Boolean {
            val needed = if (Build.VERSION.SDK_INT >= 31) {
                listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                listOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            return needed.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        }
    }
}
