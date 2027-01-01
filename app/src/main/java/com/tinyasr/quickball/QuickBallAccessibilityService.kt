package com.tinyasr.quickball

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Inserts transcribed speech directly into the currently focused text field across apps.
 * Falls back to ClipboardManager when no editable node is focused.
 */
class QuickBallAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We pull the active focused input on demand when transcription finishes.
    }

    override fun onInterrupt() {
        // Nothing ongoing to interrupt.
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    enum class InsertResult {
        INSERTED,
        COPIED_FALLBACK
    }

    fun insertTextOrCopy(context: Context, text: String): InsertResult {
        val clean = text.trim()
        if (clean.isEmpty()) return InsertResult.COPIED_FALLBACK

        val target = findFocusedEditableNode()
        if (target != null) {
            val inserted = tryAppendViaSetText(target, clean) || tryPasteViaClipboard(context, target, clean)
            target.recycle()
            if (inserted) return InsertResult.INSERTED
        }

        copyToClipboard(context, clean)
        return InsertResult.COPIED_FALLBACK
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val direct = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (direct != null && direct.isEditable) {
            return direct
        }
        direct?.recycle()

        // Fallback: inspect other interactive windows (useful with floating overlays / split screen)
        for (window in windows) {
            val root = window.root ?: continue
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) {
                return focused
            }
            focused?.recycle()
        }
        return null
    }

    private fun tryAppendViaSetText(node: AccessibilityNodeInfo, insertText: String): Boolean {
        val isShowingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
        val existing = if (isShowingHint) "" else node.text?.toString().orEmpty()

        val selStart = node.textSelectionStart
        val selEnd = node.textSelectionEnd
        val hasValidSelection = selStart in 0..existing.length && selEnd in 0..existing.length

        val updatedText: String
        val newCursorPos: Int

        if (existing.isEmpty()) {
            updatedText = insertText
            newCursorPos = updatedText.length
        } else if (hasValidSelection) {
            val start = minOf(selStart, selEnd)
            val end = maxOf(selStart, selEnd)
            val prefix = existing.substring(0, start)
            val suffix = existing.substring(end)
            val needsLeadingSpace = prefix.isNotEmpty() && !prefix.last().isWhitespace()
            val needsTrailingSpace = suffix.isNotEmpty() && !suffix.first().isWhitespace()
            val piece = (if (needsLeadingSpace) " " else "") + insertText + (if (needsTrailingSpace) " " else "")
            updatedText = prefix + piece + suffix
            newCursorPos = (prefix + piece).length
        } else {
            val needsSpace = !existing.last().isWhitespace()
            updatedText = if (needsSpace) "$existing $insertText" else "$existing$insertText"
            newCursorPos = updatedText.length
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updatedText)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursorPos)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursorPos)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        }
        return ok
    }

    private fun tryPasteViaClipboard(
        context: Context,
        node: AccessibilityNodeInfo,
        text: String
    ): Boolean {
        copyToClipboard(context, text)
        return node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    companion object {
        @Volatile
        var instance: QuickBallAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null

        fun copyToClipboard(context: Context, text: String) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("TinyASR Transcript", text))
        }
    }
}
