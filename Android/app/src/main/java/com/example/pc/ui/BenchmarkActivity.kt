package com.example.pc.ui

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.example.pc.R
import com.example.pc.data.PongMessage
import com.example.pc.network.WebSocketManager
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil

class BenchmarkActivity : BaseActivity() {

    private data class BenchmarkSample(
        val seq: Int,
        val rttMs: Double,
        val tClient: Long,
        val tServerUs: Long
    )

    private val uiScope = MainScope()
    private var benchJob: Job? = null
    private var benchSocket: WebSocketManager? = null
    private var isSocketOnline = false
    private var selectedIp: String = ""

    private val sentNanosMap = ConcurrentHashMap<Int, Long>()
    private val pendingDeferreds = ConcurrentHashMap<Int, CompletableDeferred<BenchmarkSample>>()
    private val lastSamples = mutableListOf<BenchmarkSample>()

    private lateinit var spinnerDevice: Spinner
    private lateinit var tvConnStatus: TextView
    private lateinit var tvProgressCount: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnRun: MaterialButton
    private lateinit var btnSaveCsv: MaterialButton
    private lateinit var btnShareCsv: MaterialButton

    private lateinit var tvMetricMin: TextView
    private lateinit var tvMetricP50: TextView
    private lateinit var tvMetricP95: TextView
    private lateinit var tvMetricP99: TextView
    private lateinit var tvMetricJitter: TextView
    private lateinit var tvMetricLoss: TextView

    companion object {
        private const val TOTAL_PACKETS = 100
        private const val PACKET_TIMEOUT_MS = 1500L
        private const val PACKET_PACING_MS = 15L
    }

    private fun isRussian(): Boolean {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        return prefs.getString("APP_LANGUAGE", "RU") == "RU"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_benchmark)

        spinnerDevice = findViewById(R.id.spinnerBenchDevice)
        tvConnStatus = findViewById(R.id.tvBenchConnStatus)
        tvProgressCount = findViewById(R.id.tvBenchProgressCount)
        progressBar = findViewById(R.id.benchProgressBar)
        btnRun = findViewById(R.id.btnRunBenchmark)
        btnSaveCsv = findViewById(R.id.btnSaveCsv)
        btnShareCsv = findViewById(R.id.btnShareCsv)

        tvMetricMin = findViewById(R.id.tvMetricMin)
        tvMetricP50 = findViewById(R.id.tvMetricP50)
        tvMetricP95 = findViewById(R.id.tvMetricP95)
        tvMetricP99 = findViewById(R.id.tvMetricP99)
        tvMetricJitter = findViewById(R.id.tvMetricJitter)
        tvMetricLoss = findViewById(R.id.tvMetricLoss)

        applyLocalizedLabels()

        findViewById<View>(R.id.btnBack).setOnClickListener {
            vibrate()
            finish()
        }

        setupDeviceSpinner()

        btnRun.setOnClickListener {
            vibrate()
            if (benchJob?.isActive == true) {
                cancelBenchmark()
            } else {
                startBenchmark()
            }
        }

        btnSaveCsv.setOnClickListener {
            vibrate()
            saveCsvToDownloads()
        }

