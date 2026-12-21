package com.nacly.handset

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Token ids to text.
 *
 * The model's decoder is a SentencePiece BPE with a byte-fallback decoder, so a
 * token table of precomputed bytes is enough: concatenate the bytes for every id,
 * then decode once as UTF-8. Special and control tokens ship as zero-length
 * entries and are simply skipped.
 */
class Vocab(private val table: Array<ByteArray>) {

    fun decode(ids: IntArray): String {
        val out = ByteArrayOutputStream(ids.size * 4)
        for (id in ids) {
            if (id in table.indices) out.write(table[id])
        }
        return String(out.toByteArray(), Charsets.UTF_8).trim()
    }

    companion object {
        fun load(context: Context): Vocab {
            val lines = context.assets.open("vocab.txt").bufferedReader().use { it.readLines() }
            return fromLines(lines)
        }

        /** A model that ships its own token table (vocab.txt beside the graphs). */
        fun load(file: File): Vocab = fromLines(file.readLines())

        private fun fromLines(lines: List<String>): Vocab {
            val table = Array(lines.size) { index ->
                val hex = lines[index].trim()
                if (hex.isEmpty()) ByteArray(0) else ByteArray(hex.length / 2) { i ->
                    hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
            }
            return Vocab(table)
        }
    }
}
