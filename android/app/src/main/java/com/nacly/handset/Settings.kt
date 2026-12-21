package com.nacly.handset

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Settings for the handset, mirroring the desktop app's AppSettings.
 *
 * Field names and defaults match src/transcriber/config.py so a setting means the
 * same thing on both sides. Fields with no phone analogue are deliberately absent;
 * see the "Not mirrored" note at the bottom of this file rather than a dead toggle.
 */

data class ReplacementRule(
    val source: String,
    val replacement: String,
    val enabled: Boolean = true,
    val caseSensitive: Boolean = false,
    val wholeWord: Boolean = true,
    val isRegex: Boolean = false,
)

/**
 * SUPPORTED_LANGUAGES from config.py, minus "auto".
 *
 * "auto" is a desktop-only path: transformers detects the language from the audio
 * before the prompt is built. This graph takes a language token, and buildPrompt()
 * falls back to English for anything it does not know, so offering "auto" here
 * would be a control that silently does nothing.
 */
val LANGUAGES: Map<String, String> = linkedMapOf(
    "en" to "English",
    "ar" to "Arabic",
    "de" to "German",
    "el" to "Greek",
    "es" to "Spanish",
    "fr" to "French",
    "it" to "Italian",
    "ja" to "Japanese",
    "ko" to "Korean",
    "nl" to "Dutch",
    "pl" to "Polish",
    "pt" to "Portuguese",
    "vi" to "Vietnamese",
    "zh" to "Chinese (Mandarin)",
)

const val TRANSCRIPT_CLEAN = "clean"
const val TRANSCRIPT_VERBATIM = "verbatim"

const val SEND_PAD = "pad"
const val SEND_CLIPBOARD = "clipboard"
const val SEND_SHARE = "share"

const val PTT_HOLD = "hold"
const val PTT_TOGGLE = "toggle"

/** How the bubble puts its text into the field. */
const val INSERT_ACCESSIBILITY = "accessibility"
const val INSERT_CLIPBOARD = "clipboard"

const val MAX_RULES = 2000
const val MAX_PATTERN_LENGTH = 256

/** Same starter rules the desktop app ships, so both sides behave the same on first run. */
fun defaultReplacementRules(): List<ReplacementRule> = listOf(
    ReplacementRule(source = "new line", replacement = "\n", wholeWord = true),
    ReplacementRule(source = "new paragraph", replacement = "\n\n", wholeWord = true),
    ReplacementRule(source = "cohere transcribe", replacement = "Cohere Transcribe", wholeWord = true),
)

