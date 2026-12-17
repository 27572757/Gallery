@file:Suppress("MagicNumber", "TooGenericExceptionCaught")

package org.fossify.gallery.smartsearch

import java.io.File
import org.json.JSONObject

/**
 * Minimal CLIP byte-level BPE tokenizer (same algorithm as OpenAI CLIP /
 * Hugging Face CLIPTokenizer), implemented in pure Kotlin so no extra
 * native tokenizer library is needed on-device.
 *
 * Input files (downloaded with the model): vocab.json + merges.txt.
 * Output: token ids padded/truncated to [CONTEXT_LENGTH] with
 * <|startoftext|> ... <|endoftext|> and zero padding.
 */
class ClipTokenizer(vocabFile: File, mergesFile: File) {

    private val encoder: HashMap<String, Int> = HashMap()
    private val bpeRanks: HashMap<Pair<String, String>, Int> = HashMap()
    private val byteEncoder: Map<Int, Char> = buildByteEncoder()
    private val cache = HashMap<String, List<String>>()

    val startToken: Int
    val endToken: Int

    init {
        val vocab = JSONObject(vocabFile.readText())
        val keys = vocab.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            encoder[key] = vocab.getInt(key)
        }
        var rank = 0
        mergesFile.forEachLine { line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val parts = trimmed.split(" ")
                if (parts.size == 2) {
                    bpeRanks[parts[0] to parts[1]] = rank++
                }
            }
        }
        startToken = encoder["<|startoftext|>"] ?: 49406
        endToken = encoder["<|endoftext|>"] ?: 49407
    }

    fun encode(text: String): LongArray {
        val ids = ArrayList<Int>()
        ids.add(startToken)
        val cleaned = text.lowercase()
            .replace(Regex("\\s+"), " ")
            .trim()
        for (token in tokenPattern.findAll(cleaned)) {
            val piece = token.value
            val byteEncoded = buildString {
                for (byte in piece.toByteArray(Charsets.UTF_8)) {
                    append(byteEncoder[byte.toInt() and 0xFF])
                }
            }
            for (bpeToken in bpe(byteEncoded)) {
                encoder[bpeToken]?.let { ids.add(it) }
            }
        }
        ids.add(endToken)
        val result = LongArray(CONTEXT_LENGTH)
        val count = minOf(ids.size, CONTEXT_LENGTH)
        for (i in 0 until count) {
            result[i] = ids[i].toLong()
        }
        if (ids.size > CONTEXT_LENGTH) {
            result[CONTEXT_LENGTH - 1] = endToken.toLong()
        }
        return result
    }

    private fun bpe(token: String): List<String> {
        cache[token]?.let { return it }
        var word = token.map { it.toString() }.toMutableList()
        if (word.isEmpty()) return emptyList()
        word[word.lastIndex] = word[word.lastIndex] + "</w>"
        while (word.size > 1) {
            var bestPair: Pair<String, String>? = null
            var bestRank = Int.MAX_VALUE
            for (i in 0 until word.size - 1) {
                val pair = word[i] to word[i + 1]
                val rank = bpeRanks[pair]
                if (rank != null && rank < bestRank) {
                    bestRank = rank
                    bestPair = pair
                }
            }
            if (bestPair == null) break
            val merged = ArrayList<String>()
            var i = 0
            while (i < word.size) {
                if (i < word.size - 1 && word[i] == bestPair.first && word[i + 1] == bestPair.second) {
                    merged.add(word[i] + word[i + 1])
                    i += 2
                } else {
                    merged.add(word[i])
                    i++
                }
            }
            word = merged
        }
        cache[token] = word
        return word
    }

    companion object {
        const val CONTEXT_LENGTH = 77

        // CLIP pre-tokenization pattern (simplified, no contractions table:
        // apostrophe forms are split by the pattern itself)
        private val tokenPattern = Regex(
            "<\\|startoftext\\|>|<\\|endoftext\\|>|'s|'t|'re|'ve|'m|'ll|'d|" +
                "[\\p{L}]+|[\\p{N}]|[^\\s\\p{L}\\p{N}]+",
            RegexOption.IGNORE_CASE
        )

        private fun buildByteEncoder(): Map<Int, Char> {
            val bytes = ArrayList<Int>()
            for (b in '!'.code..'~'.code) bytes.add(b)
            for (b in '¡'.code..'¬'.code) bytes.add(b)
            for (b in '®'.code..'ÿ'.code) bytes.add(b)
            val chars = ArrayList<Int>(bytes)
            var n = 0
            for (b in 0..255) {
                if (b !in bytes) {
                    bytes.add(b)
                    chars.add(256 + n)
                    n++
                }
            }
            val result = HashMap<Int, Char>()
            for (i in bytes.indices) {
                result[bytes[i]] = chars[i].toChar()
            }
            return result
        }
    }
}
