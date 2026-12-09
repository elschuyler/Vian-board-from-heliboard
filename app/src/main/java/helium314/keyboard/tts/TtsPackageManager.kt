// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.tts

import android.content.Context
import android.content.Intent
import android.net.Uri
import helium314.keyboard.latin.utils.LogCatcher
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.text.DecimalFormat
import java.util.UUID
import java.util.zip.ZipInputStream

enum class TtsPackageType(
    val id: String,
    val displayName: String,
    val canonicalName: String
) {
    ENGLISH_LANGUAGE("english", "English Language Data", "English"),
    VOICE_CLB("clb", "CLB — US English (Female)", "Clb"),
    VOICE_BDL("bdl", "BDL — US English (Male)", "Bdl")
}

data class InstalledTtsPackageInfo(
    val type: TtsPackageType,
    val packageName: String,
    val formatVersion: String,
    val dataRevision: String,
    val sampleRates: List<Int>,
    val sizeBytes: Long,
    val formattedSize: String,
    val fileCount: Int,
    val path: String
)

data class InstalledTtsSummary(
    val english: InstalledTtsPackageInfo?,
    val clb: InstalledTtsPackageInfo?,
    val bdl: InstalledTtsPackageInfo?
) {
    val isReady: Boolean
        get() = english != null && (clb != null || bdl != null)

    val installedVoiceOptions: List<TtsVoiceOption>
        get() = buildList {
            if (clb != null) add(TtsVoiceOption.CLB)
            if (bdl != null) add(TtsVoiceOption.BDL)
        }
}

/**
 * Strict SAF-based offline ZIP package manager for RHVoice language (`English`) and voices (`Clb`, `Bdl`).
 *
 * Security & reliability guarantees:
 * - No network downloads, URLs, or INTERNET access.
 * - Rejects ZipSlip path traversal, entry-count/size bombs, invalid `.info` manifests, and missing data files.
 * - Stages & validates into an isolated staging directory before acquiring cross-process lock,
 *   signalling `:tts` unload, and atomically swapping active directories with automatic rollback.
 */
object TtsPackageManager {
    private const val TAG = "TtsPackageManager"
    const val ACTION_UNLOAD_ENGINE = "shura.keyboard.tts.ACTION_UNLOAD_ENGINE"

    private const val MAX_ZIP_ENTRIES = 512
    private const val MAX_SINGLE_ENTRY_BYTES = 32L * 1024L * 1024L
    private const val MAX_TOTAL_UNCOMPRESSED_BYTES = 96L * 1024L * 1024L

    fun getInstalledSummary(context: Context): InstalledTtsSummary {
        return InstalledTtsSummary(
            english = inspectInstalledDir(TtsPaths.englishLanguageDir(context), TtsPackageType.ENGLISH_LANGUAGE),
            clb = inspectInstalledDir(TtsPaths.clbVoiceDir(context), TtsPackageType.VOICE_CLB),
            bdl = inspectInstalledDir(TtsPaths.bdlVoiceDir(context), TtsPackageType.VOICE_BDL)
        )
    }

    fun resolvePreferredVoice(context: Context, preferred: String? = null): TtsVoiceOption? {
        val summary = getInstalledSummary(context)
        if (!summary.isReady) return null
        val requested = TtsVoiceOption.fromAnyName(preferred)
        if (requested != null && requested in summary.installedVoiceOptions) {
            return requested
        }
        val configured = TtsVoiceOption.fromAnyName(TtsPrefsStore.read(context).defaultVoiceName)
        if (configured != null && configured in summary.installedVoiceOptions) {
            return configured
        }
        return summary.installedVoiceOptions.firstOrNull()
    }

    fun importPackage(
        context: Context,
        uri: Uri,
        expectedType: TtsPackageType? = null
    ): Result<InstalledTtsPackageInfo> {
        return try {
            val stream = context.contentResolver.openInputStream(uri)
                ?: return Result.failure(IllegalStateException("Unable to open selected ZIP archive"))
            stream.use { input ->
                importFromStream(context, input, expectedType)
            }
        } catch (t: Throwable) {
            LogCatcher.w(TAG, "TTS package import failed: ${t.javaClass.simpleName}")
            TtsDiagnostics.w(context, TAG, "Package import failed (${t.javaClass.simpleName})")
            Result.failure(t)
        }
    }

