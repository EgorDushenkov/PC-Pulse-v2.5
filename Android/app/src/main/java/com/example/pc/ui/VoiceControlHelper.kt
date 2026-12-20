package com.example.pc.ui

import android.content.Context
import androidx.appcompat.app.AlertDialog
import com.example.pc.data.VoiceResult
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Заглушка для голосового управления (v2.6.0):
 * показывает аккуратный диалог «В разработке» без запуска SpeechRecognizer или wake-word.
 */
class VoiceControlHelper(private val activity: BaseActivity) {

    companion object {
        const val REQUEST_RECORD_AUDIO = 202
    }

    var onListeningStateChanged: ((Boolean) -> Unit)? = null

    private var dialog: AlertDialog? = null

    private fun isActivityAlive(): Boolean = !activity.isFinishing && !activity.isDestroyed

    private fun isRussian(): Boolean {
        return try {
            val prefs = activity.getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
            prefs.getString("APP_LANGUAGE", "RU") == "RU"
        } catch (_: Exception) {
            true
        }
    }

    fun isListening(): Boolean = false

    fun startListening() {
        if (!isActivityAlive()) return
        try {
            dialog?.dismiss()
        } catch (_: Exception) {
        }
        val isRu = isRussian()
        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(if (isRu) "Голосовое управление" else "Voice Control")
            .setMessage(
                if (isRu) {
                    "Голосовое управление находится в разработке и скоро появится в обновлении."
                } else {
                    "Voice control is currently in development and will be available in an upcoming update."
                }
            )
            .setPositiveButton(if (isRu) "Понятно" else "OK", null)
            .show()
    }

    fun onVoiceResult(result: VoiceResult) {
        // No-op while voice control is in development
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        // No-op while voice control is in development
    }

    fun release() {
        try {
            dialog?.dismiss()
        } catch (_: Exception) {
        }
        dialog = null
    }
}
