package com.nacly.handset

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

/**
 * Confide has one screen: the settings. Dictation itself is the bubble, the Quick
 * Settings tile or the keyboard, and the model status sits at the top of the page.
 */
class MainActivity : ComponentActivity() {

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions()
        logKeyboards()
        setContent {
            HandsetTheme {
                ConfideApp()
            }
        }
    }

    private fun logKeyboards() {
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java) ?: return
        val listed = imm.inputMethodList.map { it.id }
        val enabled = imm.enabledInputMethodList.map { it.id }
        Log.i("Confide", "Keyboards listed=$listed enabled=$enabled")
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

private enum class ModelStage { Missing, Downloading, Ready, Error }

@Composable
private fun ConfideApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf(Settings.load(context)) }
    val dir = modelDir(context, settings)
    // A different model folder can be selected at any time, so the card follows the
    // settings instead of only the first folder looked at.
    var stage by remember(dir) {
        mutableStateOf(if (modelFilesPresent(dir)) ModelStage.Ready else ModelStage.Missing)
    }
    var progress by remember { mutableStateOf(0f) }
    var status by remember { mutableStateOf("") }

    SettingsScreen(
        settings = settings,
        onChange = {
            settings = it.validated(allowBlankRules = true)
            Settings.save(context, settings)
        },
        modelCard = {
            ModelStatusCard(
                stage = stage,
                progress = progress,
                status = status,
                custom = settings.modelPath.isNotBlank(),
                modelPath = settings.modelPath,
                onDownload = {
                    stage = ModelStage.Downloading
                    progress = 0f
                    scope.launch {
                        val ok = downloadModel(context, dir) { fraction -> progress = fraction }
                        if (ok) {
                            stage = ModelStage.Ready
                        } else {
                            stage = ModelStage.Error
                            status = "Download failed. Tap to retry."
                        }
                    }
                },
            )
        },
    )
}

@Composable
private fun ModelStatusCard(
    stage: ModelStage,
    progress: Float,
    status: String,
    custom: Boolean,
    modelPath: String,
    onDownload: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                when (stage) {
                    ModelStage.Ready -> "Model ready"
                    ModelStage.Missing -> if (custom) "No model in that folder" else "Model not downloaded"
                    ModelStage.Downloading -> "Downloading model"
                    ModelStage.Error -> "Download failed"
                },
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                when (stage) {
                    ModelStage.Ready -> "Dictation runs on this phone. The bubble, the tile and the keyboard are the input."
                    ModelStage.Missing -> if (custom) {
                        "Model folder: $modelPath. It needs encoder*.onnx and decoder*.onnx."
                    } else {
                        "The model downloads once (about 456 MB) and stays on the phone."
                    }
                    ModelStage.Downloading -> "${(progress * 100).toInt()}%"
                    ModelStage.Error -> status
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (stage == ModelStage.Downloading) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (!custom && (stage == ModelStage.Missing || stage == ModelStage.Error)) {
                androidx.compose.foundation.layout.Spacer(Modifier.height(4.dp))
                Button(onClick = onDownload) { Text("Download model") }
            }
        }
    }
}