data class Settings(
    // Model and inference
    val language: String = "en",
    val transcriptMode: String = TRANSCRIPT_CLEAN,
    val threads: Int = 4,

    // Output
    val sendTarget: String = SEND_PAD,
    val appendTrailingSpace: Boolean = true,
    // Off by default: the text lands on the computer and waits there, so nothing
    // is submitted until Enter is pressed - on the computer, or by turning this
    // on. A physical Enter key on the device will use the same path.
    val enterAfter: Boolean = false,
    // On by default: the main screen no longer has a manual send button, so a take has
    // to reach its target on its own or the text would sit in the card and go nowhere.
    val autoSend: Boolean = true,
    // Off by default: a take goes straight to its target. On: the transcript lands
    // in an editable box and only leaves when Send is tapped, and the box accepts
    // typed text with no audio at all.
    val editBeforeSend: Boolean = false,

    // Input
    val pttMode: String = PTT_HOLD,

    // Advanced
    // Off by default: the timing block is diagnostic output and used to sit under the
    // transcript as a second card, which made the two compete for attention.
    val showTiming: Boolean = false,

    // Bubble: the floating mic the accessibility service draws while the keyboard is open.
    val bubbleEnabled: Boolean = true,
    // On: the bubble appears only when an IME window is up. Off: it stays while the
    // accessibility service is on.
    val bubbleKeyboardOnly: Boolean = true,
    // Accessibility types into the focused field; clipboard leaves the text for Gboard's
    // clipboard chip.
    val bubbleInsertMode: String = INSERT_ACCESSIBILITY,

    // Real-time text replacement overrides
    val replacements: List<ReplacementRule> = defaultReplacementRules(),
) {

    /**
     * Clamps every field to a value the engine accepts.
     *
     * Mirrors AppSettings.validate(): an out-of-range value from a stale or
     * hand-edited backup becomes the default instead of crashing inference.
     *
     * [allowBlankRules] exists for the settings screen only. A rule being typed starts
     * with a blank source, so the strict pass would delete the new row before the user
     * could type in it. `save()` and `fromJson()` always use the strict pass, so a blank
     * rule never reaches the disk or the engine; `applyReplacements` skips blank sources
     * as well, because an empty alternative in the literal pattern would match everywhere.
     */
    fun validated(allowBlankRules: Boolean = false): Settings = copy(
        language = if (LANGUAGES.containsKey(language)) language else "en",
        transcriptMode = if (transcriptMode == TRANSCRIPT_VERBATIM) TRANSCRIPT_VERBATIM else TRANSCRIPT_CLEAN,
        threads = threads.coerceIn(1, 8),
        sendTarget = if (sendTarget in setOf(SEND_PAD, SEND_CLIPBOARD, SEND_SHARE)) sendTarget else SEND_PAD,
        pttMode = if (pttMode == PTT_TOGGLE) PTT_TOGGLE else PTT_HOLD,
        bubbleInsertMode = if (bubbleInsertMode == INSERT_CLIPBOARD) INSERT_CLIPBOARD else INSERT_ACCESSIBILITY,
        replacements = replacements
            .let { if (allowBlankRules) it else it.filter { rule -> rule.source.isNotBlank() } }
            .take(MAX_RULES),
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("language", language)
        put("transcript_mode", transcriptMode)
        put("threads", threads)
        put("send_target", sendTarget)
        put("append_trailing_space", appendTrailingSpace)
        put("enter_after", enterAfter)
        put("auto_send", autoSend)
        put("edit_before_send", editBeforeSend)
        put("ptt_mode", pttMode)
        put("show_timing", showTiming)
        put("bubble_enabled", bubbleEnabled)
        put("bubble_keyboard_only", bubbleKeyboardOnly)
        put("bubble_insert_mode", bubbleInsertMode)
        put("replacements", JSONArray().apply {
            replacements.forEach { rule ->
                put(JSONObject().apply {
                    put("source", rule.source)
                    put("replacement", rule.replacement)
                    put("enabled", rule.enabled)
                    put("case_sensitive", rule.caseSensitive)
                    put("whole_word", rule.wholeWord)
                    put("is_regex", rule.isRegex)
                })
            }
        })
    }

    companion object {
        private const val PREFS = "handset_settings"
        private const val KEY = "settings"

        fun fromJson(raw: JSONObject): Settings {
            val rules = ArrayList<ReplacementRule>()
            val parsed = raw.optJSONArray("replacements")
            if (parsed != null) {
                for (i in 0 until minOf(parsed.length(), MAX_RULES)) {
                    val item = parsed.optJSONObject(i) ?: continue
                    val source = item.optString("source", "")
                    if (source.isBlank() || source.length > MAX_PATTERN_LENGTH) continue
                    rules.add(
                        ReplacementRule(
                            source = source,
                            replacement = item.optString("replacement", ""),
                            enabled = item.optBoolean("enabled", true),
                            caseSensitive = item.optBoolean("case_sensitive", false),
                            wholeWord = item.optBoolean("whole_word", true),
                            isRegex = item.optBoolean("is_regex", false),
                        )
                    )
                }
            }
            return Settings(
                language = raw.optString("language", "en"),
                transcriptMode = raw.optString("transcript_mode", TRANSCRIPT_CLEAN),
                threads = raw.optInt("threads", 4),
                sendTarget = raw.optString("send_target", SEND_PAD),
                appendTrailingSpace = raw.optBoolean("append_trailing_space", true),
                enterAfter = raw.optBoolean("enter_after", false),
                autoSend = raw.optBoolean("auto_send", true),
                editBeforeSend = raw.optBoolean("edit_before_send", false),
                pttMode = raw.optString("ptt_mode", PTT_HOLD),
                showTiming = raw.optBoolean("show_timing", false),
                bubbleEnabled = raw.optBoolean("bubble_enabled", true),
                bubbleKeyboardOnly = raw.optBoolean("bubble_keyboard_only", true),
                bubbleInsertMode = raw.optString("bubble_insert_mode", INSERT_ACCESSIBILITY),
                replacements = rules,
            ).validated()
        }

        fun load(context: Context): Settings {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val text = prefs.getString(KEY, null) ?: return Settings()
            return try {
                fromJson(JSONObject(text))
            } catch (t: Throwable) {
                // Never silent: a settings parse failure that falls back to defaults makes
                // every control look broken, so name it in the log.
                Log.e("Settings", "could not read saved settings, using defaults: ${t.message}", t)
                Settings()
            }
        }

        fun save(context: Context, settings: Settings) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY, settings.validated().toJson().toString())
                .apply()
        }
    }
}

