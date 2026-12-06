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

    private val flightBuffer = mutableListOf<SampleData>()
    private val hitBuffer = mutableListOf<SampleData>()
    private var hitTrigger: SampleData? = null
    private val hitLock = Any()
    private var sampleSessionId: String? = null
    private const val HIT_SAMPLE_MS = 30L // config_sensor_loop_ms in firmware
    private const val MAX_HIT_SAMPLES = 201
    private const val NORMAL_SAMPLE_MS = 150L // firmware sends every fifth sample
    private const val MAX_BUFFER_SIZE = 12000
    var onHitEventReceivedListener: ((HistoryEntry) -> Unit)? = null

    private var sharedPrefs: SharedPreferences? = null

    private var configCharacteristic: BluetoothGattCharacteristic? = null
    private var dataCharacteristic: BluetoothGattCharacteristic? = null

    var latestLat: Float = 0.0f
        private set
    var latestLon: Float = 0.0f
        private set
    var latestFix: Boolean = false
        private set

    var onGpsDataUpdateMain: ((lat: Float, lon: Float, fix: Boolean) -> Unit)? = null
    var onGpsDataUpdateLocation: ((lat: Float, lon: Float, fix: Boolean) -> Unit)? = null
    var onDataSampleReceivedListener: ((h3x: Float, h3y: Float, h3z: Float, ax: Float, ay: Float, az: Float, gx: Float, gy: Float, gz: Float) -> Unit)? = null

    var latestBatteryVoltage: Float = 0.0f
    var latestBatteryPercent: Float = 0.0f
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
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter
        sharedPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

        if (!receiverRegistered) {
            val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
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
        val char = dataCharacteristic ?: return
        if (!gatt.setCharacteristicNotification(char, true)) {
            Log.e(TAG, "Nie można włączyć powiadomień BLE")
            return
        }
        if (char.getDescriptor(CCCD_UUID) == null) return
        setupStarted = true
        subscribeAndRead(gatt, 0)
    }

    private fun subscribeAndRead(gatt: BluetoothGatt, attempt: Int) {
        if (gatt !== bluetoothGatt || !isConnected) return
        enqueue(GattOp(OpKind.CCCD, done = { ok ->
            if (ok) {
                configReady = true
                readInitialConfiguration(gatt, 0)
            } else if (attempt < 3 && gatt === bluetoothGatt && isConnected) {
                handler.postDelayed({ subscribeAndRead(gatt, attempt + 1) }, 500)
            } else {
                Log.e(TAG, "Nie udało się zapisać CCCD")
            }
        }))
    }

    private fun readInitialConfiguration(gatt: BluetoothGatt, attempt: Int) {
        if (gatt !== bluetoothGatt || !isConnected) return
        enqueue(GattOp(OpKind.READ, done = { ok ->
            if (!ok && attempt < 3 && gatt === bluetoothGatt && isConnected) {
                handler.postDelayed({ readInitialConfiguration(gatt, attempt + 1) }, 500)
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
                disconnect()
            }
        }, 8000)
    }

    private fun finishOp(ok: Boolean) {
        val op = activeOp ?: return
        activeOp = null
        if (!ok) Log.w(TAG, "GATT nie powiodło się: ${op.kind} ${op.command}")
        op.done(ok)
        pumpQueue()
    }

    // Called by the history/settings UI. Never delete active training buffers.
    fun clearNonSessionHistory(): Int? = synchronized(hitLock) {
        if (SessionManager.isSessionActive) return@synchronized null
        flightBuffer.removeAll { it.sessionId == null }
        if (hitTrigger?.sessionId == null && hitBuffer.all { it.sessionId == null }) {
            hitBuffer.clear()
            hitTrigger = null
        }
        HistoryCacheManager.clearNonSessionEvents()
    }

    private fun clearLinkState() {
        synchronized(hitLock) {
            // Do not mix samples from different connections.
            if (hitTrigger != null) Log.w(TAG, "BLE disconnect: incomplete HIT discarded")
            hitBuffer.clear()
            hitTrigger = null
            flightBuffer.clear()
        }
        configReady = false
        setupStarted = false
        initialConfigRead = true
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
        bluetoothGatt?.let { existing ->
            // Po utracie zasięgu użytkownik może dotknąć statusu BLE.
            if (!isConnected) existing.connect()
            return
        }
        if (bluetoothAdapter == null || !bluetoothAdapter!!.isEnabled) {
            Log.e(TAG, "Bluetooth jest wyłączony lub niedostępny na tym urządzeniu!")
            return
        }

        // Zapamiętany bond pozwala połączyć się również poza trybem publicznego parowania.
        val knownAddress = sharedPrefs?.getString("SMARTBALL_DEVICE_ADDRESS", null)
        val knownDevice = bluetoothAdapter?.bondedDevices?.firstOrNull { it.address == knownAddress }
        if (knownDevice != null) {
            connectToDevice(context.applicationContext, knownDevice)
            return
        }

        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            Log.e(TAG, "Brak dostępu do BluetoothLeScanner!")
            return
        }

        try {
            val filter = ScanFilter.Builder()
                .setDeviceName("SmartBall")
                .build()

            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()

            scanner.startScan(listOf(filter), settings, object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult?) {
                    val device = result?.device ?: return
                    Log.i(TAG, "Znaleziono urządzenie: ${device.name} [${device.address}]")
                    scanner.stopScan(this)
                    handler.post {
                        if (bluetoothGatt == null) connectToDevice(context.applicationContext, device)
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    Log.e(TAG, "Błąd skanowania BLE: $errorCode")
                }
            })
        } catch (e: SecurityException) {
            Log.e(TAG, "Brak wymaganych uprawnień BLE: ${e.message}")
        }
    }

    private fun connectToDevice(context: Context, device: BluetoothDevice) {
        if (lastDeviceAddress != device.address) {
            manualAwake = false
            lastAwakeConfirmed = null
            lastDeviceAddress = device.address
        }
        val autoConnect = device.bondState == BluetoothDevice.BOND_BONDED

        bluetoothGatt = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            device.connectGatt(context, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(context, autoConnect, gattCallback)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            handler.post {
                if (gatt == null || gatt !== bluetoothGatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    isConnected = true
                    onConnectionStateChanged?.invoke(true)
                    notifyAwake()
                    if (!gatt.requestMtu(512)) gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    isConnected = false
                    clearLinkState()
                    onConnectionStateChanged?.invoke(false)
                    // Zachowujemy GATT z autoConnect dla znanego urządzenia.
                    if (gatt.device.bondState != BluetoothDevice.BOND_BONDED || status != BluetoothGatt.GATT_SUCCESS) {
                        bluetoothGatt = null
                        gatt.close()
                    }
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            handler.post {
                if (gatt != null && gatt === bluetoothGatt && isConnected) gatt.discoverServices()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            handler.post {
                if (gatt == null || gatt !== bluetoothGatt || !isConnected || status != BluetoothGatt.GATT_SUCCESS) return@post
                val service = gatt.getService(SERVICE_UUID) ?: return@post
                configCharacteristic = service.getCharacteristic(CONFIG_CHAR_UUID)
                dataCharacteristic = service.getCharacteristic(DATA_CHAR_UUID)
                val device = gatt.device
                if (device.bondState == BluetoothDevice.BOND_BONDED) {
                    handler.postDelayed({ setupNotificationsAndRead(gatt) }, 300)
                } else if (device.bondState == BluetoothDevice.BOND_NONE) {
                    device.createBond()
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?) {
            @Suppress("DEPRECATION")
            if (gatt !== bluetoothGatt || !isConnected) return
            val bytes = characteristic?.value ?: return
            handleIncomingData(bytes)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (gatt !== bluetoothGatt || !isConnected) return
            handleIncomingData(value)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (gatt === bluetoothGatt && descriptor.uuid == CCCD_UUID && activeOp?.kind == OpKind.CCCD) {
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
            val wasInitialRead = initialConfigRead
            if (ok) {
                val response = String(value, Charsets.UTF_8)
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
                onDataReceivedListener?.invoke(response)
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

    private fun handleIncomingData(bytes: ByteArray) {
        if (bytes.size < 40) {
            val text = String(bytes)
            Log.i(TAG, "[BLE RX TXT] Odebrano (${bytes.size} B): '$text'")
            parseAndSaveConfiguration(text)
            onDataReceivedListener?.invoke(text)
            return
        }

        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)

        try {
            val receivedAt = System.currentTimeMillis()
            val packetType = buffer.get()

            val h3x = buffer.float; val h3y = buffer.float; val h3z = buffer.float
            val ax = buffer.float; val ay = buffer.float; val az = buffer.float
            val gx = buffer.float; val gy = buffer.float; val gz = buffer.float
            val lat = buffer.float; val lon = buffer.float
            val fix = buffer.get() != 0.toByte()

            latestLat = lat
            latestLon = lon
            latestFix = fix

            if (buffer.remaining() >= 8) {
                latestBatteryVoltage = buffer.float
                latestBatteryPercent = buffer.float
                onBatteryDataUpdateMain?.invoke(latestBatteryVoltage, latestBatteryPercent)
                onBatteryDataUpdateSettings?.invoke(latestBatteryVoltage, latestBatteryPercent)
            }

            Log.i(
                TAG,
                String.format(
                    java.util.Locale.US,
                    "[BLE RX] Odebrano (%d B) | Typ: %d | H3[%.2f, %.2f, %.2f] | IMU[%.2f, %.2f, %.2f] | GYRO[%.1f, %.1f, %.1f] | GPS[%.5f, %.5f, fix=%b] | BAT[%.2fV, %.0f%%]",
                    bytes.size,
                    packetType.toInt() and 0xFF,
                    h3x, h3y, h3z,
                    ax, ay, az,
                    gx, gy, gz,
                    lat, lon, fix,
                    latestBatteryVoltage, latestBatteryPercent
                )
            )

            if (packetType != 2.toByte()) {
                onDataSampleReceivedListener?.invoke(h3x, h3y, h3z, ax * 1000f, ay * 1000f, az * 1000f, gx, gy, gz)
            }

            onGpsDataUpdateMain?.invoke(lat, lon, fix)
            onGpsDataUpdateLocation?.invoke(lat, lon, fix)

            // Firmware sends g; SampleData and MetricsCalculator use mg.
            val type = packetType.toInt() and 0xFF
            synchronized(hitLock) {
                if (isConnected) {
                    val ref = SessionManager.logSampleToCurrentSession(
                        h3x, h3y, h3z, ax, ay, az, gx, gy, gz, lat, lon, fix,
                        receivedAt, type
                    )
                    // A training boundary must not mix rows from different CSV files.
                    if (sampleSessionId != ref.first) {
                        hitBuffer.clear()
                        hitTrigger = null
                        flightBuffer.clear()
                        sampleSessionId = ref.first
                    }
                    val sample = SampleData(ax * 1000f, ay * 1000f, az * 1000f,
                        gx, gy, gz, receivedAt, type == 0, ref.second, ref.first)
                    processEventSample(type, sample)
                }
            }
        } catch (e: Exception) {
            Log.e("SMART_BALL", "BLE BŁĄD (${bytes.size} B): ${e.message}", e)
        }
    }

    // Called with hitLock held. PRE and POST are not separate events.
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
            onHitEventReceivedListener?.invoke(saved)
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
        onHitEventReceivedListener?.invoke(saved)
    }

    fun applyMasterConfiguration(sharedPrefs: SharedPreferences) {
        if (!isConnected) return
        // Tylko istniejące parametry sensora, nigdy AWAKE.
        for (key in listOf("ESP_WAKE_THS", "ESP_SLEEP_THS", "ESP_IDLE_TIME", "ESP_HIT_THS")) {
            val value = sharedPrefs.all[key] ?: continue
            sendCommand("CMD:${key.removePrefix("ESP_")}:$value")
        }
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
        val gatt = bluetoothGatt
        bluetoothGatt = null
        isConnected = false
        clearLinkState()
        try {
            gatt?.disconnect()
        } finally {
            gatt?.close()
            onConnectionStateChanged?.invoke(false)
        }
    }
}
