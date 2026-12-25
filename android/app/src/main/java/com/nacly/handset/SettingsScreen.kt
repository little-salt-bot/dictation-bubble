package com.nacly.handset

import android.content.Intent
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** Rows are at least this tall, so every row is a 48 dp target even with short text. */
private val ROW_MIN_HEIGHT = 56.dp

/**
 * Settings screen. Sections and ordering follow the desktop dialog so the two
 * apps are recognisably the same program: Model, Output, Input, Advanced,
 * Replacements.
 *
 * One container per section, one row style per kind of control: the earlier
 * version wrapped pickers in cards and left switches bare, which read as two
 * different kinds of item under the same heading.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: Settings,
    onChange: (Settings) -> Unit,
    modelCard: @Composable () -> Unit,
) {
    var showReplacements by remember { mutableStateOf(false) }
    if (showReplacements) {
        ReplacementsScreen(
            rules = settings.replacements,
            onChange = { onChange(settings.copy(replacements = it)) },
            onClose = { showReplacements = false },
        )
        return
    }

    var showModelFolder by remember { mutableStateOf(false) }
    if (showModelFolder) {
        ModelFolderScreen(
            current = settings.modelPath,
            onApply = {
                onChange(settings.copy(modelPath = it))
                showModelFolder = false
            },
            onClose = { showModelFolder = false },
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopAppBar(
            title = { Text("Confide", style = MaterialTheme.typography.titleLarge) },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
                titleContentColor = MaterialTheme.colorScheme.onSurface,
            ),
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {

            modelCard()

            // ---- Model ----
            SettingsGroup("Model") {
                NavigationRow(
                    label = "Model folder",
                    value = settings.modelPath.ifBlank { "Built-in (downloaded)" },
                    onClick = { showModelFolder = true },
                )
                RowDivider()
                PickerRow(
                    label = "Language",
                    value = LANGUAGES[settings.language] ?: settings.language,
                    options = LANGUAGES.map { it.key to it.value },
                    onSelect = { onChange(settings.copy(language = it)) },
                )
                RowDivider()
                PickerRow(
                    label = "Transcript style",
                    value = if (settings.transcriptMode == TRANSCRIPT_VERBATIM) "Verbatim" else "Clean",
                    options = listOf(
                        TRANSCRIPT_CLEAN to "Clean",
                        TRANSCRIPT_VERBATIM to "Verbatim",
                    ),
                    onSelect = { onChange(settings.copy(transcriptMode = it)) },
                    hint = "Clean drops filler words. Verbatim keeps them.",
                )
                RowDivider()
                StepperRow(
                    label = "Inference threads",
                    hint = "Applies the next time the engine loads.",
                    value = settings.threads,
                    range = 1..8,
                    onChange = { onChange(settings.copy(threads = it)) },
                )
            }

            // ---- Bubble ----
            val bubbleContext = LocalContext.current
            val accessibilityOn = remember(bubbleContext) {
                AndroidSettings.Secure.getString(
                    bubbleContext.contentResolver,
                    AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ).orEmpty().contains(bubbleContext.packageName)
            }
            SettingsGroup("Bubble") {
                SwitchRow(
                    label = "Show bubble with keyboard",
                    hint = "A floating mic while the keyboard is open. Needs the accessibility service.",
                    checked = settings.bubbleEnabled,
                    onChange = { onChange(settings.copy(bubbleEnabled = it)) },
                )
                RowDivider()
                SwitchRow(
                    label = "Bubble only with keyboard",
                    hint = "Off: the bubble stays while the accessibility service is on.",
                    checked = settings.bubbleKeyboardOnly,
                    onChange = { onChange(settings.copy(bubbleKeyboardOnly = it)) },
                )
                RowDivider()
                PickerRow(
                    label = "Bounce",
                    value = when (settings.bubblePulse) {
                        PULSE_OFF -> "Off"
                        PULSE_SUBTLE -> "Subtle"
                        PULSE_NORMAL -> "Normal"
                        else -> "Big"
                    },
                    options = listOf(
                        PULSE_OFF to "Off (still icon)",
                        PULSE_SUBTLE to "Subtle",
                        PULSE_NORMAL to "Normal",
                        PULSE_BIG to "Big (3x)",
                    ),
                    onSelect = { onChange(settings.copy(bubblePulse = it)) },
                    hint = "How far the icon swells with your voice. Big runs from 1.15x " +
                        "to 3.10x of the bubble radius.",
                )
                RowDivider()
                SliderRow(
                    label = "Size",
                    value = settings.bubbleSize,
                    range = 0.5f..3.5f,
                    steps = 29,
                    onChange = { onChange(settings.copy(bubbleSize = it)) },
                    hint = "Tiny to huge. Applies the next time the bubble appears.",
                )
                RowDivider()
                SliderRow(
                    label = "Opacity",
                    value = settings.bubbleOpacity,
                    range = 0.1f..1f,
                    steps = 8,
                    onChange = { onChange(settings.copy(bubbleOpacity = it)) },
                    hint = "Faint to solid. Applies the next time the bubble appears.",
                )
                RowDivider()
                SwitchRow(
                    label = "Paste fallback",
                    hint = "On: when the text cannot be committed by the keyboard, the " +
                        "bubble pastes it at the cursor and the transcript stays on the " +
                        "clipboard. Off: the bubble never touches the clipboard.",
                    checked = settings.pasteFallback,
                    onChange = { onChange(settings.copy(pasteFallback = it)) },
                )
                RowDivider()
                if (settings.bubbleInsertMode != INSERT_CLIPBOARD) {
                    SwitchRow(
                        label = "Clear clipboard after paste",
                        hint = "On: 0.8 s after the bubble pastes, the clipboard is emptied " +
                            "so the transcript is not left behind for the next paste. Off: " +
                            "the transcript stays on the clipboard. Does not affect the " +
                            "Confide keyboard, which never uses the clipboard.",
                        checked = settings.clearClipboardAfterPaste,
                        onChange = { onChange(settings.copy(clearClipboardAfterPaste = it)) },
                    )
                    RowDivider()
                }
                val canSwitchKeyboard = remember(bubbleContext) {
                    bubbleContext.checkSelfPermission(
                        android.Manifest.permission.WRITE_SECURE_SETTINGS,
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                }
                var showGrant by remember { mutableStateOf(false) }
                if (canSwitchKeyboard) {
                    SwitchRow(
                        label = "Switch keyboard for a take",
                        hint = "On: the keyboard flips to the invisible Confide keyboard " +
                            "for the take and back, so the text commits at the cursor " +
                            "with no clipboard, whatever keyboard you type with.",
                        checked = settings.autoSwitchIme,
                        onChange = { onChange(settings.copy(autoSwitchIme = it)) },
                    )
                } else {
                    NavigationRow(
                        label = "Switch keyboard for a take",
                        value = "Needs the secure-settings grant — tap for the steps",
                        onClick = { showGrant = true },
                    )
                }
                if (showGrant) {
                    val grantCommand =
                        "adb shell pm grant com.nacly.dctbubble " +
                            "android.permission.WRITE_SECURE_SETTINGS"
                    AlertDialog(
                        onDismissRequest = { showGrant = false },
                        title = { Text("Grant keyboard switching") },
                        text = {
                            Text(
                                "1. Settings > System > Developer options > " +
                                    "Wireless debugging.\n" +
                                    "2. Pair device with pairing code, and keep the code.\n" +
                                    "3. On a computer on the same Wi-Fi, with the phone's " +
                                    "IP and ports from that screen:\n" +
                                    "   adb pair IP:PAIR_PORT\n" +
                                    "   adb connect IP:DEBUG_PORT\n" +
                                    "   $grantCommand\n\n" +
                                    "No computer? Install LADB, connect it to wireless " +
                                    "debugging, and run the same pm grant line there."
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                val clip = bubbleContext.getSystemService(
                                    android.content.ClipboardManager::class.java,
                                )
                                clip?.setPrimaryClip(
                                    android.content.ClipData.newPlainText("Confide", grantCommand),
                                )
                                showGrant = false
                            }) { Text("Copy command") }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                bubbleContext.startActivity(
                                    Intent(AndroidSettings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                                )
                            }) { Text("Developer options") }
                        },
                    )
                }
                RowDivider()
                PickerRow(
                    label = "Bubble text goes to",
                    value = if (settings.bubbleInsertMode == INSERT_CLIPBOARD) {
                        "Clipboard only"
                    } else {
                        "Insert at cursor"
                    },
                    options = listOf(
                        INSERT_ACCESSIBILITY to "Insert at cursor (pastes)",
                        INSERT_CLIPBOARD to "Clipboard only (copies)",
                    ),
                    onSelect = { onChange(settings.copy(bubbleInsertMode = it)) },
                    hint = "Insert at cursor pastes the text where the cursor is, so it works " +
                        "mid-sentence and a placeholder can never end up in front of it. " +
                        "The transcript stays on the clipboard afterwards unless Clear " +
                        "clipboard after paste is on: Android blocks clipboard reads, so " +
                        "the old clip cannot be put back. While the " +
                        "Confide keyboard is the one on screen, the text goes straight into " +
                        "the field instead and the clipboard is not touched.",
                )
                RowDivider()
                SwitchRow(
                    label = "Append trailing space",
                    hint = "One space after the text, so the next word does not run on.",
                    checked = settings.appendTrailingSpace,
                    onChange = { onChange(settings.copy(appendTrailingSpace = it)) },
                )
                RowDivider()
                NavigationRow(
                    label = "Accessibility service",
                    value = if (accessibilityOn) "On" else "Off — tap to enable",
                    onClick = {
                        bubbleContext.startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                )
                RowDivider()
                val imm = bubbleContext.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                val imeListed = remember {
                    imm?.inputMethodList?.any { it.packageName == bubbleContext.packageName } == true
                }
                val imeEnabled = remember {
                    imm?.enabledInputMethodList?.any { it.packageName == bubbleContext.packageName } == true
                }
                val currentIme = remember {
                    AndroidSettings.Secure.getString(
                        bubbleContext.contentResolver,
                        AndroidSettings.Secure.DEFAULT_INPUT_METHOD,
                    ).orEmpty()
                }
                NavigationRow(
                    label = "Confide keyboard (IME)",
                    value = when {
                        currentIme.startsWith(bubbleContext.packageName) -> "Current keyboard"
                        imeEnabled -> "On — switch keyboards to pick it"
                        imeListed -> "Off — tap, then Manage on-screen keyboards"
                        else -> "Not listed by the system"
                    },
                    onClick = {
                        bubbleContext.startActivity(Intent(AndroidSettings.ACTION_INPUT_METHOD_SETTINGS))
                    },
                )
                RowDivider()
                SwitchRow(
                    label = "Keyboard bar",
                    hint = if (settings.imeBar) {
                        "On: the Confide keyboard draws its bar. Text still lands at the " +
                            "cursor with no clipboard."
                    } else {
                        "Off: the Confide keyboard draws nothing. The screen keeps its " +
                            "height, and the bubble or the tile still puts text at the cursor."
                    },
                    checked = settings.imeBar,
                    onChange = { onChange(settings.copy(imeBar = it)) },
                )
                RowDivider()
                NavigationRow(
                    label = "Test bubble",
                    value = if (accessibilityOn) "Show the bubble now" else "Turn the accessibility service on first",
                    onClick = {
                        val service = com.nacly.handset.bubble.KeyWatcherService.instance
                        if (service != null) {
                            service.showBubbleNow()
                        } else {
                            android.widget.Toast.makeText(
                                bubbleContext,
                                "Accessibility service is not running",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
            }

            // ---- Replacements ----
            SettingsGroup("Text") {
                NavigationRow(
                    label = "Replacements",
                    value = "${settings.replacements.size} rule" +
                        if (settings.replacements.size == 1) "" else "s",
                    onClick = { showReplacements = true },
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp),
        )
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column { content() }
        }
    }
}

@Composable
private fun RowDivider() {
    HorizontalDivider(
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(start = 16.dp),
    )
}

/**
 * A setting that opens a menu. The whole row is the target, the value sits under
 * the label, and a chevron says the row goes somewhere. The old version repeated
 * the word `change` on every row, which named the mechanic instead of the setting.
 */
