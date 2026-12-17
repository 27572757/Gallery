@file:Suppress("MagicNumber", "TooGenericExceptionCaught", "SwallowedException")

package org.fossify.gallery.smartsearch

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * On-device smart-search model, bundled in the APK as assets.
 *
 * Model: CLIP ViT-B/32 (OpenAI, MIT license), ONNX export by Xenova /
 * Hugging Face. The model files ship inside the APK under
 * `assets/smart_model/` (downloaded and SHA-256 verified at build time,
 * see `downloadSmartModel` in app/build.gradle.kts) and are extracted to
 * internal storage on first use. No network access is needed or used at
 * runtime; photos and search queries never leave the device.
 *
 * As a fallback, the same files can be imported from a ZIP chosen by the
 * user (see [importFromZip]).
 */
object SmartModel {

    private const val TAG = "SmartModel"
    private const val ASSET_DIR = "smart_model"

    /** Why preparing the model failed, so the UI can explain it in Hebrew. */
    enum class Failure {
        NOT_ENOUGH_SPACE,
        CORRUPT_FILE,
        MISSING_FILE,
        IO_ERROR
    }

    class ModelException(val failure: Failure, val fileName: String, cause: Throwable? = null) :
        Exception("Smart model $failure: $fileName", cause)

    data class ModelFile(val name: String, val sha256: String, val size: Long)

    // Pinned values; must match downloadSmartModel in app/build.gradle.kts.
    val files: List<ModelFile> = listOf(
        ModelFile(
            name = "vision_model.onnx",
            sha256 = "d238c4e0afe798c47c5991a046b923c5bcbeed19c2d75d7c0db845ba73bb7b87",
            size = 53267374
        ),
        ModelFile(
            name = "text_model.onnx",
            sha256 = "7640460b1389da7d4fa3b3ebcc80299fbe6850b209a009b5067d25c4a9d027d2",
            size = 72531963
        ),
        ModelFile(
            name = "vocab.json",
            sha256 = "5047b556ce86ccaf6aa22b3ffccfc52d391ea4accdab9c2f2407da5b742d4363",
            size = 862328
        ),
        ModelFile(
            name = "merges.txt",
            sha256 = "9fd691f7c8039210e0fced15865466c65820d09b63988b0174bfe25de299051a",
            size = 524619
        )
    )

    fun totalSizeMb(): Int = ((files.sumOf { it.size } + 999_999) / 1_000_000).toInt()

    fun modelDir(context: Context): File =
        File(context.applicationContext.filesDir, "smart_model").apply { mkdirs() }

    fun file(context: Context, name: String): File = File(modelDir(context), name)

    /** True when every model file is present in internal storage. */
    fun isReady(context: Context): Boolean {
        return files.all { modelFile ->
            val local = file(context, modelFile.name)
            local.exists() && local.length() == modelFile.size
        }
    }

    private fun isVerified(context: Context, modelFile: ModelFile): Boolean {
        val local = file(context, modelFile.name)
        return local.exists() && local.length() == modelFile.size &&
            sha256(local).equals(modelFile.sha256, ignoreCase = true)
    }

    /**
     * Bytes still needed to prepare the model (files not yet verified),
     * plus a small safety margin.
     */
    private fun neededBytes(context: Context): Long {
        val missing = files.filterNot { isVerified(context, it) }.sumOf { it.size }
        return if (missing == 0L) 0L else missing + 5_000_000L
    }

    private fun ensureFreeSpace(context: Context) {
        val needed = neededBytes(context)
        if (needed == 0L) return
        val available = try {
            StatFs(context.applicationContext.filesDir.absolutePath).availableBytes
        } catch (e: Exception) {
            Log.w(TAG, "Could not check free space", e)
            return
        }
        if (available < needed) {
            Log.e(TAG, "Not enough space for smart model: need $needed, available $available")
            throw ModelException(Failure.NOT_ENOUGH_SPACE, "")
        }
    }

    /**
     * Extracts the bundled model from assets to internal storage.
     * Each file goes through a `.part` file with size + SHA-256
     * verification before it is renamed into place, so an interrupted
     * extraction never leaves a corrupt model behind. Progress reports
     * total bytes across all files. Throws [ModelException] on failure.
     */
    fun extractFromAssets(
        context: Context,
        onProgress: (done: Long, total: Long) -> Unit
    ) {
        ensureFreeSpace(context)
        val total = files.sumOf { it.size }
        var completedBytes = 0L
        for (modelFile in files) {
            if (isVerified(context, modelFile)) {
                completedBytes += modelFile.size
                onProgress(completedBytes, total)
                continue
            }
            val input = try {
                context.applicationContext.assets.open("$ASSET_DIR/${modelFile.name}")
            } catch (e: IOException) {
                Log.e(TAG, "Bundled model asset missing: ${modelFile.name}", e)
                throw ModelException(Failure.MISSING_FILE, modelFile.name, e)
            }
            input.use { stream ->
                writeVerified(context, modelFile, stream) { fileBytes ->
                    onProgress(completedBytes + fileBytes, total)
                }
            }
            completedBytes += modelFile.size
            onProgress(completedBytes, total)
        }
        if (!isReady(context)) {
            throw ModelException(Failure.CORRUPT_FILE, "")
        }
    }

