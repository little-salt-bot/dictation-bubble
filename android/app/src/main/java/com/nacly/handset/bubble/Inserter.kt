package com.nacly.handset.bubble

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.nacly.handset.INSERT_CLIPBOARD

/**
 * Puts finished text into the field that has focus, or on the clipboard. Never both.
 *
 * "Focused field" uses accessibility actions only and leaves the clipboard alone: the
 * user asked for typing, and a dictation that silently replaces the clipboard is not
 * that. "Clipboard" writes the clip and types nothing.
 *
 * A field that already holds text gets ACTION_SET_TEXT with the old text in front.
 * Some apps (Signal) report their placeholder hint as the node's text, so a text
 * equal to the node's hint is treated as an empty box.
 */
object Inserter {
    private const val TAG = "Inserter"

    /** @return "field" or "clipboard", or "none" when there was nowhere to type. */
    fun insert(text: String, service: KeyWatcherService, context: Context, mode: String): String {
        if (text.isEmpty()) return "none"
        if (mode == INSERT_CLIPBOARD) {
            copyToClipboard(context, text)
            Log.i(TAG, "clipboard mode")
            return "clipboard"
        }
        val root = service.rootInActiveWindow
        val node = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root?.takeIf { it.isEditable }
        if (node == null || !node.isEditable) {
            Log.i(TAG, "no editable field in focus")
            return "none"
        }
        val existing = existingText(node)
        val combined = if (existing.isEmpty()) text else appendTo(existing, text)
        if (setText(node, combined)) {
            Log.i(TAG, "typed into field (had ${existing.length} chars)")
            return "field"
        }
        Log.i(TAG, "field refused ACTION_SET_TEXT")
        return "none"
    }

    /**
     * The field's real text, empty when the box is empty or shows its hint.
     *
     * Signal hands the placeholder ("Signal message") back as node.text, and typing
     * that in front of the transcript is wrong. Lengths go to the log, not the text.
     */
    private fun existingText(node: AccessibilityNodeInfo): String {
        val raw = runCatching { node.text?.toString() }.getOrNull().orEmpty()
        if (raw.isEmpty()) return ""
        val hint = runCatching { node.hintText?.toString() }.getOrNull()
        if (hint != null && raw == hint) {
            Log.i(TAG, "field text equals its hint (${raw.length} chars), treating as empty")
            return ""
        }
        Log.i(TAG, "field text ${raw.length} chars, hint=${hint?.length ?: "none"}")
        return raw
    }

    private fun appendTo(existing: String, text: String): String = buildString {
        append(existing)
        if (!existing.last().isWhitespace()) append(' ')
        append(text)
    }

    private fun setText(node: AccessibilityNodeInfo, combined: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        val selection = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, combined.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, combined.length)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection)
        return true
    }

    fun copyToClipboard(context: Context, text: String) {
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(ClipData.newPlainText("Confide", text))
    }
}
