package com.example.odbior_pomiarow

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import java.util.*
import android.content.SharedPreferences
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@SuppressLint("MissingPermission")
object BleManager {
    private const val TAG = "BLE_MANAGER"
    val SERVICE_UUID: UUID = UUID.fromString("D7863B5F-AD11-431D-8A2D-05BD307ACB96")
    val CONFIG_CHAR_UUID: UUID = UUID.fromString("07694EBE-272D-4D30-ADB0-223B449DBF48")
    val DATA_CHAR_UUID: UUID = UUID.fromString("1C081A8B-3707-4E39-A5BA-2D10191AE744")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val flightBuffer = mutableListOf<SampleData>()
    private val hitBuffer = mutableListOf<SampleData>()
    private var hitTrigger: SampleData? = null
    // One FIFO worker owns all measurement buffers, event calculations and session writes.
    // The short ingress lock only protects enqueue order; it never covers disk or metrics.
    private val ingressLock = Any()
    private val telemetryWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "SmartBall-Telemetry")
    }
    private val uiPending = AtomicReference<UiFrame?>(null)
    private val uiScheduled = AtomicBoolean(false)
    @Volatile private var linkGeneration = 0L
    @Volatile var sessionTransitionPending = false
        private set
    private var lastGpsUiAt = 0L // main thread only
    private var lastLagWarningAt = 0L // telemetry worker only
    private data class UiFrame(
        val generation: Long, val type: Int, val values: FloatArray,
        val lat: Float, val lon: Float, val fix: Boolean,
        val voltage: Float, val percent: Float, val hasBattery: Boolean
    )
    private const val UI_PERIOD_MS = 50L
    private const val GPS_UI_PERIOD_MS = 250L

    private fun enqueueWork(task: () -> Unit) {
        synchronized(ingressLock) {
            telemetryWorker.execute {
                try { task() } catch (e: Exception) {
                    Log.e(TAG, "Telemetry worker failed", e)
                }
            }
        }
    }

    // Copy bytes before returning from the Bluetooth callback. No disk or UI here.
    private fun enqueuePacket(gatt: BluetoothGatt?, bytes: ByteArray) {
        val receivedAt = System.currentTimeMillis()
        val queuedAt = SystemClock.elapsedRealtime()
        synchronized(ingressLock) {
            if (gatt == null || gatt !== bluetoothGatt || !isConnected) return
            val generation = linkGeneration
            if (firstNotification) {
                firstNotification = false
                Log.i(TAG, "BLE LINK: first notification ${bytes.size} B")
            }
            val copy = bytes.copyOf()
            enqueueWork {
                val now = SystemClock.elapsedRealtime()
                if (now - queuedAt > 250L && now - lastLagWarningAt > 2000L) {
                    lastLagWarningAt = now
                    Log.w(TAG, "TELEMETRY LAG: ${now - queuedAt} ms")
                }
                handleIncomingData(copy, receivedAt, generation)
            }
        }
    }

    // Latest-only UI mailbox: at most one scheduled render, no growing UI queue.
    // Every packet is still processed and stored by the telemetry worker.
    private fun publishUi(frame: UiFrame) {
        // Keep a HIT marker until one render can display it; coalesce other samples.
        while (true) {
            val previous = uiPending.get()
            if (previous?.type == 1 && previous.generation == frame.generation && frame.type != 1) break
            if (uiPending.compareAndSet(previous, frame)) break
        }
        if (uiScheduled.compareAndSet(false, true)) {
            handler.postDelayed({
                uiScheduled.set(false)
                val f = uiPending.getAndSet(null)
                if (f != null && isConnected && f.generation == linkGeneration) {
                    val a = f.values
                    onDataSampleReceivedListener?.invoke(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7], a[8])
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastGpsUiAt >= GPS_UI_PERIOD_MS) {
                        lastGpsUiAt = now
                        onGpsDataUpdateMain?.invoke(f.lat, f.lon, f.fix)
                        onGpsDataUpdateLocation?.invoke(f.lat, f.lon, f.fix)
                        if (f.hasBattery) {
                            onBatteryDataUpdateMain?.invoke(f.voltage, f.percent)
                            onBatteryDataUpdateSettings?.invoke(f.voltage, f.percent)
                        }
                    }
                }
            }, UI_PERIOD_MS)
        }
    }

    // Main-thread API. Session boundaries share the same FIFO as received packets.
    fun startSessionAsync(context: Context, name: String, done: (Result<String>) -> Unit) {
        if (sessionTransitionPending) {
            done(Result.failure(IllegalStateException("Trwa zmiana sesji")))
            return
        }
        sessionTransitionPending = true
        val app = context.applicationContext
        enqueueWork {
            val result = runCatching { SessionManager.startNewSession(app, name) }
            handler.post { sessionTransitionPending = false; done(result) }
        }
    }

    fun stopSessionAsync(done: () -> Unit) {
        if (sessionTransitionPending) return
        sessionTransitionPending = true
        enqueueWork {
            try { SessionManager.stopCurrentSession() }
            finally { handler.post { sessionTransitionPending = false; done() } }
        }
    }
    private var sampleSessionId: String? = null
    private const val HIT_SAMPLE_MS = 30L // config_sensor_loop_ms in firmware
    private const val MAX_HIT_SAMPLES = 201
    private const val NORMAL_SAMPLE_MS = 150L // firmware sends every fifth sample
    private const val MAX_BUFFER_SIZE = 12000
    var onHitEventReceivedListener: ((HistoryEntry) -> Unit)? = null

    private var sharedPrefs: SharedPreferences? = null

    private var configCharacteristic: BluetoothGattCharacteristic? = null
    private var dataCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile var latestLat: Float = 0.0f
        private set
    @Volatile var latestLon: Float = 0.0f
        private set
    @Volatile var latestFix: Boolean = false
        private set

    var onGpsDataUpdateMain: ((lat: Float, lon: Float, fix: Boolean) -> Unit)? = null
    var onGpsDataUpdateLocation: ((lat: Float, lon: Float, fix: Boolean) -> Unit)? = null
    var onDataSampleReceivedListener: ((h3x: Float, h3y: Float, h3z: Float, ax: Float, ay: Float, az: Float, gx: Float, gy: Float, gz: Float) -> Unit)? = null

    @Volatile var latestBatteryVoltage: Float = 0.0f
    @Volatile var latestBatteryPercent: Float = 0.0f
    var onBatteryDataUpdateMain: ((voltage: Float, percent: Float) -> Unit)? = null
    var onBatteryDataUpdateSettings: ((voltage: Float, percent: Float) -> Unit)? = null

    private var bluetoothAdapter: BluetoothAdapter? = null
    @Volatile private var bluetoothGatt: BluetoothGatt? = null

    @Volatile var isConnected = false
        private set

    var onDataReceivedListener: ((String) -> Unit)? = null
    var onConnectionStateChanged: ((Boolean) -> Unit)? = null

    // Wszystkie operacje GATT (CCCD, READ, WRITE) są serializowane na głównym wątku.
    private val handler = Handler(Looper.getMainLooper())
    private enum class OpKind { CCCD, READ, WRITE }
    private class GattOp(
        val kind: OpKind,
        val command: String = "",
        val simOnly: Boolean = false,
        val done: (Boolean) -> Unit = {}
    )
    private val operations = ArrayDeque<GattOp>()
    private var activeOp: GattOp? = null
    @Volatile private var configReady = false
    private var setupStarted = false
    private var receiverRegistered = false
    private var awakePending = false
    private var lastDeviceAddress: String? = null
    private var initialConfigRead = true
    private var simTransactionPending = false
    private var lastSimConfig: SimConfig? = null

    data class SimConfig(
        val apn: String, val username: String, val network: Int,
        val auth: Int, val hasPassword: Boolean, val status: String,
        val mqttConnected: Boolean, val operatorName: String
    )

    private fun parseSimConfiguration(response: String): SimConfig? {
        val t = response.trimEnd('\r', '\n').split(":")
        if (t.size != 16 || t[0] != "CFG" || t[6] != "SIM1" || t[15] != "END") return null
        val network = t[9].toIntOrNull() ?: return null
        val auth = t[10].toIntOrNull() ?: return null
        if (network !in 0..4 || auth !in 0..3 || t[11] !in listOf("0", "1") || t[13] !in listOf("0", "1")) return null
        return SimConfig(t[7], t[8], network, auth, t[11] == "1", t[12], t[13] == "1", t[14])
    }

    // ASCII bez separatorów protokołu i znaków mogących przerwać argument AT.
    fun validSimApn(value: String) = value.matches(Regex("[A-Za-z0-9._-]{1,100}"))
    fun validSimCredential(value: String) = value.length <= 64 &&
        value.all { it.code in 32..126 && it != '"' && it != '\\' && it != '|' && it != ':' }
    fun validSimPin(value: String) = value.isEmpty() || value.matches(Regex("[0-9]{4,8}"))
    // All connection setup fields are owned by the main looper.
    private var connecting = false
    private var discoveryStarted = false
    @Volatile private var firstNotification = true
    private var scanInProgress = false
    private var scanToken = 0L
    private var connectionAttempt = 0L
    private var cancelScan: (() -> Unit)? = null

    private var reconnectEnabled = false
    private var appContext: Context? = null
    private val reconnectTask = Runnable {
        if (reconnectEnabled) appContext?.let { startScanAndConnect(it) }
    }

    private fun scheduleReconnect() {
        handler.removeCallbacks(reconnectTask)
        if (!reconnectEnabled || bluetoothAdapter?.isEnabled != true) return
        Log.i(TAG, "BLE LINK: automatic retry in 5 s")
        handler.postDelayed(reconnectTask, 5000L)
    }

    private fun retryLink() {
        closeLink()
        scheduleReconnect()
    }

    var manualAwake = false
        private set
    var awakeConfirmed: Boolean? = null
        private set
    var lastAwakeConfirmed: Boolean? = null
        private set
    var onAwakeStateChanged: (() -> Unit)? = null
    val awakeReady: Boolean
        get() = isConnected && configReady && awakeConfirmed != null && !awakePending

    private fun notifyAwake() = onAwakeStateChanged?.invoke()

    fun init(context: Context) {
        appContext = context.applicationContext
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter
        sharedPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

        if (!receiverRegistered) {
            val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED).apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.applicationContext.registerReceiver(
                    bondStateReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.applicationContext.registerReceiver(bondStateReceiver, filter)
            }
            receiverRegistered = true
        }
    }

    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                handler.post {
                    when (state) {
                        BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                            handler.removeCallbacks(reconnectTask)
                            if (bluetoothGatt != null || connecting || scanInProgress) closeLink()
                        }
                        BluetoothAdapter.STATE_ON -> scheduleReconnect()
                    }
                }
                return
            }
            if (intent?.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                if (device == null || device.address != bluetoothGatt?.device?.address) return
                val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                val prev = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)

                if (state == BluetoothDevice.BOND_BONDED && prev == BluetoothDevice.BOND_BONDING) {
                    Log.i(TAG, "Parowanie systemowe zakończone sukcesem! Uruchamiam telemetrię...")
                    setupNotificationsAndRead(bluetoothGatt)
                } else if (state == BluetoothDevice.BOND_NONE) {
                    Log.w(TAG, "Użytkownik odrzucił parowanie lub usunięto urządzenie!")
                    disconnect()
                }
            }
        }
    }

    private fun setupNotificationsAndRead(gatt: BluetoothGatt?) {
        if (gatt == null || gatt !== bluetoothGatt || !isConnected || setupStarted) return
        val char = dataCharacteristic ?: run {
            Log.e(TAG, "BLE LINK: missing data characteristic")
            return
        }
        Log.i(TAG, "BLE LINK: enabling notifications")
        if (!gatt.setCharacteristicNotification(char, true)) {
            Log.e(TAG, "Nie można włączyć powiadomień BLE")
            retryLink()
            return
        }
        if (char.getDescriptor(CCCD_UUID) == null) {
            Log.e(TAG, "BLE LINK: missing CCCD")
            retryLink()
            return
        }
        setupStarted = true
        subscribeAndRead(gatt, 0)
    }

    private fun subscribeAndRead(gatt: BluetoothGatt, attempt: Int) {
        if (gatt !== bluetoothGatt || !isConnected) return
        enqueue(GattOp(OpKind.CCCD, done = { ok ->
            if (ok) {
                configReady = true
                Log.i(TAG, "BLE LINK: CCCD OK; reading configuration")
                readInitialConfiguration(gatt, 0)
            } else if (attempt < 3 && gatt === bluetoothGatt && isConnected) {
                handler.postDelayed({ subscribeAndRead(gatt, attempt + 1) }, 500)
            } else {
                Log.e(TAG, "Nie udało się zapisać CCCD")
                if (gatt === bluetoothGatt) retryLink()
            }
        }))
    }

    private fun readInitialConfiguration(gatt: BluetoothGatt, attempt: Int) {
        if (gatt !== bluetoothGatt || !isConnected) return
        enqueue(GattOp(OpKind.READ, done = { ok ->
            if (!ok && attempt < 3 && gatt === bluetoothGatt && isConnected) {
                handler.postDelayed({ readInitialConfiguration(gatt, attempt + 1) }, 500)
            } else if (!ok && gatt === bluetoothGatt) {
                Log.e(TAG, "BLE LINK: configuration read failed")
                retryLink()
            }
        }))
    }

    private fun enqueue(op: GattOp) {
        operations.addLast(op)
        pumpQueue()
    }

    private fun pumpQueue() {
        if (activeOp != null || operations.isEmpty()) return
        val gatt = bluetoothGatt ?: return
        if (!isConnected) return
        val op = operations.removeFirst()
        activeOp = op
        val accepted = try {
            when (op.kind) {
                OpKind.CCCD -> {
                    val desc = dataCharacteristic?.getDescriptor(CCCD_UUID)
                    if (desc == null) false
                    else if (android.os.Build.VERSION.SDK_INT >= 33) {
                        gatt.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(desc)
                    }
                }
                OpKind.READ -> configCharacteristic?.let { gatt.readCharacteristic(it) } ?: false
                OpKind.WRITE -> {
                    val char = configCharacteristic
                    val bytes = op.command.toByteArray(Charsets.UTF_8)
                    if (char == null) false
                    else if (android.os.Build.VERSION.SDK_INT >= 33) {
                        gatt.writeCharacteristic(char, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                    } else {
                        char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        @Suppress("DEPRECATION")
                        char.value = bytes
                        @Suppress("DEPRECATION")
                        gatt.writeCharacteristic(char)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Operacja GATT nieudana", e)
            false
        }
        if (!accepted) {
            finishOp(false)
            return
        }
        handler.postDelayed({
            if (activeOp === op && bluetoothGatt === gatt) {
                Log.e(TAG, "Timeout GATT: ${op.kind}; zamykam połączenie")
                // Nie przechodzimy do następnego zapisu: spóźniony callback mógłby go potwierdzić.
                retryLink()
            }
        }, 8000)
    }

    private fun finishOp(ok: Boolean) {
        val op = activeOp ?: return
        activeOp = null
        if (!ok) Log.w(TAG, "GATT nie powiodło się: ${op.kind}") // bez haseł i PIN-u
        op.done(ok)
        pumpQueue()
    }

    // Called by the history/settings UI. Never delete active training buffers.
    fun clearNonSessionHistory(done: (Int?) -> Unit) {
        enqueueWork {
            val removed = if (SessionManager.isSessionActive) null else {
                flightBuffer.removeAll { it.sessionId == null }
                if (hitTrigger?.sessionId == null && hitBuffer.all { it.sessionId == null }) {
                    hitBuffer.clear()
                    hitTrigger = null
                }
                uiPending.set(null)
                HistoryCacheManager.clearNonSessionEvents()
            }
            handler.post { done(removed) }
        }
    }

    private fun clearLinkState() {
        synchronized(ingressLock) {
            linkGeneration++
            uiPending.set(null)
            enqueueWork {
                // Already accepted packets are processed before resetting buffers.
                if (hitTrigger != null) Log.w(TAG, "BLE disconnect: incomplete HIT discarded")
                hitBuffer.clear()
                hitTrigger = null
                flightBuffer.clear()
                sampleSessionId = null
            }
        }
        connecting = false
        discoveryStarted = false
        firstNotification = true
        configReady = false
        setupStarted = false
        initialConfigRead = true
        lastSimConfig = null
        configCharacteristic = null
        dataCharacteristic = null
        awakeConfirmed = null
        val pending = ArrayList<GattOp>()
        activeOp?.let { pending.add(it) }
        activeOp = null
        while (operations.isNotEmpty()) pending.add(operations.removeFirst())
        pending.forEach { it.done(false) }
        awakePending = false
        notifyAwake()
    }

    fun startScanAndConnect(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { startScanAndConnect(context.applicationContext) }
            return
        }
        appContext = context.applicationContext
        reconnectEnabled = true
        handler.removeCallbacks(reconnectTask)
        if (isConnected || connecting || scanInProgress) return
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            Log.e(TAG, "BLE LINK: Bluetooth disabled")
            return
        }
        // Explicit retry must not reuse a disconnected/stale GATT instance.
        if (bluetoothGatt != null) closeLink()
        try {
            val knownAddress = sharedPrefs?.getString("SMARTBALL_DEVICE_ADDRESS", null)
            val bonded = adapter.bondedDevices
            val knownDevice = bonded.firstOrNull { it.address == knownAddress }
                ?: bonded.filter { it.name == "SmartBall" }.singleOrNull()
            if (knownDevice != null) {
                Log.i(TAG, "BLE LINK: using bonded SmartBall")
                connectToDevice(context.applicationContext, knownDevice)
                return
            }
            val scanner = adapter.bluetoothLeScanner ?: run {
                Log.e(TAG, "BLE LINK: scanner unavailable")
                scheduleReconnect()
                return
            }
            val filter = ScanFilter.Builder().setDeviceName("SmartBall").build()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanInProgress = true
            val token = ++scanToken
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult?) {
                    val device = result?.device ?: return
                    handler.post {
                        if (!scanInProgress || token != scanToken) return@post
                        stopCurrentScan()
                        Log.i(TAG, "BLE LINK: SmartBall found")
                        if (bluetoothGatt == null) connectToDevice(context.applicationContext, device)
                    }
                }
                override fun onScanFailed(errorCode: Int) {
                    handler.post {
                        if (token != scanToken) return@post
                        Log.e(TAG, "BLE LINK: scan failed=$errorCode")
                        stopCurrentScan()
                        scheduleReconnect()
                    }
                }
            }
            cancelScan = { scanner.stopScan(callback) }
            Log.i(TAG, "BLE LINK: scanning")
            scanner.startScan(listOf(filter), settings, callback)
            handler.postDelayed({
                if (scanInProgress && token == scanToken) {
                    Log.w(TAG, "BLE LINK: scan timeout")
                    stopCurrentScan()
                    scheduleReconnect()
                }
            }, 15000L)
        } catch (e: Exception) {
            stopCurrentScan()
            Log.e(TAG, "BLE LINK: cannot start connection", e)
            scheduleReconnect()
        }
    }

    private fun stopCurrentScan() {
        scanInProgress = false
        scanToken++
        val stop = cancelScan
        cancelScan = null
        try { stop?.invoke() } catch (e: Exception) { Log.w(TAG, "BLE LINK: stop scan", e) }
    }

    private fun connectToDevice(context: Context, device: BluetoothDevice) {
        if (lastDeviceAddress != device.address) {
            manualAwake = false
            lastAwakeConfirmed = null
            lastDeviceAddress = device.address
        }
        connecting = true
        discoveryStarted = false
        val attempt = ++connectionAttempt
        Log.i(TAG, "BLE LINK: connectGatt direct, bond=${device.bondState}")
        try {
            // Foreground, explicit connection. Do not wait indefinitely in autoConnect.
            bluetoothGatt = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, gattCallback)
            }
            if (bluetoothGatt == null) {
                connecting = false
                Log.e(TAG, "BLE LINK: connectGatt returned null")
                scheduleReconnect()
                return
            }
            handler.postDelayed({
                if (connecting && !isConnected && attempt == connectionAttempt) {
                    Log.e(TAG, "BLE LINK: connection timeout")
                    retryLink()
                }
            }, 15000L)
        } catch (e: Exception) {
            connecting = false
            Log.e(TAG, "BLE LINK: connectGatt failed", e)
            retryLink()
        }
    }

    private fun discoverOnce(gatt: BluetoothGatt) {
        if (gatt !== bluetoothGatt || !isConnected || discoveryStarted) return
        discoveryStarted = true
        Log.i(TAG, "BLE LINK: discovering services")
        if (!gatt.discoverServices()) {
            Log.e(TAG, "BLE LINK: discoverServices rejected")
            retryLink()
            return
        }
        handler.postDelayed({
            if (gatt === bluetoothGatt && isConnected && dataCharacteristic == null) {
                Log.e(TAG, "BLE LINK: service discovery timeout")
                retryLink()
            }
        }, 10000L)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            handler.post {
                if (gatt == null || gatt !== bluetoothGatt) return@post
                Log.i(TAG, "BLE LINK: state=$newState status=$status")
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    handler.removeCallbacks(reconnectTask)
                    connecting = false
                    isConnected = true
                    onConnectionStateChanged?.invoke(true)
                    notifyAwake()
                    if (!gatt.requestMtu(512)) {
                        Log.w(TAG, "BLE LINK: MTU request rejected")
                        discoverOnce(gatt)
                    } else {
                        Log.i(TAG, "BLE LINK: waiting for MTU callback")
                        handler.postDelayed({
                            if (gatt === bluetoothGatt && isConnected && !discoveryStarted) {
                                Log.e(TAG, "BLE LINK: MTU timeout")
                                retryLink()
                            }
                        }, 10000L)
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    retryLink()
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            handler.post {
                if (gatt != null && gatt === bluetoothGatt && isConnected) {
                    Log.i(TAG, "BLE LINK: MTU=$mtu status=$status")
                    if (status != BluetoothGatt.GATT_SUCCESS || mtu < 57) {
                        Log.w(TAG, "BLE LINK: MTU may be too small for 54-byte telemetry")
                    }
                    discoverOnce(gatt)
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            handler.post {
                if (gatt == null || gatt !== bluetoothGatt || !isConnected) return@post
                Log.i(TAG, "BLE LINK: services status=$status")
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    retryLink()
                    return@post
                }
                val service = gatt.getService(SERVICE_UUID)
                configCharacteristic = service?.getCharacteristic(CONFIG_CHAR_UUID)
                dataCharacteristic = service?.getCharacteristic(DATA_CHAR_UUID)
                if (configCharacteristic == null || dataCharacteristic == null) {
                    Log.e(TAG, "BLE LINK: SmartBall service/characteristics missing")
                    retryLink()
                    return@post
                }
                val device = gatt.device
                Log.i(TAG, "BLE LINK: characteristics found; bond=${device.bondState}")
                if (device.bondState == BluetoothDevice.BOND_BONDED) {
                    handler.postDelayed({ setupNotificationsAndRead(gatt) }, 300)
                } else if (device.bondState == BluetoothDevice.BOND_NONE) {
                    if (!device.createBond()) Log.w(TAG, "BLE LINK: createBond rejected")
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?) {
            @Suppress("DEPRECATION")
            if (gatt !== bluetoothGatt || !isConnected) return
            if (characteristic?.uuid != DATA_CHAR_UUID) return
            val bytes = characteristic?.value ?: return
            enqueuePacket(gatt, bytes)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (gatt !== bluetoothGatt || !isConnected) return
            if (characteristic.uuid != DATA_CHAR_UUID) return
            enqueuePacket(gatt, value)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (gatt === bluetoothGatt && descriptor.uuid == CCCD_UUID && activeOp?.kind == OpKind.CCCD) {
                    Log.i(TAG, "BLE LINK: CCCD status=$status")
                    finishOp(status == BluetoothGatt.GATT_SUCCESS)
                }
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handler.post {
                if (gatt === bluetoothGatt && characteristic.uuid == CONFIG_CHAR_UUID && activeOp?.kind == OpKind.WRITE) {
                    finishOp(status == BluetoothGatt.GATT_SUCCESS)
                }
            }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handleConfigRead(gatt, characteristic, characteristic.value?.copyOf() ?: byteArrayOf(), status)
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            handleConfigRead(gatt, characteristic, value.copyOf(), status)
        }
    }

    private fun handleConfigRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        handler.post {
            if (gatt !== bluetoothGatt || characteristic.uuid != CONFIG_CHAR_UUID || activeOp?.kind != OpKind.READ) return@post
            val ok = status == BluetoothGatt.GATT_SUCCESS
            Log.i(TAG, "BLE LINK: configuration status=$status bytes=${value.size}")
            val wasInitialRead = initialConfigRead
            if (ok) {
                val response = String(value, Charsets.UTF_8)
                lastSimConfig = parseSimConfiguration(response)
                parseAndSaveConfiguration(response)
                if (response.startsWith("CFG:")) {
                    val awake = when (response.trim().split(":").getOrNull(5)) {
                        "1" -> true
                        "0" -> false
                        else -> null
                    }
                    awakeConfirmed = awake
                    if (awake != null) {
                        lastAwakeConfirmed = awake
                        sharedPrefs?.edit()?.putString("SMARTBALL_DEVICE_ADDRESS", gatt.device.address)?.apply()
                        if (initialConfigRead) {
                            // Po zakończeniu treningu offline nie wysyłamy automatycznie OFF.
                            if (!SessionManager.isSessionActive) manualAwake = awake
                            initialConfigRead = false
                        }
                    }
                    notifyAwake()
                }
                if (activeOp?.simOnly != true) onDataReceivedListener?.invoke(response)
            } else {
                lastSimConfig = null
            }
            finishOp(ok)
            // Po restarcie piłki w trakcie treningu ponownie włącz ochronę.
            if (ok && wasInitialRead && SessionManager.isSessionActive && awakeConfirmed == false && !awakePending) {
                setAwake(true) { success ->
                    if (!success) Log.e(TAG, "Nie przywrócono AWAKE po ponownym połączeniu")
                }
            }
        }
    }

    private fun parseAndSaveConfiguration(response: String) {
        if (response.startsWith("CFG:")) {
            val tokens = response.trim().split(":")
            if (tokens.size >= 5) {
                sharedPrefs?.edit()?.apply {
                    putString("ESP_WAKE_THS", tokens[1])
                    putString("ESP_SLEEP_THS", tokens[2])
                    putString("ESP_IDLE_TIME", tokens[3])
                    putString("ESP_HIT_THS", tokens[4])
                    apply()
                }

                tokens[4].toFloatOrNull()?.let { hitG ->
                    MetricsCalculator.updateHitThresholdFromBle(hitG)
                }
                Log.i(TAG, "Zsynchronizowano pamięć telefonu z fizycznymi ustawieniami ESP32!")
            }
        }
    }

    private fun handleIncomingData(bytes: ByteArray, receivedAt: Long, generation: Long) {
        if (bytes.size < 40) {
            val text = String(bytes)
            Log.i(TAG, "[BLE RX TXT] Odebrano (${bytes.size} B): '$text'")
            handler.post {
                if (isConnected && generation == linkGeneration) {
                    parseAndSaveConfiguration(text)
                    onDataReceivedListener?.invoke(text)
                }
            }
            return
        }

        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)

        try {
            require(bytes.size >= 46) { "Niepełna ramka BLE: ${bytes.size} B" }
            val packetType = buffer.get()

            val h3x = buffer.float; val h3y = buffer.float; val h3z = buffer.float
            val ax = buffer.float; val ay = buffer.float; val az = buffer.float
            val gx = buffer.float; val gy = buffer.float; val gz = buffer.float
            val lat = buffer.float; val lon = buffer.float
            val fix = buffer.get() != 0.toByte()

            val type = packetType.toInt() and 0xFF
            if (type !in 0..4) {
                Log.w(TAG, "Unknown packet type: $type")
                return
            }
            val hasBattery = buffer.remaining() >= 8
            val voltage = if (hasBattery) buffer.float else latestBatteryVoltage
            val percent = if (hasBattery) buffer.float else latestBatteryPercent

            // PRE is historical. Display NORMAL, HIT, POST and END at up to 20 Hz.
            if (type != 2 && generation == linkGeneration) {
                latestLat = lat
                latestLon = lon
                latestFix = fix
                latestBatteryVoltage = voltage
                latestBatteryPercent = percent
                publishUi(UiFrame(generation, type,
                    floatArrayOf(h3x, h3y, h3z, ax * 1000f, ay * 1000f, az * 1000f, gx, gy, gz),
                    lat, lon, fix, voltage, percent, hasBattery))
            }
            // Avoid formatting a long log string for every incoming packet.
            if (type == 1 || type == 4) Log.d(TAG, "BLE RX: TYPE=$type bytes=${bytes.size}")

            val ref = SessionManager.logSampleToCurrentSession(
                h3x, h3y, h3z, ax, ay, az, gx, gy, gz, lat, lon, fix,
                receivedAt, type
            )
            if (sampleSessionId != ref.first) {
                hitBuffer.clear()
                hitTrigger = null
                flightBuffer.clear()
                sampleSessionId = ref.first
            }
            val sample = SampleData(ax * 1000f, ay * 1000f, az * 1000f,
                gx, gy, gz, receivedAt, type == 0, ref.second, ref.first)
            processEventSample(type, sample)
        } catch (e: Exception) {
            Log.e("SMART_BALL", "BLE BŁĄD (${bytes.size} B): ${e.message}", e)
        }
    }

    // Telemetry worker only. PRE and POST are not separate events.
    private fun processEventSample(type: Int, sample: SampleData) {
        when (type) {
            0 -> {
                // Recover if the last POST packet was lost.
                if (hitTrigger != null) finishHit(false) else hitBuffer.clear()
                if (flightBuffer.size < MAX_BUFFER_SIZE) flightBuffer.add(sample)
            }
            2 -> {
                // A new PRE block also terminates an unfinished previous event.
                if (hitTrigger != null) finishHit(false)
                if (hitBuffer.size < MAX_HIT_SAMPLES - 1) hitBuffer.add(sample)
            }
            1 -> {
                if (hitTrigger != null) {
                    Log.w(TAG, "Unexpected duplicate HIT marker; ignoring")
                    return
                }
                finishFlight(sample.timestamp)
                hitTrigger = sample
                hitBuffer.add(sample)
            }
            3, 4 -> {
                // Without the actual HIT marker, do not manufacture a shot.
                if (hitTrigger == null) {
                    hitBuffer.clear()
                    return
                }
                if (hitBuffer.size < MAX_HIT_SAMPLES) hitBuffer.add(sample)
                if (type == 4) finishHit(true)
            }
            else -> Log.w(TAG, "Unknown packet type: $type")
        }
    }

    private fun finishFlight(hitTimestamp: Long) {
        if (flightBuffer.isEmpty()) return
        // Normal telemetry is downsampled by five in the supplied firmware.
        val airCount = flightBuffer.count {
            val mag = kotlin.math.sqrt((it.ax * it.ax + it.ay * it.ay + it.az * it.az).toDouble())
            mag < MetricsCalculator.airThresholdMg
        }
        val flightDurationMs = airCount * NORMAL_SAMPLE_MS
        if (flightDurationMs > 150L) {
            val maxSpinDps = flightBuffer.maxOfOrNull {
                kotlin.math.sqrt((it.gx * it.gx + it.gy * it.gy + it.gz * it.gz).toDouble()).toFloat()
            } ?: 0f
            val entry = HistoryEntry(EntryType.FLIGHT,
                Date(hitTimestamp - flightDurationMs), flightDurationMs,
                flightBuffer.toList(), maxSpinDps)
            val saved = HistoryCacheManager.addEvent(entry)
            handler.post { onHitEventReceivedListener?.invoke(saved) }
        }
        flightBuffer.clear()
    }

    private fun finishHit(endReceived: Boolean) {
        val trigger = hitTrigger ?: return
        val samples = hitBuffer.toList()
        hitBuffer.clear()
        hitTrigger = null
        if (samples.isEmpty()) return
        val peakMg = samples.maxOf {
            kotlin.math.sqrt((it.ax * it.ax + it.ay * it.ay + it.az * it.az).toDouble()).toFloat()
        }
        // Approximate span of the recorded window, NOT actual contact time.
        val durationMs = (samples.size - 1) * HIT_SAMPLE_MS
        val entry = HistoryEntry(EntryType.HIT, Date(trigger.timestamp),
            durationMs, samples, peakMg)
        if (!endReceived || samples.size != MAX_HIT_SAMPLES) {
            Log.w(TAG, "HIT window: ${samples.size}/$MAX_HIT_SAMPLES samples, end=$endReceived (short PRE or missing packets)")
        }
        val saved = HistoryCacheManager.addEvent(entry)
        handler.post { onHitEventReceivedListener?.invoke(saved) }
    }

    fun applyMasterConfiguration(sharedPrefs: SharedPreferences) {
        if (!isConnected) return
        // Tylko istniejące parametry sensora, nigdy AWAKE.
        for (key in listOf("ESP_WAKE_THS", "ESP_SLEEP_THS", "ESP_IDLE_TIME", "ESP_HIT_THS")) {
            val value = sharedPrefs.all[key] ?: continue
            sendCommand("CMD:${key.removePrefix("ESP_")}:$value")
        }
    }

    // Wywołania z SettingsActivity są na głównym wątku. Osobny callback nie
    // nadpisuje pól czujników podczas odświeżania statusu GSM.
    fun readSimConfiguration(done: (SimConfig?) -> Unit) {
        val gatt = bluetoothGatt
        if (gatt == null || !isConnected || !configReady) { done(null); return }
        enqueue(GattOp(OpKind.READ, simOnly = true, done = { ok ->
            done(if (ok && gatt === bluetoothGatt) lastSimConfig else null)
        }))
    }

    fun saveSimConfiguration(
        apn: String, username: String, password: String, pin: String,
        network: Int, auth: Int, replacePassword: Boolean, done: (Boolean) -> Unit
    ) {
        if (!validSimApn(apn) || !validSimCredential(username) || !validSimCredential(password) ||
            !validSimPin(pin) || network !in 0..4 || auth !in 0..3 ||
            (!replacePassword && password.isNotEmpty())) { done(false); return }
        val payload = listOf(apn, username, password, pin, network.toString(), auth.toString(),
            if (replacePassword) "1" else "0").joinToString("|")
        // 4 bajty prefiksu + 16 danych = max 20 bajtów zapisu ATT.
        val commands = listOf("SIM:BEGIN") + payload.chunked(16).map { "SIM+$it" } + "SIM:APPLY"
        runSimTransaction(commands, done)
    }

    fun resetSimConfiguration(done: (Boolean) -> Unit) = runSimTransaction(listOf("SIM:RESET"), done)

    private fun runSimTransaction(commands: List<String>, done: (Boolean) -> Unit) {
        val gatt = bluetoothGatt
        if (gatt == null || !isConnected || !configReady || simTransactionPending || lastSimConfig == null) {
            done(false); return
        }
        simTransactionPending = true
        fun finish(ok: Boolean) {
            simTransactionPending = false
            done(ok)
        }
        fun step(index: Int) {
            if (gatt !== bluetoothGatt || !isConnected || !configReady) { finish(false); return }
            if (index == commands.size) { finish(true); return }
            enqueue(GattOp(OpKind.WRITE, commands[index]) { ok ->
                if (ok) step(index + 1)
                else if (gatt === bluetoothGatt && isConnected && configReady) {
                    enqueue(GattOp(OpKind.WRITE, "SIM:CANCEL") { finish(false) })
                } else finish(false)
            })
        }
        step(0)
    }

    fun readConfiguration() {
        val gatt = bluetoothGatt ?: return
        handler.post {
            if (gatt === bluetoothGatt && isConnected && configReady) enqueue(GattOp(OpKind.READ))
        }
    }

    // Zachowuje dotychczasowe API: true oznacza przyjęcie do kolejki, nie ACK.
    // Wywołania z LocationActivity mogą pochodzić z Dispatchers.IO.
    fun sendCommand(command: String): Boolean {
        val gatt = bluetoothGatt ?: return false
        if (!isConnected || !configReady || command.startsWith("CMD:AWAKE:")) return false
        handler.post {
            if (gatt === bluetoothGatt && isConnected && configReady) {
                enqueue(GattOp(OpKind.WRITE, command))
            }
        }
        return true
    }

    // Wyłącznie ta funkcja steruje AWAKE. Sukces pochodzi z odpowiedzi GATT.
    fun setAwake(enabled: Boolean, onResult: (Boolean) -> Unit = {}) {
        if (!awakeReady || (!enabled && SessionManager.isSessionActive)) {
            onResult(false)
            return
        }
        awakePending = true
        notifyAwake()
        enqueue(GattOp(OpKind.WRITE, "CMD:AWAKE:${if (enabled) 1 else 0}") { ok ->
            awakePending = false
            awakeConfirmed = if (ok && isConnected) enabled else null
            if (ok && isConnected) lastAwakeConfirmed = enabled
            onResult(ok && isConnected)
            notifyAwake()
            if (!ok && isConnected && configReady) readConfiguration()
        })
    }

    fun setManualAwake(enabled: Boolean, onResult: (Boolean) -> Unit = {}) {
        if (SessionManager.isSessionActive) {
            onResult(false)
            return
        }
        setAwake(enabled) { ok ->
            if (ok) manualAwake = enabled
            onResult(ok)
            notifyAwake()
        }
    }

    fun disconnect() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { disconnect() }
            return
        }
        reconnectEnabled = false
        handler.removeCallbacks(reconnectTask)
        closeLink()
    }

    private fun closeLink() {
        stopCurrentScan()
        connectionAttempt++
        val gatt = bluetoothGatt
        bluetoothGatt = null
        isConnected = false
        clearLinkState()
        try { gatt?.disconnect() } catch (e: Exception) {
            Log.w(TAG, "BLE LINK: disconnect", e)
        }
        try { gatt?.close() } catch (e: Exception) {
            Log.w(TAG, "BLE LINK: close", e)
        }
        onConnectionStateChanged?.invoke(false)
    }
}
