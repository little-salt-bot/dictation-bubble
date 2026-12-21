package com.nacly.handset

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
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
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

/**
 * Confide has no dictation screen of its own. The bubble and the tile do the
 * dictation; this screen only shows the model and opens Settings.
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

@OptIn(ExperimentalMaterial3Api::class)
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
    var showSettings by remember { mutableStateOf(false) }

    if (showSettings) {
        SettingsScreen(
            settings = settings,
            onChange = {
                settings = it.validated(allowBlankRules = true)
                Settings.save(context, settings)
            },
            onClose = { showSettings = false },
        )
        return
    }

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
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val custom = settings.modelPath.isNotBlank()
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
                            ModelStage.Ready -> "Dictation runs on this phone. The bubble and the Quick Settings tile are the input."
                            ModelStage.Missing -> if (custom) {
                                "Model folder: ${settings.modelPath}. It needs encoder*.onnx and decoder*.onnx."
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
                        Spacer(Modifier.height(4.dp))
                        Button(onClick = {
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
                        }) { Text("Download model") }
                    }
                }
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showSettings = true }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Settings", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Icon(
                        Icons.Filled.Settings,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
