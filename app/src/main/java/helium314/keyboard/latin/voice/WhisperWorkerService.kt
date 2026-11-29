// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated native Whisper inference worker service running in `android:process=":voice"`.
 * Hosts ONLY WhisperEngine / libwhisper.so so native SIGSEGV/SIGABRT or OS lmkd OOM kills
 * terminate only this worker process without ever taking down LatinIME or the keyboard UI.
 * Never touches LogCatcher disk files or UI/Settings singletons.
 */
class WhisperWorkerService : Service() {

    companion object {
        private const val TAG = "WhisperWorkerService"
    }

    private val workerHandler = Handler(Looper.getMainLooper(), ::handleClientMessage)
    private val workerMessenger = Messenger(workerHandler)
    @Volatile
    private var clientMessenger: Messenger? = null

    private val whisperEngine = WhisperEngine()
    private val inferenceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VianWhisperWorker").apply { isDaemon = true }
    }
    private val latestFinalGeneration = AtomicLong(0L)
    private val sessionEpoch = AtomicLong(0L)

    override fun onBind(intent: Intent?): IBinder? {
        android.util.Log.i(TAG, "Bound to WhisperWorkerService (PID: ${android.os.Process.myPid()})")
        return workerMessenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        sessionEpoch.incrementAndGet()
        android.util.Log.i(TAG, "Client unbound from WhisperWorkerService - releasing Whisper context")
        clientMessenger = null
        releaseEngineAsync()
        stopSelf()
        return false
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        ) {
            val msg = "Trim memory in :voice worker (level=$level) - releasing Whisper context"
            android.util.Log.w(TAG, msg)
            sendWorkerLog('W', TAG, msg)
            releaseEngineAsync()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        sessionEpoch.incrementAndGet()
        workerHandler.removeCallbacksAndMessages(null)
        if (!inferenceExecutor.isShutdown) {
            try {
                inferenceExecutor.execute {
                    try {
                        whisperEngine.release()
                    } finally {
                        inferenceExecutor.shutdown()
                    }
                }
            } catch (_: Throwable) {
                inferenceExecutor.shutdown()
            }
        }
    }

    private fun handleClientMessage(msg: Message): Boolean {
        when (msg.what) {
            VoiceIpcProtocol.WORKER_CMD_REGISTER -> {
                clientMessenger = msg.replyTo
                sendWorkerLog('I', TAG, "Worker registered in :voice (PID: ${android.os.Process.myPid()})")
            }
            VoiceIpcProtocol.WORKER_CMD_PREWARM -> {
                val data = msg.data
                val requestId = data?.getLong(VoiceIpcProtocol.KEY_REQUEST_ID, 0L) ?: 0L
                val modelPath = data?.getString(VoiceIpcProtocol.KEY_MODEL_PATH)
                enqueuePrewarm(requestId, modelPath)
            }
            VoiceIpcProtocol.WORKER_CMD_TRANSCRIBE -> {
                val data = msg.data
                val incomingAudio = AudioIpcTransport.extractIncoming(data)
                if (data == null) {
                    incomingAudio?.close()
                    return true
                }
                val requestId = data.getLong(VoiceIpcProtocol.KEY_REQUEST_ID, 0L)
                val generation = data.getLong(VoiceIpcProtocol.KEY_GENERATION, 0L)
                val isFinal = data.getBoolean(VoiceIpcProtocol.KEY_IS_FINAL, false)
                val modelPath = data.getString(VoiceIpcProtocol.KEY_MODEL_PATH)
                val numThreads = data.getInt(VoiceIpcProtocol.KEY_NUM_THREADS, 2)
                val useBeamSearch = data.getBoolean(VoiceIpcProtocol.KEY_USE_BEAM_SEARCH, false)
                val initialPrompt = data.getString(VoiceIpcProtocol.KEY_INITIAL_PROMPT)
                val suppressAnnotations = data.getBoolean(VoiceIpcProtocol.KEY_SUPPRESS_ANNOTATIONS, true)
                if (isFinal) {
                    latestFinalGeneration.updateAndGet { prev -> maxOf(prev, generation) }
                }
                enqueueTranscribe(
                    requestId = requestId,
                    generation = generation,
                    isFinal = isFinal,
                    modelPath = modelPath,
                    numThreads = numThreads,
                    useBeamSearch = useBeamSearch,
                    initialPrompt = initialPrompt,
                    suppressAnnotations = suppressAnnotations,
                    incomingAudio = incomingAudio
                )
            }
            VoiceIpcProtocol.WORKER_CMD_UNLOAD -> {
                sessionEpoch.incrementAndGet()
                sendWorkerLog('I', TAG, "Worker unloading Whisper context on client command")
                releaseEngineAsync()
            }
        }
        return true
    }

    private fun releaseEngineAsync() {
        if (!inferenceExecutor.isShutdown) {
            try {
                inferenceExecutor.execute {
                    whisperEngine.release()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun enqueuePrewarm(requestId: Long, modelPath: String?) {
        if (inferenceExecutor.isShutdown) return
        val enqueueEpoch = sessionEpoch.get()
        try {
            inferenceExecutor.execute {
                if (sessionEpoch.get() != enqueueEpoch || clientMessenger == null) {
                    return@execute
                }
                val modelFile = resolveModelFile(modelPath)
                if (modelFile == null || !modelFile.exists() || modelFile.length() <= 1024 * 1024) {
                    sendPrewarmResult(requestId, success = false, elapsedMs = 0L, modelName = modelFile?.name, errorMessage = null, nativeAvailable = WhisperEngine.isNativeAvailable())
                    return@execute
                }
                if (whisperEngine.isModelLoaded) {
                    sendPrewarmResult(requestId, success = true, elapsedMs = 0L, modelName = modelFile.name, errorMessage = null, nativeAvailable = WhisperEngine.isNativeAvailable())
                    return@execute
                }
                if (!WhisperEngine.isNativeAvailable()) {
                    sendWorkerLog('W', "WhisperEngine", "libwhisper.so unavailable in :voice (raw audio mode)")
                    sendPrewarmResult(requestId, success = false, elapsedMs = 0L, modelName = modelFile.name, errorMessage = null, nativeAvailable = false)
                    return@execute
                }
                val memIssue = WhisperEngine.checkMemoryHeadroom(applicationContext, modelFile, requireModelOverhead = true)
                if (memIssue != null) {
                    sendWorkerLog('W', "WhisperEngine", "Prewarm skipped due to memory headroom: $memIssue")
                    whisperEngine.release()
                    sendPrewarmResult(requestId, success = false, elapsedMs = 0L, modelName = modelFile.name, errorMessage = memIssue, nativeAvailable = true)
                    return@execute
                }
                val startMs = System.currentTimeMillis()
                val loaded = whisperEngine.loadModel(modelFile)
                val elapsed = System.currentTimeMillis() - startMs
                if (!loaded) {
                    sendWorkerLog('W', "WhisperEngine", "Model load failed for ${modelFile.name}: ${whisperEngine.lastErrorDetail ?: "unknown"}")
                }
                sendPrewarmResult(
                    requestId = requestId,
                    success = loaded,
                    elapsedMs = elapsed,
                    modelName = modelFile.name,
                    errorMessage = if (!loaded) (whisperEngine.lastErrorDetail?.let { "Model init failed ($it)" } ?: "Model init failed") else null,
                    nativeAvailable = true
                )
            }
        } catch (t: Throwable) {
            sendPrewarmResult(
                requestId = requestId,
                success = false,
                elapsedMs = 0L,
                modelName = null,
                errorMessage = "Engine stopped (${t.javaClass.simpleName})",
                nativeAvailable = WhisperEngine.isNativeAvailable()
            )
        }
    }

    private fun enqueueTranscribe(
        requestId: Long,
        generation: Long,
        isFinal: Boolean,
        modelPath: String?,
        numThreads: Int,
        useBeamSearch: Boolean,
        initialPrompt: String?,
        suppressAnnotations: Boolean,
        incomingAudio: AudioIpcTransport.IncomingAudioHandle?
    ) {
        if (inferenceExecutor.isShutdown) {
            incomingAudio?.close()
            sendTranscribeResult(requestId, generation, isFinal, null, 0L, 0f, "Engine stopped", WhisperEngine.isNativeAvailable())
            return
        }
        val enqueueEpoch = sessionEpoch.get()
        try {
            inferenceExecutor.execute {
                var rawText: String? = null
                var elapsedMs = 0L
                var rtf = 0f
                var errorMessage: String? = null
                var cancelledBySession = false
                val nativeAvailable = WhisperEngine.isNativeAvailable()
                try {
                    if (sessionEpoch.get() != enqueueEpoch || clientMessenger == null) {
                        cancelledBySession = true
                        android.util.Log.i(TAG, "Aborted queued :voice job (gen=$generation) after unbind/unload")
                        return@execute
                    }
                    if (!isFinal && generation < latestFinalGeneration.get()) {
                        return@execute
                    }
                    val modelFile = resolveModelFile(modelPath)
                    if (modelFile == null || !modelFile.exists() || modelFile.length() <= 1024 * 1024) {
                        return@execute
                    }
                    if (!whisperEngine.isModelLoaded) {
                        if (!nativeAvailable) {
                            return@execute
                        }
                        val memIssue = WhisperEngine.checkMemoryHeadroom(applicationContext, modelFile, requireModelOverhead = true)
                        if (memIssue != null) {
                            sendWorkerLog('W', "WhisperEngine", "Inference skipped (load headroom): $memIssue")
                            whisperEngine.release()
                            errorMessage = memIssue
                            return@execute
                        }
                        val loadStartMs = System.currentTimeMillis()
                        if (!whisperEngine.loadModel(modelFile)) {
                            errorMessage = whisperEngine.lastErrorDetail?.let { "Model init failed ($it)" } ?: "Model init failed"
                            sendWorkerLog('W', "WhisperEngine", "Model load failed during inference: $errorMessage")
                            return@execute
                        }
                        sendWorkerLog('I', "WhisperEngine", "Loaded ${modelFile.name} in :voice (${System.currentTimeMillis() - loadStartMs}ms)")
                    } else {
                        val memIssue = WhisperEngine.checkMemoryHeadroom(applicationContext, modelFile, requireModelOverhead = false)
                        if (memIssue != null) {
                            sendWorkerLog('W', "WhisperEngine", "Inference skipped (runtime headroom): $memIssue")
                            whisperEngine.release()
                            errorMessage = memIssue
                            return@execute
                        }
                    }

                    if (sessionEpoch.get() != enqueueEpoch || clientMessenger == null) {
                        cancelledBySession = true
                        return@execute
                    }
                    if (!isFinal && generation < latestFinalGeneration.get()) {
                        return@execute
                    }

                    val samples = incomingAudio?.readFloats()
                    if (samples == null || samples.isEmpty()) {
                        if (isFinal && incomingAudio != null && incomingAudio.sampleCount > 0) {
                            errorMessage = "Audio transfer failed"
                            sendWorkerLog('W', TAG, "Audio IPC transfer returned null/empty (mode=${incomingAudio.transportMode}, samples=${incomingAudio.sampleCount})")
                        }
                        return@execute
                    }

                    val durationSec = samples.size / WhisperEngine.SAMPLE_RATE_HZ.toFloat()
                    val startMs = System.currentTimeMillis()
                    rawText = whisperEngine.transcribe(
                        audioSamples = samples,
                        numThreads = numThreads,
                        useBeamSearch = useBeamSearch,
                        initialPrompt = initialPrompt,
                        suppressAnnotations = suppressAnnotations
                    )
                    elapsedMs = System.currentTimeMillis() - startMs
                    rtf = if (durationSec > 0f) elapsedMs / (durationSec * 1000f) else 0f
                    if (rawText == null && whisperEngine.isModelLoaded) {
                        val detail = whisperEngine.lastErrorDetail
                        whisperEngine.release()
                        errorMessage = detail ?: "Engine stopped"
                    }
                } catch (t: Throwable) {
                    android.util.Log.e(TAG, "Exception in :voice worker inference", t)
                    whisperEngine.release()
                    errorMessage = "Engine stopped (${t.javaClass.simpleName})"
                } finally {
                    incomingAudio?.close()
                    if (!cancelledBySession) {
                        sendTranscribeResult(
                            requestId = requestId,
                            generation = generation,
                            isFinal = isFinal,
                            rawText = rawText,
                            elapsedMs = elapsedMs,
                            rtf = rtf,
                            errorMessage = errorMessage,
                            nativeAvailable = nativeAvailable
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            incomingAudio?.close()
            sendTranscribeResult(
                requestId = requestId,
                generation = generation,
                isFinal = isFinal,
                rawText = null,
                elapsedMs = 0L,
                rtf = 0f,
                errorMessage = "Engine stopped (${t.javaClass.simpleName})",
                nativeAvailable = WhisperEngine.isNativeAvailable()
            )
        }
    }

    private fun resolveModelFile(modelPath: String?): File? {
        if (!modelPath.isNullOrBlank()) {
            return File(modelPath)
        }
        return VoiceModelManager.getActiveModelFile(applicationContext)
    }

    private fun sendPrewarmResult(
        requestId: Long,
        success: Boolean,
        elapsedMs: Long,
        modelName: String?,
        errorMessage: String?,
        nativeAvailable: Boolean
    ) {
        val messenger = clientMessenger ?: return
        try {
            val msg = Message.obtain(null, VoiceIpcProtocol.WORKER_EVENT_PREWARM_RESULT)
            msg.data = Bundle().apply {
                putLong(VoiceIpcProtocol.KEY_REQUEST_ID, requestId)
                putBoolean(VoiceIpcProtocol.KEY_SUCCESS, success)
                putLong(VoiceIpcProtocol.KEY_ELAPSED_MS, elapsedMs)
                if (modelName != null) putString(VoiceIpcProtocol.KEY_MODEL_NAME, modelName)
                if (errorMessage != null) putString(VoiceIpcProtocol.KEY_ERROR_MESSAGE, errorMessage)
                putBoolean(VoiceIpcProtocol.KEY_NATIVE_AVAILABLE, nativeAvailable)
            }
            messenger.send(msg)
        } catch (e: RemoteException) {
            clientMessenger = null
        }
    }

    private fun sendTranscribeResult(
        requestId: Long,
        generation: Long,
        isFinal: Boolean,
        rawText: String?,
        elapsedMs: Long,
        rtf: Float,
        errorMessage: String?,
        nativeAvailable: Boolean
    ) {
        val messenger = clientMessenger ?: return
        try {
            val msg = Message.obtain(null, VoiceIpcProtocol.WORKER_EVENT_TRANSCRIBE_RESULT)
            msg.data = Bundle().apply {
                putLong(VoiceIpcProtocol.KEY_REQUEST_ID, requestId)
                putLong(VoiceIpcProtocol.KEY_GENERATION, generation)
                putBoolean(VoiceIpcProtocol.KEY_IS_FINAL, isFinal)
                if (rawText != null) putString(VoiceIpcProtocol.KEY_RAW_TEXT, rawText)
                putLong(VoiceIpcProtocol.KEY_ELAPSED_MS, elapsedMs)
                putFloat(VoiceIpcProtocol.KEY_RTF, rtf)
                if (errorMessage != null) putString(VoiceIpcProtocol.KEY_ERROR_MESSAGE, errorMessage)
                putBoolean(VoiceIpcProtocol.KEY_NATIVE_AVAILABLE, nativeAvailable)
            }
            messenger.send(msg)
        } catch (e: RemoteException) {
            clientMessenger = null
        }
    }

    private fun sendWorkerLog(level: Char, tag: String, message: String) {
        val messenger = clientMessenger ?: return
        try {
            val msg = Message.obtain(null, VoiceIpcProtocol.WORKER_EVENT_LOG)
            msg.data = Bundle().apply {
                putChar(VoiceIpcProtocol.KEY_LOG_LEVEL, level)
                putString(VoiceIpcProtocol.KEY_LOG_TAG, tag)
                putString(VoiceIpcProtocol.KEY_LOG_MESSAGE, message)
            }
            messenger.send(msg)
        } catch (_: RemoteException) {
            clientMessenger = null
        }
    }
}
