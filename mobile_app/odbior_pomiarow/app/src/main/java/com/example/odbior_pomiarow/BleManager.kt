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

@SuppressLint("MissingPermission")
object BleManager {
    private const val TAG = "BLE_MANAGER"
    val SERVICE_UUID: UUID = UUID.fromString("D7863B5F-AD11-431D-8A2D-05BD307ACB96")
    val CONFIG_CHAR_UUID: UUID = UUID.fromString("07694EBE-272D-4D30-ADB0-223B449DBF48")
    val DATA_CHAR_UUID: UUID = UUID.fromString("1C081A8B-3707-4E39-A5BA-2D10191AE744")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private var sharedPrefs: SharedPreferences? = null

    private var configCharacteristic: BluetoothGattCharacteristic? = null
    private var dataCharacteristic: BluetoothGattCharacteristic? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    @Volatile private var bluetoothGatt: BluetoothGatt? = null

    @Volatile var isConnected = false
        private set

    var onDataReceivedListener: ((String) -> Unit)? = null
    var onConnectionStateChanged: ((Boolean) -> Unit)? = null

    // Wszystkie operacje GATT (CCCD, READ, WRITE) sa serializowane na glownym watku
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
    data class SimConfig(
        val apn: String, val username: String, val network: Int,
        val auth: Int, val hasPassword: Boolean, val status: String,
        val mqttConnected: Boolean, val operatorName: String
    )
    private var connecting = false
    private var discoveryStarted = false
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

    private val configuration = BleConfiguration(
        currentGatt = { bluetoothGatt },
        connected = { isConnected },
        ready = { configReady },
        preferences = { sharedPrefs },
        enqueueRead = { simOnly, done -> enqueue(GattOp(OpKind.READ, simOnly = simOnly, done = done)) },
        enqueueWrite = { command, done -> enqueue(GattOp(OpKind.WRITE, command, done = done)) },
        sendCommand = ::sendCommand,
        readConfiguration = ::readConfiguration
    )
    private val telemetry = BleTelemetry(handler, { isConnected }) { text ->
        configuration.parseAndSaveConfiguration(text)
        onDataReceivedListener?.invoke(text)
    }


    val sessionTransitionPending: Boolean get() = telemetry.sessionTransitionPending
    val latestLat: Float get() = telemetry.latestLat
    val latestLon: Float get() = telemetry.latestLon
    val latestFix: Boolean get() = telemetry.latestFix
    val latestBatteryVoltage: Float get() = telemetry.latestBatteryVoltage
    val latestBatteryPercent: Float get() = telemetry.latestBatteryPercent
    var onHitEventReceivedListener: ((HistoryEntry) -> Unit)?
        get() = telemetry.onHitEventReceivedListener
        set(value) { telemetry.onHitEventReceivedListener = value }
    var onGpsDataUpdateMain: ((lat: Float, lon: Float, fix: Boolean) -> Unit)?
        get() = telemetry.onGpsDataUpdateMain
        set(value) { telemetry.onGpsDataUpdateMain = value }
    var onGpsDataUpdateLocation: ((lat: Float, lon: Float, fix: Boolean) -> Unit)?
        get() = telemetry.onGpsDataUpdateLocation
        set(value) { telemetry.onGpsDataUpdateLocation = value }
    var onDataSampleReceivedListener: ((h3x: Float, h3y: Float, h3z: Float, ax: Float, ay: Float, az: Float, gx: Float, gy: Float, gz: Float) -> Unit)?
        get() = telemetry.onDataSampleReceivedListener
        set(value) { telemetry.onDataSampleReceivedListener = value }
    var onBatteryDataUpdateMain: ((voltage: Float, percent: Float) -> Unit)?
        get() = telemetry.onBatteryDataUpdateMain
        set(value) { telemetry.onBatteryDataUpdateMain = value }
    var onBatteryDataUpdateSettings: ((voltage: Float, percent: Float) -> Unit)?
        get() = telemetry.onBatteryDataUpdateSettings
        set(value) { telemetry.onBatteryDataUpdateSettings = value }
    var onAwakeStateChanged: (() -> Unit)?
        get() = configuration.onAwakeStateChanged
        set(value) { configuration.onAwakeStateChanged = value }
    val manualAwake: Boolean get() = configuration.manualAwake
    val awakeConfirmed: Boolean? get() = configuration.awakeConfirmed
    val lastAwakeConfirmed: Boolean? get() = configuration.lastAwakeConfirmed
    val awakeReady: Boolean get() = configuration.awakeReady

