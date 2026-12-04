// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.App
import helium314.keyboard.latin.utils.LogCatcher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WhisperWorkerSplitTest {

    @Test
    fun app_identifiesVoiceWorkerProcessNameSafely() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(App.isVoiceWorkerProcess(context))
        assertTrue(App.isVoiceWorkerProcessName("shura.keyboard:voice", "shura.keyboard"))
        assertTrue(App.isVoiceWorkerProcessName("any.pkg:voice", "other.pkg"))
        assertFalse(App.isVoiceWorkerProcessName("shura.keyboard", "shura.keyboard"))
        assertFalse(App.isVoiceWorkerProcessName(null, "shura.keyboard"))
    }

    @Test
    fun whisperEngine_enforcesAvailMemHeadroomEvenAfterModelLoaded() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val shadowAm = Shadows.shadowOf(am)
        val modelFile = File(context.cacheDir, "test_headroom_model.bin")
        RandomAccessFile(modelFile, "rw").use { it.setLength(32L * 1024L * 1024L) }

        try {
            // 40MB free < 48MB + 0.5 * 32MB (~64MB) -> must warn even with requireModelOverhead = false
            shadowAm.setMemoryInfo(ActivityManager.MemoryInfo().apply {
                lowMemory = false
                availMem = 40L * 1024L * 1024L
            })
            val lowIssue = WhisperEngine.checkMemoryHeadroom(context, modelFile, requireModelOverhead = false)
            assertNotNull("Expected low availMem warning when model is loaded", lowIssue)
            assertTrue(lowIssue!!.contains("Low memory"))

            // 512MB free -> safe for both initial load and inference
            shadowAm.setMemoryInfo(ActivityManager.MemoryInfo().apply {
                lowMemory = false
                availMem = 512L * 1024L * 1024L
            })
            assertNull(WhisperEngine.checkMemoryHeadroom(context, modelFile, requireModelOverhead = false))
            assertNull(WhisperEngine.checkMemoryHeadroom(context, modelFile, requireModelOverhead = true))
        } finally {
            modelFile.delete()
        }
    }

    @Test
    @Config(sdk = [36])
    fun audioIpcTransport_roundTripsSamplesOverSharedMemoryOrFallbackOnApi36() {
        val samples = FloatArray(16_000) { i -> ((i % 200) - 100) / 100.0f }
        val outgoing = AudioIpcTransport.createOutgoing(samples)
        val bundle = Bundle()
        outgoing.writeToBundle(bundle)

        val incoming = AudioIpcTransport.extractIncoming(bundle)
        assertNotNull(incoming)
        try {
            val decoded = incoming!!.readFloats()
            assertNotNull(decoded)
            assertArrayEquals(samples, decoded!!, 1e-6f)
        } finally {
            incoming?.close()
            outgoing.close()
        }
    }

    @Test
    fun audioIpcTransport_roundTripsSamplesOverPipeFallback() {
        val samples = FloatArray(24_576) { i -> kotlin.math.sin(i * 0.05).toFloat() }
        val outgoing = AudioIpcTransport.createPipeOutgoing(samples)
        assertEquals(AudioIpcTransport.TRANSPORT_PIPE, outgoing.transportMode)
        Thread.sleep(100)
        val bundle = Bundle()
        outgoing.writeToBundle(bundle)

        val incoming = AudioIpcTransport.extractIncoming(bundle)
        assertNotNull(incoming)
        try {
            val decoded = incoming!!.readFloats()
            assertNotNull(decoded)
            assertArrayEquals(samples, decoded!!, 1e-6f)
        } finally {
            incoming?.close()
            outgoing.close()
        }
    }

    @Test
    fun voiceInputService_workerProcessDeathTransitionsCleanlyToPausedWithoutCrashing() {
        val service = Robolectric.setupService(VoiceInputService::class.java)
        val stateField = VoiceInputService::class.java.getDeclaredField("currentState").apply { isAccessible = true }
        val bufferField = VoiceInputService::class.java.getDeclaredField("audioBuffer").apply { isAccessible = true }
        val countField = VoiceInputService::class.java.getDeclaredField("audioSampleCount").apply { isAccessible = true }
        val pendingField = VoiceInputService::class.java.getDeclaredField("pendingFinalCount").apply { isAccessible = true }
        val clientField = VoiceInputService::class.java.getDeclaredField("clientMessenger").apply { isAccessible = true }
        val workerListenerField = VoiceInputService::class.java.getDeclaredField("workerListener").apply { isAccessible = true }

        val receivedStates = mutableListOf<Int>()
        val receivedErrors = mutableListOf<String>()
        var finalizationCompleted = false
        val clientHandler = Handler(Looper.getMainLooper()) { msg ->
            when (msg.what) {
                VoiceIpcProtocol.EVENT_STATE_CHANGED -> receivedStates.add(msg.arg1)
                VoiceIpcProtocol.EVENT_ERROR -> msg.data?.getString(VoiceIpcProtocol.KEY_ERROR_MESSAGE)?.let { receivedErrors.add(it) }
                VoiceIpcProtocol.EVENT_FINALIZATION_COMPLETE -> finalizationCompleted = true
            }
            true
        }
        clientField.set(service, Messenger(clientHandler))
        bufferField.set(service, FloatArray(16_000))
        countField.setInt(service, 8_500)
        stateField.set(service, VoiceIpcProtocol.ServiceState.RECORDING)
        (pendingField.get(service) as AtomicInteger).set(1)

        val listener = workerListenerField.get(service) as WhisperWorkerClient.Listener
        listener.onWorkerDied("Engine stopped")
        ShadowLooper.runUiThreadTasks()

        assertEquals(VoiceIpcProtocol.ServiceState.PAUSED, stateField.get(service))
        assertNull(bufferField.get(service))
        assertEquals(0, countField.getInt(service))
        assertEquals(0, (pendingField.get(service) as AtomicInteger).get())
        assertTrue(finalizationCompleted)
        assertEquals(listOf("Engine stopped"), receivedErrors)
        assertEquals(listOf(VoiceIpcProtocol.ServiceState.PAUSED.ordinal), receivedStates)
    }

    @Test
    fun whisperWorkerClient_unbindsOnWorkerDeathAndNotifiesOnce() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val bindCount = AtomicInteger(0)
        val unbindCount = AtomicInteger(0)
        val trackingContext = object : ContextWrapper(baseContext) {
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                bindCount.incrementAndGet()
                return true
            }

            override fun unbindService(conn: ServiceConnection) {
                unbindCount.incrementAndGet()
            }
        }

        val diedCount = AtomicInteger(0)
        val diedReasons = mutableListOf<String>()
        val client = WhisperWorkerClient(
            trackingContext,
            object : WhisperWorkerClient.Listener {
                override fun onPrewarmResult(
                    requestId: Long, success: Boolean, elapsedMs: Long,
                    modelName: String?, errorMessage: String?, nativeAvailable: Boolean
                ) {}

                override fun onTranscribeResult(
                    requestId: Long, generation: Long, isFinal: Boolean,
                    rawText: String?, elapsedMs: Long, rtf: Float,
                    errorMessage: String?, nativeAvailable: Boolean
                ) {}

                override fun onWorkerDied(reason: String) {
                    diedCount.incrementAndGet()
                    diedReasons.add(reason)
                }
            }
        )

        client.ensureConnected()
        ShadowLooper.runUiThreadTasks()
        assertEquals(1, bindCount.get())

        val connField = WhisperWorkerClient::class.java.getDeclaredField("serviceConnection").apply { isAccessible = true }
        val serviceConn = connField.get(client) as ServiceConnection
        serviceConn.onServiceConnected(null, Binder())

        // Both onServiceDisconnected and deathRecipient run when :voice crashes; must unbind & notify only once
        serviceConn.onServiceDisconnected(null)
        val deathField = WhisperWorkerClient::class.java.getDeclaredField("deathRecipient").apply { isAccessible = true }
        (deathField.get(client) as android.os.IBinder.DeathRecipient).binderDied()
        ShadowLooper.runUiThreadTasks()

        assertEquals(1, unbindCount.get())
        assertEquals(1, diedCount.get())
        assertEquals(listOf("Engine stopped"), diedReasons)

        // Timeout case must also unbind the ServiceConnection
        client.ensureConnected()
        ShadowLooper.runUiThreadTasks()
        assertEquals(2, bindCount.get())
        val timeoutField = WhisperWorkerClient::class.java.getDeclaredField("connectTimeoutRunnable").apply { isAccessible = true }
        (timeoutField.get(client) as Runnable).run()
        assertEquals(2, unbindCount.get())
        assertEquals(2, diedCount.get())
        assertEquals("Voice worker timeout", diedReasons.last())
    }

    @Test
    @Suppress("DEPRECATION")
    fun voiceInputService_ignoresUiHiddenTrimDuringRecordingAndPausesOnRealMemoryPressure() {
        assertFalse(VoiceInputService.isMemoryPressureTrimLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, isActiveSession = true))
        assertFalse(VoiceInputService.isMemoryPressureTrimLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, isActiveSession = false))
        assertFalse(VoiceInputService.isMemoryPressureTrimLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, isActiveSession = true))
        assertTrue(VoiceInputService.isMemoryPressureTrimLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, isActiveSession = false))
        assertTrue(VoiceInputService.isMemoryPressureTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, isActiveSession = true))
        assertTrue(VoiceInputService.isMemoryPressureTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, isActiveSession = true))
        assertTrue(VoiceInputService.isMemoryPressureTrimLevel(ComponentCallbacks2.TRIM_MEMORY_MODERATE, isActiveSession = true))
        assertTrue(VoiceInputService.isMemoryPressureTrimLevel(ComponentCallbacks2.TRIM_MEMORY_COMPLETE, isActiveSession = true))

        val service = Robolectric.setupService(VoiceInputService::class.java)
        val stateField = VoiceInputService::class.java.getDeclaredField("currentState").apply { isAccessible = true }
        stateField.set(service, VoiceIpcProtocol.ServiceState.RECORDING)

        service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        ShadowLooper.runUiThreadTasks()
        assertEquals(VoiceIpcProtocol.ServiceState.RECORDING, stateField.get(service))

        service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        ShadowLooper.runUiThreadTasks()
        assertEquals(VoiceIpcProtocol.ServiceState.PAUSED, stateField.get(service))
    }

    @Test
    fun voiceInputService_idleTimeoutDoesNotStopActiveRecording() {
        val service = Robolectric.setupService(VoiceInputService::class.java)
        val stateField = VoiceInputService::class.java.getDeclaredField("currentState").apply { isAccessible = true }
        val bufferField = VoiceInputService::class.java.getDeclaredField("audioBuffer").apply { isAccessible = true }
        val shutdownField = VoiceInputService::class.java.getDeclaredField("autoShutdownRunnable").apply { isAccessible = true }

        val sentinelBuffer = FloatArray(1024)
        bufferField.set(service, sentinelBuffer)
        stateField.set(service, VoiceIpcProtocol.ServiceState.RECORDING)

        // Firing the 60s timeout while actively RECORDING must keep state & audioBuffer alive
        (shutdownField.get(service) as Runnable).run()
        assertEquals(VoiceIpcProtocol.ServiceState.RECORDING, stateField.get(service))
        assertNotNull(bufferField.get(service))

        // Once PAUSED, firing idle timeout cleans up pipeline & returns to IDLE
        stateField.set(service, VoiceIpcProtocol.ServiceState.PAUSED)
        (shutdownField.get(service) as Runnable).run()
        assertEquals(VoiceIpcProtocol.ServiceState.IDLE, stateField.get(service))
        assertNull(bufferField.get(service))
    }

    @Test
    fun whisperWorkerClient_queuedSendFailureBreaksAndNotifiesOnce() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val unbindCount = AtomicInteger(0)
        val trackingContext = object : ContextWrapper(baseContext) {
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean = true
            override fun unbindService(conn: ServiceConnection) {
                unbindCount.incrementAndGet()
            }
        }

        val diedCount = AtomicInteger(0)
        val client = WhisperWorkerClient(
            trackingContext,
            object : WhisperWorkerClient.Listener {
                override fun onPrewarmResult(
                    requestId: Long, success: Boolean, elapsedMs: Long,
                    modelName: String?, errorMessage: String?, nativeAvailable: Boolean
                ) {}

                override fun onTranscribeResult(
                    requestId: Long, generation: Long, isFinal: Boolean,
                    rawText: String?, elapsedMs: Long, rtf: Float,
                    errorMessage: String?, nativeAvailable: Boolean
                ) {}

                override fun onWorkerDied(reason: String) {
                    diedCount.incrementAndGet()
                }
            }
        )

        val modelFile = File(baseContext.cacheDir, "test_queued_fail.bin")
        RandomAccessFile(modelFile, "rw").use { it.setLength(2L * 1024L * 1024L) }
        try {
            client.prewarmModel(modelFile)
            client.transcribe(
                generation = 1L,
                isFinal = true,
                modelFile = modelFile,
                samples = FloatArray(16_000),
                numThreads = 2,
                useBeamSearch = false,
                initialPrompt = null,
                suppressAnnotations = true
            )
            ShadowLooper.runUiThreadTasks()

            val transactCalls = AtomicInteger(0)
            val failingAfterRegisterBinder = object : IBinder {
                override fun getInterfaceDescriptor(): String = "android.os.IMessenger"
                override fun pingBinder(): Boolean = false
                override fun isBinderAlive(): Boolean = false
                override fun queryLocalInterface(descriptor: String): IInterface? = null
                override fun dump(fd: FileDescriptor, args: Array<out String>?) {}
                override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) {}
                override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {}
                override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true
                override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    // 1st call is WORKER_CMD_REGISTER; queued WORKER_CMD_PREWARM fails with DeadObjectException
                    if (transactCalls.incrementAndGet() >= 2) {
                        throw DeadObjectException()
                    }
                    return true
                }
            }

            val connField = WhisperWorkerClient::class.java.getDeclaredField("serviceConnection").apply { isAccessible = true }
            (connField.get(client) as ServiceConnection).onServiceConnected(null, failingAfterRegisterBinder)
            ShadowLooper.runUiThreadTasks()

            val activePayloadsField = WhisperWorkerClient::class.java.getDeclaredField("activePayloads").apply { isAccessible = true }
            val activePayloads = activePayloadsField.get(client) as Map<*, *>
            assertEquals(1, unbindCount.get())
            assertEquals(1, diedCount.get())
            assertTrue(activePayloads.isEmpty())
        } finally {
            modelFile.delete()
        }
    }

    @Test
    fun voiceInputService_workerDeathAbortsQueuedTriggerInferenceWithoutRebinding() {
        val service = Robolectric.setupService(VoiceInputService::class.java)
        val modelFile = VoiceModelManager.getActiveModelFile(service.applicationContext)
        modelFile.parentFile?.mkdirs()
        RandomAccessFile(modelFile, "rw").use { it.setLength(2L * 1024L * 1024L) }

        val ensureConnectedCalls = AtomicInteger(0)
        val transcribeCalls = AtomicInteger(0)
        val spyClient = object : WhisperWorkerClient(
            service.applicationContext,
            object : Listener {
                override fun onPrewarmResult(
                    requestId: Long, success: Boolean, elapsedMs: Long,
                    modelName: String?, errorMessage: String?, nativeAvailable: Boolean
                ) {}

                override fun onTranscribeResult(
                    requestId: Long, generation: Long, isFinal: Boolean,
                    rawText: String?, elapsedMs: Long, rtf: Float,
                    errorMessage: String?, nativeAvailable: Boolean
                ) {}

                override fun onWorkerDied(reason: String) {}
            }
        ) {
            override fun ensureConnected() {
                ensureConnectedCalls.incrementAndGet()
            }

            override fun transcribe(
                generation: Long,
                isFinal: Boolean,
                modelFile: File,
                samples: FloatArray,
                numThreads: Int,
                useBeamSearch: Boolean,
                initialPrompt: String?,
                suppressAnnotations: Boolean
            ): Long {
                transcribeCalls.incrementAndGet()
                return 1L
            }
        }
        service.workerClient = spyClient

        try {
            val stateField = VoiceInputService::class.java.getDeclaredField("currentState").apply { isAccessible = true }
            val bufferField = VoiceInputService::class.java.getDeclaredField("audioBuffer").apply { isAccessible = true }
            val countField = VoiceInputService::class.java.getDeclaredField("audioSampleCount").apply { isAccessible = true }
            val pendingField = VoiceInputService::class.java.getDeclaredField("pendingFinalCount").apply { isAccessible = true }
            val executorField = VoiceInputService::class.java.getDeclaredField("dispatchExecutor").apply { isAccessible = true }
            val workerListenerField = VoiceInputService::class.java.getDeclaredField("workerListener").apply { isAccessible = true }
            val triggerMethod = VoiceInputService::class.java.getDeclaredMethod("triggerInference", Boolean::class.javaPrimitiveType).apply {
                isAccessible = true
            }

            val executor = executorField.get(service) as ExecutorService
            val blockerLatch = CountDownLatch(1)
            val enteredLatch = CountDownLatch(1)
            executor.execute {
                enteredLatch.countDown()
                blockerLatch.await(3, TimeUnit.SECONDS)
            }
            assertTrue(enteredLatch.await(3, TimeUnit.SECONDS))

            bufferField.set(service, FloatArray(16_000))
            countField.setInt(service, 12_000)
            stateField.set(service, VoiceIpcProtocol.ServiceState.RECORDING)

            // Queue final inference while coordinator thread is busy, then simulate :voice worker death
            triggerMethod.invoke(service, false)
            (workerListenerField.get(service) as WhisperWorkerClient.Listener).onWorkerDied("Engine stopped")

            blockerLatch.countDown()
            val drainedLatch = CountDownLatch(1)
            executor.execute { drainedLatch.countDown() }
            assertTrue(drainedLatch.await(3, TimeUnit.SECONDS))
            ShadowLooper.runUiThreadTasks()

            assertEquals(0, ensureConnectedCalls.get())
            assertEquals(0, transcribeCalls.get())
            assertEquals(0, (pendingField.get(service) as AtomicInteger).get())
            assertEquals(VoiceIpcProtocol.ServiceState.PAUSED, stateField.get(service))
        } finally {
            modelFile.delete()
        }
    }

    @Test
    fun whisperWorkerClient_bindFlagsOmitBindImportantAndForwardWorkerLogs() {
        assertEquals(Context.BIND_AUTO_CREATE, WhisperWorkerClient.WORKER_BIND_FLAGS)
        assertEquals(0, WhisperWorkerClient.WORKER_BIND_FLAGS and Context.BIND_IMPORTANT)

        val context = ApplicationProvider.getApplicationContext<Context>()
        LogCatcher.init(context)
        LogCatcher.setEnabled(true)
        LogCatcher.clearLogs()

        val client = WhisperWorkerClient(
            context,
            object : WhisperWorkerClient.Listener {
                override fun onPrewarmResult(
                    requestId: Long, success: Boolean, elapsedMs: Long,
                    modelName: String?, errorMessage: String?, nativeAvailable: Boolean
                ) {}

                override fun onTranscribeResult(
                    requestId: Long, generation: Long, isFinal: Boolean,
                    rawText: String?, elapsedMs: Long, rtf: Float,
                    errorMessage: String?, nativeAvailable: Boolean
                ) {}

                override fun onWorkerDied(reason: String) {}
            }
        )

        val handleWorkerMsg = WhisperWorkerClient::class.java.getDeclaredMethod(
            "handleWorkerMessage",
            Message::class.java
        ).apply { isAccessible = true }

        val msg = Message.obtain(null, VoiceIpcProtocol.WORKER_EVENT_LOG).apply {
            data = Bundle().apply {
                putChar(VoiceIpcProtocol.KEY_LOG_LEVEL, 'W')
                putString(VoiceIpcProtocol.KEY_LOG_TAG, "WhisperWorkerService")
                putString(VoiceIpcProtocol.KEY_LOG_MESSAGE, "Test IPC worker log breadcrumb")
            }
        }
        handleWorkerMsg.invoke(client, msg)

        val logs = LogCatcher.getLogs()
        assertTrue(
            logs.any {
                it.level == 'W' &&
                    it.tag == "WhisperWorkerService" &&
                    it.message == "Test IPC worker log breadcrumb"
            }
        )
    }

    @Test
    fun whisperWorkerService_sessionEpochAbortsQueuedTranscribeAfterUnbindAndUnload() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val service = Robolectric.setupService(WhisperWorkerService::class.java)
        val executorField = WhisperWorkerService::class.java.getDeclaredField("inferenceExecutor").apply {
            isAccessible = true
        }
        val handleClientMsg = WhisperWorkerService::class.java.getDeclaredMethod(
            "handleClientMessage",
            Message::class.java
        ).apply { isAccessible = true }

        val modelFile = File(context.cacheDir, "test_worker_epoch.bin")
        RandomAccessFile(modelFile, "rw").use { it.setLength(2L * 1024L * 1024L) }

        val receivedResults = AtomicInteger(0)
        val replyHandler = Handler(Looper.getMainLooper()) { msg ->
            if (msg.what == VoiceIpcProtocol.WORKER_EVENT_TRANSCRIBE_RESULT) {
                receivedResults.incrementAndGet()
            }
            true
        }
        val replyMessenger = Messenger(replyHandler)

        try {
            handleClientMsg.invoke(
                service,
                Message.obtain(null, VoiceIpcProtocol.WORKER_CMD_REGISTER).apply { replyTo = replyMessenger }
            )

            val executor = executorField.get(service) as ExecutorService
            val blockerLatch = CountDownLatch(1)
            val enteredLatch = CountDownLatch(1)
            executor.execute {
                enteredLatch.countDown()
                blockerLatch.await(3, TimeUnit.SECONDS)
            }
            assertTrue(enteredLatch.await(3, TimeUnit.SECONDS))

            val payload = AudioIpcTransport.createOutgoing(FloatArray(8_000) { 0.1f })
            val transcribeMsg = Message.obtain(null, VoiceIpcProtocol.WORKER_CMD_TRANSCRIBE).apply {
                data = Bundle().apply {
                    putLong(VoiceIpcProtocol.KEY_REQUEST_ID, 42L)
                    putLong(VoiceIpcProtocol.KEY_GENERATION, 1L)
                    putBoolean(VoiceIpcProtocol.KEY_IS_FINAL, true)
                    putString(VoiceIpcProtocol.KEY_MODEL_PATH, modelFile.absolutePath)
                    putInt(VoiceIpcProtocol.KEY_NUM_THREADS, 2)
                    putBoolean(VoiceIpcProtocol.KEY_USE_BEAM_SEARCH, false)
                    putBoolean(VoiceIpcProtocol.KEY_SUPPRESS_ANNOTATIONS, true)
                    payload.writeToBundle(this)
                }
            }
            handleClientMsg.invoke(service, transcribeMsg)
            payload.close()

            // Unbind before queued job executes -> job must abort cleanly without fake error event
            service.onUnbind(null)

            blockerLatch.countDown()
            val drainedLatch = CountDownLatch(1)
            executor.execute { drainedLatch.countDown() }
            assertTrue(drainedLatch.await(3, TimeUnit.SECONDS))
            ShadowLooper.runUiThreadTasks()
            assertEquals(0, receivedResults.get())

            // Re-register and repeat with WORKER_CMD_UNLOAD
            handleClientMsg.invoke(
                service,
                Message.obtain(null, VoiceIpcProtocol.WORKER_CMD_REGISTER).apply { replyTo = replyMessenger }
            )
            val blockerLatch2 = CountDownLatch(1)
            val enteredLatch2 = CountDownLatch(1)
            executor.execute {
                enteredLatch2.countDown()
                blockerLatch2.await(3, TimeUnit.SECONDS)
            }
            assertTrue(enteredLatch2.await(3, TimeUnit.SECONDS))

            val payload2 = AudioIpcTransport.createOutgoing(FloatArray(8_000) { 0.2f })
            val transcribeMsg2 = Message.obtain(null, VoiceIpcProtocol.WORKER_CMD_TRANSCRIBE).apply {
                data = Bundle().apply {
                    putLong(VoiceIpcProtocol.KEY_REQUEST_ID, 43L)
                    putLong(VoiceIpcProtocol.KEY_GENERATION, 2L)
                    putBoolean(VoiceIpcProtocol.KEY_IS_FINAL, true)
                    putString(VoiceIpcProtocol.KEY_MODEL_PATH, modelFile.absolutePath)
                    payload2.writeToBundle(this)
                }
            }
            handleClientMsg.invoke(service, transcribeMsg2)
            payload2.close()
            handleClientMsg.invoke(service, Message.obtain(null, VoiceIpcProtocol.WORKER_CMD_UNLOAD))

            blockerLatch2.countDown()
            val drainedLatch2 = CountDownLatch(1)
            executor.execute { drainedLatch2.countDown() }
            assertTrue(drainedLatch2.await(3, TimeUnit.SECONDS))
            ShadowLooper.runUiThreadTasks()
            assertEquals(0, receivedResults.get())
        } finally {
            modelFile.delete()
        }
    }

    @Test
    fun voiceInputService_pauseRecordingWithoutTriggerFinalInferenceReleasesAudioBuffer() {
        val service = Robolectric.setupService(VoiceInputService::class.java)
        val stateField = VoiceInputService::class.java.getDeclaredField("currentState").apply { isAccessible = true }
        val bufferField = VoiceInputService::class.java.getDeclaredField("audioBuffer").apply { isAccessible = true }
        val countField = VoiceInputService::class.java.getDeclaredField("audioSampleCount").apply { isAccessible = true }
        val pauseMethod = VoiceInputService::class.java.getDeclaredMethod(
            "pauseRecording",
            Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }

        bufferField.set(service, FloatArray(16_000))
        countField.setInt(service, 4_000)
        stateField.set(service, VoiceIpcProtocol.ServiceState.RECORDING)

        pauseMethod.invoke(service, false)

        assertEquals(VoiceIpcProtocol.ServiceState.PAUSED, stateField.get(service))
        assertNull(bufferField.get(service))
        assertEquals(0, countField.getInt(service))
    }

    @Test
    fun voiceInputService_trimUnbindsWorkerAndReleasesAudioPipelineViaOnTrimAndClientCmd() {
        val service = Robolectric.setupService(VoiceInputService::class.java)
        val unbindCalls = AtomicInteger(0)
        val spyClient = object : WhisperWorkerClient(
            service.applicationContext,
            object : Listener {
                override fun onPrewarmResult(
                    requestId: Long, success: Boolean, elapsedMs: Long,
                    modelName: String?, errorMessage: String?, nativeAvailable: Boolean
                ) {}

                override fun onTranscribeResult(
                    requestId: Long, generation: Long, isFinal: Boolean,
                    rawText: String?, elapsedMs: Long, rtf: Float,
                    errorMessage: String?, nativeAvailable: Boolean
                ) {}

                override fun onWorkerDied(reason: String) {}
            }
        ) {
            override fun unbindAndRelease() {
                unbindCalls.incrementAndGet()
            }
        }
        service.workerClient = spyClient

        val stateField = VoiceInputService::class.java.getDeclaredField("currentState").apply { isAccessible = true }
        val bufferField = VoiceInputService::class.java.getDeclaredField("audioBuffer").apply { isAccessible = true }
        val pipelineField = VoiceInputService::class.java.getDeclaredField("audioPipeline").apply { isAccessible = true }
        val handleClientMsg = VoiceInputService::class.java.getDeclaredMethod(
            "handleClientMessage",
            Message::class.java
        ).apply { isAccessible = true }

        // 1) Client-driven CMD_TRIM_MEMORY during RECORDING must release audio, unbind :voice, and pause cleanly
        bufferField.set(service, FloatArray(16_000))
        stateField.set(service, VoiceIpcProtocol.ServiceState.RECORDING)
        handleClientMsg.invoke(service, Message.obtain(null, VoiceIpcProtocol.CMD_TRIM_MEMORY))
        ShadowLooper.runUiThreadTasks()

        assertEquals(VoiceIpcProtocol.ServiceState.PAUSED, stateField.get(service))
        assertNull(bufferField.get(service))
        assertNull(pipelineField.get(service))
        assertEquals(1, unbindCalls.get())

        // 2) OS onTrimMemory(RUNNING_CRITICAL) while RECORDING must do the same
        bufferField.set(service, FloatArray(16_000))
        stateField.set(service, VoiceIpcProtocol.ServiceState.RECORDING)
        service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        ShadowLooper.runUiThreadTasks()

        assertEquals(VoiceIpcProtocol.ServiceState.PAUSED, stateField.get(service))
        assertNull(bufferField.get(service))
        assertEquals(2, unbindCalls.get())
    }

    @Test
    fun voiceInputService_emitsFinalizationCompleteOnlyWhenLastPendingFinalFinishes() {
        val service = Robolectric.setupService(VoiceInputService::class.java)
        val pendingField = VoiceInputService::class.java.getDeclaredField("pendingFinalCount").apply { isAccessible = true }
        val clientField = VoiceInputService::class.java.getDeclaredField("clientMessenger").apply { isAccessible = true }
        val executorField = VoiceInputService::class.java.getDeclaredField("dispatchExecutor").apply { isAccessible = true }
        val workerListenerField = VoiceInputService::class.java.getDeclaredField("workerListener").apply { isAccessible = true }

        val finalizationCompleteCount = AtomicInteger(0)
        val finalsReceived = mutableListOf<String>()
        val clientHandler = Handler(Looper.getMainLooper()) { msg ->
            when (msg.what) {
                VoiceIpcProtocol.EVENT_FINAL_TRANSCRIPTION ->
                    msg.data?.getString(VoiceIpcProtocol.KEY_FINAL_TEXT)?.let { finalsReceived.add(it) }
                VoiceIpcProtocol.EVENT_FINALIZATION_COMPLETE ->
                    finalizationCompleteCount.incrementAndGet()
            }
            true
        }
        clientField.set(service, Messenger(clientHandler))
        (pendingField.get(service) as AtomicInteger).set(2)

        val listener = workerListenerField.get(service) as WhisperWorkerClient.Listener
        val executor = executorField.get(service) as ExecutorService

        // First of two pending finals completes -> must commit text WITHOUT emitting FINALIZATION_COMPLETE yet
        listener.onTranscribeResult(
            requestId = 1L,
            generation = 1L,
            isFinal = true,
            rawText = "first chunk",
            elapsedMs = 400L,
            rtf = 0.35f,
            errorMessage = null,
            nativeAvailable = true
        )
        val drain1 = CountDownLatch(1)
        executor.execute { drain1.countDown() }
        assertTrue(drain1.await(3, TimeUnit.SECONDS))
        ShadowLooper.runUiThreadTasks()

        assertEquals(listOf("first chunk"), finalsReceived)
        assertEquals(0, finalizationCompleteCount.get())

        // Second (last) pending final completes -> now FINALIZATION_COMPLETE must fire once
        listener.onTranscribeResult(
            requestId = 2L,
            generation = 2L,
            isFinal = true,
            rawText = "second chunk",
            elapsedMs = 300L,
            rtf = 0.35f,
            errorMessage = null,
            nativeAvailable = true
        )
        val drain2 = CountDownLatch(1)
        executor.execute { drain2.countDown() }
        assertTrue(drain2.await(3, TimeUnit.SECONDS))
        ShadowLooper.runUiThreadTasks()

        assertEquals(listOf("first chunk", "second chunk"), finalsReceived)
        assertEquals(1, finalizationCompleteCount.get())
    }

    @Test
    fun voiceInputConnection_coalescesConcurrentConnectAndStartWhileBindingPending() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val bindCalls = AtomicInteger(0)
        val startServiceCalls = AtomicInteger(0)
        val trackingContext = object : ContextWrapper(baseContext) {
            override fun startService(service: Intent?): android.content.ComponentName? {
                startServiceCalls.incrementAndGet()
                return android.content.ComponentName(baseContext, VoiceInputService::class.java)
            }

            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                bindCalls.incrementAndGet()
                return true
            }
        }

        val connection = VoiceInputConnection(
            trackingContext,
            object : VoiceInputConnection.VoiceConnectionListener {
                override fun onRmsChanged(rms: Float) {}
                override fun onStateChanged(state: VoiceIpcProtocol.ServiceState) {}
                override fun onSpeechActivity(isSpeaking: Boolean) {}
                override fun onError(message: String) {}
                override fun onTranscriptionPreview(text: String) {}
                override fun onFinalTranscription(text: String) {}
            }
        )

        connection.connectAndStart(1)
        connection.connectAndStart(2)

        assertTrue(connection.isConnectedOrConnecting())
        assertEquals(1, startServiceCalls.get())
        assertEquals(1, bindCalls.get())
    }

    @Test
    fun voiceInputView_secondStopDoesNotAbortActiveFlushAndCommitsMultipleFinals() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        helium314.keyboard.latin.settings.Settings.init(baseContext)
        helium314.keyboard.latin.settings.Settings.getInstance().loadSettings(baseContext)
        val view = android.view.LayoutInflater.from(
            android.view.ContextThemeWrapper(baseContext, helium314.keyboard.latin.R.style.platformActivityTheme)
        ).inflate(helium314.keyboard.latin.R.layout.voice_input_view, null) as VoiceInputView

        val isVoiceActiveField = VoiceInputView::class.java.getDeclaredField("isVoiceActive").apply { isAccessible = true }
        val hasLiveSpeechField = VoiceInputView::class.java.getDeclaredField("hasLiveSpeechInUtterance").apply { isAccessible = true }
        val keyboardListenerField = VoiceInputView::class.java.getDeclaredField("keyboardActionListener").apply { isAccessible = true }
        val voiceConnectionField = VoiceInputView::class.java.getDeclaredField("voiceConnection").apply { isAccessible = true }
        val connectionListenerField = VoiceInputView::class.java.getDeclaredField("connectionListener").apply { isAccessible = true }

        val committedTexts = mutableListOf<String>()
        val actionListener = object : helium314.keyboard.keyboard.KeyboardActionListener.Adapter() {
            override fun onTextInput(text: String?) {
                if (text != null) committedTexts.add(text)
            }
        }

        val trackingContext = object : ContextWrapper(baseContext) {
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean = true
            override fun unbindService(conn: ServiceConnection) {}
            override fun stopService(name: Intent?): Boolean = true
        }
        val connListener = connectionListenerField.get(view) as VoiceInputConnection.VoiceConnectionListener
        val connection = VoiceInputConnection(trackingContext, connListener)
        val isBoundField = VoiceInputConnection::class.java.getDeclaredField("isBound").apply { isAccessible = true }
        val serviceMessengerField = VoiceInputConnection::class.java.getDeclaredField("serviceMessenger").apply { isAccessible = true }
        isBoundField.setBoolean(connection, true)
        serviceMessengerField.set(connection, Messenger(Handler(Looper.getMainLooper())))

        isVoiceActiveField.setBoolean(view, true)
        hasLiveSpeechField.setBoolean(view, true)
        keyboardListenerField.set(view, actionListener)
        voiceConnectionField.set(view, connection)

        // First stop (finish_input_view) starts deferred flush; second stop (lite_mode_single_modal) must NOT cancel it
        view.stopVoiceInput("finish_input_view")
        assertTrue(view.hasPendingFlush())
        view.stopVoiceInput("lite_mode_single_modal")
        assertTrue(view.hasPendingFlush())

        connListener.onFinalTranscription("chunk one")
        connListener.onFinalTranscription("chunk two")
        ShadowLooper.runUiThreadTasks()

        assertTrue(view.hasPendingFlush())
        assertEquals(listOf("chunk one", "chunk two"), committedTexts)

        connListener.onFinalizationComplete()
        ShadowLooper.runUiThreadTasks()
        assertFalse(view.hasPendingFlush())
    }

    @Test
    fun voiceInputView_previewFallbackPreventsDuplicateLateFinal_whileSpacePauseCommitsNormally() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        helium314.keyboard.latin.settings.Settings.init(baseContext)
        helium314.keyboard.latin.settings.Settings.getInstance().loadSettings(baseContext)
        val view = android.view.LayoutInflater.from(
            android.view.ContextThemeWrapper(baseContext, helium314.keyboard.latin.R.style.platformActivityTheme)
        ).inflate(helium314.keyboard.latin.R.layout.voice_input_view, null) as VoiceInputView

        val isVoiceActiveField = VoiceInputView::class.java.getDeclaredField("isVoiceActive").apply { isAccessible = true }
        val hasLiveSpeechField = VoiceInputView::class.java.getDeclaredField("hasLiveSpeechInUtterance").apply { isAccessible = true }
        val keyboardListenerField = VoiceInputView::class.java.getDeclaredField("keyboardActionListener").apply { isAccessible = true }
        val voiceConnectionField = VoiceInputView::class.java.getDeclaredField("voiceConnection").apply { isAccessible = true }
        val connectionListenerField = VoiceInputView::class.java.getDeclaredField("connectionListener").apply { isAccessible = true }
        val flushAndRunMethod = VoiceInputView::class.java.getDeclaredMethod(
            "flushAndRunKeyAction",
            Function0::class.java
        ).apply { isAccessible = true }

        val committedTexts = mutableListOf<String>()
        var deferredKeyCount = 0
        val actionListener = object : helium314.keyboard.keyboard.KeyboardActionListener.Adapter() {
            override fun onTextInput(text: String?) {
                if (text != null) committedTexts.add(text)
            }
        }

        val trackingContext = object : ContextWrapper(baseContext) {
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean = true
            override fun unbindService(conn: ServiceConnection) {}
            override fun stopService(name: Intent?): Boolean = true
        }
        val connListener = connectionListenerField.get(view) as VoiceInputConnection.VoiceConnectionListener
        val connection = VoiceInputConnection(trackingContext, connListener)
        val isBoundField = VoiceInputConnection::class.java.getDeclaredField("isBound").apply { isAccessible = true }
        val serviceMessengerField = VoiceInputConnection::class.java.getDeclaredField("serviceMessenger").apply { isAccessible = true }
        isBoundField.setBoolean(connection, true)
        serviceMessengerField.set(connection, Messenger(Handler(Looper.getMainLooper())))

        isVoiceActiveField.setBoolean(view, true)
        hasLiveSpeechField.setBoolean(view, true)
        keyboardListenerField.set(view, actionListener)
        voiceConnectionField.set(view, connection)

        // 1. Preview arrives, then engine errors -> preview fallback commits once
        connListener.onTranscriptionPreview("hello world")
        ShadowLooper.runUiThreadTasks()
        connListener.onError("timeout")
        ShadowLooper.runUiThreadTasks()
        assertEquals(listOf("hello world"), committedTexts)

        // 2. Late final arrives for the same utterance -> must be ignored (no duplicate commit!)
        connListener.onFinalTranscription("hello world")
        ShadowLooper.runUiThreadTasks()
        assertEquals(listOf("hello world"), committedTexts)

        // 3. New utterance starts -> normal Space-pause (flushAndRunKeyAction) + final commits once & runs key action
        view.resumeVoiceInput()
        connListener.onStateChanged(VoiceIpcProtocol.ServiceState.RECORDING)
        connListener.onSpeechActivity(true)
        ShadowLooper.runUiThreadTasks()

        val deferredAction: () -> Unit = { deferredKeyCount++ }
        flushAndRunMethod.invoke(view, deferredAction)
        connListener.onFinalTranscription("next phrase")
        ShadowLooper.runUiThreadTasks()

        assertEquals(listOf("hello world", "next phrase"), committedTexts)
        assertEquals(1, deferredKeyCount)
    }
}
