// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.app.ActivityManager
import android.content.Context
import helium314.keyboard.latin.utils.LogCatcher
import java.io.File

/**
 * JNI wrapper and lifecycle manager for on-device Whisper inference.
 * Safely bridges Kotlin audio floats to the native C/C++ libwhisper runtime.
 * Rigorously connected to LogCatcher for operational telemetry without logging PII.
 */
class WhisperEngine {

    companion object {
        private const val TAG = "WhisperEngine"
        private const val COMPONENT_NAME = "WhisperEngine"
        const val SAMPLE_RATE_HZ = 16000
        private const val MIN_HEADROOM_BYTES = 48L * 1024L * 1024L

        @Volatile
        private var isLibraryLoaded: Boolean = false
        @Volatile
        private var loadAttempted: Boolean = false
        private val loadLock = Any()

        val primaryAbi: String = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        val isArm64: Boolean = primaryAbi.contains("arm64")
        val isArmV7: Boolean = primaryAbi.contains("armeabi") || primaryAbi.contains("armv7")

        private fun logI(msg: String) {
            try { android.util.Log.i(TAG, msg) } catch (_: Throwable) {}
            LogCatcher.i(TAG, msg)
        }

        private fun logW(msg: String) {
            try { android.util.Log.w(TAG, msg) } catch (_: Throwable) {}
            LogCatcher.w(TAG, msg)
        }

        private fun logE(msg: String, t: Throwable? = null) {
            try { android.util.Log.e(TAG, msg, t) } catch (_: Throwable) {}
            LogCatcher.e(TAG, msg, t)
        }

        fun ensureNativeLoaded(): Boolean {
            if (loadAttempted) return isLibraryLoaded
            synchronized(loadLock) {
                if (loadAttempted) return isLibraryLoaded
                loadAttempted = true
                logI("Initializing WhisperEngine (Architecture: $primaryAbi, 64-bit=$isArm64, 32-bit=$isArmV7)")
                try {
                    System.loadLibrary("whisper")
                    isLibraryLoaded = true
                    logI("Native whisper library (libwhisper.so) loaded successfully")
                    LogCatcher.markComponentActive(COMPONENT_NAME, "VoiceEngine", "Native Library Ready ($primaryAbi)")
                } catch (e: UnsatisfiedLinkError) {
                    isLibraryLoaded = false
                    logW("libwhisper.so not loaded (requires CI compilation): ${e.message}")
                } catch (t: Throwable) {
                    isLibraryLoaded = false
                    logE("Unexpected error loading libwhisper.so", t)
                }
                return isLibraryLoaded
            }
        }

        fun isNativeAvailable(): Boolean = ensureNativeLoaded()

        /**
         * Checks whether the OS currently has enough free RAM headroom to safely load or run
         * the given Whisper model without triggering an OS lmkd kill.
         * Returns null when safe, or a short non-PII reason string when memory is constrained.
         */
        fun checkMemoryHeadroom(context: Context, modelFile: File, requireModelOverhead: Boolean): String? {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            if (memInfo.lowMemory) {
                return "Low system memory"
            }
            val modelBytes = modelFile.length().coerceAtLeast(0L)
            val multiplier = if (requireModelOverhead) {
                if (isArmV7) 2.5 else 1.25
            } else {
                if (isArmV7) 1.0 else 0.5
            }
            val required = (modelBytes * multiplier).toLong() + MIN_HEADROOM_BYTES
            if (memInfo.availMem > 0L && memInfo.availMem < required) {
                return "Low memory (${memInfo.availMem / (1024 * 1024)}MB free)"
            }
            return null
        }

        fun recommendedThreads(context: Context): Int {
            val cpus = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            return if (isArmV7 || memInfo.lowMemory || (memInfo.availMem in 1L until 256L * 1024L * 1024L)) {
                minOf(2, cpus)
            } else {
                minOf(3, cpus)
            }
        }

        /**
         * Strips common Whisper hallucination artifacts and control tokens.
         * Suppresses bracketed non-speech annotations like [cough], [music], [applause], etc.
         */
        fun cleanWhisperOutput(raw: String, suppressAnnotations: Boolean = true): String {
            var text = raw.replace(Regex("<\\|.*?\\|>"), "")
            if (suppressAnnotations) {
                // Universal non-speech acoustic annotations: [cough], [music], [laughter], [applause], etc.
                text = text.replace(Regex("\\[[a-zA-Z\\s\\-_]+\\]"), "")
                text = text.replace(Regex("\\([a-zA-Z\\s\\-_]+\\)"), "")
            }
            return text.replace(Regex("\\s+"), " ").trim()
        }
    }

    private var contextPtr: Long = 0L

    @Volatile
    var lastErrorDetail: String? = null
        private set

    val isModelLoaded: Boolean
        get() = contextPtr != 0L

