package com.example.odbior_pomiarow

import android.os.Handler
import android.os.Looper
import org.eclipse.paho.client.mqttv3.*
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.util.concurrent.TimeUnit
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.github.mikephil.charting.charts.LineChart
import com.github.mikephil.charting.components.YAxis
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.github.mikephil.charting.listener.ChartTouchListener
import com.github.mikephil.charting.listener.OnChartGestureListener
import java.util.*
import java.util.concurrent.Executors
import kotlin.math.sqrt
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

class MainActivity : AppCompatActivity() {

    private val BLE_PERMISSION_REQUEST_CODE = 101
    private val LOG_TAG = "MAIN_ACTIVITY"

    private lateinit var accelChart: LineChart
    private lateinit var gyroChart: LineChart
    private var chartSampleCount = 0f
    private var appliedClearVersion = HistoryCacheManager.nonSessionClearVersion
    private val MAX_VISIBLE_SAMPLES = 200
    private val statisticsWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "SmartBall-UI-Statistics")
    }
    private var statisticsRequest = 0L

    private var isSyncingCharts = false


    private lateinit var statusTextView: TextView
    private lateinit var connectionStatusTextView: TextView
    private lateinit var mqttStatusTextView: TextView
    private val mqttObserver: (MqttManager.State) -> Unit = { state ->
        val (label, color) = when (state) {
            MqttManager.State.CONNECTED -> "MQTT aplikacji: Połączono" to "#B3FFB3"
            MqttManager.State.CONNECTING -> "MQTT aplikacji: Łączenie..." to "#FFF0B3"
            MqttManager.State.DISCONNECTED -> "MQTT aplikacji: Rozłączono" to "#FFB3B3"
        }
        mqttStatusTextView.text = label
        mqttStatusTextView.setBackgroundColor(Color.parseColor(color))
    }

    override fun onStart() {
        super.onStart()
        MqttManager.observe(mqttObserver)
        MqttManager.start()
    }

    override fun onStop() {
        MqttManager.removeObserver(mqttObserver)
        super.onStop()
    }
    private lateinit var switchKeepAwake: SwitchCompat
    private lateinit var tvAwakeStatus: TextView
    private var updatingAwakeSwitch = false
    private lateinit var btnOpenLastShot: Button

    private lateinit var tvSessionShots: TextView
    private lateinit var tvSessionEnergy: TextView
    private lateinit var tvSessionConsistency: TextView

    private lateinit var h3AccelX: TextView; private lateinit var h3AccelY: TextView; private lateinit var h3AccelZ: TextView
    private lateinit var imuAccelX: TextView; private lateinit var imuAccelY: TextView; private lateinit var imuAccelZ: TextView
    private lateinit var gyroX: TextView; private lateinit var gyroY: TextView; private lateinit var gyroZ: TextView
    private lateinit var gpsLat: TextView; private lateinit var gpsLon: TextView; private lateinit var gpsFix: TextView


    private var currentLat: Float = 0.0f
    private var currentLon: Float = 0.0f
    private var currentFix: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        MetricsCalculator.loadPreferences(this)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }



        BleManager.onDataSampleReceivedListener = { h3x, h3y, h3z, ax, ay, az, gx, gy, gz ->
            runOnUiThread {
                applyHistoryClearIfNeeded()
                addSampleToChart(h3x, h3y, h3z, ax, ay, az, gx, gy, gz)

                h3AccelX.text = String.format("X: %.2f G", h3x)
                h3AccelY.text = String.format("Y: %.2f G", h3y)
                h3AccelZ.text = String.format("Z: %.2f G", h3z)

                imuAccelX.text = String.format("X: %.2f mg", ax)
                imuAccelY.text = String.format("Y: %.2f mg", ay)
                imuAccelZ.text = String.format("Z: %.2f mg", az)

                gyroX.text = String.format("X: %.1f dps", gx)
                gyroY.text = String.format("Y: %.1f dps", gy)
                gyroZ.text = String.format("Z: %.1f dps", gz)
            }
        }

        BleManager.onHitEventReceivedListener = { entry ->
            runOnUiThread {
                if (entry.type == EntryType.HIT) {
                    val gForce = entry.peakValue / 1000f
                    Toast.makeText(this, "💥 ZDERZENIE: ${String.format("%.1f", gForce)} G!", Toast.LENGTH_SHORT).show()
                } else {
                    val rpm = entry.peakValue / 6f
                    Toast.makeText(this, "✈️ LOT: ${entry.durationMs}ms | ${String.format("%.0f", rpm)} RPM", Toast.LENGTH_SHORT).show()
                }


                updateSessionStatistics()
            }
        }

        initializeViews()

        BleManager.init(this)
        BleManager.onAwakeStateChanged = {
            runOnUiThread { if (!isDestroyed) updateAwakeSwitch() }
        }
        updateAwakeSwitch()
        BleManager.onConnectionStateChanged = { isConnected ->
            runOnUiThread {
                if (isConnected) {
                    connectionStatusTextView.text = "Status: Połączono BLE"
                    connectionStatusTextView.setBackgroundColor(Color.parseColor("#B3FFB3"))
                } else {
                    connectionStatusTextView.text = "Status: Rozłączono BLE"
                    connectionStatusTextView.setBackgroundColor(Color.parseColor("#FFB3B3"))
                }
                updateAwakeSwitch()
            }
        }

        checkAndRequestBlePermissions()
    }

    private fun createSyncGestureListener(
        srcChart: LineChart,
        dstChart: LineChart
    ): OnChartGestureListener {

        return object : OnChartGestureListener {

            override fun onChartScale(
                me: MotionEvent?,
                scaleX: Float,
                scaleY: Float
            ) {
                syncCharts(srcChart, dstChart)
            }

            override fun onChartTranslate(
                me: MotionEvent?,
                dX: Float,
                dY: Float
            ) {
                syncCharts(srcChart, dstChart)
            }

            override fun onChartGestureStart(
                me: MotionEvent?,
                lastPerformedGesture: ChartTouchListener.ChartGesture?
            ) {}

            override fun onChartGestureEnd(
                me: MotionEvent?,
                lastPerformedGesture: ChartTouchListener.ChartGesture?
            ) {}

            override fun onChartLongPressed(me: MotionEvent?) {}

            override fun onChartDoubleTapped(me: MotionEvent?) {}

            override fun onChartSingleTapped(me: MotionEvent?) {}

            override fun onChartFling(
                me1: MotionEvent?,
                me2: MotionEvent?,
                velocityX: Float,
                velocityY: Float
            ) {}
        }
    }

    private fun setupDualCharts() {
        accelChart.apply {
            description.text = "Przyspieszenie [G] - skala logarytmiczna"
            setTouchEnabled(true)
            isDragEnabled = true
            isScaleXEnabled = true
            isScaleYEnabled = false
            setPinchZoom(false)
            setBackgroundColor(Color.WHITE)
        }

        val setImuAccel = LineDataSet(mutableListOf(), "IMU Accel [G]").apply {
            color = Color.RED
            setDrawCircles(false)
            lineWidth = 2f
            setDrawValues(false)
            axisDependency = YAxis.AxisDependency.LEFT
        }

        val setH3Accel = LineDataSet(mutableListOf(), "H3 High-G [G]").apply {
            color = Color.BLACK
            setDrawCircles(false)
            lineWidth = 2f
            setDrawValues(false)
            axisDependency = YAxis.AxisDependency.RIGHT
        }

        accelChart.data = LineData(setImuAccel, setH3Accel)

        // Lewa oś – IMU (0–16 G), skala logarytmiczna
        accelChart.axisLeft.apply {
            textColor = Color.RED
            setDrawGridLines(true)

            axisMinimum = 0f
            axisMaximum = log10(1f + 16f)

            isGranularityEnabled = false
            setLabelCount(5, true)

            valueFormatter = object :
                com.github.mikephil.charting.formatter.ValueFormatter() {

                override fun getFormattedValue(value: Float): String {
                    val acceleration = 10.0.pow(value.toDouble()) - 1.0

                    return String.format(
                        java.util.Locale.US, "%.1f G", acceleration
                    )
                }
            }
        }

        // Prawa oś – H3LIS (0–200 G), skala logarytmiczna
        accelChart.axisRight.apply {
            isEnabled = true
            textColor = Color.BLACK
            setDrawGridLines(false)

            axisMinimum = 0f
            axisMaximum = log10(1f + 200f)

            isGranularityEnabled = false
            setLabelCount(5, true)

            valueFormatter = object :
                com.github.mikephil.charting.formatter.ValueFormatter() {

                override fun getFormattedValue(value: Float): String {
                    val acceleration = 10.0.pow(value.toDouble()) - 1.0

                    return String.format(
                        java.util.Locale.US, "%.1f G", acceleration
                    )
                }
            }
        }

        // Konfiguracja wykresu żyroskopu
        gyroChart.apply {
            description.text = "Rotacja [dps]"
            setTouchEnabled(true)
            isDragEnabled = true
            isScaleXEnabled = true
            isScaleYEnabled = false
            setPinchZoom(false)
            setBackgroundColor(Color.WHITE)
        }

        val setGyroX = LineDataSet(mutableListOf(), "Żyroskop X").apply {
            color = Color.BLUE
            setDrawCircles(false)
            lineWidth = 2.5f
            setDrawValues(false)
            axisDependency = YAxis.AxisDependency.LEFT
        }

        val setGyroY = LineDataSet(mutableListOf(), "Żyroskop Y").apply {
            color = Color.parseColor("#4CAF50")
            setDrawCircles(false)
            lineWidth = 2.5f
            setDrawValues(false)
            axisDependency = YAxis.AxisDependency.LEFT
        }

        val setGyroZ = LineDataSet(mutableListOf(), "Żyroskop Z").apply {
            color = Color.parseColor("#FF9800")
            setDrawCircles(false)
            lineWidth = 2.5f
            setDrawValues(false)
            axisDependency = YAxis.AxisDependency.LEFT
        }

        gyroChart.data = LineData(setGyroX, setGyroY, setGyroZ)

        // Początkowa symetryczna skala żyroskopu
        gyroChart.axisLeft.apply {
            textColor = Color.BLACK
            setDrawGridLines(true)

            axisMinimum = -10f
            axisMaximum = 10f

            setLabelCount(5, true)
        }

        gyroChart.axisRight.isEnabled = false

        accelChart.onChartGestureListener =
            createSyncGestureListener(accelChart, gyroChart)

        gyroChart.onChartGestureListener =
            createSyncGestureListener(gyroChart, accelChart)
    }

    private fun syncCharts(src: LineChart, dst: LineChart) {
        if (isSyncingCharts) return
        isSyncingCharts = true
        val srcMatrix = src.viewPortHandler.matrixTouch
        val dstMatrix = dst.viewPortHandler.matrixTouch
        val vals = FloatArray(9)
        srcMatrix.getValues(vals)
        val dstVals = FloatArray(9)
        dstMatrix.getValues(dstVals)
        dstVals[0] = vals[0]
        dstVals[2] = vals[2]
        dstMatrix.setValues(dstVals)
        dst.viewPortHandler.refresh(dstMatrix, dst, true)
        isSyncingCharts = false
    }




    private fun addSampleToChart(
        h3x: Float,
        h3y: Float,
        h3z: Float,
        ax: Float,
        ay: Float,
        az: Float,
        gx: Float,
        gy: Float,
        gz: Float
    ) {
        runOnUiThread {
            val accelData = accelChart.data ?: return@runOnUiThread
            val gyroData = gyroChart.data ?: return@runOnUiThread

            val setImu = accelData.getDataSetByIndex(0)
            val setH3 = accelData.getDataSetByIndex(1)

            val setGyroX = gyroData.getDataSetByIndex(0)
            val setGyroY = gyroData.getDataSetByIndex(1)
            val setGyroZ = gyroData.getDataSetByIndex(2)

            // Obliczanie rzeczywistych wartości przyspieszenia
            val imuMagMg =
                sqrt((ax * ax + ay * ay + az * az).toDouble()).toFloat()

            val h3MagG =
                sqrt((h3x * h3x + h3y * h3y + h3z * h3z).toDouble()).toFloat()

            // Przekształcenie logarytmiczne WYŁĄCZNIE do wizualizacji
            val imuChartValue = log10(1f + imuMagMg / 1000f)
            val h3ChartValue = log10(1f + h3MagG)

            accelData.addEntry(
                Entry(chartSampleCount, imuChartValue), 0
            )

            accelData.addEntry(
                Entry(chartSampleCount, h3ChartValue), 1
            )

            // Żyroskop – wartości bez przekształcenia
            gyroData.addEntry(Entry(chartSampleCount, gx), 0)
            gyroData.addEntry(Entry(chartSampleCount, gy), 1)
            gyroData.addEntry(Entry(chartSampleCount, gz), 2)

            chartSampleCount++

            // Usuwanie najstarszych próbek z wykresów
            if (setImu.entryCount > MAX_VISIBLE_SAMPLES)
                setImu.removeEntry(0)

            if (setH3.entryCount > MAX_VISIBLE_SAMPLES)
                setH3.removeEntry(0)

            if (setGyroX.entryCount > MAX_VISIBLE_SAMPLES)
                setGyroX.removeEntry(0)

            if (setGyroY.entryCount > MAX_VISIBLE_SAMPLES)
                setGyroY.removeEntry(0)

            if (setGyroZ.entryCount > MAX_VISIBLE_SAMPLES)
                setGyroZ.removeEntry(0)

            accelData.notifyDataChanged()
            gyroData.notifyDataChanged()

            // Dynamiczna, symetryczna skala żyroskopu
            val gyroMax = maxOf(
                abs(gyroData.yMin),
                abs(gyroData.yMax)
            )

            val gyroRange = maxOf(10f, gyroMax * 1.15f)

            gyroChart.axisLeft.axisMinimum = -gyroRange
            gyroChart.axisLeft.axisMaximum = gyroRange

            accelChart.notifyDataSetChanged()
            gyroChart.notifyDataSetChanged()

            // Aktualizacja zakresu poziomego obu wykresów
            val minX =
                (chartSampleCount - MAX_VISIBLE_SAMPLES).coerceAtLeast(0f)

            accelChart.xAxis.axisMinimum = minX
            accelChart.xAxis.axisMaximum = chartSampleCount

            gyroChart.xAxis.axisMinimum = minX
            gyroChart.xAxis.axisMaximum = chartSampleCount

            accelChart.invalidate()
            gyroChart.invalidate()
        }
    }

    private fun applyHistoryClearIfNeeded() {
        val version = HistoryCacheManager.nonSessionClearVersion
        if (version == appliedClearVersion) return
        appliedClearVersion = version
        chartSampleCount = 0f

        listOf(accelChart, gyroChart).forEach { chart ->
            chart.data?.let { data ->
                data.dataSets.forEach { it.clear() }
                data.notifyDataChanged()
            }
            chart.xAxis.axisMinimum = 0f
            chart.xAxis.axisMaximum = 1f
            chart.notifyDataSetChanged()
            chart.fitScreen()
            chart.invalidate()
        }
        updateSessionStatistics()
    }

    override fun onResume() {
        super.onResume()
        applyHistoryClearIfNeeded()
        updateAwakeSwitch()

        // 1. Natychmiastowe odświeżenie GPS z pamięci BleManager po powrocie do menu głównego
        if (BleManager.isConnected && (BleManager.latestLat != 0.0f || BleManager.latestLon != 0.0f)) {
            gpsLat.text = String.format("Lat: %.5f", BleManager.latestLat)
            gpsLon.text = String.format("Lon: %.5f", BleManager.latestLon)
            gpsFix.text = if (BleManager.latestFix) "FIX: TAK" else "FIX: NIE"
        }

        // 2. Nasłuch na żywo dla MainActivity
        BleManager.onGpsDataUpdateMain = { lat, lon, fix ->
            currentLat = lat
            currentLon = lon
            currentFix = fix

            runOnUiThread {
                gpsLat.text = String.format("Lat: %.5f", lat)
                gpsLon.text = String.format("Lon: %.5f", lon)
                gpsFix.text = if (fix) "FIX: TAK" else "FIX: NIE"
            }
        }

        BleManager.onDataSampleReceivedListener = { h3x, h3y, h3z, ax, ay, az, gx, gy, gz ->
            runOnUiThread {
                applyHistoryClearIfNeeded()
                addSampleToChart(h3x, h3y, h3z, ax, ay, az, gx, gy, gz)

                h3AccelX.text = String.format("X: %.2f G", h3x)
                h3AccelY.text = String.format("Y: %.2f G", h3y)
                h3AccelZ.text = String.format("Z: %.2f G", h3z)

                imuAccelX.text = String.format("X: %.2f mg", ax)
                imuAccelY.text = String.format("Y: %.2f mg", ay)
                imuAccelZ.text = String.format("Z: %.2f mg", az)

                gyroX.text = String.format("X: %.1f dps", gx)
                gyroY.text = String.format("Y: %.1f dps", gy)
                gyroZ.text = String.format("Z: %.1f dps", gz)
            }
        }

        updateSessionStatistics()
    }

    override fun onPause() {
        super.onPause()
        BleManager.onDataSampleReceivedListener = null
        BleManager.onGpsDataUpdateMain = null
    }
    private fun initializeViews() {
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnShowHistory).setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }
        findViewById<Button>(R.id.btnShowLocation).setOnClickListener {
            startActivity(Intent(this, LocationActivity::class.java))
        }
        findViewById<Button>(R.id.btnOpenSessions)?.setOnClickListener {
            startActivity(Intent(this, SessionActivity::class.java))
        }

        accelChart = findViewById(R.id.accelLiveChart)
        gyroChart = findViewById(R.id.gyroLiveChart)
        setupDualCharts()


        statusTextView = findViewById(R.id.statusTextView)
        connectionStatusTextView = findViewById(R.id.connectionStatusTextView)
        mqttStatusTextView = findViewById(R.id.mqttStatusTextView)
        switchKeepAwake = findViewById(R.id.switchKeepAwake)
        tvAwakeStatus = findViewById(R.id.tvAwakeStatus)
        switchKeepAwake.setOnCheckedChangeListener { _, checked ->
            if (!updatingAwakeSwitch) {
                BleManager.setManualAwake(checked) { success ->
                    if (isDestroyed) return@setManualAwake
                    Toast.makeText(this,
                        if (success) {
                            if (checked) "Ochrona GPS/GSM włączona" else "Automatyczne usypianie dozwolone"
                        } else "Nie potwierdzono zmiany AWAKE",
                        Toast.LENGTH_SHORT).show()
                    updateAwakeSwitch()
                }
            }
        }
        connectionStatusTextView.setOnClickListener {
            if (!BleManager.isConnected) checkAndRequestBlePermissions()
            else if (BleManager.awakeConfirmed == null) BleManager.readConfiguration()
            else if (SessionManager.isSessionActive && BleManager.awakeConfirmed == false) {
                BleManager.setAwake(true) { ok ->
                    if (!isDestroyed) Toast.makeText(this,
                        if (ok) "Przywrócono ochronę treningu" else "Nie potwierdzono ochrony",
                        Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnOpenLastShot = findViewById(R.id.btnOpenLastShot)
        btnOpenLastShot.setOnClickListener {
            val history = HistoryCacheManager.history
            if (history.isNotEmpty()) {
                val intent = Intent(this, ShotDetailsActivity::class.java).apply {
                    putExtra("EXTRA_HIT_ENTRY", history[0]) // Wysyłamy najświeższy obiekt
                }
                startActivity(intent)
            } else {
                Toast.makeText(this, "Brak zarejestrowanych zdarzeń w pamięci!", Toast.LENGTH_SHORT).show()
            }
        }

        tvSessionShots = findViewById(R.id.tvSessionShots)
        tvSessionEnergy = findViewById(R.id.tvSessionEnergy)
        tvSessionConsistency = findViewById(R.id.tvSessionConsistency)

        h3AccelX = findViewById(R.id.h3AccelX)
        h3AccelY = findViewById(R.id.h3AccelY)
        h3AccelZ = findViewById(R.id.h3AccelZ)

        imuAccelX = findViewById(R.id.imuAccelX)
        imuAccelY = findViewById(R.id.imuAccelY)
        imuAccelZ = findViewById(R.id.imuAccelZ)

        gyroX = findViewById(R.id.gyroX)
        gyroY = findViewById(R.id.gyroY)
        gyroZ = findViewById(R.id.gyroZ)

        gpsLat = findViewById(R.id.gpsLat)
        gpsLon = findViewById(R.id.gpsLon)
        gpsFix = findViewById(R.id.gpsFix)

    }

    private fun updateAwakeSwitch() {
        val confirmed = BleManager.awakeConfirmed
        val training = SessionManager.isSessionActive
        updatingAwakeSwitch = true
        switchKeepAwake.isChecked = confirmed ?: BleManager.lastAwakeConfirmed ?: false
        switchKeepAwake.isEnabled = BleManager.awakeReady && !training
        switchKeepAwake.text = if (training) "AWAKE (trening)" else "AWAKE"
        updatingAwakeSwitch = false

        tvAwakeStatus.text = when {
            !BleManager.isConnected -> when (BleManager.lastAwakeConfirmed) {
                true -> "Ostatnio AWAKE ON • brak BLE, stan bieżący nieznany"
                false -> "Ostatnio AWAKE OFF • brak BLE, stan bieżący nieznany"
                null -> "Brak BLE • stan AWAKE nieznany"
            }
            confirmed == null -> "Oczekiwanie na stan AWAKE z ESP32"
            !BleManager.awakeReady -> "Oczekiwanie na potwierdzenie AWAKE"
            training && !confirmed -> "UWAGA: trening bez potwierdzonej ochrony!"
            confirmed && training -> "Trening: ochrona GPS/GSM aktywna"
            confirmed -> "Ochrona GPS/GSM aktywna po utracie BLE"
            else -> "Automatyczne usypianie po utracie BLE i bezruchu"
        }
        tvAwakeStatus.setTextColor(when {
            !BleManager.isConnected || confirmed == null || !BleManager.awakeReady -> Color.DKGRAY
            training && !confirmed -> Color.parseColor("#B71C1C")
            confirmed -> Color.parseColor("#1B5E20")
            else -> Color.DKGRAY
        })
    }

    private fun checkAndRequestBlePermissions() {
        val permissionsToRequest = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }

        if (permissionsToRequest.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permissionsToRequest.toTypedArray(), BLE_PERMISSION_REQUEST_CODE)
        } else {
            BleManager.startScanAndConnect(this)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == BLE_PERMISSION_REQUEST_CODE) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                BleManager.startScanAndConnect(this)
            } else {
                Toast.makeText(this, "Aplikacja wymaga uprawnień Bluetooth!", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        statisticsWorker.shutdownNow()
        BleManager.onHitEventReceivedListener = null
        BleManager.onAwakeStateChanged = null
        try {
            BleManager.disconnect()
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Błąd zamykania zasobów: ${e.message}")
        }
    }


    private fun updateSessionStatistics() {
        if (isDestroyed || statisticsWorker.isShutdown) return
        val request = ++statisticsRequest
        statisticsWorker.execute {
            val history = HistoryCacheManager.history
            val hits = history.count { it.type == EntryType.HIT }
            val energy = MetricsCalculator.calculateTotalEnergyExpenditureJ(history)
            val consistency = MetricsCalculator.calculateConsistencyScore(history)
            runOnUiThread {
                if (!isDestroyed && request == statisticsRequest) {
                    tvSessionShots.text = "Uderzenia: $hits"
                    tvSessionEnergy.text = "Energia: ${String.format("%.1f", energy)} J"
                    tvSessionConsistency.text = "Powtarzalność: $consistency%"
                }
            }
        }
    }
}

// Jeden klient MQTT na proces aplikacji. Operacje sieciowe poza wątkiem UI.
object MqttManager {
    enum class State { CONNECTING, CONNECTED, DISCONNECTED }
    private const val BROKER_URI = "tcp://broker.emqx.io:1883"
    private const val LOCATION_TOPIC = "esp32/device/location"
    private const val AUDIO_TOPIC = "esp32/device/audio"
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var client: MqttClient? = null
    @Volatile private var state = State.DISCONNECTED
    private var started = false
    private var subscribed = false // tylko worker
    @Volatile private var locationWanted = false
    private val observers = mutableSetOf<(State) -> Unit>() // tylko UI
    private var locationListener: ((String) -> Unit)? = null // tylko UI

    fun observe(listener: (State) -> Unit) {
        observers.add(listener)
        listener(state)
    }
    fun removeObserver(listener: (State) -> Unit) { observers.remove(listener) }
    private fun updateState(value: State) {
        state = value
        main.post { observers.toList().forEach { it(state) } }
    }
    @Synchronized fun start() {
        if (started) return
        started = true
        // Ponawia również pierwszą nieudaną próbę; bez równoległych connect().
        worker.scheduleWithFixedDelay({ maintainConnection() }, 0, 5, TimeUnit.SECONDS)
    }
    private fun maintainConnection() {
        try {
            val c = client ?: MqttClient(BROKER_URI, MqttClient.generateClientId(), MemoryPersistence()).also { newClient ->
                newClient.setCallback(object : MqttCallback {
                    override fun connectionLost(cause: Throwable?) {
                        worker.execute {
                            subscribed = false
                            if (!newClient.isConnected) updateState(State.DISCONNECTED)
                        }
                    }
                    override fun messageArrived(topic: String?, message: MqttMessage?) {
                        if (topic != LOCATION_TOPIC || message == null || BleManager.isConnected) return
                        val payload = String(message.payload, Charsets.UTF_8)
                        main.post { if (locationWanted && !BleManager.isConnected) locationListener?.invoke(payload) }
                    }
                    override fun deliveryComplete(token: IMqttDeliveryToken?) {}
                })
                newClient.timeToWait = 10000L
                client = newClient
            }
            if (!c.isConnected) {
                subscribed = false
                updateState(State.CONNECTING)
                c.connect(MqttConnectOptions().apply {
                    isCleanSession = true
                    isAutomaticReconnect = false // ponawianie kontroluje worker
                    connectionTimeout = 8
                    keepAliveInterval = 15
                })
            }
            if (state != State.CONNECTED) updateState(State.CONNECTED)
            syncSubscription()
        } catch (e: Exception) {
            Log.w("SMART_BALL", "MQTT: błąd połączenia/subskrypcji", e)
            updateState(if (client?.isConnected == true) State.CONNECTED else State.DISCONNECTED)
        }
    }
    private fun syncSubscription() {
        val c = client ?: return
        if (!c.isConnected) { subscribed = false; return }
        val wanted = locationWanted && !BleManager.isConnected
        if (wanted == subscribed) return
        if (wanted) c.subscribe(LOCATION_TOPIC, 0) else c.unsubscribe(LOCATION_TOPIC)
        subscribed = wanted
    }
    fun setLocationListener(listener: ((String) -> Unit)?) {
        locationListener = listener
        locationWanted = listener != null
        refreshLocationSubscription()
    }
    fun refreshLocationSubscription() {
        worker.execute {
            try { syncSubscription() } catch (e: Exception) { Log.w("SMART_BALL", "MQTT: subskrypcja", e) }
        }
    }
    fun sendBuzzer(turnOn: Boolean, done: (Boolean) -> Unit) {
        worker.execute {
            val success = try {
                val c = client
                if (c == null || !c.isConnected) false else {
                    c.publish(AUDIO_TOPIC, MqttMessage((if (turnOn) "PLAY" else "STOP").toByteArray()).apply { qos = 1 })
                    true
                }
            } catch (e: Exception) { Log.w("SMART_BALL", "MQTT: publikacja", e); false }
            main.post { done(success) }
        }
    }
}
