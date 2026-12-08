package com.example.odbior_pomiarow

import android.bluetooth.BluetoothGatt
import android.content.SharedPreferences
import android.util.Log
import com.example.odbior_pomiarow.BleManager.SimConfig

internal class BleConfiguration(
    private val currentGatt: () -> BluetoothGatt?,
    private val connected: () -> Boolean,
    private val ready: () -> Boolean,
    private val preferences: () -> SharedPreferences?,
    private val enqueueRead: (Boolean, (Boolean) -> Unit) -> Unit,
    private val enqueueWrite: (String, (Boolean) -> Unit) -> Unit,
    private val sendCommand: (String) -> Boolean,
    private val readConfiguration: () -> Unit
) {
    private companion object { const val TAG = "BLE_MANAGER" }
    private val bluetoothGatt get() = currentGatt()
    private val isConnected get() = connected()
    private val configReady get() = ready()
    private val sharedPrefs get() = preferences()
    private var awakePending = false
    private var lastDeviceAddress: String? = null
    private var initialConfigRead = true
    private var simTransactionPending = false
    private var lastSimConfig: SimConfig? = null
    private fun parseSimConfiguration(response: String): SimConfig? {
        val t = response.trimEnd('\r', '\n').split(":")
        if (t.size != 16 || t[0] != "CFG" || t[6] != "SIM1" || t[15] != "END") return null
        val network = t[9].toIntOrNull() ?: return null
        val auth = t[10].toIntOrNull() ?: return null
        if (network !in 0..4 || auth !in 0..3 || t[11] !in listOf("0", "1") || t[13] !in listOf("0", "1")) return null
        return SimConfig(t[7], t[8], network, auth, t[11] == "1", t[12], t[13] == "1", t[14])
    }


    fun validSimApn(value: String) = value.matches(Regex("[A-Za-z0-9._-]{1,100}"))
    fun validSimCredential(value: String) = value.length <= 64 &&
        value.all { it.code in 32..126 && it != '"' && it != '\\' && it != '|' && it != ':' }
    fun validSimPin(value: String) = value.isEmpty() || value.matches(Regex("[0-9]{4,8}"))
    var manualAwake = false
        private set
    var awakeConfirmed: Boolean? = null
        private set
    var lastAwakeConfirmed: Boolean? = null
        private set
    var onAwakeStateChanged: (() -> Unit)? = null
    val awakeReady: Boolean
        get() = isConnected && configReady && awakeConfirmed != null && !awakePending

    fun notifyAwake() = onAwakeStateChanged?.invoke()

    fun onDeviceSelected(address: String) {
        if (lastDeviceAddress != address) {
            manualAwake = false
            lastAwakeConfirmed = null
            lastDeviceAddress = address
        }
    }

    fun resetBeforeQueueDrain() {
        initialConfigRead = true
        lastSimConfig = null
        awakeConfirmed = null
    }

    fun resetAfterQueueDrain() {
        awakePending = false
        notifyAwake()
    }

    fun onConfigRead(ok: Boolean, response: String, deviceAddress: () -> String, publish: (String) -> Unit): Boolean {
        val wasInitialRead = initialConfigRead
        if (ok) {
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
                    sharedPrefs?.edit()?.putString("SMARTBALL_DEVICE_ADDRESS", deviceAddress())?.apply()
                    if (initialConfigRead) {
                        if (!SessionManager.isSessionActive) manualAwake = awake
                        initialConfigRead = false
                    }
                }
                notifyAwake()
            }
            publish(response)
        } else {
            lastSimConfig = null
        }
        return wasInitialRead
    }

    fun afterConfigRead(ok: Boolean, wasInitialRead: Boolean) {
        if (ok && wasInitialRead && SessionManager.isSessionActive && awakeConfirmed == false && !awakePending) {
            setAwake(true) { success ->
                if (!success) Log.e(TAG, "Nie przywrócono AWAKE po ponownym połączeniu")
            }
        }
    }

    fun parseAndSaveConfiguration(response: String) {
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

    fun applyMasterConfiguration(sharedPrefs: SharedPreferences) {
        if (!isConnected) return
        for (key in listOf("ESP_WAKE_THS", "ESP_SLEEP_THS", "ESP_IDLE_TIME", "ESP_HIT_THS")) {
            val value = sharedPrefs.all[key] ?: continue
            sendCommand("CMD:${key.removePrefix("ESP_")}:$value")
        }
    }

    fun readSimConfiguration(done: (SimConfig?) -> Unit) {
        val gatt = bluetoothGatt
        if (gatt == null || !isConnected || !configReady) { done(null); return }
        enqueueRead(true) { ok ->
            done(if (ok && gatt === bluetoothGatt) lastSimConfig else null)
        }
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
            enqueueWrite(commands[index]) { ok ->
                if (ok) step(index + 1)
                else if (gatt === bluetoothGatt && isConnected && configReady) {
                    enqueueWrite("SIM:CANCEL") { finish(false) }
                } else finish(false)
            }
        }
        step(0)
    }

    fun setAwake(enabled: Boolean, onResult: (Boolean) -> Unit = {}) {
        if (!awakeReady || (!enabled && SessionManager.isSessionActive)) {
            onResult(false)
            return
        }
        awakePending = true
        notifyAwake()
        enqueueWrite("CMD:AWAKE:${if (enabled) 1 else 0}") { ok ->
            awakePending = false
            awakeConfirmed = if (ok && isConnected) enabled else null
            if (ok && isConnected) lastAwakeConfirmed = enabled
            onResult(ok && isConnected)
            notifyAwake()
            if (!ok && isConnected && configReady) readConfiguration()
        }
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
}