    /**
     * Imports the model from a user-chosen ZIP (fallback if the bundled
     * extraction is unavailable). The ZIP must contain the four model
     * files, either at its root or inside a `smart_model/` folder, under
     * their target names. Every file is verified by size + SHA-256
     * before it is moved into place. Throws [ModelException] on failure.
     */
    fun importFromZip(
        context: Context,
        uri: Uri,
        onProgress: (done: Long, total: Long) -> Unit
    ) {
        ensureFreeSpace(context)
        val total = files.sumOf { it.size }
        val found = HashSet<String>()
        var completedBytes = 0L
        val rawInput = try {
            context.applicationContext.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            Log.e(TAG, "Could not open model ZIP", e)
            throw ModelException(Failure.IO_ERROR, "", e)
        } ?: throw ModelException(Failure.MISSING_FILE, "")
        ZipInputStream(rawInput.buffered()).use { zip ->
            while (true) {
                val entry = try {
                    zip.nextEntry
                } catch (e: IOException) {
                    Log.e(TAG, "Could not read model ZIP", e)
                    throw ModelException(Failure.CORRUPT_FILE, "", e)
                } ?: break
                if (entry.isDirectory) continue
                val baseName = entry.name.substringAfterLast('/')
                val parentName = entry.name.substringBeforeLast('/', "")
                    .substringAfterLast('/')
                val modelFile = files.firstOrNull { it.name == baseName }
                if (modelFile == null || (parentName.isNotEmpty() && parentName != ASSET_DIR)) {
                    continue
                }
                if (isVerified(context, modelFile)) {
                    found.add(modelFile.name)
                    completedBytes += modelFile.size
                    onProgress(completedBytes, total)
                    continue
                }
                writeVerified(context, modelFile, zip) { fileBytes ->
                    onProgress(completedBytes + fileBytes, total)
                }
                found.add(modelFile.name)
                completedBytes += modelFile.size
                onProgress(completedBytes, total)
            }
        }
        val missing = files.firstOrNull { it.name !in found && !isVerified(context, it) }
        if (missing != null) {
            Log.e(TAG, "Model ZIP is missing ${missing.name}")
            throw ModelException(Failure.MISSING_FILE, missing.name)
        }
        if (!isReady(context)) {
            throw ModelException(Failure.CORRUPT_FILE, "")
        }
    }

    /**
     * Streams [input] into a `.part` file, verifies size + SHA-256 and
     * renames it over the target. The input stream is not closed here.
     */
    private fun writeVerified(
        context: Context,
        modelFile: ModelFile,
        input: InputStream,
        onProgress: (Long) -> Unit
    ) {
        val target = file(context, modelFile.name)
        val part = File(target.parentFile, target.name + ".part")
        part.delete()
        var written = 0L
        try {
            FileOutputStream(part).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    written += read
                    if (written > modelFile.size) {
                        throw ModelException(Failure.CORRUPT_FILE, modelFile.name)
                    }
                    output.write(buffer, 0, read)
                    onProgress(written)
                }
                output.flush()
            }
        } catch (e: ModelException) {
            part.delete()
            throw e
        } catch (e: IOException) {
            part.delete()
            Log.e(TAG, "Failed writing ${modelFile.name}", e)
            val failure = if (e.message?.contains("space", ignoreCase = true) == true) {
                Failure.NOT_ENOUGH_SPACE
            } else {
                Failure.IO_ERROR
            }
            throw ModelException(failure, modelFile.name, e)
        }
        if (part.length() != modelFile.size ||
            !sha256(part).equals(modelFile.sha256, ignoreCase = true)
        ) {
            Log.e(TAG, "Verification failed for ${modelFile.name}: size=${part.length()}")
            part.delete()
            throw ModelException(Failure.CORRUPT_FILE, modelFile.name)
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            Log.e(TAG, "Could not rename ${part.name} to ${target.name}")
            throw ModelException(Failure.IO_ERROR, modelFile.name)
        }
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
