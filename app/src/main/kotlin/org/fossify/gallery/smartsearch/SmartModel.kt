@file:Suppress("MagicNumber", "TooGenericExceptionCaught", "SwallowedException")

package org.fossify.gallery.smartsearch

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * One-time download of the on-device smart-search model.
 *
 * Model: CLIP ViT-B/32 (OpenAI, MIT license), ONNX export by Xenova /
 * Hugging Face. Only the model files are downloaded; photos and search
 * queries never leave the device. Every file is verified by SHA-256
 * against the pinned values below before it is used.
 */
object SmartModel {

    data class ModelFile(val name: String, val url: String, val sha256: String, val size: Long)

    private const val BASE_URL =
        "https://huggingface.co/Xenova/clip-vit-base-patch32/resolve/main/"

    // Pinned at build time from the official Hugging Face repository.
    val files: List<ModelFile> = listOf(
        ModelFile(
            name = "vision_model.onnx",
            url = BASE_URL + "onnx/vision_model_q4f16.onnx",
            sha256 = "d238c4e0afe798c47c5991a046b923c5bcbeed19c2d75d7c0db845ba73bb7b87",
            size = 53267374
        ),
        ModelFile(
            name = "text_model.onnx",
            url = BASE_URL + "onnx/text_model_q4f16.onnx",
            sha256 = "7640460b1389da7d4fa3b3ebcc80299fbe6850b209a009b5067d25c4a9d027d2",
            size = 72531963
        ),
        ModelFile(
            name = "vocab.json",
            url = BASE_URL + "vocab.json",
            sha256 = "5047b556ce86ccaf6aa22b3ffccfc52d391ea4accdab9c2f2407da5b742d4363",
            size = 862328
        ),
        ModelFile(
            name = "merges.txt",
            url = BASE_URL + "merges.txt",
            sha256 = "9fd691f7c8039210e0fced15865466c65820d09b63988b0174bfe25de299051a",
            size = 524619
        )
    )

    fun totalSizeMb(): Int = ((files.sumOf { it.size } + 999_999) / 1_000_000).toInt()

    fun modelDir(context: Context): File =
        File(context.applicationContext.filesDir, "smart_model").apply { mkdirs() }

    fun file(context: Context, name: String): File = File(modelDir(context), name)

    fun isDownloaded(context: Context): Boolean {
        return files.all { modelFile ->
            val local = file(context, modelFile.name)
            local.exists() && local.length() == modelFile.size
        }
    }

    /**
     * Downloads missing files with resume support (.part + Range) and
     * SHA-256 verification. Returns true only when every file is present
     * and verified. Progress reports total bytes across all files.
     */
    fun download(context: Context, onProgress: (downloaded: Long, total: Long) -> Unit): Boolean {
        val total = files.sumOf { it.size }
        var completedBytes = 0L
        for (modelFile in files) {
            val target = file(context, modelFile.name)
            if (target.exists() && target.length() == modelFile.size &&
                sha256(target).equals(modelFile.sha256, ignoreCase = true)
            ) {
                completedBytes += modelFile.size
                onProgress(completedBytes, total)
                continue
            }
            val ok = downloadOne(modelFile, target) { fileBytes ->
                onProgress(completedBytes + fileBytes, total)
            }
            if (!ok) return false
            completedBytes += modelFile.size
            onProgress(completedBytes, total)
        }
        return isDownloaded(context)
    }

    private fun downloadOne(
        modelFile: ModelFile,
        target: File,
        onProgress: (Long) -> Unit
    ): Boolean {
        val part = File(target.parentFile, target.name + ".part")
        var attempts = 0
        while (attempts < 3) {
            attempts++
            try {
                val existing = if (part.exists()) part.length() else 0L
                if (existing > modelFile.size) part.delete()
                val connection = URL(modelFile.url).openConnection() as HttpURLConnection
                connection.connectTimeout = 30_000
                connection.readTimeout = 60_000
                connection.instanceFollowRedirects = true
                if (existing in 1 until modelFile.size) {
                    connection.setRequestProperty("Range", "bytes=$existing-")
                }
                connection.connect()
                val append = existing > 0 && connection.responseCode == HttpURLConnection.HTTP_PARTIAL
                if (connection.responseCode != HttpURLConnection.HTTP_OK &&
                    connection.responseCode != HttpURLConnection.HTTP_PARTIAL
                ) {
                    connection.disconnect()
                    continue
                }
                var downloaded = if (append) existing else 0L
                connection.inputStream.use { input ->
                    FileOutputStream(part, append).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded)
                        }
                        output.flush()
                    }
                }
                connection.disconnect()
                if (part.length() != modelFile.size) continue
                if (!sha256(part).equals(modelFile.sha256, ignoreCase = true)) {
                    part.delete()
                    continue
                }
                if (target.exists()) target.delete()
                return part.renameTo(target)
            } catch (e: Exception) {
                // retry with resume
            }
        }
        return false
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
