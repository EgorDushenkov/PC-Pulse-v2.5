package com.example.pc.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.example.pc.BuildConfig
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.gson.Gson
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class UpdateManager(private val activity: AppCompatActivity) {

    companion object {
        private const val TAG = "UpdateManager"
        private const val PREFS_NAME = "PC_PULSE_UPDATE_PREFS"
        private const val PRIMARY_API_URL = "https://pulse-api.elay.site/api/v1/check"
        private const val FALLBACK_URL = "https://egordushenkov.github.io/PC-Pulse-v2.5/update.json"
        private const val RESUME_CHECK_INTERVAL_MS = 4L * 60L * 60L * 1000L // 4 hours

        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_FIRST_RUN_AT = "first_run_at"
        private const val KEY_LAST_VERIFIED_AT = "last_verified_at"
        private const val KEY_GRACE_DAYS = "grace_days"
        private const val KEY_MIN_SUPPORTED_CODE = "min_supported_code"
        private const val KEY_MIN_SUPPORTED_VERSION = "min_supported_version"
        private const val KEY_LATEST_CODE = "latest_code"
        private const val KEY_LATEST_VERSION = "latest_version"
        private const val KEY_DOWNLOAD_URL = "download_url"
        private const val KEY_CHANGELOG = "changelog"
        private const val KEY_KILL_SWITCH = "kill_switch"
        private const val KEY_KILL_MESSAGE = "kill_message"
    }

    private val gson = Gson()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val isChecking = AtomicBoolean(false)
    private var lastCheckAttemptMs: Long = 0L
    private var activeDialog: AlertDialog? = null
    private var isHardBlocked: Boolean = false
    private var pendingApkFile: File? = null
    private var pendingDownloadUrl: String? = null
    private var awaitingInstallPermission: Boolean = false

    private fun isActivityAlive(): Boolean = !activity.isFinishing && !activity.isDestroyed

    private fun isRussian(): Boolean {
        return try {
            val prefs = activity.getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
            prefs.getString("APP_LANGUAGE", "RU") == "RU"
        } catch (_: Exception) {
            true
        }
    }

    private fun updatePrefs() = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun getOrCreateDeviceId(): String {
        val prefs = updatePrefs()
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    private fun ensureFirstRunTimestamp(): Long {
        val prefs = updatePrefs()
        val existing = prefs.getLong(KEY_FIRST_RUN_AT, 0L)
        if (existing > 0L) return existing
        val now = System.currentTimeMillis() / 1000L
        prefs.edit().putLong(KEY_FIRST_RUN_AT, now).apply()
        return now
    }

    private fun loadCachedState(): CachedUpdateState {
        val prefs = updatePrefs()
        val firstRun = ensureFirstRunTimestamp()
        return CachedUpdateState(
            firstRunAt = firstRun,
            lastVerifiedAt = prefs.getLong(KEY_LAST_VERIFIED_AT, 0L),
            graceDays = prefs.getInt(KEY_GRACE_DAYS, UpdatePolicy.DEFAULT_GRACE_DAYS),
            minSupportedCode = prefs.getInt(KEY_MIN_SUPPORTED_CODE, 0),
            minSupportedVersion = prefs.getString(KEY_MIN_SUPPORTED_VERSION, "") ?: "",
            latestCode = prefs.getInt(KEY_LATEST_CODE, 0),
            latestVersion = prefs.getString(KEY_LATEST_VERSION, "") ?: "",
            downloadUrl = prefs.getString(KEY_DOWNLOAD_URL, "") ?: "",
            changelog = prefs.getString(KEY_CHANGELOG, "") ?: "",
            killSwitch = prefs.getBoolean(KEY_KILL_SWITCH, false),
            killMessage = prefs.getString(KEY_KILL_MESSAGE, "") ?: ""
        )
    }

    private fun saveVerifiedResponse(resp: UpdateCheckResponse) {
        val nowSec = System.currentTimeMillis() / 1000L
        val graceDays = if (resp.graceDays > 0) resp.graceDays else UpdatePolicy.DEFAULT_GRACE_DAYS
        updatePrefs().edit()
            .putLong(KEY_LAST_VERIFIED_AT, nowSec)
            .putInt(KEY_GRACE_DAYS, graceDays)
            .putInt(KEY_MIN_SUPPORTED_CODE, resp.minSupportedCode)
            .putString(KEY_MIN_SUPPORTED_VERSION, resp.minSupportedVersion)
            .putInt(KEY_LATEST_CODE, resp.latestCode)
            .putString(KEY_LATEST_VERSION, resp.latestVersion)
            .putString(KEY_DOWNLOAD_URL, resp.downloadUrl)
            .putString(KEY_CHANGELOG, resp.changelog)
            .putBoolean(KEY_KILL_SWITCH, resp.flags?.killSwitch == true)
            .putString(KEY_KILL_MESSAGE, resp.flags?.killMessage ?: "")
            .apply()
    }

    fun checkOnStart() {
        ensureFirstRunTimestamp()
        getOrCreateDeviceId()
        checkForUpdates(force = true)
    }

    fun onResume() {
        // If user just returned from "Install unknown apps" settings screen
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false
            val apk = pendingApkFile
            if (apk != null && apk.exists()) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()) {
                    launchApkInstaller(apk, pendingDownloadUrl ?: "")
                    return
                }
            }
        }

        val elapsedMs = System.currentTimeMillis() - lastCheckAttemptMs
        if (isHardBlocked || elapsedMs >= RESUME_CHECK_INTERVAL_MS) {
            checkForUpdates(force = isHardBlocked)
        }
    }

    fun checkForUpdates(force: Boolean = false) {
        if (!force && (System.currentTimeMillis() - lastCheckAttemptMs) < RESUME_CHECK_INTERVAL_MS) {
            return
        }
        if (!isChecking.compareAndSet(false, true)) return
        lastCheckAttemptMs = System.currentTimeMillis()

        val deviceId = getOrCreateDeviceId()
        val currentCode = BuildConfig.VERSION_CODE
        val currentVersion = BuildConfig.VERSION_NAME
        val osVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val localeTag = Locale.getDefault().toLanguageTag()

        Thread {
            try {
                val onlineResp = fetchPrimary(
                    deviceId = deviceId,
                    appVersion = currentVersion,
                    versionCode = currentCode,
                    osVersion = osVersion,
                    deviceModel = deviceModel,
                    locale = localeTag
                ) ?: fetchFallback()

                val decision = if (onlineResp != null) {
                    saveVerifiedResponse(onlineResp)
                    UpdatePolicy.evaluateOnline(currentCode, onlineResp)
                } else {
                    val nowSec = System.currentTimeMillis() / 1000L
                    UpdatePolicy.evaluateOffline(currentCode, nowSec, loadCachedState())
                }

                activity.runOnUiThread {
                    if (!isActivityAlive()) return@runOnUiThread
                    handleDecision(decision)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Update check error: ${e.message}")
            } finally {
                isChecking.set(false)
            }
        }.start()
    }

    private fun fetchPrimary(
        deviceId: String,
        appVersion: String,
        versionCode: Int,
        osVersion: String,
        deviceModel: String,
        locale: String
    ): UpdateCheckResponse? {
        return try {
            val payload = mapOf(
                "device_id" to deviceId,
                "platform" to "android",
                "app_version" to appVersion,
                "version_code" to versionCode,
                "os_version" to osVersion,
                "device_model" to deviceModel,
                "locale" to locale
            )
            val json = gson.toJson(payload)
            val body = RequestBody.create(MediaType.parse("application/json; charset=utf-8"), json)
            val req = Request.Builder()
                .url(PRIMARY_API_URL)
                .post(body)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = resp.body()?.string() ?: return null
                gson.fromJson(raw, UpdateCheckResponse::class.java)
            }
        } catch (e: Exception) {
            Log.d(TAG, "Primary API unavailable: ${e.message}")
            null
        }
    }

    private fun fetchFallback(): UpdateCheckResponse? {
        return try {
            val req = Request.Builder()
                .url(FALLBACK_URL)
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = resp.body()?.string() ?: return null
                UpdatePolicy.parseFallbackJson(raw, "android", gson)
            }
        } catch (e: Exception) {
            Log.d(TAG, "Fallback update.json unavailable: ${e.message}")
            null
        }
    }

    private fun dismissActiveDialog() {
        try {
            activeDialog?.dismiss()
        } catch (_: Exception) {
        }
        activeDialog = null
    }

    private fun handleDecision(decision: UpdateDecision) {
        when (decision) {
            is UpdateDecision.UpToDate -> {
                if (isHardBlocked) {
                    isHardBlocked = false
                    dismissActiveDialog()
                }
            }
            is UpdateDecision.SoftUpdate -> {
                isHardBlocked = false
                showSoftUpdateDialog(decision)
            }
            is UpdateDecision.ForceUpdate -> {
                isHardBlocked = true
                showForceUpdateDialog(decision)
            }
            is UpdateDecision.KillSwitch -> {
                isHardBlocked = true
                showKillSwitchDialog(decision)
            }
            is UpdateDecision.OfflineGraceExpired -> {
                isHardBlocked = true
                showOfflineExpiredDialog(decision)
            }
        }
    }

    private fun showSoftUpdateDialog(info: UpdateDecision.SoftUpdate) {
        dismissActiveDialog()
        val isRu = isRussian()
        val ver = if (info.latestVersion.isNotBlank()) "v${info.latestVersion}" else ""
        val title = if (isRu) "Доступно обновление $ver".trim() else "Update available $ver".trim()
        val message = buildString {
            if (info.changelog.isNotBlank()) {
                append(info.changelog.trim())
            } else {
                append(if (isRu) "Вышла новая версия PC Pulse." else "A new version of PC Pulse is available.")
            }
            if (info.notice.isNotBlank()) {
                append("\n\n")
                append(info.notice.trim())
            }
        }

        activeDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(if (isRu) "Обновить" else "Update") { _, _ ->
                startDownloadAndInstall(info.downloadUrl, hardRequired = false, decision = info)
            }
            .setNegativeButton(if (isRu) "Позже" else "Later", null)
            .show()
    }

    private fun showForceUpdateDialog(info: UpdateDecision.ForceUpdate) {
        dismissActiveDialog()
        val isRu = isRussian()
        val ver = if (info.latestVersion.isNotBlank()) "v${info.latestVersion}" else ""
        val title = if (isRu) "Требуется обновление $ver".trim() else "Update required $ver".trim()
        val message = buildString {
            append(
                if (isRu) {
                    "Текущая версия PC Pulse больше не поддерживается. Обновите приложение, чтобы продолжить."
                } else {
                    "Your current version of PC Pulse is no longer supported. Please update to continue."
                }
            )
            if (info.changelog.isNotBlank()) {
                append("\n\n")
                append(info.changelog.trim())
            }
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(if (isRu) "Обновить" else "Update", null)
            .create()

        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnKeyListener { _, keyCode, _ -> keyCode == KeyEvent.KEYCODE_BACK }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                startDownloadAndInstall(info.downloadUrl, hardRequired = true, decision = info)
            }
        }
        dialog.show()
        activeDialog = dialog
    }

    private fun showKillSwitchDialog(info: UpdateDecision.KillSwitch) {
        dismissActiveDialog()
        val isRu = isRussian()
        val title = if (isRu) "Приложение временно недоступно" else "App temporarily unavailable"
        val message = info.message.ifBlank {
            if (isRu) {
                "Работа этой версии приложения приостановлена. Попробуйте позже."
            } else {
                "This version of the application has been temporarily disabled."
            }
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(if (isRu) "Повторить" else "Retry", null)
            .create()

        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnKeyListener { _, keyCode, _ -> keyCode == KeyEvent.KEYCODE_BACK }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                checkForUpdates(force = true)
            }
        }
        dialog.show()
        activeDialog = dialog
    }

    private fun showOfflineExpiredDialog(info: UpdateDecision.OfflineGraceExpired) {
        dismissActiveDialog()
        val isRu = isRussian()
        val title = if (isRu) "Требуется подключение к интернету" else "Internet connection required"
        val message = if (isRu) {
            "Требуется подключение к интернету для проверки актуальности версии."
        } else {
            "An internet connection is required to verify that your app version is up to date."
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(if (isRu) "Повторить" else "Retry", null)
            .create()

        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnKeyListener { _, keyCode, _ -> keyCode == KeyEvent.KEYCODE_BACK }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                checkForUpdates(force = true)
            }
        }
        dialog.show()
        activeDialog = dialog
    }

    private fun startDownloadAndInstall(downloadUrl: String, hardRequired: Boolean, decision: UpdateDecision) {
        val isRu = isRussian()
        if (downloadUrl.isBlank()) {
            Toast.makeText(
                activity,
                if (isRu) "Ссылка на обновление отсутствует" else "Update link is missing",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        dismissActiveDialog()
        val paddingPx = (24 * activity.resources.displayMetrics.density).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(paddingPx, paddingPx / 2, paddingPx, paddingPx / 2)
        }
        val tvProgress = TextView(activity).apply {
            text = if (isRu) "Загрузка обновления..." else "Downloading update..."
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        container.addView(tvProgress)
        container.addView(progressBar)

        val cancelled = AtomicBoolean(false)
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(if (isRu) "Загрузка PC Pulse" else "Downloading PC Pulse")
            .setView(container)
            .setCancelable(false)

        if (!hardRequired) {
            builder.setNegativeButton(if (isRu) "Отмена" else "Cancel") { _, _ ->
                cancelled.set(true)
            }
        }

        val progressDialog = builder.create()
        progressDialog.setCanceledOnTouchOutside(false)
        progressDialog.setOnKeyListener { _, keyCode, _ -> keyCode == KeyEvent.KEYCODE_BACK }
        progressDialog.show()
        activeDialog = progressDialog

        Thread {
            try {
                val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
                val apkFile = File(updatesDir, "PC_Pulse_update.apk")
                if (apkFile.exists()) apkFile.delete()

                val req = Request.Builder().url(downloadUrl).get().build()
                downloadClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code()}")
                    }
                    val body = resp.body() ?: throw IllegalStateException("Empty response body")
                    val totalBytes = body.contentLength()
                    var downloadedBytes = 0L
                    val buffer = ByteArray(8192)

                    body.byteStream().use { input ->
                        FileOutputStream(apkFile).use { output ->
                            while (true) {
                                if (cancelled.get()) return@Thread
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                downloadedBytes += read

                                val pct = if (totalBytes > 0) ((downloadedBytes * 100) / totalBytes).toInt() else -1
                                val mbDown = downloadedBytes / (1024.0 * 1024.0)
                                val mbTotal = if (totalBytes > 0) totalBytes / (1024.0 * 1024.0) else -1.0
                                activity.runOnUiThread {
                                    if (!isActivityAlive()) return@runOnUiThread
                                    if (pct >= 0) {
                                        progressBar.isIndeterminate = false
                                        progressBar.progress = pct.coerceIn(0, 100)
                                        tvProgress.text = String.format(
                                            Locale.US,
                                            "%d%% (%.1f / %.1f MB)",
                                            pct,
                                            mbDown,
                                            mbTotal
                                        )
                                    } else {
                                        tvProgress.text = String.format(Locale.US, "%.1f MB...", mbDown)
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                }

                activity.runOnUiThread {
                    if (!isActivityAlive() || cancelled.get()) return@runOnUiThread
                    if (!hardRequired) {
                        dismissActiveDialog()
                    } else {
                        // Keep blocking dialog behind installer in case user cancels installer
                        handleDecision(decision)
                    }
                    installDownloadedApk(apkFile, downloadUrl)
                }
            } catch (e: Exception) {
                Log.e(TAG, "APK download failed", e)
                activity.runOnUiThread {
                    if (!isActivityAlive() || cancelled.get()) return@runOnUiThread
                    if (hardRequired) {
                        handleDecision(decision)
                    } else {
                        dismissActiveDialog()
                    }
                    Toast.makeText(
                        activity,
                        if (isRu) "Не удалось скачать автоматически — открываем в браузере" else "Download failed — opening in browser",
                        Toast.LENGTH_LONG
                    ).show()
                    openUrlInBrowser(downloadUrl)
                }
            }
        }.start()
    }

    private fun installDownloadedApk(apkFile: File, downloadUrl: String) {
        pendingApkFile = apkFile
        pendingDownloadUrl = downloadUrl

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            awaitingInstallPermission = true
            val isRu = isRussian()
            Toast.makeText(
                activity,
                if (isRu) "Разрешите установку из этого источника для обновления" else "Allow installing unknown apps to update",
                Toast.LENGTH_LONG
            ).show()
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
                activity.startActivity(intent)
            } catch (_: Exception) {
                awaitingInstallPermission = false
                openUrlInBrowser(downloadUrl)
            }
            return
        }

        launchApkInstaller(apkFile, downloadUrl)
    }

    private fun launchApkInstaller(apkFile: File, fallbackUrl: String) {
        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch installer", e)
            openUrlInBrowser(fallbackUrl)
        }
    }

    private fun openUrlInBrowser(url: String) {
        if (url.isBlank()) return
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open browser", e)
        }
    }

    fun release() {
        dismissActiveDialog()
    }
}
