package com.nacly.handset

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Where the two big ONNX graphs come from and where they live.
 *
 * Shared by the main screen and the bubble service: both need the same check and
 * the same download, and a second copy of this URL would drift.
 */
const val MODEL_BASE =
    "https://github.com/little-salt-bot/dictation-handset-models/releases/download/model-v1"

fun modelDir(context: Context): File =
    File(context.filesDir, "models").apply { mkdirs() }

/** Where the engine loads from: the folder in settings when set, else the built-in one. */
fun modelDir(context: Context, settings: Settings): File {
    val custom = settings.modelPath.trim()
    return if (custom.isEmpty()) modelDir(context) else File(custom)
}

/**
 * One model folder: an encoder graph, a cached decoder graph, and optionally its
 * own token table, prompt ids and mel front end. Absent files fall back to the
 * copies inside the APK, so a folder with only the two graphs also works.
 */
data class ModelFiles(
    val dir: File,
    val encoder: File,
    val decoder: File,
    val vocab: File?,
    val prompt: File?,
    val features: File?,
) {
    val bytes: Long get() = encoder.length() + decoder.length()
}

/**
 * Finds the graphs by name inside a folder.
 *
 * Names are matched loosely on the stem (encoder / decoder) and the .onnx suffix,
 * so encoder.onnx, encoder_int8.onnx and encoder_fp16.onnx all work. The layer and
 * head counts come from the graph itself at load time.
 */
fun findModel(dir: File): ModelFiles? {
    val files = dir.listFiles()?.filter { it.isFile } ?: return null
    fun pick(stem: String, suffix: String): File? =
        files.filter { it.name.startsWith(stem, ignoreCase = true) && it.name.endsWith(suffix, ignoreCase = true) }
            .minByOrNull { it.name }
    val encoder = pick("encoder", ".onnx") ?: return null
    val decoder = pick("decoder", ".onnx") ?: return null
    return ModelFiles(
        dir = dir,
        encoder = encoder,
        decoder = decoder,
        vocab = pick("vocab", ".txt"),
        prompt = pick("prompt", ".json"),
        features = pick("features", ".onnx"),
    )
}

fun modelFilesPresent(dir: File): Boolean = findModel(dir) != null

suspend fun downloadModel(
    context: Context,
    dir: File,
    onProgress: (Float) -> Unit,
): Boolean = withContext(Dispatchers.IO) {
    val files = listOf("encoder_int8.onnx", "decoder_cached_int8.onnx")
    for (name in files) {
        val target = File(dir, name)
        if (target.length() > 1_000_000) continue
        val connection = (URL("$MODEL_BASE/$name").openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
        }
        try {
            if (connection.responseCode !in 200..299) return@withContext false
            val expected = connection.contentLengthLong
            val temp = File(dir, "$name.part")
            connection.inputStream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(1 shl 16)
                    var written = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        written += read
                        if (expected > 0) onProgress((written.toFloat() / expected).coerceIn(0f, 1f))
                    }
                }
            }
            if (!temp.renameTo(target)) return@withContext false
        } finally {
            connection.disconnect()
        }
    }
    true
}
