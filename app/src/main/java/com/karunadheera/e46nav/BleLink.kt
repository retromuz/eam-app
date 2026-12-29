package com.karunadheera.e46nav

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import java.io.File
import java.util.ArrayDeque
import java.util.UUID

/**
 * The GATT client end of docs/nav_ble_protocol.md: finds the dashboard, keeps connected
 * and writes NavRepository's navigation to it.
 *
 * First run: scan for the service UUID, remember the dashboard's address. After that:
 * connect straight to that address with autoConnect, which lets Android reconnect by
 * itself whenever the car (and dashboard) comes back on, without scanning.
 *
 * Pairing: the dashboard only accepts writes from a bonded phone over an encrypted link.
 * Once connected, nothing is written until Android reports the dashboard as bonded. The
 * dashboard asks a new phone to pair while its pairing window is open (Settings > Pair
 * phone), which makes Android show its passkey dialog; pair() does the same from this
 * end. A paired phone's link is encrypted with the saved keys, without any dialog.
 *
 * Everything runs on the main thread: the GATT callbacks post onto it. Android allows one
 * GATT operation at a time, so writes go through a queue that moves on in
 * onCharacteristicWrite.
 *
 * Firmware updates (updateFirmware): the signed header and this dashboard's image go to
 * FW_DATA in offset-tagged pieces, filling the link whenever no navigation write is waiting,
 * with at most FW_WINDOW bytes ahead of what the dashboard has confirmed (FW_CTRL
 * notifications). A piece that went missing makes the dashboard ask to go back.
 */
