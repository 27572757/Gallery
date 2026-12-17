import com.android.build.api.variant.FilterConfiguration
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jetbrains.kotlin.konan.properties.Properties
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.detekt)
}

val keystorePropertiesFile: File = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

fun hasSigningVars(): Boolean {
    return providers.environmentVariable("SIGNING_KEY_ALIAS").orNull != null
            && providers.environmentVariable("SIGNING_KEY_PASSWORD").orNull != null
            && providers.environmentVariable("SIGNING_STORE_FILE").orNull != null
            && providers.environmentVariable("SIGNING_STORE_PASSWORD").orNull != null
}

val baseVersionCode = project.property("VERSION_CODE").toString().toInt()
val abiCodes = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2, "x86" to 3, "x86_64" to 4)
val abiSplits = providers.gradleProperty("ABI_SPLITS").map(String::toBoolean).getOrElse(false)


// Smart-search model (CLIP ViT-B/32, MIT) is bundled into the APK as assets.
// The model files are downloaded at build time from the official Hugging Face
// repository and verified against pinned SHA-256 checksums; a mismatch fails
// the build. They are never committed to git (output is under app/build) and
// the app needs no network access at runtime.
data class SmartModelFile(val remotePath: String, val assetName: String, val sha256: String, val size: Long)

val smartModelBaseUrl = "https://huggingface.co/Xenova/clip-vit-base-patch32/resolve/main/"
val smartModelFiles = listOf(
    SmartModelFile(
        "onnx/vision_model_q4f16.onnx", "vision_model.onnx",
        "d238c4e0afe798c47c5991a046b923c5bcbeed19c2d75d7c0db845ba73bb7b87", 53267374
    ),
    SmartModelFile(
        "onnx/text_model_q4f16.onnx", "text_model.onnx",
        "7640460b1389da7d4fa3b3ebcc80299fbe6850b209a009b5067d25c4a9d027d2", 72531963
    ),
    SmartModelFile(
        "vocab.json", "vocab.json",
        "5047b556ce86ccaf6aa22b3ffccfc52d391ea4accdab9c2f2407da5b742d4363", 862328
    ),
    SmartModelFile(
        "merges.txt", "merges.txt",
        "9fd691f7c8039210e0fced15865466c65820d09b63988b0174bfe25de299051a", 524619
    )
)
val smartModelAssetsDir = layout.buildDirectory.dir("generated/smartModel/assets")
val smartModelLicense = """
    Smart search model license
    ==========================

    The files in this directory (vision_model.onnx, text_model.onnx,
    vocab.json, merges.txt) are the CLIP ViT-B/32 model by OpenAI,
    exported to ONNX by Xenova / Hugging Face
    (Xenova/clip-vit-base-patch32, quantized q4f16 encoders).

    CLIP is released under the MIT License (OpenAI). The ONNX export is
    distributed under the same MIT terms. ONNX Runtime, used to run the
    model, is MIT licensed (Microsoft).

    MIT License

    Permission is hereby granted, free of charge, to any person obtaining
    a copy of this software and associated documentation files (the
    "Software"), to deal in the Software without restriction, including
    without limitation the rights to use, copy, modify, merge, publish,
    distribute, sublicense, and/or sell copies of the Software, and to
    permit persons to whom the Software is furnished to do so, subject to
    the following conditions:

    The above copyright notice and this permission notice shall be
    included in all copies or substantial portions of the Software.

    THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
    EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
    MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
    NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS
    BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN
    ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
    CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
    SOFTWARE.
""".trimIndent() + "\n"

fun smartModelSha256(file: File): String {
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

val downloadSmartModel by tasks.registering {
    description = "Downloads and verifies the bundled smart-search model assets"
    group = "build"
    inputs.property("smartModelFiles", smartModelFiles.toString())
    inputs.property("smartModelLicense", smartModelLicense)
    outputs.dir(smartModelAssetsDir)
    doLast {
        val outDir = smartModelAssetsDir.get().asFile.resolve("smart_model")
        outDir.mkdirs()
        for (modelFile in smartModelFiles) {
            val target = outDir.resolve(modelFile.assetName)
            if (target.exists() && target.length() == modelFile.size &&
                smartModelSha256(target).equals(modelFile.sha256, ignoreCase = true)
            ) {
                logger.lifecycle("Smart model asset up to date: ${modelFile.assetName}")
                continue
            }
            val part = outDir.resolve(modelFile.assetName + ".part")
            part.delete()
            var url = smartModelBaseUrl + modelFile.remotePath
            var redirects = 0
            while (true) {
                val connection = URI(url).toURL().openConnection() as HttpURLConnection
                connection.connectTimeout = 30_000
                connection.readTimeout = 120_000
                connection.instanceFollowRedirects = false
                connection.connect()
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw GradleException("Smart model download redirect without Location: $url")
                    connection.disconnect()
                    if (++redirects > 5) {
                        throw GradleException("Smart model download: too many redirects for $url")
                    }
                    url = URI(url).resolve(location).toString()
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    connection.disconnect()
                    throw GradleException("Smart model download failed (HTTP $code): $url")
                }
                connection.inputStream.use { input ->
                    part.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                }
                connection.disconnect()
                break
            }
            if (part.length() != modelFile.size) {
                val actual = part.length()
                part.delete()
                throw GradleException(
                    "Smart model size mismatch for ${modelFile.assetName}: $actual != ${modelFile.size}"
                )
            }
            val actualSha = smartModelSha256(part)
            if (!actualSha.equals(modelFile.sha256, ignoreCase = true)) {
                part.delete()
                throw GradleException(
                    "Smart model SHA-256 mismatch for ${modelFile.assetName}: $actualSha"
                )
            }
            target.delete()
            if (!part.renameTo(target)) {
                throw GradleException("Smart model: could not move ${part.name} to ${target.name}")
            }
            logger.lifecycle("Smart model asset downloaded and verified: ${modelFile.assetName}")
        }
        outDir.resolve("LICENSE.txt").writeText(smartModelLicense)
    }
}

