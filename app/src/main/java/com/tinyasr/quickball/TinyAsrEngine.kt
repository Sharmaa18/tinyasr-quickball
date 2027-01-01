package com.tinyasr.quickball

import android.util.Log
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

internal object TinyAsrNative {
    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("tinyasr_jni")
            isLoaded = true
        } catch (t: Throwable) {
            isLoaded = false
            loadError = t.message ?: t.javaClass.simpleName
            Log.e("TinyAsrNative", "Failed to load libtinyasr_jni.so", t)
        }
    }

    external fun nativeVersion(): Int
    external fun nativePinBigCores(): Int
    external fun nativeLoadFile(
        asrPath: String,
        vadPath: String,
        paraPath: String?,
        requestedThreads: Int
    ): Long
    external fun nativeFreeModel(modelHandle: Long)
    external fun nativeChunkMs(modelHandle: Long): Int
    external fun nativeSessionNew(
        modelHandle: Long,
        lang: String,
        beam: Int,
        lowCpu: Int
    ): Long
    external fun nativeSessionPush(
        sessionHandle: Long,
        pcmSamples: FloatArray,
        sampleCount: Int
    ): String
    external fun nativeSessionFinish(sessionHandle: Long): String
    external fun nativeSessionFree(sessionHandle: Long)
}

/**
 * Serializes all tinyasr calls onto a single background thread pinned to big CPU cores.
 * Keeps only one language pack loaded at a time (~120 MiB RAM) and swaps cleanly between EN and HI.
 */
class TinyAsrEngine(private val modelManager: ModelManager) {

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tinyasr-worker").apply {
            priority = Thread.NORM_PRIORITY + 1
        }
    }
    private val dispatcher = executor.asCoroutineDispatcher()

    private var pinnedCores: Int = 0
    private var loadedLanguage: AsrLanguage? = null
    private var loadedWithPara: Boolean = false
    private var modelHandle: Long = 0L
    private var sessionHandle: Long = 0L
    private val assembler = TranscriptAssembler()

    fun isNativeAvailable(): Boolean = TinyAsrNative.isLoaded

    fun nativeError(): String? = TinyAsrNative.loadError

    suspend fun ensureLoaded(language: AsrLanguage, usePara: Boolean): Result<Unit> =
        withContext(dispatcher) {
            runCatching {
                ensureNativeLoaded()
                ensurePinned()

                val paraPath = modelManager.optionalParaPath(usePara)
                val wantPara = paraPath != null
                if (modelHandle != 0L && loadedLanguage == language && loadedWithPara == wantPara) {
                    return@runCatching
                }

                // Close any lingering session & release previous model before loading the new one
                closeSessionInternal()
                freeModelInternal()

                val spec = modelManager.specFor(language)
                val asrFile = modelManager.fileFor(spec)
                val vadFile = modelManager.fileFor(modelManager.vadModel)

                check(asrFile.exists() && asrFile.length() > 1024L) {
                    "${spec.label} model is not installed. Download it in the app first."
                }
                check(vadFile.exists() && vadFile.length() > 1024L) {
                    "Silero VAD model is not installed. Download it in the app first."
                }

                val threads = if (pinnedCores > 0) pinnedCores.coerceAtMost(4) else 2
                modelHandle = TinyAsrNative.nativeLoadFile(
                    asrPath = asrFile.absolutePath,
                    vadPath = vadFile.absolutePath,
                    paraPath = paraPath,
                    requestedThreads = threads
                )
                loadedLanguage = language
                loadedWithPara = wantPara
            }
        }

    suspend fun startSession(language: AsrLanguage, beamWidth: Int, usePara: Boolean): Result<Unit> =
        withContext(dispatcher) {
            runCatching {
                ensureNativeLoaded()
                ensurePinned()

                val paraPath = modelManager.optionalParaPath(usePara)
                val wantPara = paraPath != null
                if (modelHandle == 0L || loadedLanguage != language || loadedWithPara != wantPara) {
                    closeSessionInternal()
                    freeModelInternal()
                    val spec = modelManager.specFor(language)
                    val asrFile = modelManager.fileFor(spec)
                    val vadFile = modelManager.fileFor(modelManager.vadModel)
                    check(asrFile.exists() && asrFile.length() > 1024L) {
                        "${spec.label} model is not installed."
                    }
                    check(vadFile.exists() && vadFile.length() > 1024L) {
                        "Silero VAD model is not installed."
                    }
                    val threads = if (pinnedCores > 0) pinnedCores.coerceAtMost(4) else 2
                    modelHandle = TinyAsrNative.nativeLoadFile(
                        asrFile.absolutePath,
                        vadFile.absolutePath,
                        paraPath,
                        threads
                    )
                    loadedLanguage = language
                    loadedWithPara = wantPara
                }

                closeSessionInternal()
                assembler.reset()
                sessionHandle = TinyAsrNative.nativeSessionNew(
                    modelHandle = modelHandle,
                    lang = language.code,
                    beam = beamWidth,
                    lowCpu = 0
                )
                check(sessionHandle != 0L) { "Could not create tinyasr session for ${language.code}" }
            }
        }

    suspend fun pushAudio(samples: FloatArray, count: Int): String = withContext(dispatcher) {
        if (sessionHandle == 0L || count <= 0) return@withContext assembler.buildDisplayText()
        val json = TinyAsrNative.nativeSessionPush(sessionHandle, samples, count)
        assembler.applyEventsJson(json)
    }

    suspend fun finishSession(): String = withContext(dispatcher) {
        if (sessionHandle == 0L) return@withContext ""
        val json = TinyAsrNative.nativeSessionFinish(sessionHandle)
        assembler.applyEventsJson(json)
        val finalText = assembler.buildFinalText()
        closeSessionInternal()
        finalText
    }

    suspend fun cancelSession() = withContext(dispatcher) {
        closeSessionInternal()
        assembler.reset()
    }

    suspend fun release() = withContext(dispatcher) {
        closeSessionInternal()
        freeModelInternal()
    }

    fun shutdown() {
        executor.execute {
            closeSessionInternal()
            freeModelInternal()
        }
        executor.shutdown()
    }

    private fun ensureNativeLoaded() {
        check(TinyAsrNative.isLoaded) {
            "Native library libtinyasr_jni.so is not loaded (${TinyAsrNative.loadError ?: "unknown error"}). Build with ./build-android.sh."
        }
    }

    private fun ensurePinned() {
        if (pinnedCores == 0) {
            pinnedCores = runCatching { TinyAsrNative.nativePinBigCores() }.getOrDefault(0)
        }
    }

    private fun closeSessionInternal() {
        if (sessionHandle != 0L) {
            TinyAsrNative.nativeSessionFree(sessionHandle)
            sessionHandle = 0L
        }
    }

    private fun freeModelInternal() {
        if (modelHandle != 0L) {
            TinyAsrNative.nativeFreeModel(modelHandle)
            modelHandle = 0L
            loadedLanguage = null
            loadedWithPara = false
        }
    }
}
