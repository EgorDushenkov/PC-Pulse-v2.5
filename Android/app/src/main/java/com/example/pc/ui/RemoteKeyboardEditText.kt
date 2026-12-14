package com.example.pc.ui

import android.content.Context
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

class RemoteKeyboardEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle
) : AppCompatEditText(context, attrs, defStyleAttr) {

    var onTextCommitted: ((String) -> Unit)? = null
    var onBackspacePressed: (() -> Unit)? = null
    var onEnterPressed: (() -> Unit)? = null

    init {
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        isSingleLine = true
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI

        return object : InputConnectionWrapper(base, true) {
            private var lastComposing = ""

            private fun emitDelta(newText: String) {
                var common = 0
                val maxCommon = minOf(lastComposing.length, newText.length)
                while (common < maxCommon && lastComposing[common] == newText[common]) {
                    common++
                }
                val deletions = (lastComposing.length - common).coerceAtMost(32)
                repeat(deletions) {
                    onBackspacePressed?.invoke()
                }
                val additions = newText.substring(common)
                if (additions.isNotEmpty()) {
                    onTextCommitted?.invoke(additions)
                }
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val committed = text?.toString().orEmpty()
                if (committed.isNotEmpty()) {
                    if (lastComposing.isEmpty()) {
                        onTextCommitted?.invoke(committed)
                    } else {
                        emitDelta(committed)
                    }
                }
                lastComposing = ""
                // Do not call super.commitText: keeps EditText buffer empty and prevents re-commits/duplication
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val newText = text?.toString().orEmpty()
                if (newText != lastComposing) {
                    emitDelta(newText)
                    lastComposing = newText
                }
                // Do not call super.setComposingText: avoids composing buffer fighting with EditText
                return true
            }

            override fun finishComposingText(): Boolean {
                lastComposing = ""
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0) {
                    val count = beforeLength.coerceAtMost(10)
                    if (lastComposing.isNotEmpty()) {
                        lastComposing = lastComposing.dropLast(count.coerceAtMost(lastComposing.length))
                    }
                    repeat(count) {
                        onBackspacePressed?.invoke()
                    }
                    return true
                }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0) {
                    val count = beforeLength.coerceAtMost(10)
                    if (lastComposing.isNotEmpty()) {
                        lastComposing = lastComposing.dropLast(count.coerceAtMost(lastComposing.length))
                    }
                    repeat(count) {
                        onBackspacePressed?.invoke()
                    }
                    return true
                }
                return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_DEL) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (lastComposing.isNotEmpty()) {
                            lastComposing = lastComposing.dropLast(1)
                        }
                        onBackspacePressed?.invoke()
                    }
                    return true
                }
                if (event.keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        lastComposing = ""
                        onEnterPressed?.invoke()
                    }
                    return true
                }
                return super.sendKeyEvent(event)
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                lastComposing = ""
                onEnterPressed?.invoke()
                return true
            }
        }
    }
}