// Only asset merging needs the model, so unit tests do not download ~127 MB.
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }
    .configureEach { dependsOn(downloadSmartModel) }

base {
    archivesName = "gallery-$baseVersionCode"
}

android {
    compileSdk = project.libs.versions.app.build.compileSDKVersion.get().toInt()

    defaultConfig {
        applicationId = project.property("APP_ID").toString()
        minSdk = project.libs.versions.app.build.minimumSDK.get().toInt()
        targetSdk = project.libs.versions.app.build.targetSDK.get().toInt()
        versionName = project.property("VERSION_NAME").toString()
        versionCode = baseVersionCode
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            register("release") {
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
            }
        } else if (hasSigningVars()) {
            register("release") {
                keyAlias = providers.environmentVariable("SIGNING_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("SIGNING_KEY_PASSWORD").get()
                storeFile = file(providers.environmentVariable("SIGNING_STORE_FILE").get())
                storePassword = providers.environmentVariable("SIGNING_STORE_PASSWORD").get()
            }
        } else {
            logger.warn("Warning: No signing config found. Build will be unsigned.")
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    buildTypes {
        debug {
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystorePropertiesFile.exists() || hasSigningVars()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    flavorDimensions.add("licensing")
    productFlavors {
        register("foss")
        register("gplay")
    }

    splits {
        abi {
            isEnable = abiSplits
            reset()
            include(*abiCodes.keys.toTypedArray())
            isUniversalApk = true
        }
    }

    sourceSets {
        getByName("main").java.directories.add("src/main/kotlin")
        getByName("main").assets.directories.add(smartModelAssetsDir.get().asFile.absolutePath)
    }

    compileOptions {
        val currentJavaVersionFromLibs =
            JavaVersion.valueOf(libs.versions.app.build.javaVersion.get())
        sourceCompatibility = currentJavaVersionFromLibs
        targetCompatibility = currentJavaVersionFromLibs
    }

    dependenciesInfo {
        includeInApk = false
    }

    androidResources {
        @Suppress("UnstableApiUsage")
        generateLocaleConfig = true
    }

    tasks.withType<KotlinCompile> {
        compilerOptions.jvmTarget.set(
            JvmTarget.fromTarget(project.libs.versions.app.build.kotlinJVMTarget.get())
        )
    }

    namespace = "org.fossify.gallery"

    lint {
        checkReleaseBuilds = false
        abortOnError = true
        warningsAsErrors = false
        baseline = file("lint-baseline.xml")
        lintConfig = rootProject.file("lint.xml")
    }

    packaging {
        resources {
            excludes += "META-INF/library_release.kotlin_module"
        }
    }

    bundle {
        language {
            enableSplit = false
        }
    }
}

if (abiSplits) {
    androidComponents {
        onVariants(selector().withBuildType("release").withFlavor("licensing" to "foss")) { variant ->
            variant.outputs.forEach { output ->
                val abi = output.filters.find {
                    it.filterType == FilterConfiguration.FilterType.ABI
                }?.identifier
                val versionCode = baseVersionCode + (abiCodes[abi] ?: 0)
                val abiSuffix = abi?.let { "-$it" }.orEmpty()
                val unsignedSuffix =
                    if (output.outputFileName.get().endsWith("-unsigned.apk")) "-unsigned" else ""
                output.versionCode.set(versionCode)
                output.outputFileName.set("gallery-$versionCode-foss${abiSuffix}-release${unsignedSuffix}.apk")
            }
        }
    }
}

detekt {
    baseline = file("detekt-baseline.xml")
    config.setFrom("$rootDir/detekt.yml")
    buildUponDefaultConfig = true
    allRules = false
}

dependencies {
    implementation(libs.fossify.commons)
    implementation(libs.androidx.print)
    implementation(libs.android.image.cropper)
    implementation(libs.exif)
    implementation(libs.android.gif.drawable)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.sanselan)
    implementation(libs.androidphotofilters)
    implementation(libs.androidsvg.aar)
    implementation(libs.gestureviews)
    implementation(libs.subsamplingscaleimageview)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.awebp)
    implementation(libs.apng)
    implementation(libs.avif)
    implementation(libs.avif.integration)
    implementation(libs.jxl.integration)
    implementation(libs.okio)
    implementation(libs.picasso) {
        exclude(group = "com.squareup.okhttp3", module = "okhttp")
    }
    compileOnly(libs.okhttp)

    ksp(libs.glide.compiler)
    implementation(libs.zjupure.webpdecoder)

    implementation(libs.bundles.room)
    implementation(libs.onnxruntime.android)
    implementation(libs.androidx.work.runtime)
    ksp(libs.androidx.room.compiler)
    detektPlugins(libs.compose.detekt)
}
