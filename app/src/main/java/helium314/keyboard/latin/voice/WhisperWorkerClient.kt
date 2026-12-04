// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import helium314.keyboard.latin.utils.LogCatcher
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Main-IME-process Binder client communicating with WhisperWorkerService (:voice).
 * Queues initial commands across async bindService handshakes, tracks open SharedMemory/PFD
 * handles per requestId for leak-free cleanup, and intercepts worker lmkd/SIGSEGV process death
 * via IBinder.DeathRecipient so VoiceInputService pauses cleanly without killing LatinIME.
 */
open class WhisperWorkerClient(
    private val context: Context,
    private val listener: Listener
) {
    companion object {
        private const val TAG = "WhisperWorkerClient"
        private const val COMPONENT_NAME = "WhisperWorkerClient"
        private const val CONNECT_TIMEOUT_MS = 5_000L
        internal const val WORKER_BIND_FLAGS = Context.BIND_AUTO_CREATE
    }

    interface Listener {
        fun onPrewarmResult(
            requestId: Long,
            success: Boolean,
            elapsedMs: Long,
            modelName: String?,
            errorMessage: String?,
            nativeAvailable: Boolean
        )

        fun onTranscribeResult(
            requestId: Long,
            generation: Long,
            isFinal: Boolean,
            rawText: String?,
            elapsedMs: Long,
            rtf: Float,
            errorMessage: String?,
            nativeAvailable: Boolean
        )

        fun onWorkerDied(reason: String)
    }

    private data class QueuedOp(
        val what: Int,
        val requestId: Long,
        val bundle: Bundle,
        val payload: AudioIpcTransport.OutgoingAudioPayload? = null
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val clientHandler = Handler(Looper.getMainLooper(), ::handleWorkerMessage)
    private val clientMessenger = Messenger(clientHandler)
    private val requestIdGen = AtomicLong(1L)

    @Volatile
    private var workerMessenger: Messenger? = null
    @Volatile
    private var isBound: Boolean = false
    @Volatile
    private var isConnecting: Boolean = false

    private val lock = Any()
    private val pendingOps = ArrayDeque<QueuedOp>()
    private val activePayloads = ConcurrentHashMap<Long, AudioIpcTransport.OutgoingAudioPayload>()

    private val connectTimeoutRunnable = Runnable {
        val timedOut: Boolean
        val wasBound: Boolean
        synchronized(lock) {
            timedOut = isConnecting && workerMessenger == null
            wasBound = isBound
            if (timedOut) {
                isConnecting = false
                isBound = false
                clearPendingOpsLocked()
            }
        }
        if (timedOut) {
            LogCatcher.e(TAG, "Timed out binding to :voice WhisperWorkerService")
            unbindServiceQuietly(wasBound)
            closeActivePayloads()
            listener.onWorkerDied("Voice worker timeout")
        }
    }

    private val deathRecipient = IBinder.DeathRecipient {
        mainHandler.post {
            handleConnectionLost(
                reason = "Engine stopped",
                logMessage = "Whisper worker (:voice) died unexpectedly (lmkd OOM kill or native SIGSEGV)",
                isError = true
            )
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            if (service == null) {
                LogCatcher.e(TAG, "onServiceConnected returned null IBinder for :voice worker")
                resetConnectionState()
                listener.onWorkerDied("Voice worker unavailable")
                return
            }

            val messenger = Messenger(service)
            val opsToFlush = ArrayList<QueuedOp>()
            synchronized(lock) {
                workerMessenger = messenger
                isBound = true
                isConnecting = false
                opsToFlush.addAll(pendingOps)
                pendingOps.clear()
            }

            try {
                service.linkToDeath(deathRecipient, 0)
                val registerMsg = Message.obtain(null, VoiceIpcProtocol.WORKER_CMD_REGISTER)
                registerMsg.replyTo = clientMessenger
                messenger.send(registerMsg)
                LogCatcher.i(TAG, "Connected to :voice WhisperWorkerService (${opsToFlush.size} queued ops)")
                LogCatcher.markComponentActive(COMPONENT_NAME, "VoiceWorker", "Connected (:voice)")
                for (i in opsToFlush.indices) {
                    if (!sendNow(messenger, opsToFlush[i])) {
                        for (j in i + 1 until opsToFlush.size) {
                            activePayloads.remove(opsToFlush[j].requestId)?.close()
                            opsToFlush[j].payload?.close()
                        }
                        break
                    }
                }
            } catch (t: Throwable) {
                LogCatcher.e(TAG, "Handshake failed with :voice WhisperWorkerService", t)
                opsToFlush.forEach { it.payload?.close() }
                unbindAndReset()
                listener.onWorkerDied("Engine stopped")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            handleConnectionLost(
                reason = "Engine stopped",
                logMessage = "Disconnected from :voice WhisperWorkerService",
                isError = false
            )
        }
    }

    private val bindRunnable = Runnable {
        synchronized(lock) {
            if (!isConnecting || workerMessenger != null || isBound) return@Runnable
        }
        try {
            val intent = Intent(context, WhisperWorkerService::class.java)
            val bound = context.bindService(
                intent,
                serviceConnection,
                WORKER_BIND_FLAGS
            )
            if (!bound) {
                synchronized(lock) {
                    isConnecting = false
                    isBound = false
                    clearPendingOpsLocked()
                }
                LogCatcher.e(TAG, "bindService returned false for :voice WhisperWorkerService")
                listener.onWorkerDied("Voice worker unavailable")
            } else {
                synchronized(lock) {
                    isBound = true
                }
                mainHandler.removeCallbacks(connectTimeoutRunnable)
                mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
            }
        } catch (t: Throwable) {
            synchronized(lock) {
                isConnecting = false
                isBound = false
                clearPendingOpsLocked()
            }
            LogCatcher.e(TAG, "Exception binding :voice WhisperWorkerService", t)
            listener.onWorkerDied("Voice worker unavailable")
        }
    }

    open fun ensureConnected() {
        synchronized(lock) {
            if (workerMessenger != null || isConnecting || isBound) return
            isConnecting = true
        }
        mainHandler.removeCallbacks(bindRunnable)
        mainHandler.post(bindRunnable)
    }

    open fun prewarmModel(modelFile: File) {
        val requestId = requestIdGen.getAndIncrement()
        val bundle = Bundle().apply {
            putLong(VoiceIpcProtocol.KEY_REQUEST_ID, requestId)
            putString(VoiceIpcProtocol.KEY_MODEL_PATH, modelFile.absolutePath)
        }
        enqueueOrSend(QueuedOp(VoiceIpcProtocol.WORKER_CMD_PREWARM, requestId, bundle))
    }

    open fun transcribe(
        generation: Long,
        isFinal: Boolean,
        modelFile: File,
        samples: FloatArray,
        numThreads: Int,
        useBeamSearch: Boolean,
        initialPrompt: String?,
        suppressAnnotations: Boolean
    ): Long {
        val requestId = requestIdGen.getAndIncrement()
        val payload = AudioIpcTransport.createOutgoing(samples)
        val bundle = Bundle().apply {
            putLong(VoiceIpcProtocol.KEY_REQUEST_ID, requestId)
            putLong(VoiceIpcProtocol.KEY_GENERATION, generation)
            putBoolean(VoiceIpcProtocol.KEY_IS_FINAL, isFinal)
            putString(VoiceIpcProtocol.KEY_MODEL_PATH, modelFile.absolutePath)
            putInt(VoiceIpcProtocol.KEY_NUM_THREADS, numThreads)
            putBoolean(VoiceIpcProtocol.KEY_USE_BEAM_SEARCH, useBeamSearch)
            if (initialPrompt != null) putString(VoiceIpcProtocol.KEY_INITIAL_PROMPT, initialPrompt)
            putBoolean(VoiceIpcProtocol.KEY_SUPPRESS_ANNOTATIONS, suppressAnnotations)
            payload.writeToBundle(this)
        }
        activePayloads[requestId] = payload
        enqueueOrSend(QueuedOp(VoiceIpcProtocol.WORKER_CMD_TRANSCRIBE, requestId, bundle, payload))
        return requestId
    }

    open fun unloadModel() {
        val messenger = synchronized(lock) { workerMessenger }
        if (messenger != null) {
            try {
                messenger.send(Message.obtain(null, VoiceIpcProtocol.WORKER_CMD_UNLOAD))
            } catch (_: Throwable) {
            }
        }
    }

    open fun unbindAndRelease() {
        mainHandler.removeCallbacks(bindRunnable)
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        unloadModel()
        unbindAndReset()
        try {
            context.stopService(Intent(context, WhisperWorkerService::class.java))
        } catch (_: Throwable) {
        }
        LogCatcher.markComponentInactive(COMPONENT_NAME, "Unbound")
    }

    private fun enqueueOrSend(op: QueuedOp) {
        val messenger = synchronized(lock) {
            val m = workerMessenger
            if (m == null) {
                pendingOps.addLast(op)
            }
            m
        }
        if (messenger != null) {
            sendNow(messenger, op)
        } else {
            ensureConnected()
        }
    }

    private fun sendNow(messenger: Messenger, op: QueuedOp): Boolean {
        return try {
            val msg = Message.obtain(null, op.what).apply {
                data = op.bundle
            }
            messenger.send(msg)
            true
        } catch (t: Throwable) {
            activePayloads.remove(op.requestId)?.close()
            op.payload?.close()
            handleConnectionLost(
                reason = "Engine stopped",
                logMessage = "Failed sending IPC command ${op.what} to :voice worker: ${t.message}",
                isError = false
            )
            false
        }
    }

    private fun handleWorkerMessage(msg: Message): Boolean {
        val data = msg.data ?: return true
        val requestId = data.getLong(VoiceIpcProtocol.KEY_REQUEST_ID, 0L)
        if (requestId > 0L) {
            activePayloads.remove(requestId)?.close()
        }

        when (msg.what) {
            VoiceIpcProtocol.WORKER_EVENT_PREWARM_RESULT -> {
                listener.onPrewarmResult(
                    requestId = requestId,
                    success = data.getBoolean(VoiceIpcProtocol.KEY_SUCCESS, false),
                    elapsedMs = data.getLong(VoiceIpcProtocol.KEY_ELAPSED_MS, 0L),
                    modelName = data.getString(VoiceIpcProtocol.KEY_MODEL_NAME),
                    errorMessage = data.getString(VoiceIpcProtocol.KEY_ERROR_MESSAGE),
                    nativeAvailable = data.getBoolean(VoiceIpcProtocol.KEY_NATIVE_AVAILABLE, false)
                )
            }
            VoiceIpcProtocol.WORKER_EVENT_TRANSCRIBE_RESULT -> {
                listener.onTranscribeResult(
                    requestId = requestId,
                    generation = data.getLong(VoiceIpcProtocol.KEY_GENERATION, 0L),
                    isFinal = data.getBoolean(VoiceIpcProtocol.KEY_IS_FINAL, false),
                    rawText = data.getString(VoiceIpcProtocol.KEY_RAW_TEXT),
                    elapsedMs = data.getLong(VoiceIpcProtocol.KEY_ELAPSED_MS, 0L),
                    rtf = data.getFloat(VoiceIpcProtocol.KEY_RTF, 0f),
                    errorMessage = data.getString(VoiceIpcProtocol.KEY_ERROR_MESSAGE),
                    nativeAvailable = data.getBoolean(VoiceIpcProtocol.KEY_NATIVE_AVAILABLE, false)
                )
            }
            VoiceIpcProtocol.WORKER_EVENT_LOG -> {
                val level = data.getChar(VoiceIpcProtocol.KEY_LOG_LEVEL, 'I')
                val tag = data.getString(VoiceIpcProtocol.KEY_LOG_TAG) ?: "WhisperWorkerService"
                val message = data.getString(VoiceIpcProtocol.KEY_LOG_MESSAGE)
                if (!message.isNullOrBlank()) {
                    LogCatcher.log(level, tag, message)
                }
            }
        }
        return true
    }

    private fun handleConnectionLost(reason: String, logMessage: String, isError: Boolean) {
        val wasActive: Boolean
        val wasBound: Boolean
        val oldMessenger: Messenger?
        synchronized(lock) {
            wasBound = isBound
            oldMessenger = workerMessenger
            wasActive = oldMessenger != null || isConnecting || wasBound || activePayloads.isNotEmpty()
            workerMessenger = null
            isBound = false
            isConnecting = false
            clearPendingOpsLocked()
        }
        if (!wasActive) return

        unlinkDeathQuietly(oldMessenger)
        unbindServiceQuietly(wasBound)
        closeActivePayloads()

        if (isError) {
            LogCatcher.e(TAG, logMessage)
            LogCatcher.markComponentActive(COMPONENT_NAME, "VoiceWorker", "Worker Died - Recovered")
        } else {
            LogCatcher.w(TAG, logMessage)
            LogCatcher.markComponentInactive(COMPONENT_NAME, "Disconnected")
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.onWorkerDied(reason)
        } else {
            mainHandler.post { listener.onWorkerDied(reason) }
        }
    }

    private fun unbindAndReset() {
        val wasBound: Boolean
        val oldMessenger: Messenger?
        synchronized(lock) {
            wasBound = isBound
            oldMessenger = workerMessenger
            workerMessenger = null
            isBound = false
            isConnecting = false
            clearPendingOpsLocked()
        }
        unlinkDeathQuietly(oldMessenger)
        unbindServiceQuietly(wasBound)
        closeActivePayloads()
    }

    private fun unlinkDeathQuietly(messenger: Messenger?) {
        try {
            messenger?.binder?.unlinkToDeath(deathRecipient, 0)
        } catch (_: Throwable) {
        }
    }

    private fun unbindServiceQuietly(wasBound: Boolean) {
        if (wasBound) {
            try {
                context.unbindService(serviceConnection)
            } catch (_: Throwable) {
            }
        }
    }

    private fun resetConnectionState() {
        synchronized(lock) {
            workerMessenger = null
            isBound = false
            isConnecting = false
            clearPendingOpsLocked()
        }
        closeActivePayloads()
    }

    private fun closeActivePayloads() {
        val keys = activePayloads.keys.toList()
        for (k in keys) {
            activePayloads.remove(k)?.close()
        }
    }

    private fun clearPendingOpsLocked() {
        while (pendingOps.isNotEmpty()) {
            val op = pendingOps.removeFirst()
            activePayloads.remove(op.requestId)
            op.payload?.close()
        }
    }
}