        btnShareCsv.setOnClickListener {
            vibrate()
            shareCsv()
        }
    }

    private fun applyLocalizedLabels() {
        val isRu = isRussian()
        findViewById<TextView>(R.id.tvBenchTitle).text = if (isRu) "Сетевой бенчмарк" else "Network Benchmark"
        findViewById<TextView>(R.id.tvBenchDeviceLabel).text = if (isRu) "ЦЕЛЕВОЕ УСТРОЙСТВО" else "TARGET DEVICE"
        findViewById<TextView>(R.id.tvBenchProgressLabel).text = if (isRu) "Прогресс теста" else "Test Progress"
        findViewById<TextView>(R.id.tvBenchResultsTitle).text = if (isRu) "РЕЗУЛЬТАТЫ RTT" else "RTT RESULTS"
        findViewById<TextView>(R.id.tvMetricLossLabel).text = if (isRu) "ПОТЕРИ / ПРИНЯТО" else "LOSS / RECEIVED"
        btnRun.text = if (isRu) "Запустить тест (100 пакетов)" else "Run Benchmark (100 packets)"
        btnSaveCsv.text = if (isRu) "Сохранить CSV" else "Save CSV"
        btnShareCsv.text = if (isRu) "Поделиться CSV" else "Share CSV"
    }

    private fun setupDeviceSpinner() {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val isRu = isRussian()
        val ips = prefs.getStringSet("DEVICE_IPS", emptySet())?.toList()?.sorted().orEmpty()
        val preferredIp = intent.getStringExtra("DEVICE_IP") ?: prefs.getString("SERVER_IP", null)

        if (ips.isEmpty()) {
            val emptyList = listOf(if (isRu) "Нет сохранённых ПК" else "No saved PCs")
            val adapter = ArrayAdapter(this, R.layout.item_spinner, emptyList)
            adapter.setDropDownViewResource(R.layout.item_spinner_dropdown)
            spinnerDevice.adapter = adapter
            btnRun.isEnabled = false
            tvConnStatus.text = if (isRu) "Добавьте ПК на главном экране" else "Add a PC on the home screen"
            return
        }

        val adapter = ArrayAdapter(this, R.layout.item_spinner, ips)
        adapter.setDropDownViewResource(R.layout.item_spinner_dropdown)
        spinnerDevice.adapter = adapter

        val initialIdx = preferredIp?.let { ips.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        spinnerDevice.setSelection(initialIdx)

        spinnerDevice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val ip = ips[position]
                if (ip != selectedIp) {
                    cancelBenchmark()
                    connectToDevice(ip)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun connectToDevice(ip: String) {
        benchSocket?.disconnect()
        benchSocket = null
        selectedIp = ip
        isSocketOnline = false

        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val token = prefs.getString("TOKEN_$ip", null)
        val isRu = isRussian()
        tvConnStatus.text = if (isRu) "Подключение к $ip..." else "Connecting to $ip..."

        val ws = WebSocketManager(
            gson = gson,
            token = token,
            onStatusChanged = { online ->
                isSocketOnline = online
                runOnUiThread {
                    if (!isActivityAlive()) return@runOnUiThread
                    val ru = isRussian()
                    tvConnStatus.text = if (online) {
                        if (ru) "Подключено • ws://$ip:5000/ws" else "Connected • ws://$ip:5000/ws"
                    } else {
                        if (ru) "Нет связи с $ip" else "Disconnected from $ip"
                    }
                }
            },
            onPongImmediate = { pong, receivedNanos ->
                handlePong(pong, receivedNanos)
            },
            onStatsReceived = { /* telemetry ignored during benchmark */ }
        )
        ws.connect("ws://$ip:5000/ws")
        benchSocket = ws
    }

    private fun handlePong(pong: PongMessage, receivedNanos: Long) {
        val startNanos = sentNanosMap.remove(pong.seq) ?: return
        val rttMs = (receivedNanos - startNanos) / 1_000_000.0
        val sample = BenchmarkSample(
            seq = pong.seq,
            rttMs = rttMs,
            tClient = pong.t_client,
            tServerUs = pong.t_server_us
        )
        pendingDeferreds.remove(pong.seq)?.complete(sample)
    }

    private fun startBenchmark() {
        val isRu = isRussian()
        val ws = benchSocket
        if (ws == null || !ws.isConnected()) {
            Toast.makeText(
                this,
                if (isRu) "Нет активного WebSocket-подключения к ПК" else "No active WebSocket connection to PC",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        lastSamples.clear()
        sentNanosMap.clear()
        pendingDeferreds.clear()
        progressBar.progress = 0
        tvProgressCount.text = "0 / $TOTAL_PACKETS"
        btnSaveCsv.isEnabled = false
        btnShareCsv.isEnabled = false
        btnRun.text = if (isRu) "Остановить тест" else "Stop Benchmark"

        benchJob = uiScope.launch {
            var lost = 0
            for (seq in 1..TOTAL_PACKETS) {
                val deferred = CompletableDeferred<BenchmarkSample>()
                pendingDeferreds[seq] = deferred
                val tClient = System.currentTimeMillis()
                sentNanosMap[seq] = System.nanoTime()

                ws.sendCommand("ping", mapOf("seq" to seq, "t_client" to tClient))

                val sample = withTimeoutOrNull(PACKET_TIMEOUT_MS) {
                    deferred.await()
                }
                pendingDeferreds.remove(seq)
                sentNanosMap.remove(seq)

                if (sample != null) {
                    lastSamples.add(sample)
                } else {
                    lost++
                }

                progressBar.progress = seq
                tvProgressCount.text = "$seq / $TOTAL_PACKETS"
                updateMetricsDisplay(lastSamples, seq, lost)

                if (seq < TOTAL_PACKETS) {
                    delay(PACKET_PACING_MS)
                }
            }

            btnRun.text = if (isRussian()) "Запустить тест (100 пакетов)" else "Run Benchmark (100 packets)"
            val hasResults = lastSamples.isNotEmpty()
            btnSaveCsv.isEnabled = hasResults
            btnShareCsv.isEnabled = hasResults
            vibrate(20)
        }
    }

    private fun cancelBenchmark() {
        benchJob?.cancel()
        benchJob = null
        pendingDeferreds.values.forEach { it.cancel() }
        pendingDeferreds.clear()
        sentNanosMap.clear()
        btnRun.text = if (isRussian()) "Запустить тест (100 пакетов)" else "Run Benchmark (100 packets)"
    }

    private fun updateMetricsDisplay(samples: List<BenchmarkSample>, sent: Int, lost: Int) {
        if (samples.isEmpty()) {
            tvMetricMin.text = "-- ms"
            tvMetricP50.text = "-- ms"
            tvMetricP95.text = "-- ms"
            tvMetricP99.text = "-- ms"
            tvMetricJitter.text = "-- ms"
            tvMetricLoss.text = "${((lost * 100.0) / sent.coerceAtLeast(1)).toInt()}% (0/$sent)"
            return
        }

        val sorted = samples.map { it.rttMs }.sorted()
        val minVal = sorted.first()
        val p50 = percentile(sorted, 50.0)
        val p95 = percentile(sorted, 95.0)
        val p99 = percentile(sorted, 99.0)
        val jitter = calculateJitter(samples.map { it.rttMs })
        val lossPct = (lost * 100.0) / sent.coerceAtLeast(1)

        tvMetricMin.text = String.format(Locale.US, "%.2f ms", minVal)
        tvMetricP50.text = String.format(Locale.US, "%.2f ms", p50)
        tvMetricP95.text = String.format(Locale.US, "%.2f ms", p95)
        tvMetricP99.text = String.format(Locale.US, "%.2f ms", p99)
        tvMetricJitter.text = String.format(Locale.US, "%.2f ms", jitter)
        tvMetricLoss.text = String.format(Locale.US, "%.0f%% (%d/%d)", lossPct, samples.size, sent)
    }

    private fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = (ceil((p / 100.0) * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun calculateJitter(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        var sumDiff = 0.0
        for (i in 1 until values.size) {
            sumDiff += abs(values[i] - values[i - 1])
        }
        return sumDiff / (values.size - 1)
    }

    private fun buildCsvContent(): String {
        val sorted = lastSamples.map { it.rttMs }.sorted()
        val minVal = sorted.firstOrNull() ?: 0.0
        val p50 = percentile(sorted, 50.0)
        val p95 = percentile(sorted, 95.0)
        val p99 = percentile(sorted, 99.0)
        val jitter = calculateJitter(lastSamples.map { it.rttMs })
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        return buildString {
            appendLine("# PC Pulse 2.5 WebSocket RTT Benchmark")
            appendLine("# Target IP: $selectedIp")
            appendLine("# Timestamp: $timestamp")
            appendLine(String.format(Locale.US, "# Summary: received=%d/%d, min=%.2fms, p50=%.2fms, p95=%.2fms, p99=%.2fms, jitter=%.2fms", lastSamples.size, TOTAL_PACKETS, minVal, p50, p95, p99, jitter))
            appendLine("seq,rtt_ms,t_client,t_server_us")
            lastSamples.forEach { s ->
                appendLine(String.format(Locale.US, "%d,%.3f,%d,%d", s.seq, s.rttMs, s.tClient, s.tServerUs))
            }
        }
    }

    private fun saveCsvToDownloads() {
        val isRu = isRussian()
        if (lastSamples.isEmpty()) return
        val csv = buildCsvContent()
        val filename = "pcpulse_benchmark_${System.currentTimeMillis()}.csv"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                uri?.let {
                    contentResolver.openOutputStream(it)?.use { out ->
                        out.write(csv.toByteArray(Charsets.UTF_8))
                    }
                }
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                FileOutputStream(File(dir, filename)).use { out ->
                    out.write(csv.toByteArray(Charsets.UTF_8))
                }
            }
            Toast.makeText(
                this,
                if (isRu) "Сохранено в Загрузки: $filename" else "Saved to Downloads: $filename",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                if (isRu) "Ошибка сохранения: ${e.message}" else "Save failed: ${e.message}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun shareCsv() {
        if (lastSamples.isEmpty()) return
        val isRu = isRussian()
        val csv = buildCsvContent()
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "PC Pulse RTT Benchmark ($selectedIp)")
            putExtra(Intent.EXTRA_TEXT, csv)
        }
        try {
            startActivity(
                Intent.createChooser(
                    shareIntent,
                    if (isRu) "Поделиться результатами бенчмарка" else "Share Benchmark Results"
                )
            )
        } catch (e: Exception) {
            Toast.makeText(
                this,
                if (isRu) "Не удалось открыть меню отправки" else "Failed to share results",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onDestroy() {
        cancelBenchmark()
        uiScope.cancel()
        benchSocket?.disconnect()
        benchSocket = null
        super.onDestroy()
    }
}
