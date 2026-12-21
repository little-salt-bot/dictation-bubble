package com.nacly.handset

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Peak amplitude of the microphone, 0..1, readable from anywhere that draws a level.
 *
 * [AudioCapture] writes it every chunk while recording and clears it on stop, so the
 * bubble can follow the voice without holding a reference to the capture.
 */
object MicLevel {
    @Volatile var value: Float = 0f
}

/**
 * 16 kHz mono float capture straight into memory.
 *
 * The model wants float32 at 16 kHz, and AudioRecord can deliver exactly that
 * on API 28+, so there is no resampling step and no WAV round trip.
 */
class AudioCapture(private val sampleRate: Int = 16_000) {

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    private val buffer = ByteArrayOutputStream(sampleRate * 4 * 30)
    @Volatile private var running = false
    @Volatile var level: Float = 0f
        private set

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val minBytes = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBytes <= 0) {
            Log.e(TAG, "device cannot capture float PCM at $sampleRate Hz")
            return false
        }
        val rec = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBytes * 2)
            .build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord did not initialise")
            rec.release()
            return false
        }

        synchronized(buffer) { buffer.reset() }
        record = rec
        running = true
        rec.startRecording()

        worker = thread(name = "audio-capture", isDaemon = true) {
            // 40 ms chunks: fast enough for the bubble to follow the voice, and the
            // transcription does not care how the samples are split.
            val chunk = FloatArray(sampleRate / 25)
            while (running) {
                val read = rec.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING)
                if (read <= 0) continue
                var peak = 0f
                val bytes = ByteArray(read * 4)
                val view = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
                for (i in 0 until read) {
                    view.put(chunk[i])
                    val magnitude = if (chunk[i] < 0) -chunk[i] else chunk[i]
                    if (magnitude > peak) peak = magnitude
                }
                level = peak
                MicLevel.value = peak
                synchronized(buffer) { buffer.write(bytes) }
            }
        }
        return true
    }

    /** Stops capture and returns every sample taken since [start]. */
    fun stop(): FloatArray {
        if (!running) return FloatArray(0)
        running = false
        worker?.join(500)
        worker = null
        record?.let {
            runCatching { it.stop() }
            it.release()
        }
        record = null
        level = 0f
        MicLevel.value = 0f

        val bytes = synchronized(buffer) {
            val copy = buffer.toByteArray()
            buffer.reset()
            copy
        }
        val floats = FloatArray(bytes.size / 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asFloatBuffer().get(floats)
        return floats
    }

    companion object {
        private const val TAG = "AudioCapture"

        /**
         * Reads a mono 16 kHz RIFF/WAVE file into float samples.
         *
         * Test aid: `adb shell am start -n com.nacly.handset/.MainActivity --es wav /sdcard/x.wav`
         * transcribes a file instead of the microphone, which makes the engine measurable on
         * device without a speaker in the room. Rejects anything that is not mono 16 kHz.
         */
        fun readWav16k(file: File): FloatArray {
            val bytes = file.readBytes()
            require(bytes.size > 44 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") {
                "not a RIFF/WAVE file: ${file.name}"
            }
            val order = ByteOrder.LITTLE_ENDIAN
            var pos = 12
            var channels = 0
            var rate = 0
            var bits = 0
            var format = 0
            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4)
                val size = ByteBuffer.wrap(bytes, pos + 4, 4).order(order).int
                val body = pos + 8
                when (id) {
                    "fmt " -> {
                        val buf = ByteBuffer.wrap(bytes, body, minOf(size, bytes.size - body)).order(order)
                        format = buf.short.toInt()
                        channels = buf.short.toInt()
                        rate = buf.int
                        buf.int // byte rate
                        buf.short // block align
                        bits = buf.short.toInt()
                    }
                    "data" -> {
                        require(channels == 1) { "expected mono, found $channels channels" }
                        require(rate == 16_000) { "expected 16000 Hz, found $rate Hz" }
                        val end = minOf(body + size, bytes.size)
                        val pcm = ByteBuffer.wrap(bytes, body, end - body).order(order)
                        return when {
                            format == 3 && bits == 32 -> FloatArray((end - body) / 4).also { pcm.asFloatBuffer().get(it) }
                            format == 1 && bits == 16 -> FloatArray((end - body) / 2).also { out ->
                                for (i in out.indices) out[i] = pcm.short / 32768f
                            }
                            else -> throw IllegalArgumentException("unsupported WAV: format=$format bits=$bits")
                        }
                    }
                }
                pos = body + size + (size and 1)
            }
            throw IllegalArgumentException("no data chunk in ${file.name}")
        }
    }
}