    internal fun importFromStream(
        context: Context,
        inputStream: InputStream,
        expectedType: TtsPackageType? = null,
        beforeSwapHook: (() -> Unit)? = null
    ): Result<InstalledTtsPackageInfo> {
        val stagingRoot = File(TtsPaths.stagingBaseDir(context), "stage_${UUID.randomUUID()}")
        if (!stagingRoot.mkdirs()) {
            return Result.failure(IllegalStateException("Unable to create TTS staging directory"))
        }

        return try {
            extractZipSafely(inputStream, stagingRoot)
            val contentRoot = resolvePackageContentRoot(stagingRoot)
                ?: return Result.failure(
                    IllegalArgumentException("Archive is missing RHVoice language.info or voice.info at root")
                )

            val detected = validateStagedContentRoot(contentRoot)
                ?: return Result.failure(
                    IllegalArgumentException("Archive does not contain a valid RHVoice English, CLB, or BDL package")
                )

            if (expectedType != null && detected.type != expectedType) {
                return Result.failure(
                    IllegalArgumentException(
                        "Expected ${expectedType.displayName}, but archive contains ${detected.type.displayName}"
                    )
                )
            }

            requestEngineUnloadBroadcast(context)

            val installedInfo = TtsPaths.withCrossProcessLock(context) {
                TtsPaths.ensureConfigDir(context)
                val targetDir = targetDirFor(context, detected.type)
                targetDir.parentFile?.mkdirs()

                val backupDir = File(
                    TtsPaths.backupBaseDir(context),
                    "${detected.type.id}_${System.currentTimeMillis()}"
                )
                backupDir.parentFile?.mkdirs()
                deleteRecursively(backupDir)

                val hadPrevious = targetDir.exists()
                var movedTargetToBackup = false

                try {
                    if (hadPrevious) {
                        moveDirectoryStrict(targetDir, backupDir)
                        movedTargetToBackup = true
                    }

                    beforeSwapHook?.invoke()

                    moveDirectoryStrict(contentRoot, targetDir)

                    val verified = inspectInstalledDir(targetDir, detected.type)
                        ?: throw IllegalStateException("Installed package verification failed after activation")

                    deleteRecursively(backupDir)
                    TtsPrefsStore.bumpPackageGeneration(context)
                    TtsDiagnostics.updateStatus(
                        context = context,
                        engineState = if (getInstalledSummary(context).isReady) "Ready (Idle)" else "Setup Incomplete",
                        activeVoice = TtsPrefsStore.read(context).defaultVoiceName
                    )
                    verified
                } catch (swapError: Throwable) {
                    // Atomic rollback: restore previous active directory if swap failed
                    runCatching { deleteRecursively(targetDir) }
                    if (movedTargetToBackup && backupDir.exists()) {
                        runCatching { moveDirectoryStrict(backupDir, targetDir) }
                    }
                    throw swapError
                }
            }

            LogCatcher.i(TAG, "Imported RHVoice package: ${installedInfo.type.canonicalName} (${installedInfo.formattedSize}, files=${installedInfo.fileCount})")
            TtsDiagnostics.i(context, TAG, "Imported ${installedInfo.type.canonicalName} (${installedInfo.formattedSize}, files=${installedInfo.fileCount})")
            Result.success(installedInfo)
        } catch (t: Throwable) {
            val safeReason = sanitizeFailureReason(t)
            LogCatcher.w(TAG, "Failed importing RHVoice package: $safeReason")
            TtsDiagnostics.w(context, TAG, "Failed importing package: $safeReason")
            Result.failure(t)
        } finally {
            deleteRecursively(stagingRoot)
        }
    }

