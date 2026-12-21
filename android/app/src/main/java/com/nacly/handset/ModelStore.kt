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

fun modelFilesPresent(dir: File): Boolean =
    listOf("encoder_int8.onnx", "decoder_cached_int8.onnx").all { File(dir, it).length() > 1_000_000 }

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