@SuppressLint("MissingPermission")  // MainActivity asks for the permissions before starting
class BleLink(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var running = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var ready = false
    private var mtu = 23
    private var failures = 0
    private var servicesReady = false  // discovered, MTU and INFO done; waiting for the bond
    private var authRetries = 0
    private var infoRetries = 0       // INFO reads that failed on this connection
    private var discovering = false   // our discoverServices() is running (others are ignored)
    private var subscribeRetries = 0  // notification subscriptions the dashboard refused
    private var cacheRefreshed = false  // this connection's service list was re-read once

    private var stateChr: BluetoothGattCharacteristic? = null
    private var iconChr: BluetoothGattCharacteristic? = null
    private var fwCtrlChr: BluetoothGattCharacteristic? = null
    private var fwDataChr: BluetoothGattCharacteristic? = null
    private var clockChr: BluetoothGattCharacteristic? = null
    private var diagChr: BluetoothGattCharacteristic? = null
    /** Fault memory over the car's K-Line (DIAG). */
    private val diag = DiagClient(main) { payload ->
        diagChr?.let {
            queue.add(Op(it, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, false))
            pump()
        }
    }

    private class Op(
        val chr: BluetoothGattCharacteristic,
        val value: ByteArray,
        val writeType: Int,
        val isState: Boolean,
        /** Set: write this descriptor (of chr) instead of the characteristic. */
        val desc: BluetoothGattDescriptor? = null,
    )
    private val queue = ArrayDeque<Op>()
    private var busy = false

    // What the dashboard has: the icon it holds (by content) and its id.
    private var sentIcon: ByteArray? = null
    private var sentIconId = 0
    private var nextIconId = (System.currentTimeMillis() and 0xFFFF).toInt()
    private var lastSent: NavInfo? = null

    private val repoListener: () -> Unit = { sendCurrent(force = false) }

    // A firmware update being sent: [fwStream] is the signed header, then the image.
    private var fwStream: ByteArray? = null
    private var fwVersion = ""
    private var fwStarted = false  // the dashboard accepted BEGIN
    private var fwSent = 0         // next offset to send
    private var fwAcked = 0        // the dashboard has everything before this
    private var fwLastAckAt = 0L
    private var fwBegunAt = 0L

    fun start() {
        if (running) return
        running = true
        NavRepository.addListener(repoListener)
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(bondReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(bondReceiver, filter)
        }
        main.post(keepAlive)
        connectOrScan()
    }

    fun stop() {
        running = false
        NavRepository.removeListener(repoListener)
        runCatching { context.unregisterReceiver(bondReceiver) }
        main.removeCallbacksAndMessages(null)
        stopScan()
        gatt?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        gatt = null
        resetConnection()
        report("Link off", false)
    }

    /** Forget the dashboard (its address and the pairing) and look for it again. */
    fun rescan() {
        dashboardDevice()?.let { removeBond(it) }
        Prefs.setDashboardAddress(context, null)
        gatt?.let { runCatching { it.close() } }
        gatt = null
        resetConnection()
        if (running) connectOrScan()
    }

    /** Pair with the dashboard (its pairing window must be open: Settings > Phone > Pair phone). */
    fun pair() {
        val device = dashboardDevice()
        if (device == null) {
            report("Looking for the dashboard - is it on?", false)
            return
        }
        when (device.bondState) {
            BluetoothDevice.BOND_BONDED -> onBonded()
            BluetoothDevice.BOND_BONDING -> Unit
            else -> {
                report("Pairing - type in the passkey shown on the dashboard", NavRepository.linkConnected, true)
                if (bt("createBond") { device.createBond() } != true) report("Couldn't start pairing - try again", false, true)
            }
        }
    }

    /**
     * Bluetooth switched off or on - by the user, or by Android restarting its Bluetooth
     * service after it died. Every Bluetooth object from before is dead then: drop the
     * connection, and start over once it's back on.
     */
    private fun onAdapterState(state: Int) {
        when (state) {
            BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                Log.i(TAG, "Bluetooth turned off")
                dropConnection()
                stopScan()
                main.removeCallbacks(reconnect)
                report("Bluetooth is off", false)
            }
            BluetoothAdapter.STATE_ON -> {
                Log.i(TAG, "Bluetooth turned on")
                if (running && gatt == null) {
                    main.removeCallbacks(reconnect)
                    main.postDelayed(reconnect, 1000)
                }
            }
        }
    }

    private val reconnect = Runnable { connectOrScan() }

    /** Drops the connection and connects again (the service list is read afresh). */
    fun reconnectNow() {
        if (!running) return
        Log.i(TAG, "Reconnecting to the dashboard")
        gatt?.let { runCatching { it.disconnect() } }
        dropConnection()
        cacheRefreshed = false
        main.removeCallbacks(reconnect)
        main.postDelayed(reconnect, 1000)
    }

    private fun dropConnection() {
        val g = gatt
        gatt = null
        if (g != null) runCatching { g.close() }
        resetConnection()
    }

    /**
     * Runs a call into Android's Bluetooth service. If that service has died (Android 14
     * throws DeadSystemException from e.g. writeCharacteristic) or refuses, the link is
     * dropped and retried in a few seconds instead of the app crashing.
     */
    private inline fun <T> bt(what: String, block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        Log.w(TAG, "Bluetooth call failed ($what): $e")
        dropConnection()
        stopScan()
        report("Bluetooth restarted - reconnecting", false)
        if (running) {
            main.removeCallbacks(reconnect)
            main.postDelayed(reconnect, 3000)
        }
        null
    }

    private fun dashboardDevice(): BluetoothDevice? =
        gatt?.device ?: Prefs.dashboardAddress(context)?.let { a ->
            runCatching { adapter?.getRemoteDevice(a) }.getOrNull()
        }

    /** Android has no public call for unpairing; this hidden one works on current phones. */
    private fun removeBond(device: BluetoothDevice) {
        runCatching { device.javaClass.getMethod("removeBond").invoke(device) }
            .onFailure { Log.w(TAG, "removeBond", it) }
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                onAdapterState(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR))
                return
            }
            @Suppress("DEPRECATION")
            val device: BluetoothDevice = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE) ?: return
            if (device.address != dashboardDevice()?.address) return
            val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            val previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
            when (bondState) {
                BluetoothDevice.BOND_BONDING ->
                    report("Pairing - type in the passkey shown on the dashboard", NavRepository.linkConnected, true)
                BluetoothDevice.BOND_BONDED -> {
                    Log.i(TAG, "Paired with the dashboard")
                    onBonded()
                }
                BluetoothDevice.BOND_NONE -> if (previous == BluetoothDevice.BOND_BONDING) {
                    report("Pairing failed or cancelled. On the dashboard: Settings > Phone > Pair phone, then tap Pair", false, true)
                }
            }
        }
    }

    private fun onBonded() {
        if (servicesReady && !ready && gatt != null) {
            ready = true
            authRetries = 0
            report("Connected to the dashboard", true)
            subscribeAll()
            DiagRepository.setSupported(diagChr != null)
            sendCurrent(force = true)
            main.removeCallbacks(clockTick)
            main.post(clockTick)
        } else if (!ready) {
            report("Paired - connecting...", false)
        }
    }

    // --- Finding and connecting -----------------------------------------------------

    private fun connectOrScan() {
        if (!running) return
        if (gatt != null || scanning) return  // already connecting / looking (several retries can be queued)
        val a = adapter
        if (a == null || !a.isEnabled) {
            report("Bluetooth is off", false)
            main.postDelayed({ connectOrScan() }, 5000)
            return
        }
        val address = Prefs.dashboardAddress(context)
        if (address != null && failures < 3) {
            val device = runCatching { a.getRemoteDevice(address) }.getOrNull()
            if (device != null) {
                connect(device, autoConnect = true)
                return
            }
        }
        startScan()
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: run {
            main.postDelayed({ connectOrScan() }, 5000)
            return
        }
        report("Looking for the dashboard...", false)
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(NavProtocol.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        runCatching { scanner.startScan(listOf(filter), settings, scanCallback) }
            .onFailure { Log.w(TAG, "startScan", it) }
        scanning = true
        // Android throttles apps that start scans too often (5 per 30 s): long, spaced scans.
        main.postDelayed(scanTimeout, 30_000)
    }

    private val scanTimeout = Runnable {
        stopScan()
        report("Dashboard not found - retrying", false)
        main.postDelayed({ connectOrScan() }, 15_000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        main.removeCallbacks(scanTimeout)
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            main.post {
                if (!scanning) return@post
                stopScan()
                Log.i(TAG, "Found the dashboard at ${result.device.address}")
                Prefs.setDashboardAddress(context, result.device.address)
                failures = 0
                connect(result.device, autoConnect = false)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                scanning = false
                main.removeCallbacks(scanTimeout)
                report("Scan failed ($errorCode) - retrying", false)
                main.postDelayed({ connectOrScan() }, 15_000)
            }
        }
    }

    private fun connect(device: BluetoothDevice, autoConnect: Boolean) {
        report(if (autoConnect) "Waiting for the dashboard..." else "Connecting...", false)
        gatt?.let { runCatching { it.close() } }
        gatt = null
        gatt = bt("connectGatt") { device.connectGatt(context, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE) }
    }

    private fun resetConnection() {
        if (fwStream != null) {
            // The dashboard restarts by itself once an update is in, which looks like this.
            val allSent = fwSent >= (fwStream?.size ?: 0)
            fwFinish(if (allSent) "Dashboard restarting - it shows the new version once it reconnects"
                     else "Connection lost - firmware not installed. Try again")
        }
        FirmwareRepository.setDashboard(null)
        fwCtrlChr = null
        fwDataChr = null
        clockChr = null
        diagChr = null
        diag.reset()
        DiagRepository.setSupported(null)
        main.removeCallbacks(clockTick)
        ready = false
        servicesReady = false
        busy = false
        queue.clear()
        stateChr = null
        iconChr = null
        sentIcon = null
        lastSent = null
        mtu = 23
        infoRetries = 0
        subscribeRetries = 0
        discovering = false
    }

    /** Reads the dashboard's services; only the answer to this is used (see onServicesDiscovered). */
    private fun discover(g: BluetoothGatt) {
        if (g != gatt) return
        discovering = true
        if (bt("discoverServices") { g.discoverServices() } == false) {
            discovering = false
            main.postDelayed({ discover(g) }, 500)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g != gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    failures = 0
                    report("Connected - setting up", false)
                    // A short pause before discovery avoids a known race on some phones.
                    main.postDelayed({ discover(g) }, 300)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.i(TAG, "Disconnected (status $status)")
                    cacheRefreshed = false
                    runCatching { g.close() }
                    gatt = null
                    resetConnection()
                    if (status != BluetoothGatt.GATT_SUCCESS) failures++
                    report("Dashboard out of reach", false)
                    if (running) main.postDelayed({ connectOrScan() }, 2000)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g != gatt) return@post
                // Android can report the services by itself right after (re)connecting, from
                // its cache and incomplete (e.g. after the app was updated while connected):
                // set up only from the answer to our own discovery.
                if (!discovering || ready) {
                    Log.i(TAG, "Services reported without our asking - waiting for our own discovery")
                    return@post
                }
                discovering = false
                val service = g.getService(NavProtocol.SERVICE)
                if (status != BluetoothGatt.GATT_SUCCESS || service == null) {
                    report("Not an E46 dashboard - scanning again", false)
                    rescan()
                    return@post
                }
                if ((service.getCharacteristic(NavProtocol.FW_CTRL) == null ||
                        service.getCharacteristic(NavProtocol.CLOCK) == null ||
                        service.getCharacteristic(NavProtocol.DIAG) == null) && !cacheRefreshed
                ) {
                    // Android keeps a paired device's service list from the first connection,
                    // so characteristics added by newer dashboard firmware (firmware update,
                    // clock) stay invisible. Drop that copy and look again, once.
                    cacheRefreshed = true
                    val refreshed = runCatching { g.javaClass.getMethod("refresh").invoke(g) as Boolean }
                        .getOrDefault(false)
                    Log.i(TAG, "Firmware-update or clock characteristic missing from the cached list - re-reading it (refresh: $refreshed)")
                    main.postDelayed({ discover(g) }, 600)
                    return@post
                }
                if (service.getCharacteristic(NavProtocol.FW_CTRL) == null) {
                    Log.i(TAG, "Dashboard has no firmware-update service (firmware older than 2.0.6)")
                }
                stateChr = service.getCharacteristic(NavProtocol.STATE)
                iconChr = service.getCharacteristic(NavProtocol.ICON)
                fwCtrlChr = service.getCharacteristic(NavProtocol.FW_CTRL)
                fwDataChr = service.getCharacteristic(NavProtocol.FW_DATA)
                clockChr = service.getCharacteristic(NavProtocol.CLOCK)
                diagChr = service.getCharacteristic(NavProtocol.DIAG)
                if (bt("requestMtu") { g.requestMtu(247) } == false) afterMtu(g)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            main.post {
                if (g != gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
                afterMtu(g)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val value = c.value ?: ByteArray(0)
            main.post { onInfo(g, status, value) }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            main.post { onInfo(g, status, value) }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = c.value ?: return
            if (Build.VERSION.SDK_INT >= 33) return  // the other overload is called
            main.post { if (g == gatt) onNotified(c.uuid, value) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            main.post { if (g == gatt) onNotified(c.uuid, value) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post {
                if (g != gatt) return@post
                busy = false
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    Log.i(TAG, "Notifications on: ${d.characteristic.uuid.toString().substring(4, 8)}")
                } else {
                    Log.w(TAG, "Descriptor write failed: $status")
                    // A notification subscription refused (e.g. the link not encrypted yet):
                    // without it no firmware-update progress or fault memory reply arrives.
                    if (subscribeRetries++ < 3) main.postDelayed({ if (g == gatt && ready) subscribeAll() }, 1500)
                }
                pump()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (g != gatt) return@post
                busy = false
                if (status == GATT_INSUFFICIENT_AUTHENTICATION || status == GATT_INSUFFICIENT_ENCRYPTION ||
                    status == GATT_AUTH_FAIL
                ) {
                    onAuthRefused(status)
                    return@post
                }
                if (status == BluetoothGatt.GATT_SUCCESS) authRetries = 0 else Log.w(TAG, "Write failed: $status")
                pump()
            }
        }
    }

    private fun onNotified(uuid: UUID, value: ByteArray) {
        when (uuid) {
            NavProtocol.FW_CTRL -> onFirmwareStatus(value)
            NavProtocol.DIAG -> diag.onNotify(value)
        }
    }

    private fun afterMtu(g: BluetoothGatt) {
        val info = g.getService(NavProtocol.SERVICE)?.getCharacteristic(NavProtocol.INFO)
        if (info == null) {
            if (infoRetries++ < 5) {
                // An incomplete service list: read it again.
                Log.i(TAG, "INFO missing from the service list - reading the services again")
                main.postDelayed({ if (g == gatt && !ready) discover(g) }, 500)
            } else {
                onReady(null)
            }
            return
        }
        when (bt("readCharacteristic") { g.readCharacteristic(info) }) {
            true -> Unit  // onCharacteristicRead -> onInfo
            false -> if (infoRetries++ < 5) {
                // Android refused to start the read (still busy setting up a connection it
                // had already, e.g. right after the app restarted): try again shortly.
                Log.i(TAG, "INFO read not started - trying again")
                main.postDelayed({ if (g == gatt && !ready) afterMtu(g) }, 500)
            } else {
                onReady(null)
            }
            null -> Unit  // Bluetooth died: bt() dropped the link and will reconnect
        }
    }

    private fun onInfo(g: BluetoothGatt, status: Int, value: ByteArray) {
        if (g != gatt || ready) return
        if (status != BluetoothGatt.GATT_SUCCESS && infoRetries++ < 3) {
            // Right after connecting, while the link is being encrypted, a read can fail:
            // without INFO the app wouldn't know the dashboard's firmware. Ask again.
            Log.i(TAG, "INFO read failed ($status) - asking again")
            main.postDelayed({ if (g == gatt && !ready) afterMtu(g) }, 700)
            return
        }
        val text = if (status == BluetoothGatt.GATT_SUCCESS) String(value, Charsets.US_ASCII) else null
        Log.i(TAG, "Dashboard INFO: ${text ?: "unreadable ($status)"}")
        onReady(text)
    }

    private fun onReady(info: String?) {
        servicesReady = true
        val fw = info?.let { FirmwarePackage.dashboardFirmware(it) }
        DiagRepository.setVersion(info?.let { DiagProtocol.diagVersion(it) } ?: 0)
        FirmwareRepository.setDashboard(fw, tooOld = info != null && (fw == null || (!fw.updatable && !fw.custom)))
        val version = info?.let { NavProtocol.infoVersion(it) }
        if (version != null && version != NavProtocol.VERSION) {
            report("Dashboard speaks protocol $version, this app ${NavProtocol.VERSION} - update " +
                if (version > NavProtocol.VERSION) "the app" else "the dashboard", false)
            return
        }
        val device = gatt?.device ?: return
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            onBonded()
        } else {
            report("Not paired. On the dashboard: Settings > Phone > Pair phone, then tap Pair here", false, true)
        }
    }

    /**
     * The dashboard refused a write for lack of security. Right after connecting this can be
     * the link still being encrypted, so try again once; after that the dashboard doesn't
     * know this phone (e.g. "Forget phones" there) and they have to pair again.
     */
    private fun onAuthRefused(status: Int) {
        if (authRetries++ < 2) {
            Log.i(TAG, "Write refused ($status) - retrying once the link is encrypted")
            lastSent = null
            queue.clear()  // this also dropped the notification subscriptions and the clock: redo them
            sentIcon = null
            main.postDelayed({
                if (!ready) return@postDelayed
                subscribeAll()
                sendCurrent(force = true)
                sendClock()
            }, 1500)
            return
        }
        ready = false
        queue.clear()
        report("The dashboard doesn't know this phone. Tap Forget & find again, then pair", false, true)
    }

    // --- Sending --------------------------------------------------------------------

    /** Re-send the state every 20 s while navigating, so the dashboard knows it's live. */
    private val keepAlive = object : Runnable {
        override fun run() {
            if (NavRepository.nav.active) sendCurrent(force = true)
            main.postDelayed(this, 20_000)
        }
    }

    /**
     * The phone's local date and time to the dashboard, now and every 5 minutes: it sets its
     * own clock and the car's from it (dashboard firmware with a CLOCK characteristic).
     */
    private val clockTick = object : Runnable {
        override fun run() {
            if (!ready) return
            sendClock()
            main.postDelayed(this, 300_000)
        }
    }

    private fun sendClock() {
        val c = clockChr ?: return
        val now = java.time.LocalDateTime.now()
        val payload = NavProtocol.encodeClock(now.year, now.monthValue, now.dayOfMonth, now.hour, now.minute, now.second)
        queue.removeIf { it.chr == c }  // only the newest time matters
        queue.add(Op(c, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, false))
        Log.i(TAG, "Send: clock $now")
        pump()
    }

    private fun sendCurrent(force: Boolean) {
        if (!ready) return
        val nav = NavRepository.nav
        if (!force && nav == lastSent) return
        val s = stateChr ?: return
        val icon = nav.icon
        var iconId: Int? = null
        if (nav.active && icon != null) {
            if (sentIcon == null || !icon.contentEquals(sentIcon)) {
                val i = iconChr
                if (i != null) {
                    nextIconId = (nextIconId + 1) and 0xFFFF
                    // Any icon still queued is out of date now.
                    queue.removeIf { !it.isState && it.chr == i }
                    val chunkData = (mtu - 3 - 4).coerceAtLeast(16)
                    for (chunk in NavProtocol.iconChunks(nextIconId, icon, chunkData)) {
                        queue.add(Op(i, chunk, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE, false))
                    }
                    sentIcon = icon
                    sentIconId = nextIconId
                    Log.i(TAG, "Send: new arrow, icon $nextIconId (${icon.size} bytes in ${(icon.size + chunkData - 1) / chunkData} writes)")
                }
            }
            if (sentIcon != null && icon.contentEquals(sentIcon)) iconId = sentIconId
        }
        val payload = NavProtocol.encodeState(nav.active, iconId, nav.distance, nav.instruction, nav.trip, nav.route)
        queue.removeIf { it.isState }  // only the newest state matters
        queue.add(Op(s, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, true))
        if (nav != lastSent) {
            Log.i(TAG, "Send: " + (if (!nav.active) "navigation ended" else
                "${nav.distance} | ${nav.instruction} | ${nav.trip} | icon ${iconId ?: "-"}" +
                    (nav.route?.let { r -> " | route ${r.progress}/1000, ${r.segments.size} segments" } ?: "")) +
                " (${payload.size} bytes)")
        } else {
            Log.d(TAG, "Send: keep-alive (${payload.size} bytes)")
        }
        lastSent = nav
        pump()
    }

    private var writeRetries = 0

    private fun pump() {
        if (busy) return
        val g = gatt ?: return
        val op = queue.poll() ?: nextFirmwarePiece() ?: return
        val ok = bt("writeCharacteristic") {
            val d = op.desc
            if (d != null) {
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(d, op.value) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        d.value = op.value
                        g.writeDescriptor(d)
                    }
                }
            } else if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(op.chr, op.value, op.writeType) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    op.chr.writeType = op.writeType
                    op.chr.setValue(op.value)
                    g.writeCharacteristic(op.chr)
                }
            }
        } ?: return  // Bluetooth died: bt() dropped the link and will reconnect
        if (ok) {
            busy = true
            writeRetries = 0
        } else if (++writeRetries > 40) {
            // Refused for 2 s: the link is gone without Android saying so. Start over.
            Log.w(TAG, "Writes refused for 2 s - reconnecting")
            writeRetries = 0
            dropConnection()
            report("Dashboard link stuck - reconnecting", false)
            main.removeCallbacks(reconnect)
            main.postDelayed(reconnect, 1000)
        } else {
            // The stack is busy (or the link just dropped): try again shortly.
            if (op.chr == fwDataChr && op.desc == null) {
                fwSent = minOf(fwSent, offsetOf(op.value))  // made again from the stream
            } else {
                queue.addFirst(op)
            }
            main.postDelayed({ pump() }, 50)
        }
    }

    // --- Firmware update ------------------------------------------------------------

    /** Sends the release in [file] to the dashboard (FirmwareRepository shows how it goes). */
    fun updateFirmware(file: File) {
        val dash = FirmwareRepository.dashboard
        val ctrl = fwCtrlChr
        if (!ready || dash == null || ctrl == null || fwDataChr == null || !dash.updatable) {
            Log.w(TAG, "Firmware: can't start - ready=$ready dashboard=$dash ctrl=${ctrl != null} data=${fwDataChr != null}")
            FirmwareRepository.setStatus(
                if (ready && dash != null && ctrl == null) {
                    reconnectNow()
                    "The phone doesn't see the dashboard's update service yet - reconnecting; try again in a few seconds"
                } else {
                    "Connect to the dashboard first"
                }, false)
            return
        }
        if (fwStream != null) {
            Log.i(TAG, "Firmware: an update is already being sent")
            FirmwareRepository.setStatus("An update is already being sent", true, (fwAcked.toLong() * 100 / (fwStream?.size ?: 1)).toInt())
            return
        }
        val header: ByteArray
        val image: ByteArray
        try {
            val release = FirmwarePackage.parse(file.readBytes())
            val entry = release.entry(dash.variant)
                ?: throw IllegalArgumentException("This release has no firmware for this dashboard (${dash.variant})")
            fwVersion = release.version
            header = release.header
            image = release.image(entry)
        } catch (e: Exception) {
            Log.w(TAG, "Firmware: file unusable", e)
            FirmwareRepository.setStatus(e.message ?: "Firmware file unusable", false)
            return
        }
        val headerLen = header.size
        val stream = header + image
        fwStream = stream
        fwStarted = false
        fwSent = 0
        fwAcked = 0
        fwBegunAt = System.currentTimeMillis()
        fwLastAckAt = fwBegunAt
        Log.i(TAG, "Firmware: sending $fwVersion to ${dash.variant} (${stream.size} bytes)")
        FirmwareRepository.setStatus("Starting the update...", true, 0)
        bt("requestConnectionPriority") { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
        queue.add(Op(ctrl, FirmwarePackage.begin(headerLen, stream.size - headerLen),
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, false))
        main.removeCallbacks(fwWatch)
        main.postDelayed(fwWatch, 2000)
        pump()
    }

    /** Stops an update being sent; the dashboard keeps its firmware. */
    fun cancelFirmwareUpdate() {
        val ctrl = fwCtrlChr
        if (fwStream == null) return
        if (ctrl != null) queue.add(Op(ctrl, FirmwarePackage.abort(), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, false))
        fwFinish("Update cancelled - the dashboard keeps its firmware")
        pump()
    }

    /** The dashboard's notifications: firmware-update progress and fault memory replies. */
    private fun subscribeAll() {
        subscribe(fwCtrlChr)
        subscribe(diagChr)
        pump()
    }

    private fun subscribe(chr: BluetoothGattCharacteristic?) {
        val g = gatt ?: return
        val c = chr ?: return
        val cccd = c.getDescriptor(CCCD)
        if (cccd == null) {
            Log.w(TAG, "No notification descriptor on ${c.uuid}")
            return
        }
        if (bt("setCharacteristicNotification") { g.setCharacteristicNotification(c, true) } != true) {
            Log.w(TAG, "Notifications for ${c.uuid} not set up - trying again")
            if (subscribeRetries++ < 3) main.postDelayed({ if (g == gatt && ready) subscribeAll() }, 1500)
            return
        }
        queue.removeIf { it.desc === cccd }  // one request per subscription is enough
        queue.add(Op(c, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, false, cccd))
    }

    // --- Fault memory (Diagnosis screen) ----------------------------------------------

    private fun diagReady(): Boolean {
        if (ready && diagChr != null) return true
        DiagRepository.setStatus(
            if (!ready) "Connect to the dashboard first"
            else "The dashboard's firmware has no fault memory reading yet - update it first", false)
        return false
    }

    fun diagScan() { if (diagReady()) diag.scan() }

    fun diagRead(address: Int) { if (diagReady()) diag.read(DiagProtocol.unitAt(address)) }

    fun diagClear(address: Int) { if (diagReady()) diag.clear(DiagProtocol.unitAt(address)) }

    private fun offsetOf(piece: ByteArray): Int =
        (piece[0].toInt() and 0xFF) or ((piece[1].toInt() and 0xFF) shl 8) or
            ((piece[2].toInt() and 0xFF) shl 16) or ((piece[3].toInt() and 0xFF) shl 24)

    /** The next FW_DATA piece, if one may go now. */
    private fun nextFirmwarePiece(): Op? {
        val stream = fwStream ?: return null
        val data = fwDataChr ?: return null
        if (!fwStarted || fwSent >= stream.size || fwSent - fwAcked >= FW_WINDOW) return null
        val withCrc = (FirmwareRepository.dashboard?.updateProtocol ?: 2) >= 2
        val room = mtu - 3 - 4 - if (withCrc) 4 else 0
        val piece = FirmwarePackage.data(stream, fwSent, room.coerceAtLeast(16), withCrc)
        fwSent += FirmwarePackage.pieceBytes(piece, withCrc)
        return Op(data, piece, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE, false)
    }

    private fun onFirmwareStatus(value: ByteArray) {
        val s = FirmwarePackage.status(value) ?: return
        val stream = fwStream ?: return
        when (s.phase) {
            FirmwarePackage.Phase.RECEIVING -> {
                val next = s.next.toInt()
                if (!fwStarted) {
                    if (next != 0) return
                    fwStarted = true
                    Log.i(TAG, "Firmware: the dashboard is ready")
                }
                if (next > fwAcked) {
                    fwAcked = next
                    fwLastAckAt = System.currentTimeMillis()
                }
                if (s.resend && next < fwSent) {
                    Log.i(TAG, "Firmware: resending from $next (was at $fwSent)")
                    fwSent = next
                }
                val pct = (fwAcked.toLong() * 100 / stream.size).toInt()
                val left = if (fwAcked > 0) {
                    val ms = System.currentTimeMillis() - fwBegunAt
                    ((stream.size - fwAcked).toLong() * ms / fwAcked / 1000).toInt()
                } else -1
                FirmwareRepository.setStatus(
                    "Sending firmware $fwVersion: $pct %" + (if (left >= 0) " (about ${left / 60}:${"%02d".format(left % 60)} left)" else ""),
                    true, pct)
                pump()
            }
            FirmwarePackage.Phase.DONE -> fwFinish("Firmware $fwVersion installed - the dashboard is restarting")
            FirmwarePackage.Phase.FAILED -> fwFinish("Not installed: ${s.error.ifEmpty { "the dashboard refused it" }}")
            FirmwarePackage.Phase.IDLE -> fwFinish("Update cancelled - the dashboard keeps its firmware")
        }
    }

    private fun fwFinish(text: String) {
        if (fwStream == null) return
        Log.i(TAG, "Firmware: $text")
        fwStream = null
        fwStarted = false
        main.removeCallbacks(fwWatch)
        queue.removeIf { it.chr == fwDataChr && it.desc == null }
        // Not through bt(): this also runs while the link is being torn down.
        runCatching { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
        FirmwareRepository.setStatus(text, false)
    }

    /** Nothing confirmed for a while: start again from what the dashboard has. */
    private val fwWatch = object : Runnable {
        override fun run() {
            val stream = fwStream ?: return
            val now = System.currentTimeMillis()
            if (!fwStarted && now - fwBegunAt > 15_000) {
                fwFinish("The dashboard didn't answer - is its firmware up to date enough? Try again")
                return
            }
            if (fwStarted && fwSent > fwAcked && now - fwLastAckAt > 4000) {
                Log.i(TAG, "Firmware: nothing confirmed for 4 s - resending from $fwAcked")
                fwSent = fwAcked
                fwLastAckAt = now
                pump()
            }
            if (fwStream === stream) main.postDelayed(this, 2000)
        }
    }

    private fun report(text: String, connected: Boolean, needsPairing: Boolean = false) {
        if (text != NavRepository.linkStatus) Log.i(TAG, "Link: $text")
        NavRepository.setLink(text, connected, needsPairing)
    }

    companion object {
        private const val TAG = "E46Nav"
        private const val GATT_INSUFFICIENT_AUTHENTICATION = 0x05
        private const val GATT_INSUFFICIENT_ENCRYPTION = 0x0F
        private const val GATT_AUTH_FAIL = 0x89
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        /** Bytes of firmware sent ahead of what the dashboard has confirmed. */
        private const val FW_WINDOW = 12 * 1024
    }
}