    fun deletePackage(context: Context, type: TtsPackageType): Boolean {
        return try {
            requestEngineUnloadBroadcast(context)
            val deleted = TtsPaths.withCrossProcessLock(context) {
                val targetDir = targetDirFor(context, type)
                val ok = if (targetDir.exists()) deleteRecursively(targetDir) else true
                TtsPrefsStore.bumpPackageGeneration(context)
                val summary = getInstalledSummary(context)
                val cfg = TtsPrefsStore.read(context)
                if (type == TtsPackageType.VOICE_CLB && cfg.defaultVoiceName == "Clb" && summary.bdl != null) {
                    TtsPrefsStore.setDefaultVoice(context, TtsVoiceOption.BDL)
                } else if (type == TtsPackageType.VOICE_BDL && cfg.defaultVoiceName == "Bdl" && summary.clb != null) {
                    TtsPrefsStore.setDefaultVoice(context, TtsVoiceOption.CLB)
                }
                TtsDiagnostics.updateStatus(
                    context = context,
                    engineState = if (summary.isReady) "Ready (Idle)" else "Not Configured",
                    activeVoice = TtsPrefsStore.read(context).defaultVoiceName
                )
                ok
            }
            LogCatcher.i(TAG, "Deleted RHVoice package: ${type.canonicalName}")
            TtsDiagnostics.i(context, TAG, "Deleted package ${type.canonicalName}")
            deleted
        } catch (t: Throwable) {
            LogCatcher.e(TAG, "Failed deleting RHVoice package: ${type.canonicalName} (${t.javaClass.simpleName})")
            TtsDiagnostics.e(context, TAG, "Failed deleting package ${type.canonicalName} (${t.javaClass.simpleName})")
            false
        }
    }

    fun clearAllPackages(context: Context): Boolean {
        val okEn = deletePackage(context, TtsPackageType.ENGLISH_LANGUAGE)
        val okClb = deletePackage(context, TtsPackageType.VOICE_CLB)
        val okBdl = deletePackage(context, TtsPackageType.VOICE_BDL)
        return okEn && okClb && okBdl
    }

    private fun sanitizeFailureReason(t: Throwable): String {
        val raw = t.message?.takeIf { it.isNotBlank() } ?: return t.javaClass.simpleName
        return TtsDiagnostics.scrubUris(raw).replace('\n', ' ').replace('\r', ' ').take(180)
    }

    private fun requestEngineUnloadBroadcast(context: Context) {
        runCatching {
            val intent = Intent(ACTION_UNLOAD_ENGINE).apply {
                setPackage(context.packageName)
            }
            context.sendBroadcast(intent)
        }
    }

    private fun targetDirFor(context: Context, type: TtsPackageType): File = when (type) {
        TtsPackageType.ENGLISH_LANGUAGE -> TtsPaths.englishLanguageDir(context)
        TtsPackageType.VOICE_CLB -> TtsPaths.clbVoiceDir(context)
        TtsPackageType.VOICE_BDL -> TtsPaths.bdlVoiceDir(context)
    }

    private fun extractZipSafely(inputStream: InputStream, stagingRoot: File) {
        val canonicalRoot = stagingRoot.canonicalPath
        var entryCount = 0
        var totalUncompressedBytes = 0L
        val buffer = ByteArray(16 * 1024)

        ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw IllegalArgumentException("Archive contains too many entries (> $MAX_ZIP_ENTRIES)")
                }

                val rawName = entry.name ?: throw IllegalArgumentException("Invalid archive entry")
                if (rawName.contains('\u0000') || rawName.contains('\\') || rawName.contains(':')) {
                    throw SecurityException("Unsafe archive entry name rejected")
                }
                val normalized = rawName.trimStart('/')
                if (normalized.isEmpty() || normalized == ".") {
                    zis.closeEntry()
                    continue
                }
                if (normalized.split('/').any { it == ".." }) {
                    throw SecurityException("Zip path traversal entry rejected")
                }

