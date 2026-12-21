package com.nacly.handset

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SAMPLE_RATE = 16_000

/*
 * Colours live in Theme.kt as Material roles. The screen only names intent now:
 * primaryContainer for the idle action, errorContainer while recording. That keeps the
 * action's 6.6:1 and 5.0:1 contrast without every composable carrying its own hex.
 */

class MainActivity : ComponentActivity() {

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions()
        // Test hook: `--es wav /sdcard/clip.wav` transcribes a file instead of the microphone.
        val wavPath = intent?.getStringExtra("wav")
        setContent {
            HandsetTheme {
                HandsetScreen(wavPath)
            }
        }
    }

    private fun requestPermissions() {
        val wanted = listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (wanted.isNotEmpty()) permissions.launch(wanted.toTypedArray())
    }
}

private enum class Stage { NeedsModel, Downloading, Loading, Ready, Error }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HandsetScreen(wavPath: String? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modelDir = remember { File(context.filesDir, "models").apply { mkdirs() } }

    var stage by remember { mutableStateOf(if (modelFilesPresent(modelDir)) Stage.Loading else Stage.NeedsModel) }
    var progress by remember { mutableStateOf(0f) }
    var status by remember { mutableStateOf("") }
    var transcript by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<Transcriber.Result?>(null) }
    var recording by remember { mutableStateOf(false) }
    var transcribing by remember { mutableStateOf(false) }
    // Has the current transcript left the phone yet? Drives the Send button in
    // approval mode, and resets on every new transcription.
    var sent by remember { mutableStateOf(false) }
    // Delivery result is its own state: a send result must not overwrite an engine error.
    var delivery by remember { mutableStateOf("") }
    var deliveryOk by remember { mutableStateOf(true) }
    var settings by remember { mutableStateOf(Settings.load(context)) }
    var showSettings by remember { mutableStateOf(false) }

    fun updateSettings(updated: Settings) {
        // Lenient: a rule row starts blank, and the strict pass would delete it mid-typing.
        // Settings.save() still writes the strict form, so a blank row never reaches disk.
        settings = updated.validated(allowBlankRules = true)
        Settings.save(context, settings)
    }

    val engine = remember { EngineHolder() }
    val capture = remember { AudioCapture() }

    /** Routes finished text to the clipboard, or to the share sheet. */
    fun deliver(text: String) {
        val out = outgoingText(text, settings)
        if (out.isBlank()) return
        if (settings.sendTarget == SEND_SHARE) {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, out)
            }
            context.startActivity(Intent.createChooser(send, "Send dictation"))
            deliveryOk = true
            delivery = "Share sheet opened"
            sent = true
        } else {
            val clip = context.getSystemService(ClipboardManager::class.java)
            clip?.setPrimaryClip(ClipData.newPlainText("Dictation", out))
            deliveryOk = true
            delivery = "Copied to clipboard"
            sent = true
        }
    }

    fun copyTranscript() {
        if (transcript.isBlank()) return
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(ClipData.newPlainText("Dictation", transcript))
        deliveryOk = true
        delivery = "Copied to clipboard"
    }

    fun startListening() {
        if (recording || stage != Stage.Ready) return
        if (capture.start()) {
            recording = true
            transcribing = false
            // In edit mode the box may hold typed text: a failed take must not wipe it.
            if (!settings.editBeforeSend) transcript = ""
            result = null
            delivery = ""
            status = "Listening..."
        } else {
            status = "Microphone refused to start"
        }
    }

    fun stopAndTranscribe() {
        if (!recording) return
        recording = false
        status = "Transcribing..."
        transcribing = true
        val audio = capture.stop()
        if (audio.size < SAMPLE_RATE / 2) {
            transcribing = false
            status = "Too short to transcribe"
            return
        }
        scope.launch {
            val outcome = withContext(Dispatchers.Default) {
                runCatching {
                    engine.transcriber!!.transcribe(
                        audio,
                        language = settings.language,
                        mode = settings.transcriptMode,
                    )
                }
            }
            outcome.onSuccess {
                transcribing = false
                transcript = it.text
                result = it
                status = ""
                sent = false
                // Auto-send is the default: stop talking and the text is
                // already on the clipboard. With it off, the Send button
                // appears under the transcript instead. In edit mode the box
                // is the point, so the take always waits for Send.
                if (settings.autoSend && !settings.editBeforeSend) deliver(it.text)
            }.onFailure {
                transcribing = false
                status = "Transcription failed: ${it.message}"
            }
        }
    }

    fun loadEngine() {
        scope.launch {
            stage = Stage.Loading
            status = "Loading graphs..."
            val loaded = withContext(Dispatchers.IO) {
                runCatching { Transcriber.load(context, modelDir, settings.threads) }
            }
            loaded.onSuccess {
                engine.transcriber = it
                stage = Stage.Ready
                status = ""
            }.onFailure {
                stage = Stage.Error
                status = "Load failed: ${it.message}"
            }
        }
    }

    // LaunchedEffect, not a bare call: the composition body runs more than once, and a bare call
    // loaded the 496 MB encoder twice (2.5 GB PSS, measured on a Pixel 6).
    LaunchedEffect(Unit) {
        if (stage == Stage.Loading && engine.transcriber == null) loadEngine()
    }

    // Test hook: transcribe the file passed with `--es wav <path>` once the engine is up.
    LaunchedEffect(stage, wavPath) {
        if (stage != Stage.Ready || wavPath == null || engine.transcriber == null) return@LaunchedEffect
        status = "Transcribing file..."
        val outcome = withContext(Dispatchers.Default) {
            runCatching {
                val samples = AudioCapture.readWav16k(File(wavPath))
                engine.transcriber!!.transcribe(
                    samples,
                    language = settings.language,
                    mode = settings.transcriptMode,
                )
            }
        }
        outcome.onSuccess {
            transcript = it.text
            result = it
            status = ""
            val rtf = "%.3f".format(it.realtimeFactor)
            Log.i(
                "HandsetWav",
                "feMs=${it.feMs} encMs=${it.encMs} decMs=${it.decMs} steps=${it.steps} " +
                    "audioMs=${it.audioMs} rtf=$rtf text=${it.text}",
            )
            // Same delivery step the microphone path uses, so the hook proves the whole pipe.
            sent = false
            if (settings.autoSend && !settings.editBeforeSend) deliver(it.text)
        }.onFailure {
            status = "File transcribe failed: ${it.message}"
            Log.e("HandsetWav", "file transcribe failed", it)
        }
    }

    if (showSettings) {
        SettingsScreen(
            settings = settings,
            onChange = { updateSettings(it) },
            onClose = { showSettings = false },
        )
        return
    }

    // Anything still in `status` after the state words is a failure message, so it is the
    // one thing allowed to use the error colour under the status line.
    val notice = status.takeIf {
        it.isNotEmpty() &&
            !it.startsWith("Listening") &&
            !it.startsWith("Transcribing") &&
            !it.startsWith("Downloading") &&
            !it.startsWith("Loading") &&
            it != "Ready"
    } ?: ""

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Confide", style = MaterialTheme.typography.titleLarge) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
                actions = {
                    IconButton(onClick = { showSettings = true }) {
                        Icon(
                            Icons.Filled.Settings,
                            contentDescription = "Settings",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )
        },
        bottomBar = {
            ActionArea(
                stage = stage,
                progress = progress,
                recording = recording,
                pttMode = settings.pttMode,
                editing = settings.editBeforeSend,
                onDownload = {
                    stage = Stage.Downloading
                    scope.launch {
                        val ok = downloadModel(context, modelDir) { fraction ->
                            progress = fraction
                            status = "Downloading model: ${(fraction * 100).toInt()}%"
                        }
                        if (ok) loadEngine() else {
                            stage = Stage.Error
                            status = "Download failed"
                        }
                    }
                },
                onRetry = { loadEngine() },
                onStart = { startListening() },
                onStop = { stopAndTranscribe() },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(horizontal = 16.dp),
        ) {
            StatusLine(
                stage = stage,
                recording = recording,
                transcribing = transcribing,
                notice = notice,
            )

            Spacer(Modifier.height(16.dp))

            // The result area scrolls on its own. The action below stays where the thumb
            // expects it, no matter how long the transcript gets.
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (settings.editBeforeSend) {
                    EditCard(
                        text = transcript,
                        onChange = { transcript = it },
                        canSend = transcript.isNotBlank() && !transcribing,
                        onCopy = { copyTranscript() },
                        onSend = { deliver(transcript) },
                    )
                    if (delivery.isNotEmpty()) {
                        DeliveryLine(text = delivery, ok = deliveryOk)
                    }
                } else if (transcript.isEmpty()) {
                    Text(
                        if (stage == Stage.Ready) "Your transcript will appear here."
                        else "The engine is not ready yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    TranscriptCard(
                        text = transcript,
                        // The Send button is the safety net: it appears when auto-send
                        // is off, and also when an automatic send failed, so a
                        // transcript is never stranded with no way to its target.
                        canSend = !sent,
                        onCopy = { copyTranscript() },
                        onSend = { deliver(transcript) },
                    )
                    if (delivery.isNotEmpty()) {
                        DeliveryLine(text = delivery, ok = deliveryOk)
                    }
                }

                if (settings.showTiming) {
                    result?.let { TimingCard(it) }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/**
 * The whole link and engine state, in one place.
 *
 * The screen used to carry three competing lines (`Done`, the link payload, the engine
 * word) plus a button label. This collapses them to one primary word, and only a real
 * failure gets a third line.
 */
@Composable
private fun StatusLine(
    stage: Stage,
    recording: Boolean,
    transcribing: Boolean,
    notice: String,
) {
    val colors = MaterialTheme.colorScheme
    val primary = when {
        stage == Stage.NeedsModel -> "Model needed"
        stage == Stage.Downloading -> "Downloading model"
        stage == Stage.Loading -> "Loading model"
        stage == Stage.Error -> "Can't load model"
        recording -> "Listening"
        transcribing -> "Transcribing"
        else -> "Ready"
    }
    val dot = when {
        stage == Stage.Error -> colors.error
        recording -> colors.errorContainer
        stage == Stage.Ready -> colors.primary
        else -> colors.onSurfaceVariant
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(8.dp)
                    .background(dot, RoundedCornerShape(4.dp)),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                primary,
                style = MaterialTheme.typography.bodyLarge,
                color = if (stage == Stage.Error) colors.error else colors.onSurface,
            )
        }
        if (notice.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                notice,
                style = MaterialTheme.typography.bodySmall,
                color = colors.error,
                modifier = Modifier.padding(start = 18.dp),
            )
        }
    }
}

/**
 * The persistent bottom action.
 *
 * Every stage puts exactly one control here, so the button never moves and there is only
 * one way forward: download, retry, or dictate.
 */
@Composable
private fun ActionArea(
    stage: Stage,
    progress: Float,
    recording: Boolean,
    pttMode: String,
    editing: Boolean,
    onDownload: () -> Unit,
    onRetry: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
            // Keeps the bar above the keyboard so the action and the editable
            // box stay reachable while typing.
            .imePadding()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when (stage) {
            Stage.NeedsModel -> {
                Text(
                    "The model is not on this phone yet. It downloads once and stays here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onDownload, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Text("Download model")
                }
            }
            Stage.Downloading -> {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Button(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Text("Downloading ${(progress * 100).toInt()}%")
                }
            }
            Stage.Loading -> {
                Button(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Text("Loading model")
                }
            }
            Stage.Error -> {
                Button(onClick = onRetry, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Text("Retry")
                }
            }
            Stage.Ready -> {
                Text(
                    helperText(pttMode, recording, editing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                DictationButton(
                    mode = pttMode,
                    enabled = true,
                    recording = recording,
                    editing = editing,
                    onStart = onStart,
                    onStop = onStop,
                )
            }
        }
    }
}

private fun helperText(pttMode: String, recording: Boolean, editing: Boolean): String {
    val verb = if (editing) "edit" else "send"
    return when {
        pttMode == PTT_HOLD && recording -> "Release to $verb."
        pttMode == PTT_HOLD -> "Hold while you speak. Release to $verb."
        recording -> "Tap again to $verb."
        else -> "Tap once to start. Tap again to $verb."
    }
}

/**
 * The editable text box, shown when "Edit before sending" is on.
 *
 * The same state holds the transcript and the typed text, so a take drops its
 * transcript in here and the user edits from there; typing with no audio at all
 * works because nothing in this box needs the microphone or the engine.
 */
@Composable
private fun EditCard(
    text: String,
    onChange: (String) -> Unit,
    canSend: Boolean,
    onCopy: () -> Unit,
    onSend: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Text",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onCopy, enabled = text.isNotEmpty()) { Text("Copy") }
                TextButton(onClick = onSend, enabled = canSend) { Text("Send") }
            }
            BasicTextField(
                value = text,
                onValueChange = onChange,
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp)
                    .semantics { contentDescription = "Editable text" },
                decorationBox = { field ->
                    Box {
                        if (text.isEmpty()) {
                            Text(
                                "Speak or type. Edit, then tap Send.",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        field()
                    }
                },
            )
        }
    }
}

