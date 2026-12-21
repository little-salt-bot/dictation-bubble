package com.nacly.handset

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import org.json.JSONObject

/**
 * Three ONNX graphs, run in order: log-mel front end, encoder, decoder.
 *
 * The decoder keeps a KV cache, threaded by hand: one token in, one token out,
 * eight cache tensors in and out. The prompt is fed one token at a time too, so
 * a call never has more than one query and the graph needs no causal mask and
 * no data-dependent branch.
 *
 * Measured on a 4-core desktop, 10.02 s clip: features 0.06 s, encoder 0.97 s,
 * decoder 1.64 s over 41 steps. 0.27x real time.
 */
class Transcriber private constructor(
    private val env: OrtEnvironment,
    private val feSession: OrtSession,
    private val encSession: OrtSession,
    private val decSession: OrtSession,
    private val vocab: Vocab,
    private val prompt: JSONObject,
) {

    data class Result(
        val text: String,
        val feMs: Long,
        val encMs: Long,
        val decMs: Long,
        val steps: Int,
        val audioMs: Long,
    ) {
        val totalMs: Long get() = feMs + encMs + decMs
        val realtimeFactor: Double get() = totalMs.toDouble() / audioMs.coerceAtLeast(1)
    }

    /**
     * @param audio mono 16 kHz float samples in [-1, 1]
     */
    fun transcribe(audio: FloatArray, language: String = "en", mode: String = "clean"): Result {
        val promptIds = buildPrompt(language, mode)
        // Leading and trailing silence costs encoder time and invites invented words.
        val speech = trimSilence(audio)
        val audioMs = speech.size * 1000L / SAMPLE_RATE

        var feMs = 0L
        var encMs = 0L
        var decMs = 0L
        var steps = 0
        val generated = ArrayList<Int>(64)

        val waveform = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(speech), longArrayOf(1, speech.size.toLong())
        )
        try {
            var t0 = System.nanoTime()
            val feOut = feSession.run(mapOf("waveform" to waveform))
            feMs = (System.nanoTime() - t0) / 1_000_000
            try {
                val features = feOut.get("input_features").get() as OnnxTensor
                // The mask leaves the graph as int32 after optimisation; the
                // encoder graph was traced with int64, so rebuild it.
                val maskValues = longValues(feOut.get("attention_mask").get() as OnnxTensor)
                val mask = OnnxTensor.createTensor(
                    env,
                    LongBuffer.wrap(maskValues),
                    longArrayOf(1, maskValues.size.toLong()),
                )
                try {
                    t0 = System.nanoTime()
                    val encOut = encSession.run(
                        mapOf("input_features" to features, "attention_mask" to mask)
                    )
                    encMs = (System.nanoTime() - t0) / 1_000_000
                    try {
                        val hidden = encOut.get("encoder_hidden").get() as OnnxTensor
                        val encMaskValues = longValues(encOut.get("encoder_mask").get() as OnnxTensor)
                        val encMask = OnnxTensor.createTensor(
                            env,
                            LongBuffer.wrap(encMaskValues),
                            longArrayOf(1, encMaskValues.size.toLong()),
                        )
                        try {
                            t0 = System.nanoTime()
                            val outcome = decode(promptIds, hidden, encMask, generated)
                            decMs = (System.nanoTime() - t0) / 1_000_000
                            steps = outcome
                        } finally {
                            encMask.close()
                        }
                    } finally {
                        encOut.close()
                    }
                } finally {
                    mask.close()
                }
            } finally {
                feOut.close()
            }
        } finally {
            waveform.close()
        }

        return Result(
            text = vocab.decode(generated.toIntArray()),
            feMs = feMs,
            encMs = encMs,
            decMs = decMs,
            steps = steps,
            audioMs = audioMs,
        )
    }

    /**
     * Runs one half-second clip through the whole pipeline.
     *
     * The first inference of a session allocates its memory arenas and repacks
     * quantized weights; on a phone that costs noticeably more than later runs. A
     * warm-up hides it behind the user's speech instead of in front of the text.
     */
    fun warm() {
        val started = System.nanoTime()
        runCatching { transcribe(FloatArray(SAMPLE_RATE / 2)) }
            .onSuccess { Log.i(TAG, "warm run in ${(System.nanoTime() - started) / 1_000_000}ms") }
            .onFailure { Log.w(TAG, "warm run failed: ${it.message}") }
    }

    /**
     * Drops silence off both ends, keeping 150 ms of air around the speech.
     *
     * A take is often tap, pause, talk, tap, pause, so half the audio can be room
     * tone. The encoder costs time per frame, so that air is paid for twice: in the
     * wait and in the risk of a quiet hallucinated word.
     */
    private fun trimSilence(audio: FloatArray): FloatArray {
        val window = SAMPLE_RATE / 50 // 20 ms
        if (audio.size < window * 10) return audio
        val frames = audio.size / window
        val rms = FloatArray(frames)
        var peak = 0f
        for (frame in 0 until frames) {
            var sum = 0f
            val base = frame * window
            for (i in 0 until window) {
                val v = audio[base + i]
                sum += v * v
            }
            val value = kotlin.math.sqrt(sum / window)
            rms[frame] = value
            if (value > peak) peak = value
        }
        val floor = maxOf(0.004f, peak * 0.08f)
        var first = 0
        while (first < frames && rms[first] < floor) first++
        if (first == frames) return audio // nothing above the floor: leave it as recorded
        var last = frames - 1
        while (last > first && rms[last] < floor) last--
        val pad = 7 // 140 ms
        val start = (first - pad).coerceAtLeast(0) * window
        val end = ((last + 1 + pad).coerceAtMost(frames)) * window
        val spokenMs = (end - start) * 1000L / SAMPLE_RATE
        val totalMs = audio.size * 1000L / SAMPLE_RATE
        if (end - start >= audio.size) return audio
        Log.i(TAG, "trimmed silence: $totalMs ms -> $spokenMs ms")
        return audio.copyOfRange(start, end)
    }

    /** Greedy loop with the cache held in the previous run's result. */
    private fun decode(
        promptIds: IntArray,
        hidden: OnnxTensor,
        encMask: OnnxTensor,
        generated: MutableList<Int>,
    ): Int {
        var cache: OrtSession.Result? = null
        val emptyKeys = ArrayList<OnnxTensor>(LAYERS)
        val emptyValues = ArrayList<OnnxTensor>(LAYERS)
        var steps = 0
        try {
            for (layer in 0 until LAYERS) {
                emptyKeys.add(
                    OnnxTensor.createTensor(
                        env, FloatBuffer.allocate(0), longArrayOf(1, KV_HEADS.toLong(), 0, HEAD_DIM)
                    )
                )
                emptyValues.add(
                    OnnxTensor.createTensor(
                        env, FloatBuffer.allocate(0), longArrayOf(1, KV_HEADS.toLong(), 0, HEAD_DIM)
                    )
                )
            }

            var nextIndex = 0
            while (steps < MAX_STEPS) {
                val token = if (nextIndex < promptIds.size) {
                    promptIds[nextIndex]
                } else {
                    generated[nextIndex - promptIds.size]
                }

                val ids = OnnxTensor.createTensor(
                    env, LongBuffer.wrap(longArrayOf(token.toLong())), longArrayOf(1, 1)
                )
                val feed = HashMap<String, OnnxTensor>(11)
                feed["input_ids"] = ids
                feed["encoder_hidden"] = hidden
                feed["encoder_mask"] = encMask
                for (layer in 0 until LAYERS) {
                    if (cache == null) {
                        feed["past_k$layer"] = emptyKeys[layer]
                        feed["past_v$layer"] = emptyValues[layer]
                    } else {
                        feed["past_k$layer"] = cache!!.get("new_k$layer").get() as OnnxTensor
                        feed["past_v$layer"] = cache!!.get("new_v$layer").get() as OnnxTensor
                    }
                }

                val out = ids.use { decSession.run(feed) }
                steps++
                nextIndex++

                val previous = cache
                cache = out
                previous?.close()

                // >= not >: logits after the LAST prompt token predict the first new token.
                // With >, the loop asked for generated[0] before anything had been sampled.
                if (nextIndex >= promptIds.size) {
                    val best = argmaxLastRow(out.get("logits").get() as OnnxTensor)
                    if (best == EOS) break
                    generated.add(best)
                }
                if (generated.size >= MAX_NEW_TOKENS) break
            }
        } finally {
            cache?.close()
            for (tensor in emptyKeys) tensor.close()
            for (tensor in emptyValues) tensor.close()
        }
        return steps
    }

    private fun argmaxLastRow(logits: OnnxTensor): Int {
        val vocabSize = logits.info.shape[2].toInt()
        val row = logits.floatBuffer
        val offset = row.limit() - vocabSize
        var best = 0
        var value = row.get(offset)
        for (index in 1 until vocabSize) {
            val candidate = row.get(offset + index)
            if (candidate > value) {
                value = candidate
                best = index
            }
        }
        return best
    }

    private fun longValues(tensor: OnnxTensor): LongArray {
        val shape = tensor.info.shape
        val count = shape.fold(1L) { acc, dim -> acc * dim }.toInt()
        val out = LongArray(count)
        when (val flat = tensor.value) {
            is Array<*> -> {
                @Suppress("UNCHECKED_CAST")
                val rows = flat as Array<Any>
                var index = 0
                for (row in rows) {
                    when (row) {
                        is LongArray -> for (v in row) out[index++] = v
                        is IntArray -> for (v in row) out[index++] = v.toLong()
                        else -> error("unexpected mask tensor element ${row::class.java}")
                    }
                }
            }
            else -> error("unexpected mask tensor ${flat::class.java}")
        }
        return out
    }

    private fun buildPrompt(language: String, mode: String): IntArray {
        val prefix = prompt.getJSONArray("prefix")
        val modes = prompt.getJSONObject("mode")
        val languages = prompt.getJSONObject("language")
        val ids = IntArray(prefix.length() + 2)
        for (i in 0 until prefix.length()) ids[i] = prefix.getInt(i)
        ids[prefix.length()] = modes.optInt(mode, modes.getInt("clean"))
        ids[prefix.length() + 1] = languages.optInt(language, languages.getInt("en"))
        Log.i(TAG, "prompt language=$language mode=$mode ids=${ids.joinToString(",")}")
        return ids
    }

    fun close() {
        feSession.close()
        encSession.close()
        decSession.close()
    }

    companion object {
        private const val TAG = "Transcriber"
        private const val SAMPLE_RATE = 16_000
        private const val EOS = 3
        private const val LAYERS = 4
        private const val KV_HEADS = 4
        private const val HEAD_DIM = 128L
        private const val MAX_NEW_TOKENS = 200
        private const val MAX_STEPS = 260

        fun load(context: Context, modelDir: File, threads: Int = 4): Transcriber {
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads.coerceIn(1, 8))
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }

            fun session(name: String): OrtSession {
                val started = System.nanoTime()
                val session = env.createSession(File(modelDir, name).absolutePath, options)
                Log.i(TAG, "loaded $name in ${(System.nanoTime() - started) / 1_000_000}ms")
                return session
            }

            // features.onnx is tiny (35 KB) and ships inside the APK, so it is never downloaded.
            fun assetSession(name: String): OrtSession {
                val started = System.nanoTime()
                val bytes = context.assets.open(name).use { it.readBytes() }
                val session = env.createSession(bytes, options)
                Log.i(TAG, "loaded $name from assets in ${(System.nanoTime() - started) / 1_000_000}ms")
                return session
            }

            val promptJson = context.assets.open("prompt_ids.json").bufferedReader().use {
                JSONObject(it.readText())
            }

            return Transcriber(
                env = env,
                feSession = assetSession("features.onnx"),
                encSession = session("encoder_int8.onnx"),
                decSession = session("decoder_cached_int8.onnx"),
                vocab = Vocab.load(context),
                prompt = promptJson,
            )
        }
    }
}