    fun startSessionAsync(context: Context, name: String, done: (Result<String>) -> Unit) =
        telemetry.startSessionAsync(context, name, done)
    fun stopSessionAsync(done: () -> Unit) = telemetry.stopSessionAsync(done)
    fun clearNonSessionHistory(done: (Int?) -> Unit) = telemetry.clearNonSessionHistory(done)
    fun validSimApn(value: String) = configuration.validSimApn(value)
    fun validSimCredential(value: String) = configuration.validSimCredential(value)
    fun validSimPin(value: String) = configuration.validSimPin(value)
    fun applyMasterConfiguration(sharedPrefs: SharedPreferences) = configuration.applyMasterConfiguration(sharedPrefs)
    fun readSimConfiguration(done: (SimConfig?) -> Unit) = configuration.readSimConfiguration(done)
    fun saveSimConfiguration(
        apn: String, username: String, password: String, pin: String,
        network: Int, auth: Int, replacePassword: Boolean, done: (Boolean) -> Unit
    ) = configuration.saveSimConfiguration(apn, username, password, pin, network, auth, replacePassword, done)
    fun resetSimConfiguration(done: (Boolean) -> Unit) = configuration.resetSimConfiguration(done)
    fun setAwake(enabled: Boolean, onResult: (Boolean) -> Unit = {}) = configuration.setAwake(enabled, onResult)
    fun setManualAwake(enabled: Boolean, onResult: (Boolean) -> Unit = {}) = configuration.setManualAwake(enabled, onResult)

    fun init(context: Context) {
        appContext = context.applicationContext
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter
        sharedPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

        if (!receiverRegistered) {
            val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED).apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            context.applicationContext.registerReceiver(
                bondStateReceiver, filter, Context.RECEIVER_EXPORTED)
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
                val device = intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java
                )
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
                    else gatt.writeDescriptor(
                        desc,
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    ) == BluetoothStatusCodes.SUCCESS
                }
                OpKind.READ -> configCharacteristic?.let { gatt.readCharacteristic(it) } ?: false
                OpKind.WRITE -> {
                    val char = configCharacteristic
                    val bytes = op.command.toByteArray(Charsets.UTF_8)
                    if (char == null) false
                    else gatt.writeCharacteristic(
                        char, bytes,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ) == BluetoothStatusCodes.SUCCESS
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

    private fun clearLinkState() {
        telemetry.resetLink()
        connecting = false
        discoveryStarted = false
        configReady = false
        setupStarted = false
        configuration.resetBeforeQueueDrain()
        configCharacteristic = null
        dataCharacteristic = null
        val pending = ArrayList<GattOp>()
        activeOp?.let { pending.add(it) }
        activeOp = null
        while (operations.isNotEmpty()) pending.add(operations.removeFirst())
        pending.forEach { it.done(false) }
        configuration.resetAfterQueueDrain()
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
        configuration.onDeviceSelected(device.address)
        connecting = true
        discoveryStarted = false
        val attempt = ++connectionAttempt
        Log.i(TAG, "BLE LINK: connectGatt direct, bond=${device.bondState}")
        try {
            bluetoothGatt = device.connectGatt(
                context, false, gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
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
                    configuration.notifyAwake()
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



        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (gatt !== bluetoothGatt || !isConnected) return
            if (characteristic.uuid != DATA_CHAR_UUID) return
            telemetry.enqueuePacket(value) { gatt === bluetoothGatt && isConnected }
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



        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            handleConfigRead(gatt, characteristic, value.copyOf(), status)
        }
    }

    private fun handleConfigRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        handler.post {
            if (gatt !== bluetoothGatt || characteristic.uuid != CONFIG_CHAR_UUID || activeOp?.kind != OpKind.READ) return@post
            val ok = status == BluetoothGatt.GATT_SUCCESS
            Log.i(TAG, "BLE LINK: configuration status=$status bytes=${value.size}")
            val wasInitialRead = configuration.onConfigRead(ok, String(value, Charsets.UTF_8), { gatt.device.address }) { response ->
                if (activeOp?.simOnly != true) onDataReceivedListener?.invoke(response)
            }
            finishOp(ok)
            configuration.afterConfigRead(ok, wasInitialRead)
        }
    }

    fun readConfiguration() {
        val gatt = bluetoothGatt ?: return
        handler.post {
            if (gatt === bluetoothGatt && isConnected && configReady) enqueue(GattOp(OpKind.READ))
        }
    }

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