@Composable
private fun TranscriptCard(
    text: String,
    canSend: Boolean,
    onCopy: () -> Unit,
    onSend: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Transcript",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                if (canSend) TextButton(onClick = onSend) { Text("Send") }
                TextButton(onClick = onCopy) { Text("Copy") }
            }
            SelectionContainer {
                Text(
                    text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun DeliveryLine(text: String, ok: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (ok) Icons.Filled.Check else Icons.Filled.Warning,
            contentDescription = null,
            tint = if (ok) colors.onSurfaceVariant else colors.error,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = if (ok) colors.onSurfaceVariant else colors.error,
        )
    }
}

/** Diagnostic output, only reachable through Settings > Advanced. */
@Composable
private fun TimingCard(r: Transcriber.Result) {
    val rtf = "%.2f".format(r.realtimeFactor)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "Timing",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Mono("audio      ${r.audioMs} ms")
            Mono("features   ${r.feMs} ms")
            Mono("encoder    ${r.encMs} ms")
            Mono("decoder    ${r.decMs} ms  (${r.steps} tokens)")
            Mono("total      ${r.totalMs} ms")
            Mono("real time  ${rtf}x")
        }
    }
}

@Composable
private fun Mono(text: String) {
    Text(
        text,
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * The dictation control.
 *
 * Hold mode starts capture on press and stops on release, which is what a
 * push-to-talk handset does: you speak while your thumb is down and the text
 * leaves the moment you let go. detectTapGestures/tryAwaitRelease is used
 * rather than a plain click so a finger sliding off the control still ends
 * the take instead of recording until the next tap.
 *
 * Tap mode exists because holding a button down is not possible for every
 * hand; it keeps the same two-step semantics one step at a time.
 */
@Composable
private fun DictationButton(
    mode: String,
    enabled: Boolean,
    recording: Boolean,
    editing: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val hold = mode == PTT_HOLD
    val fill = when {
        !enabled -> colors.surfaceContainerHigh
        recording -> colors.errorContainer
        else -> colors.primaryContainer
    }
    val content = when {
        !enabled -> colors.onSurfaceVariant
        recording -> colors.onErrorContainer
        else -> colors.onPrimaryContainer
    }
    val label = when {
        !enabled -> "Engine not ready"
        hold && recording -> if (editing) "Release to finish" else "Release to send"
        hold -> "Hold to talk"
        recording -> if (editing) "Tap to finish" else "Tap to send"
        else -> "Tap to talk"
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxWidth()
            .height(72.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(fill)
            .then(
                when {
                    !enabled -> Modifier
                    hold -> Modifier
                        .semantics { contentDescription = label }
                        .pointerInput(enabled) {
                            detectTapGestures(
                                onPress = {
                                    onStart()
                                    tryAwaitRelease()
                                    onStop()
                                },
                            )
                        }
                    else -> Modifier.clickable { if (recording) onStop() else onStart() }
                }
            ),
    ) {
        MicGlyph(content, Modifier.size(24.dp))
        Spacer(Modifier.width(10.dp))
        Text(label, style = MaterialTheme.typography.titleMedium, color = content)
    }
}

/** Microphone glyph, drawn inline: no 10 MB icon dependency. */
@Composable
private fun MicGlyph(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val s = size.minDimension / 24f
        translate((size.width - 24f * s) / 2f, (size.height - 24f * s) / 2f) {
            scale(s, Offset.Zero) {
                val stroke = Stroke(width = 2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(9f, 3f),
                    size = Size(6f, 11f),
                    cornerRadius = CornerRadius(3f, 3f),
                    style = stroke,
                )
                val cradle = Path().apply {
                    moveTo(5f, 11f)
                    cubicTo(5f, 18f, 19f, 18f, 19f, 11f)
                }
                drawPath(cradle, tint, style = stroke)
                drawLine(tint, Offset(12f, 17.5f), Offset(12f, 21f), 2f, StrokeCap.Round)
            }
        }
    }
}

private class EngineHolder {
    var transcriber: Transcriber? = null
}
