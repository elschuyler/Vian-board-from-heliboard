// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.app.ActivityManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import helium314.keyboard.latin.database.VoiceReplacementDao
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.LogCatcher
import helium314.keyboard.latin.utils.prefs
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Speech coordinator service running in the Main IME Process.
 * Hosts AudioRecordPipeline (keeping mic capture under the active IME window), EnergyVad,
 * VoiceActionProcessor, and LogCatcher, while delegating Whisper model initialization and
 * native inference to WhisperWorkerService in the isolated :voice process.
 */
class VoiceInputService : Service(), AudioRecordPipeline.AudioPipelineListener {

    companion object {
        private const val TAG = "VoiceInputService"
        private const val COMPONENT_NAME = "VoiceInputService"
        private const val IDLE_AUTO_SHUTDOWN_MS = 60_000L
        private const val MIN_SPEECH_SAMPLES = 8_000 // 0.5 seconds at 16kHz
        private const val MAX_SPEECH_SAMPLES = 240_000 // 15 seconds at 16kHz (<1MB FloatArray)
        private const val MAX_INTERIM_SAMPLES = 48_000 // 3 seconds rolling preview window
        private const val INTERIM_INFERENCE_INTERVAL_MS = 1400L
        private const val LOW_MEMORY_THRESHOLD_BYTES = 256L * 1024L * 1024L

        internal fun isMemoryPressureTrimLevel(level: Int, isActiveSession: Boolean): Boolean {
            if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return false
            val isActivePressure = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
            return if (isActiveSession) {
                isActivePressure
            } else {
                isActivePressure || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
            }
        }

        fun recommendedWorkerThreads(context: Context): Int {
            val cpus = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: ""
            val is32BitArm = abi.contains("armeabi") || abi.contains("armv7")
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            return if (is32BitArm || memInfo.lowMemory || (memInfo.availMem in 1L until LOW_MEMORY_THRESHOLD_BYTES)) {
                minOf(2, cpus)
            } else {
                minOf(3, cpus)
            }
        }
    }

    private val serviceHandler = Handler(Looper.getMainLooper(), ::handleClientMessage)
    private val serviceMessenger = Messenger(serviceHandler)
    private var clientMessenger: Messenger? = null

    private var audioPipeline: AudioRecordPipeline? = null
    @Volatile
    private var currentState = VoiceIpcProtocol.ServiceState.IDLE