@Composable
private fun PickerRow(
    label: String,
    value: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    hint: String? = null,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { open = true }
                .heightIn(min = ROW_MIN_HEIGHT)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                Text(
                    value,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                hint?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Icon(
                Icons.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (key, text) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        onSelect(key)
                        open = false
                    },
                    trailingIcon = {
                        if (text == value) {
                            Icon(Icons.Filled.Check, contentDescription = null)
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    hint: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // One target for the whole row: the label is part of the control, so a
            // finger that lands on the words still toggles the setting.
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = ROW_MIN_HEIGHT)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            hint?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        // null callback: the row owns the gesture, so TalkBack sees one switch, not two.
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun StepperRow(
    label: String,
    value: Int,
    range: IntRange,
    onChange: (Int) -> Unit,
    hint: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = ROW_MIN_HEIGHT)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            hint?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // 48 dp targets, so the two ends of the stepper are as easy to hit as the
        // rest of the screen; the old outline buttons were text-sized.
        IconButton(
            onClick = { onChange((value - 1).coerceIn(range)) },
            enabled = value > range.first,
        ) {
            Text("−", style = MaterialTheme.typography.titleLarge)
        }
        Text(
            "$value",
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.width(24.dp),
        )
        IconButton(
            onClick = { onChange((value + 1).coerceIn(range)) },
            enabled = value < range.last,
        ) {
            Text("+", style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
private fun SliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onChange: (Float) -> Unit,
    hint: String? = null,
) {
    // Drag locally and save once the finger lifts, so one drag is one disk write.
    var drag by remember(value) { mutableStateOf(value) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(
                "${(drag * 100).roundToInt()}%",
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace,
            )
        }
        Slider(
            value = drag,
            onValueChange = { drag = it },
            onValueChangeFinished = { onChange(drag) },
            valueRange = range,
            steps = steps,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = label },
        )
        hint?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun NavigationRow(label: String, value: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = ROW_MIN_HEIGHT)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(
                value,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            Icons.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Replacements, on their own page.
 *
 * The editor used to sit at the bottom of Settings as a four-column table: on a
 * 411 dp screen that left about 90 dp per text column and 32 dp targets. One
 * card per rule, stacked fields, and every control at 48 dp reads the same data
 * without squinting.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelFolderScreen(
    current: String,
    onApply: (String) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler { onClose() }
    var text by remember { mutableStateOf(current) }
    val context = LocalContext.current
    val trimmed = text.trim()
    val dir = if (trimmed.isEmpty()) modelDir(context) else java.io.File(trimmed)
    val found = remember(trimmed) { findModel(dir) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        TopAppBar(
            title = { Text("Model folder", style = MaterialTheme.typography.titleLarge) },
            navigationIcon = {
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
                titleContentColor = MaterialTheme.colorScheme.onSurface,
            ),
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "A folder with encoder*.onnx and decoder*.onnx. Leave it empty to use the " +
                    "built-in folder that holds the downloaded model.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Field(
                label = "Folder",
                value = text,
                placeholder = "/sdcard/Android/data/${context.packageName}/files/models/2.0",
                onChange = { text = it },
            )
            val summary = if (found == null) {
                "No model in ${dir.absolutePath}: need encoder*.onnx and decoder*.onnx."
            } else {
                val extra = listOfNotNull(found.vocab?.name, found.prompt?.name, found.features?.name)
                "Found ${found.encoder.name} + ${found.decoder.name}, ${found.bytes / 1_000_000} MB" +
                    if (extra.isEmpty()) "." else ", plus ${extra.joinToString(", ")}."
            }
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Layer and head counts come from the graphs, so any Cohere Transcribe export " +
                    "of this shape runs: 2.0-nano, 2.0, int8 or fp16.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(onClick = { onApply("") }) { Text("Use built-in") }
                OutlinedButton(onClick = { onApply(trimmed) }) { Text("Save") }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReplacementsScreen(
    rules: List<ReplacementRule>,
    onChange: (List<ReplacementRule>) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler { onClose() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        TopAppBar(
            title = { Text("Replacements", style = MaterialTheme.typography.titleLarge) },
            navigationIcon = {
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
                titleContentColor = MaterialTheme.colorScheme.onSurface,
            ),
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Applied to the transcript before it is sent. \\n makes a new line. " +
                    "Regex rows match as patterns instead of literal text.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (rules.isEmpty()) {
                Text(
                    "No rules. Every transcript passes through unchanged.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            rules.forEachIndexed { index, rule ->
                RuleCard(
                    rule = rule,
                    onChange = { updated ->
                        val list = rules.toMutableList()
                        list[index] = updated
                        onChange(list)
                    },
                    onDelete = {
                        val list = rules.toMutableList()
                        list.removeAt(index)
                        onChange(list)
                    },
                )
            }

            OutlinedButton(
                onClick = { onChange(rules + ReplacementRule(source = "", replacement = "")) },
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Add rule")
            }
            TextButton(onClick = { onChange(defaultReplacementRules()) }) {
                Text("Restore the starter rules")
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun RuleCard(
    rule: ReplacementRule,
    onChange: (ReplacementRule) -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TinyCheck(rule.enabled) { onChange(rule.copy(enabled = it)) }
                Spacer(Modifier.width(4.dp))
                Text(
                    if (rule.enabled) "Enabled" else "Off",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                FlagsMenu(rule, onChange)
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Delete rule",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Field(
                label = "Spoken",
                value = rule.source,
                placeholder = "spoken text",
                onChange = { onChange(rule.copy(source = it)) },
            )
            Field(
                label = "Replace with",
                value = rule.replacement,
                placeholder = "empty",
                onChange = { onChange(rule.copy(replacement = it)) },
            )
        }
    }
}

/**
 * One editable cell.
 *
 * Newlines are shown as the two characters the hint tells people to type. The starter
 * rules store a real newline, and a real newline in a single-line cell draws as nothing,
 * so the cell would look empty. Only the display is escaped: typing is stored verbatim,
 * and the engine turns "\n" into a newline when the rule runs.
 */
@Composable
private fun Field(
    label: String,
    value: String,
    placeholder: String,
    onChange: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val style = TextStyle(color = colors.onSurface, fontSize = 15.sp)
    val shown = value.replace("\n", "\\n").replace("\t", "\\t")
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        BasicTextField(
            value = shown,
            onValueChange = onChange,
            singleLine = true,
            textStyle = style,
            cursorBrush = SolidColor(colors.primary),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            decorationBox = { field ->
                Column(Modifier.heightIn(min = 48.dp)) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (shown.isEmpty()) {
                            Text(
                                placeholder,
                                style = style,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        field()
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(colors.outlineVariant),
                    )
                }
            },
        )
    }
}

@Composable
private fun TinyCheck(checked: Boolean, onChange: (Boolean) -> Unit) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .background(
                    if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                    else Color.Transparent,
                    RoundedCornerShape(4.dp),
                )
                .border(
                    1.dp,
                    if (checked) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outline,
                    RoundedCornerShape(4.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                Icon(
                    Icons.Filled.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

/** The three rule flags. The icon brightens when a rule uses a non-default flag. */
@Composable
private fun FlagsMenu(rule: ReplacementRule, onChange: (ReplacementRule) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val nonDefault = rule.caseSensitive || rule.isRegex || !rule.wholeWord
    Box {
        IconButton(onClick = { open = true }) {
            Icon(
                Icons.Filled.MoreVert,
                contentDescription = "Match options",
                tint = if (nonDefault) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        // Stays open so several flags can be set in one visit; tap outside to dismiss.
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            FlagItem("Match case", rule.caseSensitive) { onChange(rule.copy(caseSensitive = it)) }
            FlagItem("Whole word", rule.wholeWord) { onChange(rule.copy(wholeWord = it)) }
            FlagItem("Regex", rule.isRegex) { onChange(rule.copy(isRegex = it)) }
        }
    }
}

@Composable
private fun FlagItem(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    DropdownMenuItem(
        text = { Text(label, style = MaterialTheme.typography.bodyMedium) },
        onClick = { onChange(!checked) },
        leadingIcon = {
            if (checked) {
                Icon(
                    Icons.Filled.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
            } else {
                Spacer(Modifier.size(16.dp))
            }
        },
    )
}