    @Synchronized
    fun loadModel(modelFile: File): Boolean {
        lastErrorDetail = null
        if (!isLibraryLoaded) {
            lastErrorDetail = "Native lib unavailable"
            logW("Cannot load model: native libwhisper.so is not available")
            return false
        }
        if (!modelFile.exists() || modelFile.length() < 1024 * 1024) {
            lastErrorDetail = "Invalid model file"
            logE("Model file does not exist or is invalid (<1MB)")
            return false
        }

        // Release prior model if active
        if (contextPtr != 0L) {
            release()
        }

        if (isArmV7 && modelFile.length() > 80 * 1024 * 1024) {
            logW("High memory risk on 32-bit ARM: Model size (${modelFile.length() / (1024 * 1024)}MB) > 80MB. Recommend ggml-tiny.en-q5_1.bin (~31MB) to prevent OOM.")
        }

        return try {
            val startTime = System.currentTimeMillis()
            logI("Initializing Whisper context from file (size: ${modelFile.length()} bytes)")
            val ptr = safeInitContext(modelFile.absolutePath)
            val elapsed = System.currentTimeMillis() - startTime

            if (ptr != 0L) {
                contextPtr = ptr
                logI("Whisper context initialized successfully in ${elapsed}ms (ptr=$ptr)")
                LogCatcher.markComponentActive(COMPONENT_NAME, "VoiceEngine", "Active (Context: $ptr)")
                true
            } else {
                lastErrorDetail = "Null native context"
                logE("Native initContext returned null pointer for model")
                LogCatcher.markComponentActive(COMPONENT_NAME, "VoiceEngine", "Error: Null Context")
                false
            }
        } catch (t: Throwable) {
            lastErrorDetail = t.javaClass.simpleName
            logE("Exception during native model initialization", t)
            LogCatcher.markComponentActive(COMPONENT_NAME, "VoiceEngine", "Init Exception: ${t.javaClass.simpleName}")
            false
        }
    }

    @Synchronized
    fun transcribe(
        audioSamples: FloatArray,
        numThreads: Int = minOf(4, Runtime.getRuntime().availableProcessors()),
        useBeamSearch: Boolean = false,
        initialPrompt: String? = null,
        suppressAnnotations: Boolean = true
    ): String? {
        lastErrorDetail = null
        if (contextPtr == 0L) {
            lastErrorDetail = "No active context"
            logW("transcribe called without active model context")
            return null
        }
        if (audioSamples.isEmpty()) {
            return null
        }

        return try {
            val durationSec = audioSamples.size / SAMPLE_RATE_HZ.toFloat()
            val modeStr = if (useBeamSearch) "BeamSearch(5)" else "Greedy"
            logI("Starting inference: ${audioSamples.size} samples (~${"%.2f".format(durationSec)}s, $numThreads threads, mode=$modeStr, prompt=${!initialPrompt.isNullOrEmpty()})")
            LogCatcher.markComponentActive(COMPONENT_NAME, "VoiceEngine", "Transcribing (${"%.1f".format(durationSec)}s, $modeStr)")

            val startTime = System.currentTimeMillis()
            val rawResult = safeFullTranscribe(contextPtr, numThreads, useBeamSearch, initialPrompt, audioSamples)
            val elapsed = System.currentTimeMillis() - startTime
            val rtf = if (durationSec > 0f) elapsed / (durationSec * 1000f) else 0f

            logI("Inference completed in ${elapsed}ms (RTF: ${"%.2f".format(rtf)}x realtime)")
            LogCatcher.markComponentActive(COMPONENT_NAME, "VoiceEngine", "Idle (Last inference: ${elapsed}ms, ${"%.2f".format(rtf)}x RTF)")

            if (rawResult != null) {
                val cleaned = cleanWhisperOutput(rawResult, suppressAnnotations)
                cleaned
            } else {
                lastErrorDetail = "Native inference error"
                logW("Native fullTranscribe returned null")
                null
            }
        } catch (t: Throwable) {
            lastErrorDetail = "Engine stopped (${t.javaClass.simpleName})"
            logE("Exception during native inference", t)
            LogCatcher.markComponentActive(COMPONENT_NAME, "VoiceEngine", "Inference Exception")
            null
        }
    }

    @Synchronized
    fun release() {
        if (contextPtr != 0L) {
            try {
                logI("Releasing Whisper context (ptr=$contextPtr)")
                safeFreeContext(contextPtr)
            } catch (t: Throwable) {
                logE("Exception releasing Whisper context", t)
            } finally {
                contextPtr = 0L
                LogCatcher.markComponentInactive(COMPONENT_NAME, "Released")
            }
        }
    }

    private fun safeInitContext(modelPath: String): Long {
        return try {
            initContext(modelPath)
        } catch (e: UnsatisfiedLinkError) {
            logI("Delegating initContext to FUTO bridge: ${e.message}")
            org.futo.voiceinput.whisper.WhisperEngine.initContext(modelPath)
        }
    }

    private fun safeFreeContext(ptr: Long) {
        try {
            freeContext(ptr)
        } catch (e: UnsatisfiedLinkError) {
            logI("Delegating freeContext to FUTO bridge")
            org.futo.voiceinput.whisper.WhisperEngine.freeContext(ptr)
        }
    }

    private fun safeFullTranscribe(
        contextPtr: Long,
        numThreads: Int,
        useBeamSearch: Boolean,
        initialPrompt: String?,
        audioData: FloatArray
    ): String? {
        return try {
            fullTranscribe(contextPtr, numThreads, useBeamSearch, initialPrompt, audioData)
        } catch (e: UnsatisfiedLinkError) {
            logI("Delegating fullTranscribe to FUTO bridge")
            org.futo.voiceinput.whisper.WhisperEngine.fullTranscribe(
                contextPtr, numThreads, useBeamSearch, initialPrompt, audioData
            )
        }
    }

    // --- Native JNI Method Declarations ---
    private external fun initContext(modelPath: String): Long
    private external fun freeContext(contextPtr: Long)
    private external fun fullTranscribe(
        contextPtr: Long,
        numThreads: Int,
        useBeamSearch: Boolean,
        initialPrompt: String?,
        audioData: FloatArray
    ): String?
}
