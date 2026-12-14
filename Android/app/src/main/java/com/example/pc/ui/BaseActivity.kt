package com.example.pc.ui

import com.example.pc.*
import com.example.pc.data.*
import com.example.pc.network.*
import com.example.pc.ui.*
import com.example.pc.ui.widgets.*

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Log
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.gson.Gson
import okhttp3.ResponseBody
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.io.File
import java.io.OutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import android.content.res.Configuration
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

abstract class BaseActivity : AppCompatActivity() {

    companion object {
        private val crashHandlerInstalled = AtomicBoolean(false)

        fun installCrashHandler(context: Context) {
            if (!crashHandlerInstalled.compareAndSet(false, true)) return
            val appCtx = context.applicationContext
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    val sw = StringWriter()
                    throwable.printStackTrace(PrintWriter(sw))
                    val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                    val report = buildString {
                        appendLine("Timestamp: $timestamp")
                        appendLine("Thread: ${thread.name} (id=${thread.id})")
                        appendLine("Exception: ${throwable.javaClass.name}: ${throwable.message}")
                        appendLine()
                        append(sw.toString())
                    }
                    File(appCtx.filesDir, "last_crash.txt").writeText(report)
                } catch (_: Throwable) {
                } finally {
                    previousHandler?.uncaughtException(thread, throwable)
                }
            }
        }
    }

    protected var currentApi: ApiService? = null
    protected var webSocketManager: WebSocketManager? = null
    protected val gson = Gson()

    open fun onStatsUpdated(stats: PCStats) {}
    open fun onStatusChanged(isOnline: Boolean) {}
    open fun onServiceMessage(type: String, rawJson: String) {}
    open fun onPongReceived(pong: PongMessage) {}
    open fun onPongImmediate(pong: PongMessage, receivedNanos: Long) {}
    open fun onVoiceResult(result: VoiceResult) {}

    fun sendWsCommand(action: String, params: Map<String, Any?> = emptyMap()) {
        webSocketManager?.sendCommand(action, params)
    }

    fun sendWsRawFast(json: String): Boolean {
        return webSocketManager?.sendRawJsonFast(json) == true
    }

    fun isWsConnected(): Boolean = webSocketManager?.isConnected() == true
    protected fun isActivityAlive(): Boolean = !isFinishing && !isDestroyed
    open fun onAuthFailed() {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val ip = intent.getStringExtra("DEVICE_IP") ?: prefs.getString("SERVER_IP", null)
        if (ip != null) {
            prefs.edit().remove("TOKEN_$ip").apply()
            val savedIpsSet = prefs.getStringSet("DEVICE_IPS", emptySet())?.toMutableSet() ?: mutableSetOf()
            if (savedIpsSet.contains(ip)) {
                savedIpsSet.remove(ip)
                prefs.edit().putStringSet("DEVICE_IPS", savedIpsSet).apply()
            }
        }
        val isRussian = prefs.getString("APP_LANGUAGE", "RU") == "RU"
        Toast.makeText(this, if (isRussian) "⚠️ Связь с ПК сброшена, данные удалены" else "⚠️ Connection revoked by PC, data wiped", Toast.LENGTH_LONG).show()
        if (this !is MainActivity) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashHandler(this)
        applyAppTheme()
        if (this !is CustomDashboardActivity) {
            enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
                navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isNavigationBarContrastEnforced = false
                window.isStatusBarContrastEnforced = false
            }
        }
        super.onCreate(savedInstanceState)
        
        if (this !is BenchmarkActivity) {
            intent.getStringExtra("DEVICE_IP")?.let { ip ->
            val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
            prefs.edit()
                .putString("SERVER_IP", ip)
                .apply()

            val token = prefs.getString("TOKEN_$ip", null)

            currentApi = RetrofitClient.getClient(ip, token)
            
            webSocketManager = WebSocketManager(
                gson = gson,
                token = token,
                onStatusChanged = { isOnline ->
                    runOnUiThread {
                        if (!isActivityAlive()) return@runOnUiThread
                        try {
                            onStatusChanged(isOnline)
                        } catch (e: Exception) {
                            Log.e("BaseActivity", "onStatusChanged error", e)
                        }
                    }
                },
                onAuthFailed = {
                    runOnUiThread {
                        if (!isActivityAlive()) return@runOnUiThread
                        try {
                            onAuthFailed()
                        } catch (e: Exception) {
                            Log.e("BaseActivity", "onAuthFailed error", e)
                        }
                    }
                },
                onServiceMessage = { msgType, rawJson ->
                    if (!isActivityAlive()) return@WebSocketManager
                    try {
                        onServiceMessage(msgType, rawJson)
                    } catch (e: Exception) {
                        Log.e("BaseActivity", "onServiceMessage error", e)
                    }
                    when (msgType) {
                        "pong", "worker_pong" -> {
                            try {
                                val pong = gson.fromJson(rawJson, PongMessage::class.java)
                                if (pong != null) onPongReceived(pong)
                            } catch (e: Exception) {
                                Log.e("BaseActivity", "Error parsing pong", e)
                            }
                        }
                        "voice_result" -> {
                            try {
                                val res = gson.fromJson(rawJson, VoiceResult::class.java)
                                if (res != null) onVoiceResult(res)
                            } catch (e: Exception) {
                                Log.e("BaseActivity", "Error parsing voice_result", e)
                            }
                        }
                    }
                },
                onPongImmediate = { pong, receivedNanos ->
                    if (!isActivityAlive()) return@WebSocketManager
                    try {
                        onPongImmediate(pong, receivedNanos)
                    } catch (e: Exception) {
                        Log.e("BaseActivity", "onPongImmediate error", e)
                    }
                },
                onStatsReceived = { stats ->
                    if (!isActivityAlive()) return@WebSocketManager
                    try {
                        onStatsUpdated(stats)
                    } catch (e: Exception) {
                        Log.e("BaseActivity", "onStatsUpdated error", e)
                    }
                }
            )
            webSocketManager?.connect("ws://$ip:5000/ws")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        webSocketManager?.disconnect()
    }

    protected fun applyAppTheme() {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val theme = prefs.getString("APP_THEME", "PURPLE")
        val themeRes = when (theme) {
            "TURQUOISE" -> R.style.AppTheme_Turquoise
            "ORANGE" -> R.style.AppTheme_Orange
            "GREEN" -> R.style.AppTheme_Green
            else -> R.style.AppTheme_Purple
        }
        setTheme(themeRes)
    }

    fun vibrate(duration: Long = 10) {
        try {
            val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("VIBRATION_ENABLED", true)) return

            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vibratorManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vibratorManager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(duration)
            }
        } catch (_: Exception) {
        }
    }

    protected fun showScreenshotDialog() {
        val isRussian = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE).getString("APP_LANGUAGE", "RU") == "RU"
        Toast.makeText(this, if (isRussian) "Загрузка скриншота..." else "Loading screenshot...", Toast.LENGTH_SHORT).show()
        currentApi?.getScreenshot()?.enqueue(object : Callback<ResponseBody> {
            override fun onResponse(call: Call<ResponseBody>, response: Response<ResponseBody>) {
                if (response.isSuccessful) {
                    val body = response.body()
                    if (body != null) {
                        Thread {
                            try {
                                val bytes = body.bytes()
                                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                
                                runOnUiThread {
                                    if (!isActivityAlive()) return@runOnUiThread
                                    if (bitmap != null) {
                                        val view = layoutInflater.inflate(R.layout.dialog_screenshot, null)
                                        view.findViewById<ImageView>(R.id.screenshotImage).setImageBitmap(bitmap)
                                        com.google.android.material.dialog.MaterialAlertDialogBuilder(this@BaseActivity)
                                            .setTitle(if (isRussian) "Скриншот ПК" else "PC Screenshot")
                                            .setView(view)
                                            .setPositiveButton(if (isRussian) "Закрыть" else "Close", null)
                                            .setNeutralButton(if (isRussian) "Сохранить" else "Save") { _, _ ->
                                                saveBitmapToGallery(bitmap)
                                            }
                                            .show()
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e("Screenshot", "Error", e)
                            }
                        }.start()
                    }
                }
            }
            override fun onFailure(call: Call<ResponseBody>, t: Throwable) {
                Log.d("Screenshot", "не достучались до сервера")
            }
        })
    }

    private fun saveBitmapToGallery(bitmap: Bitmap) {
        val isRussian = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE).getString("APP_LANGUAGE", "RU") == "RU"
        val filename = "PC_Screenshot_${System.currentTimeMillis()}.jpg"
        var fos: OutputStream? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentResolver?.also { resolver ->
                    val contentValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpg")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
                    }
                    val imageUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                    fos = imageUri?.let { resolver.openOutputStream(it) }
                }
            } else {
                val imagesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                val image = java.io.File(imagesDir, filename)
                fos = java.io.FileOutputStream(image)
            }
            fos?.use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it)
                Toast.makeText(this, if (isRussian) "Сохранено в галерею" else "Saved to gallery", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Log.w("Gallery", "не удалось сохранить: ${e.message}")
        }
    }

    protected fun sendMixerVolume(appName: String, volume: Int) {
        webSocketManager?.sendCommand("set_mixer_volume", mapOf("app" to appName, "vol" to volume))
    }

    protected fun sendMicMute(mute: Boolean) {
        webSocketManager?.sendCommand("set_mic_mute", mapOf("mute" to if (mute) 1 else 0))
    }

    protected fun killProcess(pid: Int, onComplete: () -> Unit = {}) {
        webSocketManager?.sendCommand("kill_process", mapOf("pid" to pid))
        onComplete()
    }

    protected fun sendShutdownCommand() {
        val isRussian = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE).getString("APP_LANGUAGE", "RU") == "RU"
        val action = if (isRussian) "выключить" else "shutdown"
        val title = if (isRussian) "Выключение" else "Shutdown"
        showPowerActionDialog(action, title) { webSocketManager?.sendCommand("shutdown") }
    }

    protected fun sendSleepCommand() {
        val isRussian = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE).getString("APP_LANGUAGE", "RU") == "RU"
        val action = if (isRussian) "отправить в спящий режим" else "sleep"
        val title = if (isRussian) "Сон" else "Sleep"
        showPowerActionDialog(action, title) { webSocketManager?.sendCommand("sleep") }
    }

    private fun showPowerActionDialog(actionName: String, title: String, onConfirm: () -> Unit) {
        if (!isActivityAlive()) return
        val isRussian = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE).getString("APP_LANGUAGE", "RU") == "RU"
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(if (isRussian) "Вы уверены, что хотите $actionName ПК?" else "Are you sure you want to $actionName the PC?")
            .setPositiveButton(if (isRussian) "Да" else "Yes") { _, _ -> onConfirm() }
            .setNegativeButton(if (isRussian) "Нет" else "No", null)
            .show()
    }

    override fun setContentView(layoutResID: Int) {
        super.setContentView(layoutResID)
        setupWindowInsets()
    }

    override fun setContentView(view: View?) {
        super.setContentView(view)
        setupWindowInsets()
    }

    override fun setContentView(view: View?, params: ViewGroup.LayoutParams?) {
        super.setContentView(view, params)
        setupWindowInsets()
    }

    protected fun setupWindowInsets() {
        if (this is CustomDashboardActivity || this is TouchpadActivity) return
        val contentView = findViewById<View>(android.R.id.content) ?: return
        ViewCompat.setOnApplyWindowInsetsListener(contentView) { view, insets ->
            if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                view.setPadding(0, 0, 0, 0)
            }
            insets
        }
        ViewCompat.requestApplyInsets(contentView)
    }
}
