package com.example.odbior_pomiarow

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class BleTelemetry(
    private val handler: Handler,
    private val isConnected: () -> Boolean,
    private val onText: (String) -> Unit
) {
    private companion object {
        const val TAG = "BLE_MANAGER"
        const val UI_PERIOD_MS = 50L
        const val GPS_UI_PERIOD_MS = 250L
        const val HIT_SAMPLE_MS = 30L
        const val MAX_HIT_SAMPLES = 201
        const val NORMAL_SAMPLE_MS = 150L
        const val MAX_BUFFER_SIZE = 12000
    }
    @Volatile private var firstNotification = true
    private val flightBuffer = mutableListOf<SampleData>()
    private val hitBuffer = mutableListOf<SampleData>()
    private var hitTrigger: SampleData? = null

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
    private fun enqueueWork(task: () -> Unit) {
        synchronized(ingressLock) {
            telemetryWorker.execute {
                try { task() } catch (e: Exception) {
                    Log.e(TAG, "Telemetry worker failed", e)
                }
            }
        }
    }

    fun enqueuePacket(
        bytes: ByteArray,
        isCurrentLink: () -> Boolean
    ) {
        val receivedAt = System.currentTimeMillis()
        val queuedAt = SystemClock.elapsedRealtime()

        synchronized(ingressLock) {
            if (!isCurrentLink()) return

            val generation = linkGeneration

            if (firstNotification) {
                firstNotification = false

                Log.i(
                    TAG,
                    "BLE LINK: first notification ${bytes.size} B"
                )
            }

            val copy = bytes.copyOf()

            // Szybka ścieżka wizualizacji, poza telemetryWorker
            publishPacketUi(copy, generation)

            // Niezależne przetwarzanie i zapisywanie danych
            enqueueWork {
                val now = SystemClock.elapsedRealtime()

                if (now - queuedAt > 250L &&
                    now - lastLagWarningAt > 2000L
                ) {
                    lastLagWarningAt = now

                    Log.w(
                        TAG,
                        "TELEMETRY LAG: ${now - queuedAt} ms"
                    )
                }

                handleIncomingData(copy, receivedAt, generation)
            }
        }
    }

    private fun publishUi(frame: UiFrame) {
        while (true) {
            val previous = uiPending.get()
            if (previous?.type == 1 && previous.generation == frame.generation && frame.type != 1) break
            if (uiPending.compareAndSet(previous, frame)) break
        }
        if (uiScheduled.compareAndSet(false, true)) {
            handler.postDelayed({
                uiScheduled.set(false)
                val f = uiPending.getAndSet(null)
                if (f != null && isConnected() && f.generation == linkGeneration) {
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
    var onHitEventReceivedListener: ((HistoryEntry) -> Unit)? = null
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

    private fun handleIncomingData(bytes: ByteArray, receivedAt: Long, generation: Long) {
        if (bytes.size < 40) {
            val text = String(bytes)
            Log.i(TAG, "[BLE RX TXT] Odebrano (${bytes.size} B): '$text'")
            handler.post {
                if (isConnected() && generation == linkGeneration) {
                    onText(text)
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
            val sample = SampleData(
                ax = ax * 1000f,
                ay = ay * 1000f,
                az = az * 1000f,
                gx = gx,
                gy = gy,
                gz = gz,
                h3x = h3x,
                h3y = h3y,
                h3z = h3z,
                timestamp = receivedAt,
                isLive = type == 0,
                sampleId = ref.second,
                sessionId = ref.first
            )
            processEventSample(type, sample)
        } catch (e: Exception) {
            Log.e("SMART_BALL", "BLE BŁĄD (${bytes.size} B): ${e.message}", e)
        }
    }

    private fun processEventSample(type: Int, sample: SampleData) {
        when (type) {
            0 -> {
                if (hitTrigger != null) finishHit(false) else hitBuffer.clear()
                if (flightBuffer.size < MAX_BUFFER_SIZE) flightBuffer.add(sample)
            }
            2 -> {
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
    private fun publishPacketUi(
        bytes: ByteArray,
        generation: Long
    ) {
        if (bytes.size < 46) return
        if (generation != linkGeneration) return

        val buffer = java.nio.ByteBuffer.wrap(bytes)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)

        val type = buffer.get().toInt() and 0xFF

        if (type !in 0..4 || type == 2) return

        val values = FloatArray(9) {
            buffer.float
        }

        // Konwersja IMU z G na mg
        values[3] *= 1000f
        values[4] *= 1000f
        values[5] *= 1000f

        val lat = buffer.float
        val lon = buffer.float
        val fix = buffer.get() != 0.toByte()

        val hasBattery = buffer.remaining() >= 8

        val voltage =
            if (hasBattery) buffer.float else latestBatteryVoltage

        val percent =
            if (hasBattery) buffer.float else latestBatteryPercent

        latestLat = lat
        latestLon = lon
        latestFix = fix
        latestBatteryVoltage = voltage
        latestBatteryPercent = percent

        publishUi(
            UiFrame(
                generation,
                type,
                values,
                lat,
                lon,
                fix,
                voltage,
                percent,
                hasBattery
            )
        )
    }

    private fun finishHit(endReceived: Boolean) {
        val trigger = hitTrigger ?: return
        val samples = hitBuffer.toList()
        hitBuffer.clear()
        hitTrigger = null
        if (samples.isEmpty()) return
        val peakMg = samples.maxOf {
            MetricsCalculator.calculateH3MagnitudeG(it) * 1000f
        }
        val durationMs = (samples.size - 1) * HIT_SAMPLE_MS
        val entry = HistoryEntry(EntryType.HIT, Date(trigger.timestamp),
            durationMs, samples, peakMg)
        if (!endReceived || samples.size != MAX_HIT_SAMPLES) {
            Log.w(TAG, "HIT window: ${samples.size}/$MAX_HIT_SAMPLES samples, end=$endReceived (short PRE or missing packets)")
        }
        val saved = HistoryCacheManager.addEvent(entry)
        handler.post { onHitEventReceivedListener?.invoke(saved) }
    }

    fun resetLink() {
        synchronized(ingressLock) {
            linkGeneration++
            uiPending.set(null)
            enqueueWork {

                if (hitTrigger != null) Log.w(TAG, "BLE disconnect: incomplete HIT discarded")
                hitBuffer.clear()
                hitTrigger = null
                flightBuffer.clear()
                sampleSessionId = null
            }
        }
        firstNotification = true
    }
}