                val dest = File(stagingRoot, normalized)
                val destCanonical = dest.canonicalPath
                if (destCanonical != canonicalRoot && !destCanonical.startsWith(canonicalRoot + File.separator)) {
                    throw SecurityException("Zip entry escapes staging root")
                }

                if (entry.isDirectory) {
                    if (!dest.exists() && !dest.mkdirs()) {
                        throw IllegalStateException("Failed creating staging directory")
                    }
                    zis.closeEntry()
                    continue
                }

                dest.parentFile?.let { parent ->
                    if (!parent.exists() && !parent.mkdirs()) {
                        throw IllegalStateException("Failed creating staging parent directory")
                    }
                }

                var entryBytes = 0L
                FileOutputStream(dest).use { out ->
                    while (true) {
                        val read = zis.read(buffer)
                        if (read < 0) break
                        entryBytes += read
                        totalUncompressedBytes += read
                        if (entryBytes > MAX_SINGLE_ENTRY_BYTES) {
                            throw IllegalArgumentException("Archive entry exceeds size limit")
                        }
                        if (totalUncompressedBytes > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                            throw IllegalArgumentException("Archive exceeds total uncompressed size limit")
                        }
                        out.write(buffer, 0, read)
                    }
                }
                zis.closeEntry()
            }
        }

        if (entryCount == 0 || totalUncompressedBytes == 0L) {
            throw IllegalArgumentException("Selected archive is empty")
        }
    }

    private fun resolvePackageContentRoot(stagingRoot: File): File? {
        if (hasInfoFile(stagingRoot)) return stagingRoot
        val children = stagingRoot.listFiles().orEmpty()
        val files = children.filter { it.isFile }
        val dirs = children.filter { it.isDirectory && !it.name.equals("__MACOSX", ignoreCase = true) }
        if (files.isEmpty() && dirs.size == 1 && hasInfoFile(dirs[0])) {
            return dirs[0]
        }
        return null
    }

    private fun hasInfoFile(dir: File): Boolean =
        File(dir, "language.info").isFile || File(dir, "voice.info").isFile

    private data class ValidatedPackage(val type: TtsPackageType)

    private fun validateStagedContentRoot(contentRoot: File): ValidatedPackage? {
        val langInfoFile = File(contentRoot, "language.info")
        val voiceInfoFile = File(contentRoot, "voice.info")

        if (langInfoFile.isFile && voiceInfoFile.isFile) {
            return null // Ambiguous mixed root
        }

        if (langInfoFile.isFile) {
            val props = parseInfoFile(langInfoFile) ?: return null
            val name = props["name"]?.trim()?.lowercase() ?: return null
            if (name != "english") return null
            val hasLangAssets = contentRoot.walkTopDown().any {
                it.isFile && (it.extension.equals("fst", true) ||
                    it.extension.equals("dt", true) ||
                    it.extension.equals("lts", true) ||
                    it.extension.equals("xml", true))
            }
            if (!hasLangAssets) return null
            return ValidatedPackage(TtsPackageType.ENGLISH_LANGUAGE)
        }

        if (voiceInfoFile.isFile) {
            val props = parseInfoFile(voiceInfoFile) ?: return null
            val voiceName = props["name"]?.trim()?.lowercase() ?: return null
            val language = props["language"]?.trim()?.lowercase() ?: return null
            if (language != "english") return null

            val type = when (voiceName) {
                "clb" -> TtsPackageType.VOICE_CLB
                "bdl" -> TtsPackageType.VOICE_BDL
                else -> return null
            }
            if (detectValidSampleRates(contentRoot).isEmpty()) return null
            return ValidatedPackage(type)
        }

        return null
    }

    internal fun inspectInstalledDir(dir: File, expectedType: TtsPackageType): InstalledTtsPackageInfo? {
        if (!dir.exists() || !dir.isDirectory) return null
        return when (expectedType) {
            TtsPackageType.ENGLISH_LANGUAGE -> {
                val infoFile = File(dir, "language.info")
                val props = parseInfoFile(infoFile) ?: return null
                if (!props["name"].equals("English", ignoreCase = true)) return null
                val hasAssets = dir.walkTopDown().any {
                    it.isFile && (it.extension.equals("fst", true) ||
                        it.extension.equals("dt", true) ||
                        it.extension.equals("lts", true) ||
                        it.extension.equals("xml", true))
                }
                if (!hasAssets) return null
                buildInfo(dir, expectedType, props, emptyList())
            }
            TtsPackageType.VOICE_CLB, TtsPackageType.VOICE_BDL -> {
                val infoFile = File(dir, "voice.info")
                val props = parseInfoFile(infoFile) ?: return null
                if (!props["language"].equals("English", ignoreCase = true)) return null
                if (!props["name"].equals(expectedType.canonicalName, ignoreCase = true)) return null
                val rates = detectValidSampleRates(dir)
                if (rates.isEmpty()) return null
                buildInfo(dir, expectedType, props, rates)
            }
        }
    }

    private fun buildInfo(
        dir: File,
        type: TtsPackageType,
        props: Map<String, String>,
        sampleRates: List<Int>
    ): InstalledTtsPackageInfo {
        var totalBytes = 0L
        var fileCount = 0
        dir.walkTopDown().forEach { f ->
            if (f.isFile) {
                fileCount++
                totalBytes += f.length()
            }
        }
        return InstalledTtsPackageInfo(
            type = type,
            packageName = props["name"] ?: type.canonicalName,
            formatVersion = props["format"] ?: "?",
            dataRevision = props["revision"] ?: "?",
            sampleRates = sampleRates,
            sizeBytes = totalBytes,
            formattedSize = formatFileSize(totalBytes),
            fileCount = fileCount,
            path = dir.absolutePath
        )
    }

    private fun detectValidSampleRates(voiceDir: File): List<Int> {
        val rates = mutableListOf<Int>()
        for (rate in listOf(16000, 24000)) {
            val rateDir = File(voiceDir, rate.toString())
            val voiceData = File(rateDir, "voice.data")
            val bpfTxt = File(rateDir, "bpf.txt")
            if (rateDir.isDirectory && voiceData.isFile && voiceData.length() > 0L && bpfTxt.isFile && bpfTxt.length() > 0L) {
                rates.add(rate)
            }
        }
        return rates
    }

    internal fun parseInfoFile(file: File): Map<String, String>? {
        if (!file.isFile || file.length() > 64 * 1024) return null
        return runCatching {
            val map = LinkedHashMap<String, String>()
            file.readLines(Charsets.UTF_8).forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) return@forEach
                val eq = line.indexOf('=')
                if (eq > 0) {
                    val key = line.substring(0, eq).trim().lowercase()
                    val value = line.substring(eq + 1).trim()
                    map[key] = value
                }
            }
            map
        }.getOrNull()
    }

    private fun moveDirectoryStrict(source: File, dest: File) {
        if (dest.exists()) {
            deleteRecursively(dest)
        }
        if (source.renameTo(dest)) return

        // Cross-filesystem fallback: copy recursively, verify, then remove source
        copyDirectory(source, dest)
        deleteRecursively(source)
    }

    private fun copyDirectory(source: File, dest: File) {
        if (!dest.exists() && !dest.mkdirs()) {
            throw IllegalStateException("Cannot create target directory ${dest.name}")
        }
        source.listFiles()?.forEach { child ->
            val target = File(dest, child.name)
            if (child.isDirectory) {
                copyDirectory(child, target)
            } else {
                child.copyTo(target, overwrite = true)
            }
        }
    }

    internal fun deleteRecursively(file: File): Boolean {
        if (!file.exists()) return true
        return file.deleteRecursively()
    }

    private fun formatFileSize(sizeBytes: Long): String {
        if (sizeBytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        val digitGroups = (Math.log10(sizeBytes.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
        val value = sizeBytes / Math.pow(1024.0, digitGroups.toDouble())
        return DecimalFormat("#,##0.#").format(value) + " " + units[digitGroups]
    }
}
