// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.tts

import android.content.ComponentCallbacks2
import android.content.Context
import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.TextToSpeech
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe lifecycle, synthesis, cancellation, and idle-unload manager for RHVoice inside `:tts`.
 *
 * Guarantees:
 * - Lazy native engine initialization (no initialization until synthesis is requested and data is ready).
 * - Non-empty config_path always supplied via `TtsPaths.ensureConfigDir(context)`.
 * - Single-threaded synthesis + destroy serialization so C++ engine memory is never freed mid-synthesis.
 * - Automatic engine teardown after configurable idle period or OS memory pressure.
 * - Zero PII logging (spoken text and SSML payloads are never logged).
 */
class RhVoiceEngineManager(
    private val context: Context,
    private val bridge: RhVoiceEngineBridge = RhVoiceNativeBridge,
    private val scheduler: java.util.concurrent.ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "VianRhVoiceIdleTimer").apply { isDaemon = true }
        },
    private val engineExecutor: java.util.concurrent.ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "VianRhVoiceSynth").apply { isDaemon = true }
        }
) {
    companion object {
        private const val TAG = "RhVoiceEngineManager"
    }

    private val stateLock = Any()
    private var enginePtr: Long = 0L
    private var loadedPackageGeneration: Long = -1L
    private var idleFuture: ScheduledFuture<*>? = null

    private val activeRequestId = AtomicLong(0L)
    private val stopRequested = AtomicBoolean(false)

    @Volatile
    var isEngineLoaded: Boolean = false
        private set

    @Volatile
    var isSynthesizing: Boolean = false
        private set

    fun synthesizeBlocking(
        text: String,
        voiceName: String,
        relativeRate: Double,
        relativePitch: Double,
        isSsml: Boolean,
        callback: SynthesisCallback
    ): Int {
        val requestId = activeRequestId.incrementAndGet()
        stopRequested.set(false)
        cancelIdleTimer()

        val resultCode = AtomicLong(RhVoiceNativeBridge.SYNTH_ERROR.toLong())
        val doneLatch = CountDownLatch(1)

        try {
            engineExecutor.execute {
                try {
                    resultCode.set(
                        executeSynthesisOnWorker(
                            requestId = requestId,
                            text = text,
                            voiceName = voiceName,
                            relativeRate = relativeRate,
                            relativePitch = relativePitch,
                            isSsml = isSsml,
                            callback = callback
                        ).toLong()
                    )
                } catch (t: Throwable) {
                    TtsDiagnostics.e(context, TAG, "Synthesis threw ${t.javaClass.simpleName}", t)
                    TtsDiagnostics.updateStatus(
                        context,
                        engineState = "Error",
                        activeVoice = voiceName,
                        lastError = t.javaClass.simpleName
                    )
                    runCatching { callback.error() }
                    destroyEngineLocked()
                    resultCode.set(RhVoiceNativeBridge.SYNTH_ERROR.toLong())
                } finally {
                    doneLatch.countDown()
                }
            }
            doneLatch.await()
        } catch (t: Throwable) {
            TtsDiagnostics.w(context, TAG, "Synthesis dispatch failed: ${t.javaClass.simpleName}")
            runCatching { callback.error() }
            return RhVoiceNativeBridge.SYNTH_ERROR
        }

        return resultCode.get().toInt()
    }

    private fun executeSynthesisOnWorker(
        requestId: Long,
        text: String,
        voiceName: String,
        relativeRate: Double,
        relativePitch: Double,
        isSsml: Boolean,
        callback: SynthesisCallback
    ): Int {
        if (stopRequested.get() || activeRequestId.get() != requestId) {
            runCatching {
                callback.start(16000, AudioFormat.ENCODING_PCM_16BIT, 1)
                callback.done()
            }
            return RhVoiceNativeBridge.SYNTH_STOPPED
        }

        val cfg = TtsPrefsStore.read(context)
        val ptr = ensureEngineInitializedLocked(cfg.packageGeneration)
        if (ptr == 0L) {
            TtsDiagnostics.w(context, TAG, "Engine unavailable for synthesis (voice=$voiceName)")
            callback.error()
            return RhVoiceNativeBridge.SYNTH_ERROR
        }

        isSynthesizing = true
        val startMs = System.currentTimeMillis()
        var startedSampleRate = 0
        var finishedCleanly = false

        TtsDiagnostics.updateStatus(
            context,
            engineState = "Speaking",
            activeVoice = voiceName
        )

        try {
            val streamCallback = object : RhVoiceNativeBridge.SynthesisStreamCallback {
                override fun onSampleRate(sampleRateHz: Int): Boolean {
                    if (stopRequested.get() || activeRequestId.get() != requestId) return false
                    if (startedSampleRate != sampleRateHz) {
                        val rc = callback.start(sampleRateHz, AudioFormat.ENCODING_PCM_16BIT, 1)
                        if (rc != TextToSpeech.SUCCESS) {
                            return false
                        }
                        startedSampleRate = sampleRateHz
                    }
                    return true
                }

                override fun onAudioSamples(pcm16LeBytes: ByteArray, byteCount: Int): Boolean {
                    if (stopRequested.get() || activeRequestId.get() != requestId) return false
                    if (startedSampleRate == 0) {
                        val rc = callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1)
                        if (rc != TextToSpeech.SUCCESS) return false
                        startedSampleRate = 24000
                    }
                    val maxChunk = callback.maxBufferSize.coerceAtLeast(1024)
                    var offset = 0
                    while (offset < byteCount) {
                        if (stopRequested.get() || activeRequestId.get() != requestId) return false
                        val len = minOf(maxChunk, byteCount - offset)
                        val rc = callback.audioAvailable(pcm16LeBytes, offset, len)
                        if (rc != TextToSpeech.SUCCESS) {
                            return false
                        }
                        offset += len
                    }
                    return true
                }
            }

            val rc = bridge.synthesize(
                enginePtr = ptr,
                text = text,
                voiceProfile = voiceName,
                relativeRate = relativeRate,
                relativePitch = relativePitch,
                isSsml = isSsml,
                callback = streamCallback
            )
            val elapsedMs = System.currentTimeMillis() - startMs

            return when (rc) {
                RhVoiceNativeBridge.SYNTH_OK -> {
                    if (startedSampleRate == 0) {
                        callback.start(16000, AudioFormat.ENCODING_PCM_16BIT, 1)
                    }
                    callback.done()
                    finishedCleanly = true
                    TtsDiagnostics.i(
                        context,
                        TAG,
                        "Synthesized utterance: voice=$voiceName, chars=${text.length}, sr=$startedSampleRate, ms=$elapsedMs"
                    )
                    TtsDiagnostics.updateStatus(
                        context,
                        engineState = "Ready (Idle)",
                        activeVoice = voiceName,
                        lastSampleRateHz = startedSampleRate,
                        lastSynthMs = elapsedMs
                    )
                    RhVoiceNativeBridge.SYNTH_OK
                }
                RhVoiceNativeBridge.SYNTH_STOPPED -> {
                    if (startedSampleRate == 0) {
                        callback.start(16000, AudioFormat.ENCODING_PCM_16BIT, 1)
                    }
                    callback.done()
                    finishedCleanly = true
                    TtsDiagnostics.i(context, TAG, "Synthesis stopped mid-utterance (voice=$voiceName, ms=$elapsedMs)")
                    TtsDiagnostics.updateStatus(
                        context,
                        engineState = "Ready (Idle)",
                        activeVoice = voiceName,
                        lastSampleRateHz = startedSampleRate,
                        lastSynthMs = elapsedMs
                    )
                    RhVoiceNativeBridge.SYNTH_STOPPED
                }
                else -> {
                    callback.error()
                    finishedCleanly = true
                    TtsDiagnostics.w(context, TAG, "Native synthesis returned error (voice=$voiceName, ms=$elapsedMs)")
                    TtsDiagnostics.updateStatus(
                        context,
                        engineState = "Error",
                        activeVoice = voiceName,
                        lastError = "Synthesis failed"
                    )
                    destroyEngineLocked()
                    RhVoiceNativeBridge.SYNTH_ERROR
                }
            }
        } finally {
            isSynthesizing = false
            if (!finishedCleanly) {
                runCatching { callback.error() }
            }
            scheduleIdleUnload(cfg.idleUnloadSec)
        }
    }

    fun stopActiveSynthesis() {
        stopRequested.set(true)
        activeRequestId.incrementAndGet()
    }

    fun stopAndUnloadAsync(reason: String = "manual") {
        stopActiveSynthesis()
        cancelIdleTimer()
        if (!engineExecutor.isShutdown) {
            runCatching {
                engineExecutor.execute {
                    if (isEngineLoaded) {
                        TtsDiagnostics.i(context, TAG, "Unloading RHVoice engine (reason=$reason)")
                    }
                    destroyEngineLocked()
                    TtsDiagnostics.updateStatus(context, engineState = "Unloaded ($reason)")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun handleTrimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        val critical = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        val moderate = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        if (critical) {
            TtsDiagnostics.w(context, TAG, "Critical memory trim (level=$level) — stopping and unloading TTS")
            stopAndUnloadAsync("trim_critical")
        } else if (moderate && !isSynthesizing && isEngineLoaded) {
            TtsDiagnostics.i(context, TAG, "Memory trim while idle (level=$level) — unloading TTS")
            stopAndUnloadAsync("trim_idle")
        }
    }

    fun shutdown() {
        stopActiveSynthesis()
        cancelIdleTimer()
        val latch = CountDownLatch(1)
        if (!engineExecutor.isShutdown) {
            runCatching {
                engineExecutor.execute {
                    destroyEngineLocked()
                    latch.countDown()
                }
                latch.await(2, TimeUnit.SECONDS)
            }
        }
        runCatching { engineExecutor.shutdownNow() }
        runCatching { scheduler.shutdownNow() }
        TtsDiagnostics.updateStatus(context, engineState = "Stopped")
    }

    private fun ensureEngineInitializedLocked(targetGeneration: Long): Long {
        synchronized(stateLock) {
            if (enginePtr != 0L && loadedPackageGeneration == targetGeneration) {
                return enginePtr
            }
        }
        // Package generation changed or not initialized: tear down old engine cleanly
        destroyEngineLocked()

        return TtsPaths.withCrossProcessLock(context) {
            val summary = TtsPackageManager.getInstalledSummary(context)
            if (!summary.isReady) {
                TtsDiagnostics.w(context, TAG, "TTS data incomplete (english=${summary.english != null}, voices=${summary.installedVoiceOptions.size})")
                TtsDiagnostics.updateStatus(context, engineState = "Not Configured", lastError = "Voice data missing")
                return@withCrossProcessLock 0L
            }
            if (!bridge.isNativeAvailable()) {
                TtsDiagnostics.e(context, TAG, "Native libRHVoice_jni.so unavailable")
                TtsDiagnostics.updateStatus(context, engineState = "Error", lastError = "Native library missing")
                return@withCrossProcessLock 0L
            }

            val dataDir = TtsPaths.dataDir(context).absolutePath
            val configDir = TtsPaths.ensureConfigDir(context).absolutePath
            val startMs = System.currentTimeMillis()
            val ptr = bridge.createEngine(dataDir, configDir)
            if (ptr == 0L) {
                TtsDiagnostics.e(context, TAG, "bridge.createEngine returned 0")
                TtsDiagnostics.updateStatus(context, engineState = "Error", lastError = "Engine init failed")
                return@withCrossProcessLock 0L
            }

            val voices = bridge.getVoices(ptr).joinToString(",") { it.name }
            synchronized(stateLock) {
                enginePtr = ptr
                loadedPackageGeneration = TtsPrefsStore.read(context).packageGeneration
                isEngineLoaded = true
            }
            TtsDiagnostics.i(
                context,
                TAG,
                "Initialized RHVoice engine lazily in ${System.currentTimeMillis() - startMs}ms (voices=$voices)"
            )
            ptr
        }
    }

    private fun destroyEngineLocked() {
        val ptrToDestroy: Long
        synchronized(stateLock) {
            ptrToDestroy = enginePtr
            enginePtr = 0L
            loadedPackageGeneration = -1L
            isEngineLoaded = false
        }
        if (ptrToDestroy != 0L) {
            runCatching { bridge.destroyEngine(ptrToDestroy) }
                .onFailure { TtsDiagnostics.w(context, TAG, "Error destroying engine: ${it.javaClass.simpleName}") }
        }
    }

    private fun cancelIdleTimer() {
        synchronized(stateLock) {
            idleFuture?.cancel(false)
            idleFuture = null
        }
    }

    private fun scheduleIdleUnload(idleTimeoutSec: Int) {
        if (scheduler.isShutdown) return
        cancelIdleTimer()
        if (idleTimeoutSec <= 0) {
            stopAndUnloadAsync("immediate_idle")
            return
        }
        synchronized(stateLock) {
            idleFuture = scheduler.schedule({
                if (!isSynthesizing && isEngineLoaded) {
                    stopAndUnloadAsync("idle_timeout_${idleTimeoutSec}s")
                }
            }, idleTimeoutSec.toLong(), TimeUnit.SECONDS)
        }
    }
}
