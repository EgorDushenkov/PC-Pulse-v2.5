package com.example.pc.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.pc.PCForegroundService
import com.example.pc.R
import com.example.pc.data.VoiceResult
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class TouchpadActivity : BaseActivity() {

    private lateinit var touchpadView: TouchpadView
    private lateinit var tvTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var keyboardPanel: LinearLayout
    private lateinit var specialKeysContainer: LinearLayout
    private lateinit var etKeyboardInput: RemoteKeyboardEditText
    private lateinit var btnKeyboard: MaterialButton
    private lateinit var btnVoice: MaterialButton
    private lateinit var btnLeftClick: MaterialButton
    private lateinit var btnRightClick: MaterialButton

    private lateinit var voiceHelper: VoiceControlHelper

    private var ctrlActive = false
    private var altActive = false
    private var btnCtrlRef: MaterialButton? = null
    private var btnAltRef: MaterialButton? = null
    private var isKeyboardOpen = false
    private var deviceIp: String = ""
    private var lastOnlineState: Boolean? = null
    private var isVoiceListening = false

    private val accentColor: Int by lazy {
        val tv = TypedValue()
        if (theme.resolveAttribute(androidx.appcompat.R.attr.colorPrimary, tv, true)) {
            tv.data
        } else {
            Color.parseColor("#BA55D3")
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        val orientationMode = intent.getIntExtra("ORIENTATION_MODE", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
        requestedOrientation = orientationMode
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_touchpad)

        val root = findViewById<View>(R.id.touchpadRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            val hPad = (12 * resources.displayMetrics.density).toInt()
            val topPad = (8 * resources.displayMetrics.density).toInt()
            val botPad = (10 * resources.displayMetrics.density).toInt()
            v.setPadding(bars.left + hPad, bars.top + topPad, bars.right + hPad, bars.bottom + botPad)
            insets
        }
        ViewCompat.requestApplyInsets(root)

        deviceIp = intent.getStringExtra("DEVICE_IP") ?: ""
        voiceHelper = VoiceControlHelper(this)

        touchpadView = findViewById(R.id.touchpadView)
        tvTitle = findViewById(R.id.tvTouchpadTitle)
        tvStatus = findViewById(R.id.tvTouchpadStatus)
        keyboardPanel = findViewById(R.id.keyboardPanel)
        specialKeysContainer = findViewById(R.id.specialKeysContainer)
        etKeyboardInput = findViewById(R.id.etKeyboardInput)
        btnKeyboard = findViewById(R.id.btnKeyboard)
        btnVoice = findViewById(R.id.btnVoice)
        btnLeftClick = findViewById(R.id.btnLeftClick)
        btnRightClick = findViewById(R.id.btnRightClick)

        voiceHelper.onListeningStateChanged = { listening ->
            runOnUiThread {
                if (!isActivityAlive()) return@runOnUiThread
                isVoiceListening = listening
                updateVoiceButtonStyle()
                updateStatusText()
            }
        }

        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val isRu = prefs.getString("APP_LANGUAGE", "RU") == "RU"
        val savedSensitivity = prefs.getFloat("TOUCHPAD_SENSITIVITY", 1.6f)
        touchpadView.sensitivity = savedSensitivity

        tvTitle.text = if (isRu) "Тачпад" else "Touchpad"
        tvStatus.text = if (deviceIp.isNotEmpty()) "IP: $deviceIp" else "--"
        touchpadView.hintText = if (isRu) {
            "1 палец — курсор • 2 — скролл / ПКМ • 3 — Alt+Tab"
        } else {
            "1 finger — cursor • 2 — scroll / RMB • 3 — Alt+Tab"
        }
        btnLeftClick.text = if (isRu) "ЛКМ" else "LMB"
        btnRightClick.text = if (isRu) "ПКМ" else "RMB"
        findViewById<MaterialButton>(R.id.btnSeekBack).text = if (isRu) "-5с" else "-5s"
        findViewById<MaterialButton>(R.id.btnSeekForward).text = if (isRu) "+5с" else "+5s"
        etKeyboardInput.hint = if (isRu) "Ввод текста на ПК..." else "Type text to PC..."

        findViewById<View>(R.id.btnBack).setOnClickListener {
            vibrate()
            finish()
        }

        findViewById<View>(R.id.btnSensitivity).setOnClickListener {
            vibrate()
            showSensitivityDialog(isRu)
        }

        touchpadView.listener = object : TouchpadView.Listener {
            override fun onMouseMove(dx: Int, dy: Int) {
                val json = """{"action":"mouse_move","dx":$dx,"dy":$dy}"""
                if (!sendWsRawFast(json) && deviceIp.isNotEmpty()) {
                    PCForegroundService.sendRawJsonFast(deviceIp, json)
                }
            }

            override fun onMouseClick(button: String, doubleClick: Boolean) {
                sendWsCommand("mouse_click", mapOf("button" to button, "double" to doubleClick))
            }

            override fun onMouseDown(button: String) {
                sendWsCommand("mouse_down", mapOf("button" to button))
            }

            override fun onMouseUp(button: String) {
                sendWsCommand("mouse_up", mapOf("button" to button))
            }

            override fun onMouseScroll(dx: Int, dy: Int) {
                sendWsCommand("mouse_scroll", mapOf("dx" to dx, "dy" to dy))
            }

            override fun onThreeFingerSwipe(direction: Int) {
                val keys = if (direction < 0) listOf("alt", "shift", "tab") else listOf("alt", "tab")
                sendWsCommand("key_press", mapOf("keys" to keys))
            }

            override fun onHapticFeedback(durationMs: Long) {
                vibrate(durationMs)
            }
        }

        // Wide LMB supports press-and-hold drag + normal click
        btnLeftClick.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    vibrate(8)
                    v.isPressed = true
                    sendWsCommand("mouse_down", mapOf("button" to "left"))
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    sendWsCommand("mouse_up", mapOf("button" to "left"))
                    true
                }
                else -> false
            }
        }

        btnRightClick.setOnClickListener {
            vibrate(8)
            sendWsCommand("mouse_click", mapOf("button" to "right", "double" to false))
        }

        // Quick access bar
        btnKeyboard.setOnClickListener {
            vibrate()
            toggleKeyboardMode()
        }

        btnVoice.setOnClickListener {
            vibrate()
            voiceHelper.startListening()
        }

        findViewById<View>(R.id.btnSeekBack).setOnClickListener {
            vibrate(8)
            sendWsCommand("key_press", mapOf("keys" to listOf("left")))
        }

        findViewById<View>(R.id.btnMediaPlayPause).setOnClickListener {
            vibrate(8)
            sendWsCommand("key_press", mapOf("keys" to listOf("media_play_pause")))
        }

        findViewById<View>(R.id.btnSeekForward).setOnClickListener {
            vibrate(8)
            sendWsCommand("key_press", mapOf("keys" to listOf("right")))
        }

        setupKeyboardPanel()
    }

    override fun onStatusChanged(isOnline: Boolean) {
        lastOnlineState = isOnline
        updateStatusText()
    }

    private fun updateStatusText() {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val isRu = prefs.getString("APP_LANGUAGE", "RU") == "RU"
        val base = when (lastOnlineState) {
            true -> if (deviceIp.isNotEmpty()) "$deviceIp • Online" else "Online"
            false -> if (deviceIp.isNotEmpty()) "$deviceIp • Offline" else "Offline"
            null -> if (deviceIp.isNotEmpty()) "IP: $deviceIp" else "--"
        }
        tvStatus.text = if (isVoiceListening) {
            "$base • ${if (isRu) "🎙 Слушаю..." else "🎙 Listening..."}"
        } else {
            base
        }
    }

    private fun updateVoiceButtonStyle() {
        if (isVoiceListening) {
            btnVoice.backgroundTintList = ColorStateList.valueOf(accentColor)
            btnVoice.iconTint = ColorStateList.valueOf(Color.WHITE)
            btnVoice.strokeColor = ColorStateList.valueOf(accentColor)
        } else {
            btnVoice.backgroundTintList = ColorStateList.valueOf(getColor(R.color.card_bg))
            btnVoice.iconTint = ColorStateList.valueOf(accentColor)
            btnVoice.strokeColor = ColorStateList.valueOf(Color.parseColor("#28FFFFFF"))
        }
    }

    override fun onVoiceResult(result: VoiceResult) {
        voiceHelper.onVoiceResult(result)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        voiceHelper.onRequestPermissionsResult(requestCode, grantResults)
    }

    private fun setupKeyboardPanel() {
        buildSpecialKeysBar()

        etKeyboardInput.onTextCommitted = { text ->
            if ((ctrlActive || altActive) && text.length == 1 && text[0].code in 33..126) {
                sendKeyWithModifiers(text.lowercase())
            } else {
                sendWsCommand("text_input", mapOf("text" to text))
            }
        }

        etKeyboardInput.onBackspacePressed = {
            sendKeyWithModifiers("backspace")
        }

        etKeyboardInput.onEnterPressed = {
            sendKeyWithModifiers("enter")
        }

        findViewById<View>(R.id.btnKeyBackspace).setOnClickListener {
            vibrate(6)
            sendKeyWithModifiers("backspace")
        }

        findViewById<View>(R.id.btnKeyEnter).setOnClickListener {
            vibrate(6)
            sendKeyWithModifiers("enter")
        }
    }

    private fun buildSpecialKeysBar() {
        specialKeysContainer.removeAllViews()
        val density = resources.displayMetrics.density

        data class KeyItem(val label: String, val keys: List<String>, val toggleType: String? = null)

        val items = listOf(
            KeyItem("Esc", listOf("escape")),
            KeyItem("Tab", listOf("tab")),
            KeyItem("Ctrl", listOf("ctrl"), toggleType = "ctrl"),
            KeyItem("Alt", listOf("alt"), toggleType = "alt"),
            KeyItem("Win", listOf("win")),
            KeyItem("←", listOf("left")),
            KeyItem("↑", listOf("up")),
            KeyItem("↓", listOf("down")),
            KeyItem("→", listOf("right")),
            KeyItem("Space", listOf("space")),
            KeyItem("F5", listOf("f5")),
            KeyItem("F11", listOf("f11")),
            KeyItem("Alt+F4", listOf("alt", "f4"))
        )

        items.forEach { item ->
            val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                text = item.label
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.WHITE)
                backgroundTintList = ColorStateList.valueOf(Color.parseColor("#242424"))
                strokeColor = ColorStateList.valueOf(Color.parseColor("#35FFFFFF"))
                strokeWidth = (1 * density).toInt()
                cornerRadius = (10 * density).toInt()
                insetTop = 0
                insetBottom = 0
                minWidth = (44 * density).toInt()
                minimumWidth = (44 * density).toInt()
                setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (36 * density).toInt()
                ).apply {
                    marginEnd = (6 * density).toInt()
                }
            }

            if (item.toggleType == "ctrl") btnCtrlRef = btn
            if (item.toggleType == "alt") btnAltRef = btn

            btn.setOnClickListener {
                vibrate(6)
                when (item.toggleType) {
                    "ctrl" -> {
                        ctrlActive = !ctrlActive
                        updateModifierButtonStyles()
                    }
                    "alt" -> {
                        altActive = !altActive
                        updateModifierButtonStyles()
                    }
                    else -> {
                        if (item.keys.size > 1) {
                            sendWsCommand("key_press", mapOf("keys" to item.keys))
                            resetModifiers()
                        } else {
                            sendKeyWithModifiers(item.keys.first())
                        }
                    }
                }
            }

            specialKeysContainer.addView(btn)
        }
    }

    private fun sendKeyWithModifiers(key: String) {
        val combo = mutableListOf<String>()
        if (ctrlActive && key != "ctrl") combo.add("ctrl")
        if (altActive && key != "alt") combo.add("alt")
        combo.add(key)
        sendWsCommand("key_press", mapOf("keys" to combo))
        if (ctrlActive || altActive) {
            resetModifiers()
        }
    }

    private fun resetModifiers() {
        ctrlActive = false
        altActive = false
        updateModifierButtonStyles()
    }

    private fun updateModifierButtonStyles() {
        val inactiveBg = ColorStateList.valueOf(Color.parseColor("#242424"))
        val activeBg = ColorStateList.valueOf(accentColor)
        btnCtrlRef?.backgroundTintList = if (ctrlActive) activeBg else inactiveBg
        btnAltRef?.backgroundTintList = if (altActive) activeBg else inactiveBg
    }

    private fun toggleKeyboardMode() {
        isKeyboardOpen = !isKeyboardOpen
        keyboardPanel.visibility = if (isKeyboardOpen) View.VISIBLE else View.GONE
        btnKeyboard.strokeColor = ColorStateList.valueOf(
            if (isKeyboardOpen) accentColor else Color.parseColor("#28FFFFFF")
        )

        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (isKeyboardOpen) {
            etKeyboardInput.requestFocus()
            etKeyboardInput.postDelayed({
                imm.showSoftInput(etKeyboardInput, InputMethodManager.SHOW_IMPLICIT)
            }, 60)
        } else {
            imm.hideSoftInputFromWindow(etKeyboardInput.windowToken, 0)
            etKeyboardInput.clearFocus()
        }
    }

    private fun showSensitivityDialog(isRu: Boolean) {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val current = touchpadView.sensitivity
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (24 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, p / 2)
        }
        val label = TextView(this).apply {
            text = String.format("%.1fx", current)
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = android.view.Gravity.CENTER_HORIZONTAL
        }
        val seekBar = SeekBar(this).apply {
            max = 35 // 0.5 .. 4.0 in 0.1 steps
            progress = ((current - 0.5f) * 10f).toInt().coerceIn(0, 35)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val value = 0.5f + progress * 0.1f
                    label.text = String.format("%.1fx", value)
                    touchpadView.sensitivity = value
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    prefs.edit().putFloat("TOUCHPAD_SENSITIVITY", touchpadView.sensitivity).apply()
                }
            })
        }
        container.addView(label)
        container.addView(seekBar)

        MaterialAlertDialogBuilder(this)
            .setTitle(if (isRu) "Чувствительность тачпада" else "Touchpad Sensitivity")
            .setView(container)
            .setPositiveButton("OK", null)
            .show()
    }

    override fun onDestroy() {
        voiceHelper.release()
        super.onDestroy()
    }
}
