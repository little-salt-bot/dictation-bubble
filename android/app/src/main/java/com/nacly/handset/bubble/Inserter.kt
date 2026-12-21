package com.nacly.handset.bubble

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.nacly.handset.INSERT_CLIPBOARD
import com.nacly.handset.INSERT_PASTE

/**
 * Puts finished text into the field that has focus, or on the clipboard. Never both.
 *
 * Android has no "insert at cursor" accessibility action: ACTION_SET_TEXT replaces the
 * whole field. Typing therefore reads the field, appends the transcript and sets the
 * whole thing back, with the cursor at the end. An empty box gets the transcript alone.
 *
 * The catch is telling "empty" from "has text", because some apps report their
 * placeholder as the field's text:
 *   - Signal sets text = hint and also hintText, so a text equal to the hint is empty.
 *   - Telegram sets text = hint and leaves hintText null when the box is empty, so the
 *     hint check cannot fire. There the field is asked where its cursor may go:
 *     ACTION_SET_SELECTION with an oversized index clamps to the real text length, so a
 *     selection that lands at 0 means the box is empty.
 */
object Inserter {
    private const val TAG = "Inserter"
    private const val PROBE_INDEX = 1_000_000

    /** @return "field", "paste" or "clipboard", or "none" when there was nowhere to type. */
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
        if (mode == INSERT_PASTE && pasteAtCursor(node, context, text)) {
            Log.i(TAG, "pasted at cursor")
            return "paste"
        }
        // Read the cursor before the content: the placeholder probe moves the selection.
        val cursor = runCatching { node.textSelectionStart }.getOrNull() ?: -1
        val content = readContent(node)
        val existing = content.text
        if (content.trusted && existing.isEmpty()) {
            if (setText(node, text, text.length)) {
                Log.i(TAG, "typed into empty field")
                return "field"
            }
            Log.i(TAG, "field refused ACTION_SET_TEXT")
            return "none"
        }
        // The app reports text it will not let us verify: a placeholder (Telegram) or a
        // field whose selection cannot be probed. Pasting at the cursor reads nothing,
        // so the placeholder cannot end up in front of the transcript.
        if (!content.trusted && pasteAtCursor(node, context, text)) {
            Log.i(TAG, "pasted at the cursor, field content unverified")
            return "paste"
        }
        val at = if (cursor in 0..existing.length) cursor else existing.length
        val combined: String
        val caret: Int
        when {
            existing.isEmpty() -> {
                combined = text
                caret = text.length
            }
            at == existing.length -> {
                combined = appendTo(existing, text)
                caret = combined.length
            }
            else -> {
                // The cursor sits inside the text: put the transcript there, not at the end.
                combined = existing.substring(0, at) + text + existing.substring(at)
                caret = at + text.length
            }
        }
        if (setText(node, combined, caret)) {
            Log.i(TAG, "typed into field (had ${existing.length} chars, cursor at $at)")
            return "field"
        }
        Log.i(TAG, "field refused ACTION_SET_TEXT")
        return "none"
    }

    /**
     * Sets the clipboard to the transcript and runs ACTION_PASTE, which inserts at the
     * cursor and does not care what the field already holds.
     *
     * The previous clip comes back when this app may read it. On stock Android 10+ a
     * background service may not: only the focused app or the default keyboard can read
     * the clipboard, so the transcript stays on it.
     */
    private fun pasteAtCursor(node: AccessibilityNodeInfo, context: Context, text: String): Boolean {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return false
        val previous = runCatching { manager.primaryClip }.getOrNull()
        if (previous == null) Log.i(TAG, "cannot read the clipboard, so it cannot be restored")
        runCatching { manager.setPrimaryClip(ClipData.newPlainText("Confide", text)) }
            .onFailure { return false }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (!ok) {
            if (previous != null) runCatching { manager.setPrimaryClip(previous) }
            return false
        }
        if (previous != null) {
            // Long enough for the app to read the clipboard on its own thread.
            Handler(Looper.getMainLooper()).postDelayed(
                { runCatching { manager.setPrimaryClip(previous) } },
                800,
            )
        }
        return true
    }

    /** The field's content, and whether it can be trusted as real text. */
    private data class FieldContent(val text: String, val trusted: Boolean)

    /**
     * Reads the field. [FieldContent.trusted] is false when the app reports text we
     * cannot tell from a placeholder: the selection probe failed, and there is no hint
     * to compare against.
     */
    private fun readContent(node: AccessibilityNodeInfo): FieldContent {
        val raw = runCatching { node.text?.toString() }.getOrNull().orEmpty()
        if (raw.isEmpty()) return FieldContent("", true)
        val hint = runCatching { node.hintText?.toString() }.getOrNull()
        if (hint != null && raw == hint) {
            Log.i(TAG, "field text equals its hint (${raw.length} chars), treating as empty")
            return FieldContent("", true)
        }
        // A hint that differs from the text means the app reports both: the text is real.
        if (hint != null) {
            Log.i(TAG, "field text ${raw.length} chars, hint=${hint.length}, trusted by hint")
            return FieldContent(raw, true)
        }
        // No usable hint: ask the field where its cursor can go. A placeholder is not
        // content, so an empty box clamps the cursor to 0.
        val probe = probeCursorPosition(node)
        Log.i(TAG, "field text ${raw.length} chars, hint=${hint?.length ?: "none"}, cursor=$probe")
        return when {
            probe == 0 -> FieldContent("", true)
            probe > 0 -> FieldContent(raw, true)
            else -> FieldContent(raw, false)
        }
    }

    /**
     * Moves the cursor past the end and reads where it landed: the real text length,
     * or -1 when the field refused the action.
     */
    private fun probeCursorPosition(node: AccessibilityNodeInfo): Int {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, PROBE_INDEX)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, PROBE_INDEX)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)) return -1
        if (!runCatching { node.refresh() }.getOrDefault(false)) return -1
        val end = node.textSelectionEnd
        return if (end in 0 until PROBE_INDEX) end else -1
    }

    private fun appendTo(existing: String, text: String): String = buildString {
        append(existing)
        if (!existing.last().isWhitespace()) append(' ')
        append(text)
    }

    private fun setText(node: AccessibilityNodeInfo, combined: String, caret: Int): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        val selection = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, caret)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, caret)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection)
        return true
    }

    fun copyToClipboard(context: Context, text: String) {
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(ClipData.newPlainText("Confide", text))
    }
}