// ---- Replacement engine -------------------------------------------------------

/**
 * Mirrors src/transcriber/replacements.py.
 *
 * Literal rules run as one alternation sorted longest-first, so a multi-word phrase
 * wins over a shorter prefix and replacements never feed each other. Regex rules then
 * run in rule order. An invalid regex is skipped, never fatal: a bad rule must not
 * lose a dictation.
 */
fun applyReplacements(text: String, rules: List<ReplacementRule>): String {
    if (text.isEmpty() || rules.isEmpty()) return text
    var out = text

    for (caseSensitive in listOf(false, true)) {
        val group = rules.filter {
            it.enabled && !it.isRegex && it.source.isNotBlank() && it.caseSensitive == caseSensitive
        }.sortedByDescending { it.source.length }
        if (group.isEmpty()) continue

        val pattern = group.joinToString("|") { literalPattern(it) }
        val byText = group.associateBy {
            if (caseSensitive) it.source else it.source.lowercase()
        }
        val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val regex = runCatching { Regex(pattern, options) }.getOrNull() ?: continue
        out = regex.replace(out) { match ->
            val key = if (caseSensitive) match.value else match.value.lowercase()
            byText[key]?.let { unescapeReplacement(it.replacement) } ?: match.value
        }
    }

    // An empty pattern is valid regex that matches between every character, so a blank
    // row ticked as Regex would shred the transcript. Skip blanks before compiling.
    for (rule in rules.filter { it.enabled && it.isRegex && it.source.isNotBlank() }) {
        val options = if (rule.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val regex = runCatching { Regex(rule.source, options) }.getOrNull() ?: continue
        out = runCatching { regex.replace(out, unescapeReplacement(rule.replacement)) }.getOrElse { out }
    }
    return out
}

private fun literalPattern(rule: ReplacementRule): String {
    val escaped = Regex.escape(rule.source)
    if (!rule.wholeWord) return escaped
    val first = rule.source.first()
    val last = rule.source.last()
    val prefix = if (first.isLetterOrDigit() || first == '_') "\\b" else "(?<!\\w)"
    val suffix = if (last.isLetterOrDigit() || last == '_') "\\b" else "(?!\\w)"
    return "$prefix$escaped$suffix"
}

/** Lets a rule typed in the UI use "\n" and "\t"; a JSON-imported rule already holds real ones. */
private fun unescapeReplacement(text: String): String {
    if (!text.contains('\\')) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\\' && i + 1 < text.length) {
            when (text[i + 1]) {
                'n' -> { out.append('\n'); i += 2; continue }
                't' -> { out.append('\t'); i += 2; continue }
                '\\' -> { out.append('\\'); i += 2; continue }
            }
        }
        out.append(c)
        i++
    }
    return out.toString()
}

/**
 * Final text handed to the pad, clipboard or share sheet.
 *
 * Order matches the desktop pipeline: ASR text -> replacements -> trailing space.
 */
fun outgoingText(text: String, settings: Settings): String {
    var out = applyReplacements(text, settings.replacements).trim()
    if (out.isEmpty()) return out
    // A replacement may itself end in a newline, so only add the space to a single line.
    if (settings.appendTrailingSpace && !out.endsWith("\n")) out += " "
    // The Enter gate: type the text, then press Enter on the computer. Without
    // this the text sits in the field until you press Enter yourself.
    if (settings.enterAfter && !out.endsWith("\n")) out += "\n"
    return out
}

/*
 * Not mirrored, and why:
 *
 *   model_id                  one model ships with the app
 *   device (cuda/mps/cpu)     no GPU/MPS provider in this build; `threads` is the
 *                             compute knob that has an effect here
 *   shortcut_toggle/cancel/   no global hotkeys on Android; hold-to-talk replaces them
 *     overlay
 *   overlay_x/y/opacity       no floating overlay yet
 *   hide_overlay_when_idle    no floating overlay yet
 *   overlay_text_timeout_s    transcript stays until the next dictation
 *   microphone_name           AudioRecord uses the system default input
 *   injection_method          no cross-app keystroke injection without an IME;
 *                             send_target (pad/clipboard/share) is the equivalent choice
 *   ipc_port                  no IPC server
 *   postprocess               needs a reachable chat endpoint and a key; off by default
 *                             on desktop too, and not yet ported
 */
