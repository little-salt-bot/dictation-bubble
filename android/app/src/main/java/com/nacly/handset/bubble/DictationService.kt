package com.nacly.handset.bubble

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.nacly.handset.AudioCapture
import com.nacly.handset.Settings
import com.nacly.handset.Transcriber
import com.nacly.handset.modelDir
import com.nacly.handset.modelFilesPresent
import com.nacly.handset.outgoingText
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One take: record, transcribe with Cohere on the phone, put the text where the
 * bubble's contract says. Started by the bubble tap or the Quick Settings tile,
 * both of which send ACTION_TOGGLE; the state in DictationBus decides what the
 * toggle means.
 */
class DictationService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** The keyboard that was active before this take switched it, or null. */
    private var switchedFrom: String? = null
    private val capture = AudioCapture()
    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Confide", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Confide is listening"
                }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_TOGGLE) {
            ACTION_TOGGLE -> toggle()
            ACTION_CANCEL -> cancel()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun toggle() {
        when (DictationBus.state) {
            BubbleState.Idle -> startRecording()
            BubbleState.Recording -> stopAndTranscribe()
            BubbleState.Busy -> Unit
        }
    }

    /** Long-press on the bubble, or Cancel in the notification: drop the take. */
    private fun cancel() {
        if (DictationBus.state != BubbleState.Recording) return
        capture.stop()
        Log.i(TAG, "cancelled")
        Toast.makeText(this, "Cancelled", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun startRecording() {
        // The field is focused now: keep its connection for the end of the take.
        ConfideImeService.captureConnection()
        switchKeyboardForTake()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "no microphone permission")
            finish()
            return
        }
        if (!enterForeground()) {
            finish()
            return
        }
        if (!capture.start()) {
            Log.e(TAG, "microphone refused to start")
            finish()
            return
        }
        // Load the model while the user is still talking: a cold load takes seconds
        // and would otherwise land between the tap and the text.
        warmUp(this)
        DictationBus.set(BubbleState.Recording)
        DictationTileService.refresh(this)
        // Rebuild with the Cancel action, which only recording shows.
        updateNotification("Listening")
        Log.i(TAG, "listening")
    }

    private fun stopAndTranscribe() {
        if (DictationBus.state != BubbleState.Recording) return
        val samples = capture.stop()
        DictationBus.set(BubbleState.Busy)
        DictationTileService.refresh(this)
        updateNotification("Transcribing")
        Log.i(TAG, "stopped: ${samples.size} samples")
        if (samples.size < MIN_SAMPLES) {
            Log.i(TAG, "too short")
            finish()
            return
        }
        val settings = Settings.load(this)
        val dir = modelDir(this, settings)
        if (!modelFilesPresent(dir)) {
            Log.e(TAG, "model missing at $dir")
            Toast.makeText(this, "Open Confide once to download the model", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        scope.launch {
            val outcome = withContext(Dispatchers.Default) {
                runCatching {
                    ensureTranscriber(dir, settings.threads)
                        .transcribe(samples, settings.language, settings.transcriptMode)
                }
            }
            waitForIme()
            outcome.onSuccess { result ->
                val text = outgoingText(result.text, settings)
                Log.i(
                    TAG,
                    "heard ${result.text.length} chars in ${result.totalMs}ms " +
                        "(fe=${result.feMs} enc=${result.encMs} dec=${result.decMs} " +
                        "steps=${result.steps} audio=${result.audioMs}ms)"
                )
                if (text.isNotBlank()) deliver(text, settings)
            }.onFailure { Log.e(TAG, "transcribe failed: ${it.message}", it) }
            finish()
        }
    }

    /**
     * Points the system keyboard at the invisible Confide keyboard for this take, so
     * commitText has a connection whatever keyboard the user types with. Put back in
     * [finish] after the text is delivered.
     */
    private fun switchKeyboardForTake() {
        if (!Settings.load(this).autoSwitchIme) return
        if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.i(TAG, "auto switch skipped: no WRITE_SECURE_SETTINGS grant")
            return
        }
        val current = android.provider.Settings.Secure.getString(
            contentResolver,
            android.provider.Settings.Secure.DEFAULT_INPUT_METHOD,
        )
        if (current == null || current.startsWith(packageName)) return
        runCatching {
            ConfideImeService.transient = true
            android.provider.Settings.Secure.putString(
                contentResolver,
                android.provider.Settings.Secure.DEFAULT_INPUT_METHOD,
                CONFIDE_IME,
            )
            switchedFrom = current
            // The take panel replaces the bubble for this take.
            KeyWatcherService.instance?.hideBubble()
            Log.i(TAG, "keyboard switched to Confide from $current")
        }.onFailure {
            ConfideImeService.transient = false
            Log.e(TAG, "keyboard switch failed: ${it.message}")
        }
    }

    /** Puts the old keyboard back. Safe to call when no switch happened. */
    private fun restoreKeyboard() {
        val back = switchedFrom ?: return
        switchedFrom = null
        runCatching {
            android.provider.Settings.Secure.putString(
                contentResolver,
                android.provider.Settings.Secure.DEFAULT_INPUT_METHOD,
                back,
            )
            Log.i(TAG, "keyboard back to $back")
        }.onFailure { Log.e(TAG, "keyboard restore failed: ${it.message}") }
        ConfideImeService.transient = false
    }

    /** The switched keyboard needs a moment to bind before it has a connection. */
    private suspend fun waitForIme() {
        if (switchedFrom == null) return
        withContext(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + 2_000
            while (ConfideImeService.active == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
        }
    }

    private fun deliver(text: String, settings: Settings) {
        val accessibility = KeyWatcherService.instance
        val keyboard = ConfideImeService.active
        val failure = if (keyboard == null) ConfideImeService.whyInactive else keyboard.commit(text)
        val committed = failure == null
        if (failure != null) Log.i(TAG, "ime did not commit: $failure")
        val how = when {
            // Clipboard only: the picker says so, so do exactly that.
            settings.bubbleInsertMode == com.nacly.handset.INSERT_CLIPBOARD -> {
                Inserter.copyToClipboard(this, text)
                "clipboard"
            }
            // The Confide keyboard is on screen: commitText lands at the cursor with
            // no clipboard and no read of the field.
            committed -> "ime"
            // Paste fallback off: the bubble will not touch the clipboard, so a take
            // that cannot commit goes nowhere and says so.
            !settings.pasteFallback -> {
                Log.i(TAG, "paste fallback is off, take goes nowhere: $failure")
                "blocked"
            }
            accessibility != null -> accessibility.insert(
                text,
                settings.bubbleInsertMode,
                settings.clearClipboardAfterPaste,
            )
            else -> {
                Inserter.copyToClipboard(this, text)
                "clipboard"
            }
        }
        Log.i(TAG, "delivered=$how chars=${text.length}")
        when (how) {
            "clipboard" -> Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
            "none" -> Toast.makeText(this, "No text field to type into", Toast.LENGTH_SHORT).show()
            "blocked" -> Toast.makeText(
                this,
                "Paste is off. Keyboard: $failure",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun enterForeground(): Boolean {
        if (foreground) return true
        val notification = buildNotification("Listening")
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            foreground = true
            true
        } catch (t: Throwable) {
            // Android 14+ while-in-use: a background start is refused with a
            // SecurityException. The caller falls back to GateActivity.
            Log.e(TAG, "foreground start refused: ${t.message}")
            false
        }
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Confide")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (DictationBus.state == BubbleState.Recording) {
            val cancel = PendingIntent.getService(
                this,
                1,
                Intent(this, DictationService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, "Cancel", cancel)
        }
        return builder.build()
    }

    private fun finish() {
        restoreKeyboard()
        // The bubble was hidden for the take panel. The keyboard change may not look
        // like a change to the window watcher, so ask for the bubble back.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            KeyWatcherService.instance?.refreshBubble()
        }, 400)
        DictationBus.set(BubbleState.Idle)
        DictationTileService.refresh(this)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        foreground = false
        stopSelf()
    }

    companion object {
        private const val TAG = "DictationService"
        private const val CHANNEL = "dictation"
        private const val NOTIF_ID = 41

        private const val CONFIDE_IME =
            "com.nacly.dctbubble/com.nacly.handset.bubble.ConfideImeService"

        /** 0.5 s at 16 kHz: below this there is nothing to transcribe. */
        private const val MIN_SAMPLES = 8_000

        const val ACTION_TOGGLE = "com.nacly.dctbubble.action.TOGGLE"
        const val ACTION_CANCEL = "com.nacly.dctbubble.action.CANCEL"

        @Volatile private var appContext: Context? = null
        @Volatile private var transcriber: Transcriber? = null
        @Volatile private var transcriberDir: String = ""
        private val warming = AtomicBoolean(false)

        /**
         * Loads the model in the background. Called when the keyboard opens and when a
         * take starts, so the load overlaps the speech instead of following it. Safe
         * to call from any thread and any number of times; no-op once loaded.
         */
        fun warmUp(context: Context) {
            val app = context.applicationContext
            appContext = app
            if (transcriber != null || !warming.compareAndSet(false, true)) return
            val settings = Settings.load(app)
            val dir = modelDir(app, settings)
            if (!modelFilesPresent(dir)) {
                warming.set(false)
                return
            }
            Thread({
                try {
                    val started = System.nanoTime()
                    val engine = ensureTranscriber(dir, settings.threads)
                    Log.i(TAG, "model warm in ${(System.nanoTime() - started) / 1_000_000}ms")
                    engine.warm()
                } catch (t: Throwable) {
                    Log.w(TAG, "warm-up failed: ${t.message}")
                } finally {
                    warming.set(false)
                }
            }, "confide-warm").start()
        }

        /**
         * One loaded engine for every take. Loading costs seconds and GB of RAM.
         *
         * The folder is part of the identity: a different model in settings replaces
         * the loaded engine instead of keeping the old one alive.
         */
        private fun ensureTranscriber(dir: File, threads: Int): Transcriber {
            val path = dir.absolutePath
            transcriber?.let { if (transcriberDir == path) return it }
            synchronized(this) {
                transcriber?.let { if (transcriberDir == path) return it }
                val context = appContext ?: error("service not created")
                val loaded = Transcriber.load(context, dir, threads)
                transcriber?.close()
                transcriber = loaded
                transcriberDir = path
                return loaded
            }
        }
    }
}