    private val dispatchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VianVoiceCoordinator").apply { isDaemon = true }
    }
    private val isTranscribing = AtomicBoolean(false)
    private val pendingFinalCount = AtomicInteger(0)
    private val utteranceGeneration = AtomicLong(0L)
    private val cancellationEpoch = AtomicLong(0L)
    private var lastInterimInferenceTime = 0L
    private var lastGainMultiplier: Int = 1
    @Volatile
    private var startErrorDispatched: Boolean = false

    private var audioBuffer: FloatArray? = null
    private var audioSampleCount = 0
    private val bufferLock = Any()

    private val workerListener = object : WhisperWorkerClient.Listener {
        override fun onPrewarmResult(
            requestId: Long,
            success: Boolean,
            elapsedMs: Long,
            modelName: String?,
            errorMessage: String?,
            nativeAvailable: Boolean
        ) {
            if (errorMessage != null) {
                LogCatcher.w(TAG, "Worker prewarm failed for ${modelName ?: "model"}: $errorMessage")
                if (currentState == VoiceIpcProtocol.ServiceState.RECORDING) {
                    pauseEngineOnFailure(errorMessage, releasePipeline = true, releaseModel = true)
                }
            } else if (success) {
                LogCatcher.i(TAG, "Whisper worker pre-warmed ${modelName ?: "model"} in ${elapsedMs}ms")
                LogCatcher.markComponentActive("WhisperEngine", "VoiceEngine", "Ready (:voice, ${elapsedMs}ms)")
            } else if (!nativeAvailable) {
                LogCatcher.w(TAG, "Whisper worker native library unavailable (raw audio mode)")
            }
        }

        override fun onTranscribeResult(
            requestId: Long,
            generation: Long,
            isFinal: Boolean,
            rawText: String?,
            elapsedMs: Long,
            rtf: Float,
            errorMessage: String?,
            nativeAvailable: Boolean
        ) {
            if (dispatchExecutor.isShutdown) {
                if (isFinal) {
                    val remaining = pendingFinalCount.updateAndGet { c -> (c - 1).coerceAtLeast(0) }
                    isTranscribing.set(false)
                    if (remaining == 0) {
                        notifyFinalizationComplete()
                    }
                } else {
                    isTranscribing.set(false)
                }
                return
            }
            dispatchExecutor.execute {
                try {
                    if (isFinal && elapsedMs > 0L) {
                        LogCatcher.i(TAG, "Inference completed in ${elapsedMs}ms (RTF: ${"%.2f".format(rtf)}x realtime)")
                    }
                    if (errorMessage != null) {
                        LogCatcher.w(TAG, "Worker inference error: $errorMessage")
                        if (currentState == VoiceIpcProtocol.ServiceState.RECORDING || isFinal) {
                            pauseEngineOnFailure(errorMessage, releasePipeline = true, releaseModel = true)
                        }
                        return@execute
                    }
                    if (isFinal) {
                        if (!rawText.isNullOrBlank()) {
                            val processedText = VoiceActionProcessor.processText(applicationContext, rawText)
                            LogCatcher.i(TAG, "Transcription finalized: ${processedText.length} chars (sanitized)")
                            notifyFinalTranscription(processedText)
                        } else if (nativeAvailable) {
                            LogCatcher.i(TAG, "Inference returned empty result (silence/noise)")
                        } else {
                            LogCatcher.i(TAG, "Whisper model not initialized (requires native lib); raw audio captured successfully")
                        }
                    } else {
                        if (!rawText.isNullOrBlank() &&
                            utteranceGeneration.get() == generation &&
                            currentState == VoiceIpcProtocol.ServiceState.RECORDING
                        ) {
                            val processedText = VoiceActionProcessor.processText(applicationContext, rawText)
                            notifyTranscriptionPreview(processedText)
                        }
                    }
                } catch (t: Throwable) {
                    LogCatcher.e(TAG, "Exception handling worker result", t)
                    pauseEngineOnFailure("Engine stopped (${t.javaClass.simpleName})", releasePipeline = true, releaseModel = true)
                } finally {
                    if (isFinal) {
                        val remaining = pendingFinalCount.updateAndGet { c -> (c - 1).coerceAtLeast(0) }
                        if (remaining == 0) {
                            isTranscribing.set(false)
                            notifyFinalizationComplete()
                        }
                    } else if (pendingFinalCount.get() == 0) {
                        isTranscribing.set(false)
                    }
                }
            }
        }

        override fun onWorkerDied(reason: String) {
            cancellationEpoch.incrementAndGet()
            utteranceGeneration.incrementAndGet()
            isTranscribing.set(false)
            val hadPendingFinal = pendingFinalCount.getAndSet(0) > 0
            if (hadPendingFinal) {
                notifyFinalizationComplete()
            }
            if (currentState == VoiceIpcProtocol.ServiceState.RECORDING || currentState == VoiceIpcProtocol.ServiceState.PAUSED) {
                pauseEngineOnFailure(reason, releasePipeline = true, releaseModel = false)
            }
        }
    }

    internal var workerClient: WhisperWorkerClient? = null

    private fun getOrCreateWorkerClient(): WhisperWorkerClient {
        return workerClient ?: WhisperWorkerClient(applicationContext, workerListener).also {
            workerClient = it
        }
    }

    private val autoShutdownRunnable = Runnable {
        if (currentState == VoiceIpcProtocol.ServiceState.RECORDING ||
            isTranscribing.get() ||
            pendingFinalCount.get() > 0
        ) {
            resetIdleTimeout()
            return@Runnable
        }
        LogCatcher.i(TAG, "Idle timeout reached (60s). Releasing audio pipeline and stopping service.")
        LogCatcher.markComponentInactive(COMPONENT_NAME, "Idle Auto-Shutdown (60s)")
        releaseAudioPipeline()
        workerClient?.unbindAndRelease()
        stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        val pid = android.os.Process.myPid()
        LogCatcher.i(TAG, "VoiceInputService created in Main IME Process (PID: $pid)")
        LogCatcher.markComponentActive(COMPONENT_NAME, "IPC Service", "Main IME Process (PID: $pid)")
        audioPipeline = AudioRecordPipeline(this)
        resetIdleTimeout()
    }

    override fun onBind(intent: Intent?): IBinder? {
        LogCatcher.i(TAG, "Client bound to VoiceInputService")
        LogCatcher.markComponentActive(COMPONENT_NAME, "IPC Service", "Client Bound")
        resetIdleTimeout()
        return serviceMessenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        LogCatcher.i(TAG, "Client unbound from VoiceInputService - Releasing pipeline and :voice worker")
        LogCatcher.markComponentActive(COMPONENT_NAME, "IPC Service", "Client Unbound (Freeing Model)")
        clientMessenger = null
        pauseRecording(triggerFinalInference = false)
        releaseAudioPipeline()
        workerClient?.unbindAndRelease()
        stopSelf()
        return false
    }

    private fun releaseWhisperAsync() {
        workerClient?.unloadModel()
    }

    private fun prewarmModelAsync() {
        if (dispatchExecutor.isShutdown) return
        val client = getOrCreateWorkerClient()
        client.ensureConnected()
        try {
            dispatchExecutor.execute {
                if (currentState != VoiceIpcProtocol.ServiceState.RECORDING) return@execute
                val modelFile = VoiceModelManager.getActiveModelFile(applicationContext)
                if (!modelFile.exists() || modelFile.length() <= 1024 * 1024) return@execute
                LogCatcher.i(TAG, "Requesting :voice worker prewarm: ${modelFile.name}")
                client.prewarmModel(modelFile)
            }
        } catch (_: Throwable) {
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val isActiveSession = currentState == VoiceIpcProtocol.ServiceState.RECORDING ||
            isTranscribing.get() ||
            pendingFinalCount.get() > 0
        if (!isMemoryPressureTrimLevel(level, isActiveSession)) {
            return
        }
        trimBackendForMemoryPressure("onTrimMemory (level=$level)")
    }

    private fun trimBackendForMemoryPressure(source: String) {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val availMb = memInfo.availMem / (1024L * 1024L)
        LogCatcher.w(TAG, "Closing :voice worker & pausing voice backend on $source (availMB=$availMb)")
        if (currentState == VoiceIpcProtocol.ServiceState.RECORDING) {
            pauseEngineOnFailure("Low memory freed", releasePipeline = true, releaseModel = false)
        } else {
            cancellationEpoch.incrementAndGet()
            if (currentState == VoiceIpcProtocol.ServiceState.PAUSED) {
                try {
                    audioPipeline?.release()
                } catch (_: Throwable) {
                }
                audioPipeline = null
            }
            synchronized(bufferLock) {
                audioBuffer = null
                audioSampleCount = 0
            }
        }
        workerClient?.unbindAndRelease()
    }

    override fun onDestroy() {
        super.onDestroy()
        cancellationEpoch.incrementAndGet()
        LogCatcher.i(TAG, "VoiceInputService onDestroy")
        LogCatcher.markComponentInactive(COMPONENT_NAME, "Destroyed")
        serviceHandler.removeCallbacksAndMessages(null)
        releaseAudioPipeline()
        workerClient?.unbindAndRelease()
        if (!dispatchExecutor.isShutdown) {
            dispatchExecutor.shutdown()
        }
    }

    private fun handleClientMessage(msg: Message): Boolean {
        resetIdleTimeout()
        when (msg.what) {
            VoiceIpcProtocol.CMD_REGISTER_CLIENT -> {
                clientMessenger = msg.replyTo
                if (currentState != VoiceIpcProtocol.ServiceState.IDLE) {
                    notifyStateChanged(currentState)
                }
            }
            VoiceIpcProtocol.CMD_UNREGISTER_CLIENT -> {
                clientMessenger = null
            }
            VoiceIpcProtocol.CMD_START_RECORDING -> {
                val gain = if (msg.arg1 in listOf(1, 2, 4)) msg.arg1 else 1
                startRecording(gain)
            }
            VoiceIpcProtocol.CMD_PAUSE_RECORDING -> {
                pauseRecording()
            }
            VoiceIpcProtocol.CMD_RESUME_RECORDING -> {
                resumeRecording()
            }
            VoiceIpcProtocol.CMD_STOP_RECORDING -> {
                stopRecording()
            }
            VoiceIpcProtocol.CMD_SET_GAIN -> {
                val gain = msg.arg1
                if (gain in listOf(1, 2, 4)) lastGainMultiplier = gain
                audioPipeline?.gainMultiplier = gain
            }
            VoiceIpcProtocol.CMD_FORCE_RELEASE -> {
                cancellationEpoch.incrementAndGet()
                releaseAudioPipeline()
                workerClient?.unbindAndRelease()
                stopSelf()
            }
            VoiceIpcProtocol.CMD_TRIM_MEMORY -> {
                trimBackendForMemoryPressure("client trim")
            }
        }
        return true
    }

    private fun allocateAudioBufferLocked(): Boolean {
        return try {
            if (audioBuffer == null) {
                audioBuffer = FloatArray(MAX_SPEECH_SAMPLES)
            }
            audioSampleCount = 0
            true
        } catch (oom: OutOfMemoryError) {
            LogCatcher.e(TAG, "OOM allocating audio buffer", oom)
            audioBuffer = null
            audioSampleCount = 0
            false
        }
    }

    private fun startRecording(gain: Int) {
        lastGainMultiplier = gain
        if (audioPipeline == null) {
            audioPipeline = AudioRecordPipeline(this)
        }
        audioPipeline?.gainMultiplier = gain
        val allocated = synchronized(bufferLock) { allocateAudioBufferLocked() }
        if (!allocated) {
            pauseEngineOnFailure("Low memory", releasePipeline = true, releaseModel = true)
            return
        }
        startErrorDispatched = false
        val success = try {
            audioPipeline?.start() ?: false
        } catch (t: Throwable) {
            LogCatcher.e(TAG, "Throwable starting AudioRecordPipeline", t)
            false
        }
        if (success) {
            currentState = VoiceIpcProtocol.ServiceState.RECORDING
            cancelIdleTimeout()
            notifyStateChanged(currentState)
            LogCatcher.markComponentActive(COMPONENT_NAME, "IPC Service", "Recording (Gain: ${gain}x)")
            prewarmModelAsync()
        } else if (!startErrorDispatched && currentState != VoiceIpcProtocol.ServiceState.PAUSED) {
            pauseEngineOnFailure("Mic unavailable", releasePipeline = true, releaseModel = false)
        }
    }

    private fun pauseRecording(triggerFinalInference: Boolean = true) {
        currentState = VoiceIpcProtocol.ServiceState.PAUSED
        audioPipeline?.pause()
        resetIdleTimeout()
        notifyStateChanged(currentState)
        LogCatcher.markComponentActive(COMPONENT_NAME, "IPC Service", "Paused")
        if (triggerFinalInference) {
            triggerInference(releaseBufferAfter = true)
        } else {
            synchronized(bufferLock) {
                audioBuffer = null
                audioSampleCount = 0
            }
        }
    }

    private fun resumeRecording() {
        val pipeline = audioPipeline
        if (pipeline == null || !pipeline.isActive()) {
            startRecording(lastGainMultiplier)
            return
        }
        val allocated = synchronized(bufferLock) {
            if (audioBuffer == null) allocateAudioBufferLocked() else true
        }
        if (!allocated) {
            pauseEngineOnFailure("Low memory", releasePipeline = true, releaseModel = true)
            return
        }
        pipeline.resume()
        currentState = VoiceIpcProtocol.ServiceState.RECORDING
        cancelIdleTimeout()
        notifyStateChanged(currentState)
        LogCatcher.markComponentActive(COMPONENT_NAME, "IPC Service", "Recording")
        prewarmModelAsync()
    }

    private fun stopRecording() {
        currentState = VoiceIpcProtocol.ServiceState.IDLE
        audioPipeline?.stop()
        resetIdleTimeout()
        notifyStateChanged(currentState)
        LogCatcher.markComponentActive(COMPONENT_NAME, "IPC Service", "Idle (Processing Final Audio)")
        triggerInference(releaseBufferAfter = true)
    }

    private fun releaseAudioPipeline() {
        cancellationEpoch.incrementAndGet()
        audioPipeline?.release()
        audioPipeline = null
        synchronized(bufferLock) {
            audioBuffer = null
            audioSampleCount = 0
        }
        currentState = VoiceIpcProtocol.ServiceState.IDLE
        notifyStateChanged(currentState)
    }

    /**
     * Stops audio & releases native Whisper worker cleanly on any non-fatal exception, memory pressure,
     * hardware error, or :voice worker death, placing the Voice modal in PAUSED state so LatinIME
     * stays alive and the user can tap to retry.
     */
    private fun pauseEngineOnFailure(
        reason: String,
        releasePipeline: Boolean = true,
        releaseModel: Boolean = true
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            cancellationEpoch.incrementAndGet()
            serviceHandler.post { pauseEngineOnFailure(reason, releasePipeline, releaseModel) }
            return
        }
        cancellationEpoch.incrementAndGet()
        if (currentState == VoiceIpcProtocol.ServiceState.IDLE && clientMessenger == null) {
            if (releasePipeline) {
                try {
                    audioPipeline?.release()
                } catch (_: Throwable) {
                }
                audioPipeline = null
            }
            synchronized(bufferLock) {
                audioBuffer = null
                audioSampleCount = 0
            }
            if (releaseModel) {
                releaseWhisperAsync()
            }
            return
        }
        utteranceGeneration.incrementAndGet()
        isTranscribing.set(false)
        currentState = VoiceIpcProtocol.ServiceState.PAUSED
        if (releasePipeline) {
            try {
                audioPipeline?.release()
            } catch (_: Throwable) {
            }
            audioPipeline = null
        } else {
            try {
                audioPipeline?.pause()
            } catch (_: Throwable) {
            }
        }
        synchronized(bufferLock) {
            audioBuffer = null
            audioSampleCount = 0
        }
        if (releaseModel) {
            releaseWhisperAsync()
        }
        LogCatcher.w(TAG, "Voice engine paused cleanly after failure: $reason")
        LogCatcher.markComponentActive(COMPONENT_NAME, "IPC Service", "Paused ($reason)")
        resetIdleTimeout()
        notifyErrorMessage(reason)
        notifyStateChanged(VoiceIpcProtocol.ServiceState.PAUSED)
    }

    private fun cancelIdleTimeout() {
        serviceHandler.removeCallbacks(autoShutdownRunnable)
    }

    private fun resetIdleTimeout() {
        serviceHandler.removeCallbacks(autoShutdownRunnable)
        if (currentState != VoiceIpcProtocol.ServiceState.RECORDING) {
            serviceHandler.postDelayed(autoShutdownRunnable, IDLE_AUTO_SHUTDOWN_MS)
        }
    }

    private fun notifyStateChanged(state: VoiceIpcProtocol.ServiceState) {
        val messenger = clientMessenger ?: return
        try {
            val msg = Message.obtain(null, VoiceIpcProtocol.EVENT_STATE_CHANGED)
            msg.arg1 = state.ordinal
            messenger.send(msg)
        } catch (e: RemoteException) {
            clientMessenger = null
        }
    }

    private fun notifyFinalTranscription(text: String) {
        val messenger = clientMessenger ?: return
        try {
            val msg = Message.obtain(null, VoiceIpcProtocol.EVENT_FINAL_TRANSCRIPTION)
            msg.data = Bundle().apply {
                putString(VoiceIpcProtocol.KEY_FINAL_TEXT, text)
                putString(VoiceIpcProtocol.KEY_TRANSCRIPTION_TEXT, text)
            }
            messenger.send(msg)
        } catch (e: RemoteException) {
            clientMessenger = null
        }
    }

    private fun notifyTranscriptionPreview(text: String) {
        val messenger = clientMessenger ?: return
        try {
            val msg = Message.obtain(null, VoiceIpcProtocol.EVENT_TRANSCRIPTION_PREVIEW)
            msg.data = Bundle().apply {
                putString(VoiceIpcProtocol.KEY_TRANSCRIPTION_TEXT, text)
            }
            messenger.send(msg)
        } catch (e: RemoteException) {
            clientMessenger = null
        }
    }

    private fun notifyErrorMessage(message: String) {
        val messenger = clientMessenger ?: return
        try {
            val msg = Message.obtain(null, VoiceIpcProtocol.EVENT_ERROR)
            msg.data = Bundle().apply {
                putString(VoiceIpcProtocol.KEY_ERROR_MESSAGE, message)
            }
            messenger.send(msg)
        } catch (e: RemoteException) {
            clientMessenger = null
        }
    }

    private fun notifyFinalizationComplete() {
        val messenger = clientMessenger ?: return
        try {
            messenger.send(Message.obtain(null, VoiceIpcProtocol.EVENT_FINALIZATION_COMPLETE))
        } catch (e: RemoteException) {
            clientMessenger = null
        }
    }

    private fun triggerInterimPreviewInference() {
        if (currentState != VoiceIpcProtocol.ServiceState.RECORDING) return
        val now = System.currentTimeMillis()
        if (now - lastInterimInferenceTime < INTERIM_INFERENCE_INTERVAL_MS) return
        if (isTranscribing.get() || pendingFinalCount.get() > 0) return

        val gen = utteranceGeneration.get()
        val samples: FloatArray
        try {
            synchronized(bufferLock) {
                val buf = audioBuffer ?: return
                if (audioSampleCount < MIN_SPEECH_SAMPLES) return
                val startIdx = (audioSampleCount - MAX_INTERIM_SAMPLES).coerceAtLeast(0)
                samples = buf.copyOfRange(startIdx, audioSampleCount)
            }
        } catch (oom: OutOfMemoryError) {
            LogCatcher.e(TAG, "OOM copying interim preview audio", oom)
            pauseEngineOnFailure("Low memory", releasePipeline = true, releaseModel = true)
            return
        }

        if (dispatchExecutor.isShutdown) return
        lastInterimInferenceTime = now
        val client = getOrCreateWorkerClient()
        try {
            dispatchExecutor.execute {
                if (pendingFinalCount.get() > 0 ||
                    utteranceGeneration.get() != gen ||
                    currentState != VoiceIpcProtocol.ServiceState.RECORDING
                ) {
                    return@execute
                }
                val modelFile = VoiceModelManager.getActiveModelFile(applicationContext)
                if (!modelFile.exists() || modelFile.length() <= 1024 * 1024) {
                    return@execute
                }
                isTranscribing.set(true)
                try {
                    val suppressAnnotations = applicationContext.prefs().getBoolean(
                        Settings.PREF_VOICE_SUPPRESS_ANNOTATIONS,
                        Defaults.PREF_VOICE_SUPPRESS_ANNOTATIONS
                    )
                    client.transcribe(
                        generation = gen,
                        isFinal = false,
                        modelFile = modelFile,
                        samples = samples,
                        numThreads = minOf(2, recommendedWorkerThreads(applicationContext)),
                        useBeamSearch = false,
                        initialPrompt = null,
                        suppressAnnotations = suppressAnnotations
                    )
                } catch (t: Throwable) {
                    isTranscribing.set(false)
                    LogCatcher.e(TAG, "Failed dispatching preview to :voice worker", t)
                    pauseEngineOnFailure("Engine stopped (${t.javaClass.simpleName})", releasePipeline = true, releaseModel = true)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun triggerInference(releaseBufferAfter: Boolean = false) {
        lastInterimInferenceTime = 0L
        val gen = utteranceGeneration.incrementAndGet()
        val samples: FloatArray
        try {
            synchronized(bufferLock) {
                val buf = audioBuffer
                if (buf == null || audioSampleCount < MIN_SPEECH_SAMPLES) {
                    audioSampleCount = 0
                    if (releaseBufferAfter) {
                        audioBuffer = null
                    }
                    if (pendingFinalCount.get() == 0) {
                        notifyFinalizationComplete()
                    }
                    return
                }
                samples = buf.copyOf(audioSampleCount)
                audioSampleCount = 0
                if (releaseBufferAfter) {
                    audioBuffer = null
                }
            }
        } catch (oom: OutOfMemoryError) {
            LogCatcher.e(TAG, "OOM copying final inference audio", oom)
            pauseEngineOnFailure("Low memory", releasePipeline = true, releaseModel = true)
            return
        }

        if (dispatchExecutor.isShutdown) {
            if (pendingFinalCount.get() == 0) {
                notifyFinalizationComplete()
            }
            return
        }
        val cancelEpoch = cancellationEpoch.get()
        pendingFinalCount.incrementAndGet()
        val client = getOrCreateWorkerClient()
        try {
            dispatchExecutor.execute {
                if (cancellationEpoch.get() != cancelEpoch) {
                    val remaining = pendingFinalCount.updateAndGet { c -> (c - 1).coerceAtLeast(0) }
                    if (remaining == 0) {
                        isTranscribing.set(false)
                        notifyFinalizationComplete()
                    }
                    return@execute
                }
                val modelFile = VoiceModelManager.getActiveModelFile(applicationContext)
                if (!modelFile.exists() || modelFile.length() <= 1024 * 1024) {
                    LogCatcher.i(TAG, "Raw audio captured (${samples.size} samples); no Whisper model loaded")
                    val remaining = pendingFinalCount.updateAndGet { c -> (c - 1).coerceAtLeast(0) }
                    if (remaining == 0) {
                        isTranscribing.set(false)
                        notifyFinalizationComplete()
                    }
                    return@execute
                }

                isTranscribing.set(true)
                try {
                    val prefs = applicationContext.prefs()
                    val suppressAnnotations = prefs.getBoolean(Settings.PREF_VOICE_SUPPRESS_ANNOTATIONS, Defaults.PREF_VOICE_SUPPRESS_ANNOTATIONS)
                    val useBeamSearch = prefs.getBoolean(Settings.PREF_VOICE_USE_BEAM_SEARCH, Defaults.PREF_VOICE_USE_BEAM_SEARCH)
                    val verboseMode = prefs.getBoolean(Settings.PREF_VOICE_VERBOSE_MODE, Defaults.PREF_VOICE_VERBOSE_MODE)

                    val vocabList = VoiceReplacementDao.getInstance(applicationContext).getAll()
                    val initialPrompt = if (vocabList.isNotEmpty()) {
                        vocabList.map { it.replacementWord }.distinct().take(30).joinToString(", ")
                    } else null

                    if (verboseMode) {
                        LogCatcher.i(TAG, "Inference telemetry: samples=${samples.size}, durationMs=${samples.size * 1000 / 16000}, beamSearch=$useBeamSearch, suppressAnnotations=$suppressAnnotations, promptVocabCount=${vocabList.size}")
                    }
                    LogCatcher.i(TAG, "Dispatching ${samples.size} samples to :voice worker (gen=$gen)")

                    client.transcribe(
                        generation = gen,
                        isFinal = true,
                        modelFile = modelFile,
                        samples = samples,
                        numThreads = recommendedWorkerThreads(applicationContext),
                        useBeamSearch = useBeamSearch,
                        initialPrompt = initialPrompt,
                        suppressAnnotations = suppressAnnotations
                    )
                } catch (t: Throwable) {
                    isTranscribing.set(false)
                    val remaining = pendingFinalCount.updateAndGet { c -> (c - 1).coerceAtLeast(0) }
                    if (remaining == 0) {
                        notifyFinalizationComplete()
                    }
                    LogCatcher.e(TAG, "Failed dispatching final inference to :voice worker", t)
                    pauseEngineOnFailure("Engine stopped (${t.javaClass.simpleName})", releasePipeline = true, releaseModel = true)
                }
            }
        } catch (t: Throwable) {
            val remaining = pendingFinalCount.updateAndGet { c -> (c - 1).coerceAtLeast(0) }
            if (remaining == 0) {
                notifyFinalizationComplete()
            }
            LogCatcher.e(TAG, "Failed to enqueue final inference", t)
            pauseEngineOnFailure("Engine stopped", releasePipeline = true, releaseModel = true)
        }
    }

    // --- AudioRecordPipeline.AudioPipelineListener Callbacks ---

    override fun onRmsChanged(rms: Float) {
        val messenger = clientMessenger ?: return
        try {
            val msg = Message.obtain(null, VoiceIpcProtocol.EVENT_RMS_UPDATE)
            msg.data = Bundle().apply {
                putFloat(VoiceIpcProtocol.KEY_RMS, rms)
            }
            messenger.send(msg)
        } catch (e: RemoteException) {
            clientMessenger = null
        }
    }

    override fun onSpeechActivityChanged(isSpeaking: Boolean) {
        val messenger = clientMessenger ?: return
        try {
            val msg = Message.obtain(null, VoiceIpcProtocol.EVENT_SPEECH_ACTIVITY)
            msg.arg1 = if (isSpeaking) 1 else 0
            messenger.send(msg)
        } catch (e: RemoteException) {
            clientMessenger = null
        }

        if (!isSpeaking && currentState == VoiceIpcProtocol.ServiceState.RECORDING) {
            LogCatcher.i(TAG, "Speech pause detected by VAD, triggering final chunk inference")
            triggerInference()
        }
    }

    override fun onAudioChunkAvailable(buffer: ShortArray, readSize: Int) {
        if (currentState != VoiceIpcProtocol.ServiceState.RECORDING) return
        var bufferFull = false
        synchronized(bufferLock) {
            if (currentState != VoiceIpcProtocol.ServiceState.RECORDING) return
            val buf = audioBuffer ?: return
            val maxToAdd = minOf(readSize, MAX_SPEECH_SAMPLES - audioSampleCount)
            for (i in 0 until maxToAdd) {
                buf[audioSampleCount++] = buffer[i] / 32768.0f
            }
            if (audioSampleCount >= MAX_SPEECH_SAMPLES) {
                bufferFull = true
            }
        }

        if (bufferFull) {
            LogCatcher.i(TAG, "Audio buffer reached 15s cap, auto-chunking speech segment")
            triggerInference()
        } else if (currentState == VoiceIpcProtocol.ServiceState.RECORDING) {
            triggerInterimPreviewInference()
        }
    }

    override fun onError(message: String) {
        startErrorDispatched = true
        LogCatcher.e(TAG, "Audio error: $message")
        pauseEngineOnFailure(message, releasePipeline = true, releaseModel = false)
    }
}
