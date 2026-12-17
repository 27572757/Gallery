@file:Suppress("MagicNumber", "TooGenericExceptionCaught", "SwallowedException")

package org.fossify.gallery.smartsearch

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.Closeable
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.sqrt

/**
 * CLIP ViT-B/32 embeddings on-device via ONNX Runtime.
 * Image and text vectors live in the same 512-dim space; both are
 * L2-normalized here so cosine similarity is a plain dot product.
 * Sessions are created lazily and only one is kept hot at a time by callers
 * (vision while indexing, text while searching).
 */
class SmartEmbedder(private val context: Context) : Closeable {

    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var visionSession: OrtSession? = null
    private var textSession: OrtSession? = null
    private var tokenizer: ClipTokenizer? = null

    private fun sessionOptions(): OrtSession.SessionOptions {
        val options = OrtSession.SessionOptions()
        try {
            options.addXnnpack(emptyMap())
        } catch (e: Exception) {
            // XNNPACK not available in this build: CPU EP still works
        }
        try {
            options.setIntraOpNumThreads(4)
        } catch (e: Exception) {
            // ignore
        }
        return options
    }

    private fun vision(): OrtSession {
        visionSession?.let { return it }
        val file = SmartModel.file(context, "vision_model.onnx")
        val session = environment.createSession(file.absolutePath, sessionOptions())
        visionSession = session
        return session
    }

    private fun text(): OrtSession {
        textSession?.let { return it }
        val file = SmartModel.file(context, "text_model.onnx")
        val session = environment.createSession(file.absolutePath, sessionOptions())
        textSession = session
        return session
    }

    private fun tokenizer(): ClipTokenizer {
        tokenizer?.let { return it }
        val created = ClipTokenizer(
            SmartModel.file(context, "vocab.json"),
            SmartModel.file(context, "merges.txt")
        )
        tokenizer = created
        return created
    }

    /** Embedding for one photo (any size; center-cropped to 224x224). */
    fun imageEmbedding(bitmap: Bitmap): FloatArray? {
        val input = preprocess(bitmap)
        val shape = longArrayOf(1, 3, IMAGE_SIZE.toLong(), IMAGE_SIZE.toLong())
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), shape).use { tensor ->
            vision().run(mapOf("pixel_values" to tensor)).use { result ->
                val output = extractVector(result)
                return output?.let { normalize(it) }
            }
        }
    }

    /** Averaged, normalized embedding for several prompt phrasings. */
    fun textEmbedding(prompts: List<String>): FloatArray? {
        if (prompts.isEmpty()) return null
        var sum: FloatArray? = null
        for (prompt in prompts) {
            val vector = singleTextEmbedding(prompt) ?: continue
            if (sum == null) {
                sum = vector.copyOf()
            } else {
                for (i in sum.indices) sum[i] += vector[i]
            }
        }
        return sum?.let { normalize(it) }
    }

    private fun singleTextEmbedding(prompt: String): FloatArray? {
        val ids = tokenizer().encode(prompt)
        val shape = longArrayOf(1, ClipTokenizer.CONTEXT_LENGTH.toLong())
        OnnxTensor.createTensor(environment, LongBuffer.wrap(ids), shape).use { tensor ->
            text().run(mapOf("input_ids" to tensor)).use { result ->
                val output = extractVector(result)
                return output?.let { normalize(it) }
            }
        }
    }

    private fun extractVector(result: OrtSession.Result): FloatArray? {
        // Prefer the projected embedding output when several are present.
        val preferred = listOf("image_embeds", "text_embeds", "embeds", "pooler_output")
        for (name in preferred) {
            val value = try {
                result.get(name).orElse(null)
            } catch (e: Exception) {
                null
            }
            if (value is OnnxTensor) {
                vectorFromTensor(value)?.let { return it }
            }
        }
        for (entry in result) {
            val value = entry.value
            if (value is OnnxTensor) {
                vectorFromTensor(value)?.let { return it }
            }
        }
        return null
    }

    private fun vectorFromTensor(tensor: OnnxTensor): FloatArray? {
        val buffer = tensor.floatBuffer ?: return null
        val count = buffer.remaining()
        if (count == 0) return null
        // [1, dim] expected; if a sequence output slips through, take the
        // last dim-sized chunk only when it divides evenly and dim matches.
        val dim = if (count % EMBED_DIM == 0) EMBED_DIM else count
        val vector = FloatArray(dim)
        val offset = count - dim
        for (i in 0 until dim) {
            vector[i] = buffer.get(offset + i)
        }
        return vector
    }

    private fun preprocess(bitmap: Bitmap): FloatArray {
        val scaled = centerCropResize(bitmap, IMAGE_SIZE)
        val pixels = IntArray(IMAGE_SIZE * IMAGE_SIZE)
        scaled.getPixels(pixels, 0, IMAGE_SIZE, 0, 0, IMAGE_SIZE, IMAGE_SIZE)
        if (scaled !== bitmap && !scaled.isRecycled) {
            // do not recycle: Glide may own the source; scaled is ours
            scaled.recycle()
        }
        val plane = IMAGE_SIZE * IMAGE_SIZE
        val input = FloatArray(3 * plane)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            val r = ((pixel shr 16) and 0xFF) / 255f
            val g = ((pixel shr 8) and 0xFF) / 255f
            val b = (pixel and 0xFF) / 255f
            input[i] = (r - MEAN[0]) / STD[0]
            input[plane + i] = (g - MEAN[1]) / STD[1]
            input[2 * plane + i] = (b - MEAN[2]) / STD[2]
        }
        return input
    }

    private fun centerCropResize(bitmap: Bitmap, size: Int): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        val scale = size.toFloat() / minOf(width, height)
        val scaledWidth = (width * scale).toInt().coerceAtLeast(size)
        val scaledHeight = (height * scale).toInt().coerceAtLeast(size)
        val scaled = Bitmap.createScaledBitmap(bitmap, scaledWidth, scaledHeight, true)
        val x = (scaledWidth - size) / 2
        val y = (scaledHeight - size) / 2
        if (x == 0 && y == 0 && scaledWidth == size && scaledHeight == size) {
            return scaled
        }
        val cropped = Bitmap.createBitmap(scaled, x, y, size, size)
        if (cropped !== scaled && !scaled.isRecycled) scaled.recycle()
        return cropped
    }

    private fun normalize(vector: FloatArray): FloatArray {
        var sum = 0.0
        for (value in vector) sum += value.toDouble() * value
        val norm = sqrt(sum).toFloat()
        if (norm <= 0f || norm.isNaN()) return vector
        for (i in vector.indices) vector[i] /= norm
        return vector
    }

    override fun close() {
        try {
            visionSession?.close()
        } catch (e: Exception) {
            // ignore
        }
        try {
            textSession?.close()
        } catch (e: Exception) {
            // ignore
        }
        visionSession = null
        textSession = null
    }

    companion object {
        private const val IMAGE_SIZE = 224
        private const val EMBED_DIM = 512
        private val MEAN = floatArrayOf(0.48145466f, 0.4578275f, 0.40821073f)
        private val STD = floatArrayOf(0.26862954f, 0.26130258f, 0.27577711f)
    }
}
