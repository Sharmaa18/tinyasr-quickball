package com.tinyasr.quickball

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

data class ModelSpec(
    val id: String,
    val label: String,
    val unpackedName: String,
    val url: String,
    val approxSizeLabel: String,
    val required: Boolean,
    val minLibraryVersion: Int = 10,
)

class ModelManager(private val context: Context) {

    val modelsDir: File = File(context.filesDir, "models").apply { mkdirs() }

    val englishModel = ModelSpec(
        id = "en",
        label = "English (en-ru-uk)",
        unpackedName = "en-ru-uk.tzf",
        url = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/en-ru-uk.tzf.gz",
        approxSizeLabel = "31.9 MiB",
        required = true,
    )

    val hindiModel = ModelSpec(
        id = "hi",
        label = "Hindi (hi-mr-ur)",
        unpackedName = "hi-mr-ur.tzf",
        url = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/hi-mr-ur.tzf.gz",
        approxSizeLabel = "30.4 MiB",
        required = true,
    )

    val vadModel = ModelSpec(
        id = "vad",
        label = "Silero VAD",
        unpackedName = "silero_vad.onnx",
        url = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz",
        approxSizeLabel = "1.9 MiB",
        required = true,
    )

    val paraModel = ModelSpec(
        id = "para",
        label = "TinyPar Paragraphs (optional)",
        unpackedName = "tinypar.tpar",
        url = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/tinypar.tpar.gz",
        approxSizeLabel = "0.7 MiB",
        required = false,
    )

    val allSpecs: List<ModelSpec> = listOf(englishModel, hindiModel, vadModel, paraModel)

    fun specFor(language: AsrLanguage): ModelSpec =
        if (language == AsrLanguage.HINDI) hindiModel else englishModel

    fun fileFor(spec: ModelSpec): File = File(modelsDir, spec.unpackedName)

    fun isInstalled(spec: ModelSpec): Boolean {
        val f = fileFor(spec)
        return f.exists() && f.isFile && f.length() > 1024L
    }

    fun isLanguageReady(language: AsrLanguage): Boolean =
        isInstalled(specFor(language)) && isInstalled(vadModel)

    fun isAnyLanguageReady(): Boolean =
        isLanguageReady(AsrLanguage.ENGLISH) || isLanguageReady(AsrLanguage.HINDI)

    fun isBothLanguagesReady(): Boolean =
        isLanguageReady(AsrLanguage.ENGLISH) && isLanguageReady(AsrLanguage.HINDI)

    fun optionalParaPath(enabled: Boolean): String? {
        if (!enabled) return null
        val f = fileFor(paraModel)
        return if (f.exists() && f.length() > 1024L) f.absolutePath else null
    }

    /**
     * If models were pre-bundled into assets/models/ (via build-android.sh --bundle-models),
     * extract any missing unpacked files atomically on first launch.
     */
    suspend fun extractBundledAssetsIfPresent(): Int = withContext(Dispatchers.IO) {
        val assetFiles = runCatching { context.assets.list("models")?.toSet() ?: emptySet() }
            .getOrDefault(emptySet())
        if (assetFiles.isEmpty()) return@withContext 0

        var extracted = 0
        for (spec in allSpecs) {
            if (isInstalled(spec)) continue
            val target = fileFor(spec)
            val tmp = File(modelsDir, "${spec.unpackedName}.tmp")
            try {
                when {
                    assetFiles.contains(spec.unpackedName) -> {
                        context.assets.open("models/${spec.unpackedName}").use { input ->
                            FileOutputStream(tmp).use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
                        }
                        replaceAtomically(tmp, target)
                        extracted++
                    }
                    assetFiles.contains("${spec.unpackedName}.gz") -> {
                        context.assets.open("models/${spec.unpackedName}.gz").use { raw ->
                            GZIPInputStream(BufferedInputStream(raw)).use { gz ->
                                FileOutputStream(tmp).use { output -> gz.copyTo(output, bufferSize = 64 * 1024) }
                            }
                        }
                        replaceAtomically(tmp, target)
                        extracted++
                    }
                }
            } catch (_: Exception) {
                tmp.delete()
            }
        }
        extracted
    }

    /**
     * Downloads a gzipped TinyASR model pack to a temp file, unpacks it, and renames atomically.
     */
    suspend fun downloadAndUnpack(
        spec: ModelSpec,
        onProgress: (percent: Int, statusText: String) -> Unit
    ) = withContext(Dispatchers.IO) {
        val target = fileFor(spec)
        val gzTmp = File(modelsDir, "${spec.unpackedName}.gz.tmp")
        val rawTmp = File(modelsDir, "${spec.unpackedName}.tmp")

        try {
            onProgress(0, "Connecting…")
            var currentUrl = spec.url
            var connection: HttpURLConnection
            var redirects = 0
            while (true) {
                connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "TinyASR-QuickBall-Android/1.0")
                }
                val code = connection.responseCode
                if (code in 300..399) {
                    val next = connection.getHeaderField("Location")
                        ?: throw IllegalStateException("Redirect missing Location header")
                    connection.disconnect()
                    if (++redirects > 6) throw IllegalStateException("Too many redirects")
                    currentUrl = next
                    continue
                }
                if (code !in 200..299) {
                    connection.disconnect()
                    throw IllegalStateException("HTTP $code while downloading ${spec.label}")
                }
                break
            }

            try {
                val totalBytes = connection.contentLengthLong
                var readBytes = 0L
                val buffer = ByteArray(64 * 1024)
                BufferedInputStream(connection.inputStream).use { input ->
                    FileOutputStream(gzTmp).use { output ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n <= 0) break
                            output.write(buffer, 0, n)
                            readBytes += n
                            if (totalBytes > 0) {
                                val pct = ((readBytes * 90L) / totalBytes).toInt().coerceIn(0, 90)
                                val mb = readBytes / (1024.0 * 1024.0)
                                val totalMb = totalBytes / (1024.0 * 1024.0)
                                onProgress(pct, String.format("Downloading %.1f / %.1f MiB", mb, totalMb))
                            } else {
                                val mb = readBytes / (1024.0 * 1024.0)
                                onProgress(50, String.format("Downloading %.1f MiB…", mb))
                            }
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }

            onProgress(93, "Unpacking…")
            GZIPInputStream(BufferedInputStream(FileInputStream(gzTmp))).use { gz ->
                FileOutputStream(rawTmp).use { output ->
                    gz.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (rawTmp.length() <= 1024L) {
                throw IllegalStateException("Unpacked file for ${spec.label} is unexpectedly empty")
            }

            replaceAtomically(rawTmp, target)
            onProgress(100, "Installed")
        } finally {
            gzTmp.delete()
            if (rawTmp.exists()) rawTmp.delete()
        }
    }

    fun deleteModel(spec: ModelSpec) {
        fileFor(spec).delete()
    }

    private fun replaceAtomically(src: File, dst: File) {
        if (dst.exists() && !dst.delete()) {
            throw IllegalStateException("Could not replace existing model ${dst.name}")
        }
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }
}
