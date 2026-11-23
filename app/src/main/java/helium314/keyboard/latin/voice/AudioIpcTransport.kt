// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.SharedMemory
import android.system.OsConstants
import androidx.annotation.RequiresApi
import helium314.keyboard.latin.utils.LogCatcher
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * Cross-process audio sample transport between the Main IME process and :voice worker process.
 * Uses SharedMemory (ashmem/memfd) on Android 8.1+ (API 27+) and ParcelFileDescriptor pipes on
 * Android 7.0–8.0 (API 24–26) to bypass the 1 MB Binder transaction buffer limit cleanly.
 */
object AudioIpcTransport {
    private const val TAG = "AudioIpcTransport"
    const val TRANSPORT_NONE = 0
    const val TRANSPORT_SHM = 1
    const val TRANSPORT_PIPE = 2

    private val pipeWriterExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "VianVoicePipeWriter").apply { isDaemon = true }
    }

    class OutgoingAudioPayload(
        val transportMode: Int,
        val sampleCount: Int,
        private val sharedMemory: Parcelable?,
        private val pipeReadFd: ParcelFileDescriptor?
    ) : Closeable {

        fun writeToBundle(bundle: Bundle) {
            bundle.putInt(VoiceIpcProtocol.KEY_TRANSPORT_MODE, transportMode)
            bundle.putInt(VoiceIpcProtocol.KEY_SAMPLE_COUNT, sampleCount)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && sharedMemory != null) {
                bundle.putParcelable(VoiceIpcProtocol.KEY_SHARED_MEMORY, sharedMemory)
            }
            if (pipeReadFd != null) {
                bundle.putParcelable(VoiceIpcProtocol.KEY_PIPE_FD, pipeReadFd)
            }
        }

        override fun close() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && sharedMemory != null) {
                closeSharedMemory(sharedMemory)
            }
            if (pipeReadFd != null) {
                try {
                    pipeReadFd.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    class IncomingAudioHandle(
        val transportMode: Int,
        val sampleCount: Int,
        private val sharedMemory: Parcelable?,
        private val pipeReadFd: ParcelFileDescriptor?
    ) : Closeable {

        fun readFloats(): FloatArray? {
            if (sampleCount <= 0) return FloatArray(0)
            return when (transportMode) {
                TRANSPORT_SHM -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && sharedMemory != null) {
                        readFromSharedMemory(sharedMemory, sampleCount)
                    } else null
                }
                TRANSPORT_PIPE -> {
                    pipeReadFd?.let { readFromPipe(it, sampleCount) }
                }
                else -> null
            }
        }

        override fun close() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && sharedMemory != null) {
                closeSharedMemory(sharedMemory)
            }
            if (pipeReadFd != null) {
                try {
                    pipeReadFd.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun createOutgoing(samples: FloatArray): OutgoingAudioPayload {
        if (samples.isEmpty()) {
            return OutgoingAudioPayload(TRANSPORT_NONE, 0, null, null)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            try {
                return createSharedMemoryOutgoing(samples)
            } catch (t: Throwable) {
                LogCatcher.w(TAG, "SharedMemory allocation failed, falling back to PFD pipe: ${t.message}")
            }
        }
        return createPipeOutgoing(samples)
    }

    fun extractIncoming(bundle: Bundle?): IncomingAudioHandle? {
        if (bundle == null) return null
        bundle.classLoader = ParcelFileDescriptor::class.java.classLoader
        val mode = bundle.getInt(VoiceIpcProtocol.KEY_TRANSPORT_MODE, TRANSPORT_NONE)
        val count = bundle.getInt(VoiceIpcProtocol.KEY_SAMPLE_COUNT, 0)
        val shm: Parcelable? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            extractSharedMemoryCompat(bundle)
        } else null
        val pfd = getParcelableCompat(bundle, VoiceIpcProtocol.KEY_PIPE_FD, ParcelFileDescriptor::class.java)
        return IncomingAudioHandle(mode, count, shm, pfd)
    }

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    private fun extractSharedMemoryCompat(bundle: Bundle): Parcelable? =
        getParcelableCompat(bundle, VoiceIpcProtocol.KEY_SHARED_MEMORY, SharedMemory::class.java)

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    private fun closeSharedMemory(shm: Parcelable) {
        try {
            (shm as? SharedMemory)?.close()
        } catch (_: Throwable) {
        }
    }

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    private fun createSharedMemoryOutgoing(samples: FloatArray): OutgoingAudioPayload {
        val byteSize = samples.size * 4
        val shm = SharedMemory.create("vian_voice_audio", byteSize)
        var mapped: ByteBuffer? = null
        try {
            mapped = shm.mapReadWrite()
            mapped.order(ByteOrder.nativeOrder())
            mapped.asFloatBuffer().put(samples)
        } catch (t: Throwable) {
            try {
                shm.close()
            } catch (_: Throwable) {
            }
            throw t
        } finally {
            if (mapped != null) {
                try {
                    SharedMemory.unmap(mapped)
                } catch (_: Throwable) {
                }
            }
        }
        try {
            shm.setProtect(OsConstants.PROT_READ)
        } catch (_: Throwable) {
            // Best-effort read-only hardening; continue safely if restricted
        }
        return OutgoingAudioPayload(TRANSPORT_SHM, samples.size, shm, null)
    }

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    private fun readFromSharedMemory(shmParcelable: Parcelable, sampleCount: Int): FloatArray? {
        val shm = shmParcelable as? SharedMemory ?: return null
        var mapped: ByteBuffer? = null
        return try {
            mapped = shm.mapReadOnly()
            if (mapped.remaining() < sampleCount * 4) {
                return null
            }
            mapped.order(ByteOrder.nativeOrder())
            val out = FloatArray(sampleCount)
            mapped.asFloatBuffer().get(out)
            out
        } finally {
            if (mapped != null) {
                try {
                    SharedMemory.unmap(mapped)
                } catch (_: Throwable) {
                }
            }
        }
    }

    internal fun createPipeOutgoing(samples: FloatArray): OutgoingAudioPayload {
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        pipeWriterExecutor.execute {
            val chunkSamples = 2048
            val byteBuf = ByteBuffer.allocate(chunkSamples * 4).order(ByteOrder.LITTLE_ENDIAN)
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { os ->
                    var idx = 0
                    while (idx < samples.size) {
                        val count = minOf(chunkSamples, samples.size - idx)
                        byteBuf.clear()
                        val fb = byteBuf.asFloatBuffer()
                        fb.put(samples, idx, count)
                        os.write(byteBuf.array(), 0, count * 4)
                        idx += count
                    }
                    os.flush()
                }
            } catch (_: IOException) {
                // Reader closed early (e.g. cancelled or worker died)
            }
        }
        return OutgoingAudioPayload(TRANSPORT_PIPE, samples.size, null, readFd)
    }

    private fun readFromPipe(readFd: ParcelFileDescriptor, sampleCount: Int): FloatArray? {
        val totalBytes = sampleCount * 4
        val raw = ByteArray(totalBytes)
        return try {
            ParcelFileDescriptor.AutoCloseInputStream(readFd).use { input ->
                var offset = 0
                while (offset < totalBytes) {
                    val read = input.read(raw, offset, totalBytes - offset)
                    if (read < 0) {
                        throw EOFException("Unexpected EOF reading audio pipe ($offset / $totalBytes bytes)")
                    }
                    offset += read
                }
            }
            val out = FloatArray(sampleCount)
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
            out
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "Failed reading PCM pipe: ${t.message}")
            null
        }
    }

    private fun <T> getParcelableCompat(bundle: Bundle, key: String, clazz: Class<T>): T? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            bundle.getParcelable(key, clazz)
        } else {
            @Suppress("DEPRECATION")
            val raw = bundle.getParcelable<android.os.Parcelable>(key)
            if (clazz.isInstance(raw)) clazz.cast(raw) else null
        }
    }
}
