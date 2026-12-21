package com.nacly.handset

import android.Manifest
import android.bluetooth.BluetoothDevice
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
import com.nacly.handset.bridge.PadClient
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SAMPLE_RATE = 16_000

/** Remembered pad address, so a restart does not need a name lookup or a scan. */
private const val PAD_ADDRESS = "pad_address"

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
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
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
    // Delivery result is its own state: one field used to carry link errors, send
    // results and pad telemetry at once, so a send could overwrite a link failure.
    var delivery by remember { mutableStateOf("") }
    var deliveryOk by remember { mutableStateOf(true) }
    var padNotice by remember { mutableStateOf("") }
    var padReady by remember { mutableStateOf(false) }
    var padBusy by remember { mutableStateOf(false) }
    var padInfo by remember { mutableStateOf<PadClient.PadInfo?>(null) }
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
    val pad = remember { PadClient(context) }
    val padPrefs = remember { context.getSharedPreferences("pad", Context.MODE_PRIVATE) }

    fun sendToPad(text: String) {
        if (text.isBlank()) return
        scope.launch {
            // Stopping the recording does not wait for the link. The pad may be
            // disconnected, still connecting, or dropped since the last send -
            // so a failed write is a reason to bring the link up and try once
            // more, not a reason to throw the transcript away. Without this the
            // text was lost whenever the connect was slower than the
            // transcription, which is exactly what 'I cannot send' looked like.
            var chunks = withContext(Dispatchers.IO) { pad.sendTypeText(text) }
            if (chunks < 0) {
                padBusy = true
                val device = withContext(Dispatchers.IO) { pickPad(pad, padPrefs) }
                if (device != null) {
                    padReady = true
                    padPrefs.edit().putString(PAD_ADDRESS, device.address).apply()
                    chunks = withContext(Dispatchers.IO) { pad.sendTypeText(text) }
                }
                padBusy = false
            }
            if (chunks >= 0) {
                sent = true
                deliveryOk = true
                delivery = "Sent to computer (${chunks} chunk${if (chunks == 1) "" else "s"})"
            } else {
                // Leave the transcript unsent so the Send button stays visible
                // and the user can retry without dictating again.
                sent = false
                padReady = false
                deliveryOk = false
                delivery = "Not sent. Tap Send to retry."
            }
        }
    }

    /**
     * Routes finished text wherever [Settings.sendTarget] points.
     *
     * The phone analogue of the desktop injection method: there is no cross-app
     * keystroke injection without shipping an IME, so the choices are the pad,
     * the clipboard, or the share sheet.
     */
    fun deliver(text: String) {
        val out = outgoingText(text, settings)
        if (out.isBlank()) return
        when (settings.sendTarget) {
            SEND_CLIPBOARD -> {
                val clip = context.getSystemService(ClipboardManager::class.java)
                clip?.setPrimaryClip(ClipData.newPlainText("Dictation", out))
                deliveryOk = true
                delivery = "Copied to clipboard"
                sent = true
            }
            SEND_SHARE -> {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, out)
                }
                context.startActivity(Intent.createChooser(send, "Send dictation"))
                deliveryOk = true
                delivery = "Share sheet opened"
                sent = true
            }
            else -> sendToPad(out)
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
                // already on the computer. With it off, the Send button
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
                title = { Text("Dictation Handset", style = MaterialTheme.typography.titleLarge) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
                actions = {
                    // Same affordance as SecretPad: one Bluetooth glyph carries the link
                    // state, tap to find and connect.
                    PadIcon(
                        ready = padReady,
                        busy = padBusy,
                        onClick = {
                            scope.launch {
                                padBusy = true
                                padNotice = ""
                                val device = withContext(Dispatchers.IO) { pickPad(pad, padPrefs) }
                                if (device == null) {
                                    padNotice = "No pad found. Check that it is powered and bonded."
                                    padReady = false
                                    padInfo = null
                                } else {
                                    padReady = true
                                    padPrefs.edit().putString(PAD_ADDRESS, device.address).apply()
                                    // Proves the write + notify round trip before
                                    // anything depends on it: a PING that comes
                                    // back means the pad is listening and the ACK
                                    // path works, so a later "nothing typed" is a
                                    // typing problem, not a plumbing problem.
                                    val pong = withContext(Dispatchers.IO) { pad.ping() }
                                    Log.i("PadClient", "self test ping=$pong")
                                    // Control channel: ask the firmware for its own
                                    // state. This is the thing streaming could never
                                    // tell us - transport, active layers, battery.
                                    val info = withContext(Dispatchers.IO) { pad.readInfo() }
                                    padInfo = info
                                    Log.i("PadClient", "state ${info?.summary()}")
                                    padNotice = ""
                                }
                                padBusy = false
                            }
                        },
                    )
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
                padReady = padReady,
                padBusy = padBusy,
                padInfo = padInfo,
                padNotice = padNotice,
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
                        // transcript is never stranded with no way to the computer.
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
 * The screen used to carry three competing lines (`Done`, the pad payload, the engine
 * word) plus a button label. This collapses them to one primary word and one pad word,
 * and only a real failure gets a third line.
 */
@Composable
private fun StatusLine(
    stage: Stage,
    recording: Boolean,
    transcribing: Boolean,
    padReady: Boolean,
    padBusy: Boolean,
    padInfo: PadClient.PadInfo?,
    padNotice: String,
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
    // Transport and battery are worth showing. The layer mask and the device
    // identifier are not: they are firmware internals, not things a user acts on.
    val pad = when {
        padBusy -> "Finding pad"
        padReady -> buildList {
            add("Pad connected")
            padInfo?.let {
                add(it.transportName)
                if (it.battery != 0xFF) add("${it.battery}%")
            }
        }.joinToString(", ")
        padNotice.isNotEmpty() -> padNotice
        else -> "Pad not connected"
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
        Spacer(Modifier.height(4.dp))
        Text(
            pad,
            style = MaterialTheme.typography.bodySmall,
            color = if (padNotice.isNotEmpty() && !padReady) colors.error else colors.onSurfaceVariant,
            modifier = Modifier.padding(start = 18.dp),
        )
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

/** Microphone glyph, drawn inline like the Bluetooth rune: no 10 MB icon dependency. */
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

/**
 * Pad link affordance, the same pattern SecretPad uses: one Bluetooth glyph in the title
 * row, tap to find and connect, and the glyph itself carries the state.
 *
 * Lucide's bluetooth geometry is drawn inline rather than pulled from an icon
 * dependency: it is ten lines of path, and material-icons-extended is 10 MB for it.
 * Shape changes only on a real state change (connected vs not), so a failed scan does
 * not make the icon flicker between glyphs.
 */
@Composable
private fun PadIcon(ready: Boolean, busy: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tint = when {
        ready -> colors.primary
        busy -> Color(0xFFE0A65F)
        else -> colors.onSurfaceVariant
    }
    val label = when {
        ready -> "Pad connected. Tap to reconnect."
        busy -> "Finding pad."
        else -> "Pad not connected. Tap to connect."
    }
    IconButton(onClick = onClick) {
        Canvas(
            Modifier
                .size(24.dp)
                .semantics { contentDescription = label },
        ) {
            val s = size.minDimension / 24f
            translate((size.width - 24f * s) / 2f, (size.height - 24f * s) / 2f) {
                scale(s, Offset.Zero) { drawBluetoothGlyph(tint, ready, busy) }
            }
        }
    }
}

/** Bluetooth rune; side ticks when connected, a slash when it is not. */
private fun DrawScope.drawBluetoothGlyph(tint: Color, connected: Boolean, busy: Boolean) {
    val stroke = Stroke(width = 2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val rune = Path().apply {
        moveTo(7f, 7f)
        lineTo(17f, 17f)
        lineTo(12f, 22f)
        lineTo(12f, 2f)
        lineTo(17f, 7f)
        lineTo(7f, 17f)
    }
    drawPath(rune, tint, style = stroke)
    when {
        connected -> {
            drawLine(tint, Offset(18f, 12f), Offset(21f, 12f), 2f, StrokeCap.Round)
            drawLine(tint, Offset(3f, 12f), Offset(6f, 12f), 2f, StrokeCap.Round)
        }
        busy -> Unit // plain rune: searching, not an error
        else -> drawLine(tint, Offset(2f, 2f), Offset(22f, 22f), 2f, StrokeCap.Round)
    }
}

private class EngineHolder {
    var transcriber: Transcriber? = null
}

private suspend fun pickPad(pad: PadClient, prefs: android.content.SharedPreferences): BluetoothDevice? {
    for (device in padCandidates(pad, prefs)) {
        // connect() does discovery and fails if the manager service is missing, so a
        // wrong identity in the bond table is skipped instead of reported as a failure.
        if (pad.connect(device)) return device
    }
    // Nothing bonded answered: the pad may be advertising under its app identity, or
    // bonded under an identity Android no longer lists. One scan, then one attempt.
    val scanned = scanOnce(pad) ?: return null
    return if (pad.connect(scanned)) scanned else null
}

/** One scan, first hit only. Stops the scan as soon as a device answers. */
private suspend fun scanOnce(pad: PadClient): BluetoothDevice? = runCatching {
    kotlinx.coroutines.withTimeoutOrNull(25_000) {
        pad.scan().firstOrNull()?.device
    }
}.getOrNull()

/**
 * Devices worth trying, in order.
 *
 * Both pad identities are bonded under the same cached name, so the list is a
 * candidate set, not an answer: the keyboard identity (...:DF) has no manager
 * service and is skipped by connect(). A remembered address goes first because it
 * is the only one that survives a restart without a name lookup.
 */
private suspend fun padCandidates(
    pad: PadClient,
    prefs: android.content.SharedPreferences,
): List<BluetoothDevice> {
    val candidates = LinkedHashSet<BluetoothDevice>()
    prefs.getString(PAD_ADDRESS, null)?.let { address -> pad.deviceFor(address)?.let(candidates::add) }
    val bonded = runCatching { pad.bondedCandidates() }.getOrElse { emptyList() }
    bonded.forEach(candidates::add)
    Log.i("PadClient", "candidates=${candidates.size} bonded=${bonded.size}")
    return candidates.toList()
}
