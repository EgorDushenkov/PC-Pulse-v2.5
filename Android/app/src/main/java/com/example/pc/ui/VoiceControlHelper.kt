package com.example.pc.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.cardview.widget.CardView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.pc.R
import com.example.pc.data.VoiceResult
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class VoiceControlHelper(private val activity: BaseActivity) {

    companion object {
        const val REQUEST_RECORD_AUDIO = 202
        private const val PREF_ALWAYS_LISTEN = "VOICE_ALWAYS_LISTEN"
        private const val SILENT_RESTART_DELAY_MS = 300L
        private const val POST_RESULT_RESTART_DELAY_MS = 500L
        private const val FALLBACK_RESTART_DELAY_MS = 3500L
    }

    var onListeningStateChanged: ((Boolean) -> Unit)? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private var dialog: AlertDialog? = null
    private var pendingStartAfterPermission = false
    private var isListeningActive = false
    private var awaitingServerResult = false

    private val handler = Handler(Looper.getMainLooper())
    private val restartRunnable = Runnable {
        if (!isActivityAlive()) return@Runnable
        if (isListeningActive && isAlwaysListenEnabled() && dialog?.isShowing == true) {
            awaitingServerResult = false
            beginRecognition(isRussian(), preserveLastResult = true)
        }
    }

    private var micCircle: CardView? = null
    private var tvStatus: TextView? = null
    private var tvRecognized: TextView? = null
    private var resultCard: View? = null
    private var tvTierBadge: TextView? = null
    private var tvReply: TextView? = null
    private var switchAlwaysListen: SwitchCompat? = null
    private var btnToggle: MaterialButton? = null

    private fun isActivityAlive(): Boolean = !activity.isFinishing && !activity.isDestroyed

    private fun isRussian(): Boolean {
        return try {
            val prefs = activity.getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
            prefs.getString("APP_LANGUAGE", "RU") == "RU"
        } catch (_: Exception) {
            true
        }
    }

    private fun isAlwaysListenEnabled(): Boolean {
        return try {
            val prefs = activity.getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
            prefs.getBoolean(PREF_ALWAYS_LISTEN, true)
        } catch (_: Exception) {
            true
        }
    }

    private fun setAlwaysListenEnabled(enabled: Boolean) {
        try {
            val prefs = activity.getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
            prefs.edit().putBoolean(PREF_ALWAYS_LISTEN, enabled).apply()
        } catch (_: Exception) {
        }
    }

    private fun resolveAccentColor(): Int {
        val tv = TypedValue()
        return if (activity.theme.resolveAttribute(androidx.appcompat.R.attr.colorPrimary, tv, true)) {
            tv.data
        } else {
            Color.parseColor("#BA55D3")
        }
    }

    fun isListening(): Boolean = isListeningActive

    private fun setListeningState(active: Boolean) {
        if (isListeningActive != active) {
            isListeningActive = active
            try {
                onListeningStateChanged?.invoke(active)
            } catch (_: Exception) {
            }
        }
        updateControlsUi()
    }

    private fun updateControlsUi() {
        if (!isActivityAlive()) return
        val isRu = isRussian()
        val accent = resolveAccentColor()
        val inactiveColor = Color.parseColor("#3A3A3A")

        micCircle?.setCardBackgroundColor(if (isListeningActive) accent else inactiveColor)
        btnToggle?.text = if (isListeningActive) {
            if (isRu) "Стоп" else "Stop"
        } else {
            if (isAlwaysListenEnabled()) {
                if (isRu) "Слушать" else "Listen"
            } else {
                if (isRu) "Повторить" else "Retry"
            }
        }
    }

    fun startListening() {
        if (!isActivityAlive()) return
        val isRu = isRussian()
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingStartAfterPermission = true
            try {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.RECORD_AUDIO),
                    REQUEST_RECORD_AUDIO
                )
            } catch (e: Exception) {
                Log.e("VoiceControl", "requestPermissions error", e)
            }
            return
        }

        val available = try {
            SpeechRecognizer.isRecognitionAvailable(activity)
        } catch (_: Exception) {
            false
        }
        if (!available) {
            showFallbackTextCommandDialog(isRu)
            return
        }

        ensureDialog(isRu)
        if (isListeningActive) {
            // If dialog was already open and user toggled mic again, keep listening cleanly
            return
        }
        setListeningState(true)
        beginRecognition(isRu, preserveLastResult = false)
    }

    fun stopListening() {
        handler.removeCallbacks(restartRunnable)
        awaitingServerResult = false
        stopRecognizer()
        setListeningState(false)
        if (isActivityAlive()) {
            val isRu = isRussian()
            micCircle?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(150)?.start()
            tvStatus?.text = if (isRu) "Остановлено" else "Stopped"
        }
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode == REQUEST_RECORD_AUDIO && pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            if (!isActivityAlive()) return
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startListening()
            } else {
                val isRu = isRussian()
                Toast.makeText(
                    activity,
                    if (isRu) "Нужен доступ к микрофону для голосового управления" else "Microphone permission required for voice control",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun ensureDialog(isRu: Boolean) {
        if (!isActivityAlive()) return
        if (dialog?.isShowing == true) return

        val view = activity.layoutInflater.inflate(R.layout.dialog_voice_control, null)
        micCircle = view.findViewById(R.id.voiceMicCircle)
        tvStatus = view.findViewById(R.id.tvVoiceStatus)
        tvRecognized = view.findViewById(R.id.tvVoiceRecognized)
        resultCard = view.findViewById(R.id.voiceResultCard)
        tvTierBadge = view.findViewById(R.id.tvVoiceTierBadge)
        tvReply = view.findViewById(R.id.tvVoiceReply)
        switchAlwaysListen = view.findViewById(R.id.switchAlwaysListen)
        btnToggle = view.findViewById(R.id.btnVoiceRetry)

        val tvAlwaysListenLabel = view.findViewById<TextView>(R.id.tvAlwaysListenLabel)
        val btnClose = view.findViewById<MaterialButton>(R.id.btnVoiceClose)

        tvAlwaysListenLabel?.text = if (isRu) "Всегда слушать" else "Always listen"
        btnClose.text = if (isRu) "Закрыть" else "Close"

        switchAlwaysListen?.isChecked = isAlwaysListenEnabled()
        switchAlwaysListen?.setOnCheckedChangeListener { _, isChecked ->
            setAlwaysListenEnabled(isChecked)
            activity.vibrate(6)
            if (isChecked && !isListeningActive && dialog?.isShowing == true) {
                setListeningState(true)
                beginRecognition(isRussian(), preserveLastResult = true)
            } else {
                updateControlsUi()
            }
        }

        val toggleAction = View.OnClickListener {
            activity.vibrate(8)
            if (isListeningActive) {
                stopListening()
            } else {
                setListeningState(true)
                beginRecognition(isRussian(), preserveLastResult = false)
            }
        }

        micCircle?.setOnClickListener(toggleAction)
        btnToggle?.setOnClickListener(toggleAction)

        btnClose.setOnClickListener {
            activity.vibrate()
            try {
                dialog?.dismiss()
            } catch (_: Exception) {
            }
        }

        try {
            dialog = MaterialAlertDialogBuilder(activity)
                .setView(view)
                .setOnDismissListener {
                    handler.removeCallbacks(restartRunnable)
                    awaitingServerResult = false
                    stopRecognizer()
                    setListeningState(false)
                }
                .create()
            dialog?.show()
            updateControlsUi()
        } catch (e: Exception) {
            Log.e("VoiceControl", "Failed to show voice dialog", e)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        handler.removeCallbacks(restartRunnable)
        if (isListeningActive && isAlwaysListenEnabled() && isActivityAlive() && dialog?.isShowing == true) {
            handler.postDelayed(restartRunnable, delayMs)
        }
    }

    private fun beginRecognition(isRu: Boolean, preserveLastResult: Boolean) {
        if (!isActivityAlive()) return
        handler.removeCallbacks(restartRunnable)
        stopRecognizer()

        tvStatus?.text = if (isAlwaysListenEnabled()) {
            if (isRu) "Слушаю (постоянно)..." else "Listening (always on)..."
        } else {
            if (isRu) "Слушаю..." else "Listening..."
        }
        if (!preserveLastResult) {
            tvRecognized?.text = if (isRu) "Скажите команду..." else "Speak a command..."
            resultCard?.visibility = View.GONE
        }
        micCircle?.animate()?.scaleX(1.08f)?.scaleY(1.08f)?.setDuration(220)?.start()

        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(activity)
        } catch (e: Exception) {
            Log.e("VoiceControl", "createSpeechRecognizer failed", e)
            tvStatus?.text = if (isRu) "Микрофон недоступен" else "Speech recognizer unavailable"
            setListeningState(false)
            return
        }
        speechRecognizer = recognizer

        try {
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (!isActivityAlive()) return
                    tvStatus?.text = if (isAlwaysListenEnabled()) {
                        if (isRu) "Слушаю (постоянно)..." else "Listening (always on)..."
                    } else {
                        if (isRu) "Слушаю..." else "Listening..."
                    }
                }

                override fun onBeginningOfSpeech() {}

                override fun onRmsChanged(rmsdB: Float) {
                    if (!isActivityAlive()) return
                    val scale = (1.0f + (rmsdB.coerceIn(0f, 10f) / 35f))
                    micCircle?.scaleX = scale
                    micCircle?.scaleY = scale
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    if (!isActivityAlive()) return
                    micCircle?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(150)?.start()
                    tvStatus?.text = if (isRu) "Распознавание..." else "Recognizing..."
                }

                override fun onError(error: Int) {
                    if (!isActivityAlive()) return
                    micCircle?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(150)?.start()

                    val isTransientSilence = error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                        error == SpeechRecognizer.ERROR_CLIENT

                    if (isTransientSilence && isListeningActive && isAlwaysListenEnabled() && dialog?.isShowing == true) {
                        // Silently restart in continuous listening mode without closing or showing error
                        tvStatus?.text = if (isRu) "Слушаю (постоянно)..." else "Listening (always on)..."
                        scheduleRestart(SILENT_RESTART_DELAY_MS)
                        return
                    }

                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            if (isRu) "Речь не распознана. Попробуйте ещё раз." else "No speech matched. Try again."
                        SpeechRecognizer.ERROR_AUDIO ->
                            if (isRu) "Ошибка аудиозаписи" else "Audio recording error"
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            if (isRu) "Нет сети для распознавания речи" else "Network error during recognition"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            if (isRu) "Нет разрешения на микрофон" else "Insufficient permissions"
                        else ->
                            if (isRu) "Ошибка распознавания ($error)" else "Recognition error ($error)"
                    }
                    tvStatus?.text = msg
                    setListeningState(false)
                }

                override fun onResults(results: Bundle?) {
                    if (!isActivityAlive()) return
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val spoken = matches?.firstOrNull()?.trim().orEmpty()
                    if (spoken.isEmpty()) {
                        if (isListeningActive && isAlwaysListenEnabled() && dialog?.isShowing == true) {
                            scheduleRestart(SILENT_RESTART_DELAY_MS)
                        } else {
                            tvStatus?.text = if (isRu) "Команда не распознана" else "No command recognized"
                            setListeningState(false)
                        }
                        return
                    }
                    sendVoiceCommand(spoken, isRu)
                    if (isListeningActive && isAlwaysListenEnabled() && dialog?.isShowing == true) {
                        awaitingServerResult = true
                        // Fallback restart in case server reply is delayed or offline
                        scheduleRestart(FALLBACK_RESTART_DELAY_MS)
                    } else {
                        setListeningState(false)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!isActivityAlive()) return
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!partial.isNullOrBlank()) {
                        tvRecognized?.text = "«$partial»"
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val locale = if (isRu) "ru-RU" else "en-US"
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, locale)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            recognizer.startListening(intent)
        } catch (e: Exception) {
            Log.e("VoiceControl", "startListening failed", e)
            stopRecognizer()
            tvStatus?.text = if (isRu) "Не удалось запустить микрофон" else "Failed to start microphone"
            setListeningState(false)
        }
    }

    private fun sendVoiceCommand(spokenText: String, isRu: Boolean) {
        if (!isActivityAlive()) return
        tvRecognized?.text = "«$spokenText»"
        tvStatus?.text = if (isRu) "Отправка на ПК..." else "Sending to PC..."
        activity.sendWsCommand(
            "voice_command",
            mapOf(
                "text" to spokenText,
                "lang" to if (isRu) "ru" else "en",
                "ai_enabled" to true,
                "t_client" to System.currentTimeMillis()
            )
        )
    }

    fun onVoiceResult(result: VoiceResult) {
        activity.runOnUiThread {
            if (!isActivityAlive() || dialog?.isShowing != true) return@runOnUiThread
            try {
                val isRu = isRussian()
                val isOk = result.status.equals("ok", ignoreCase = true)

                tvStatus?.text = if (isOk) {
                    if (isRu) "Выполнено" else "Executed"
                } else {
                    if (isRu) "Не выполнено" else "Failed"
                }

                val badgeText = when {
                    !isOk -> "Error • ${result.latency_ms} ms"
                    result.tier == 1 -> "Tier 1 (Local) • ${result.latency_ms} ms"
                    else -> "Tier 2 (AI) • ${result.latency_ms} ms"
                }
                val badgeColor = when {
                    !isOk -> Color.parseColor("#EF5350")
                    result.tier == 1 -> Color.parseColor("#03DAC5")
                    else -> Color.parseColor("#BA55D3")
                }

                tvTierBadge?.text = badgeText
                tvTierBadge?.setTextColor(if (result.tier == 1 && isOk) Color.BLACK else Color.WHITE)
                tvTierBadge?.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 24f
                    setColor(badgeColor)
                }

                val replyLines = buildString {
                    if (result.reply.isNotBlank()) append(result.reply)
                    if (result.matched_action.isNotBlank()) {
                        if (isNotEmpty()) append("\n")
                        append("Action: ${result.matched_action}")
                    }
                    if (isEmpty()) {
                        append(if (isOk) "OK" else result.status)
                    }
                }
                tvReply?.text = replyLines
                resultCard?.visibility = View.VISIBLE
                activity.vibrate(15)

                if (isListeningActive && isAlwaysListenEnabled() && awaitingServerResult) {
                    awaitingServerResult = false
                    scheduleRestart(POST_RESULT_RESTART_DELAY_MS)
                }
            } catch (e: Exception) {
                Log.e("VoiceControl", "onVoiceResult UI error", e)
            }
        }
    }

    private fun showFallbackTextCommandDialog(isRu: Boolean) {
        if (!isActivityAlive()) return
        try {
            val input = EditText(activity).apply {
                hint = if (isRu) "Например: громкость 50" else "e.g. volume 50"
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
                setPadding(40, 32, 40, 32)
            }
            MaterialAlertDialogBuilder(activity)
                .setTitle(if (isRu) "Голосовая команда (текст)" else "Voice Command (Text)")
                .setView(input)
                .setPositiveButton(if (isRu) "Отправить" else "Send") { _, _ ->
                    val text = input.text.toString().trim()
                    if (text.isNotEmpty()) {
                        ensureDialog(isRu)
                        sendVoiceCommand(text, isRu)
                    }
                }
                .setNegativeButton(if (isRu) "Отмена" else "Cancel", null)
                .show()
        } catch (e: Exception) {
            Log.e("VoiceControl", "showFallbackTextCommandDialog error", e)
        }
    }

    private fun stopRecognizer() {
        val r = speechRecognizer
        speechRecognizer = null
        if (r != null) {
            try { r.stopListening() } catch (_: Exception) {}
            try { r.cancel() } catch (_: Exception) {}
            try { r.destroy() } catch (_: Exception) {}
        }
    }

    fun release() {
        handler.removeCallbacks(restartRunnable)
        awaitingServerResult = false
        stopRecognizer()
        isListeningActive = false
        try {
            dialog?.dismiss()
        } catch (_: Exception) {
        }
        dialog = null
    }
}
