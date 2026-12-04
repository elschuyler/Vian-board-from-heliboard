// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.SystemBroadcastReceiver
import helium314.keyboard.latin.utils.LogCatcher
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.voice.VoiceInputService
import helium314.keyboard.latin.voice.VoiceIpcProtocol
import helium314.keyboard.security.VaultSessionManager
import helium314.keyboard.security.vault.crypto.VaultCryptoManager
import helium314.keyboard.settings.SettingsDestination
import helium314.keyboard.settings.isSecurityDestinationRoute
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StabilizationHardeningTest {
    private lateinit var context: Context

    @BeforeTest
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.prefs().edit(commit = true) { clear() }
        VaultSessionManager.resetLockout(context)
        VaultSessionManager.lockAll()
    }

    @Test
    fun blockScreenshotsPreference_defaultsTrue_andTogglesCleanly() {
        assertTrue(VaultSessionManager.isBlockScreenshotsEnabled(context))
        VaultSessionManager.setBlockScreenshotsEnabled(context, false)
        assertFalse(VaultSessionManager.isBlockScreenshotsEnabled(context))
        VaultSessionManager.setBlockScreenshotsEnabled(context, true)
        assertTrue(VaultSessionManager.isBlockScreenshotsEnabled(context))
    }

    @Test
    fun isSecurityDestinationRoute_matchesOnlySecurityAndVaultRoutes() {
        val secured = listOf(
            SettingsDestination.Security,
            SettingsDestination.UnlockMethods,
            SettingsDestination.PatternLock,
            SettingsDestination.SecurityPatternLock,
            SettingsDestination.PrivacyVault,
            SettingsDestination.SecurityVault,
            SettingsDestination.KdbxEntries,
            SettingsDestination.KdbxEntryEditor,
            "${SettingsDestination.KdbxEntryEditor}?uuid=sample-123"
        )
        secured.forEach { route ->
            assertTrue(isSecurityDestinationRoute(route), "Expected $route to require FLAG_SECURE when enabled")
        }

        val unsecured = listOf(
            null,
            "",
            SettingsDestination.Settings,
            SettingsDestination.About,
            SettingsDestination.Advanced,
            SettingsDestination.Debug,
            SettingsDestination.Appearance,
            SettingsDestination.VoiceInput,
            SettingsDestination.BackupRestore
        )
        unsecured.forEach { route ->
            assertFalse(isSecurityDestinationRoute(route), "Expected $route to remain screenshotable")
        }
    }

    @Test
    fun vaultSessions_expireOnMonotonicElapsedRealtime() {
        VaultSessionManager.startSecuritySession(context)
        VaultSessionManager.startPrivacySession(context)
        VaultSessionManager.startSettingsSession(context)

        assertTrue(VaultSessionManager.isSecuritySessionValid())
        assertTrue(VaultSessionManager.isPrivacySessionValid())
        assertTrue(VaultSessionManager.isSettingsSessionValid())

        // Advance monotonic clock past 3 minutes (Security & Settings timeout), still under 4 minutes (Privacy)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(181))
        assertFalse(VaultSessionManager.isSecuritySessionValid())
        assertFalse(VaultSessionManager.isSettingsSessionValid())
        assertTrue(VaultSessionManager.isPrivacySessionValid())
        assertTrue(VaultSessionManager.getPrivacySessionRemainingMs() in 1L..60_000L)

        // Advance monotonic clock past 4 minutes total
        ShadowSystemClock.advanceBy(Duration.ofSeconds(65))
        assertFalse(VaultSessionManager.isPrivacySessionValid())
        assertEquals(0L, VaultSessionManager.getPrivacySessionRemainingMs())
    }

    @Test
    fun unpackCustomFieldsJson_preservesLegacyJsonAndFailsClosedOnInvalidCiphertext() {
        assertNull(VaultCryptoManager.unpackCustomFieldsJson(null))
        assertNull(VaultCryptoManager.unpackCustomFieldsJson("   "))

        val legacyJson = """{"recovery":"code-123"}"""
        assertEquals(legacyJson, VaultCryptoManager.unpackCustomFieldsJson("  $legacyJson  "))

        // Corrupted Base64 / non-JSON payloads must return null (fail closed)
        assertNull(VaultCryptoManager.unpackCustomFieldsJson("not-base64-ciphertext!!!"))
        assertNull(VaultCryptoManager.unpackCustomFieldsJson("dGVzdC1ub3QtYWVzLWdjbQ=="))
    }

    @Test
    fun voiceInputService_ignoresTrailingChunksWhenNotRecordingWithoutAllocatingBuffer() {
        val service = Robolectric.setupService(VoiceInputService::class.java)
        val bufferField = VoiceInputService::class.java.getDeclaredField("audioBuffer").apply {
            isAccessible = true
        }
        val stateField = VoiceInputService::class.java.getDeclaredField("currentState").apply {
            isAccessible = true
        }

        // Default IDLE state must not allocate 1.92 MB FloatArray on stray chunk callbacks
        assertNull(bufferField.get(service))
        service.onAudioChunkAvailable(ShortArray(320) { 500 }, 320)
        assertNull(bufferField.get(service))

        // PAUSED state must likewise ignore chunk callbacks without allocating a fresh buffer
        stateField.set(service, VoiceIpcProtocol.ServiceState.PAUSED)
        service.onAudioChunkAvailable(ShortArray(320) { 500 }, 320)
        assertNull(bufferField.get(service))
    }

    @Test
    fun systemBroadcastReceiver_handlesNullIntentAndNullContextSafely() {
        val receiver = SystemBroadcastReceiver()
        receiver.onReceive(null, null)
        receiver.onReceive(context, null)
        receiver.onReceive(null, Intent(Intent.ACTION_LOCALE_CHANGED))
    }

    @Test
    fun logCatcher_componentRegistryUpdatesImmutably() {
        LogCatcher.markComponentActive("HardeningProbe", "Test", "Active")
        val firstSnapshot = LogCatcher.getActiveComponents().first { it.name == "HardeningProbe" }
        assertEquals("Active", firstSnapshot.status)

        LogCatcher.markComponentActive("HardeningProbe", "Test", "Running")
        val secondSnapshot = LogCatcher.getActiveComponents().first { it.name == "HardeningProbe" }
        assertEquals("Active", firstSnapshot.status)
        assertEquals("Running", secondSnapshot.status)

        LogCatcher.markComponentInactive("HardeningProbe")
        assertFalse(LogCatcher.getActiveComponents().any { it.name == "HardeningProbe" })
    }

    @Test
    fun logCatcher_filtersSuggestTypingSpamByDefault_andCapturesWhenEnabled() {
        LogCatcher.init(context)
        LogCatcher.setEnabled(true)
        LogCatcher.isSuggestionsLoggingEnabled = false
        LogCatcher.clearLogs()

        LogCatcher.i("Suggest", "getSuggestedWords: candidates=14")
        LogCatcher.i("VoiceInputService", "Voice session started")

        val defaultLogs = LogCatcher.getLogs()
        assertFalse(defaultLogs.any { it.tag == "Suggest" })
        assertTrue(defaultLogs.any { it.tag == "VoiceInputService" })

        LogCatcher.isSuggestionsLoggingEnabled = true
        LogCatcher.i("Suggest", "getSuggestedWords: candidates=12")
        assertTrue(LogCatcher.getLogs().any { it.tag == "Suggest" })
        LogCatcher.isSuggestionsLoggingEnabled = false
    }

    @Test
    fun logCatcher_persistsAndReloadsVoiceBreadcrumbsAcrossRestart() {
        LogCatcher.init(context)
        LogCatcher.setEnabled(true)
        LogCatcher.clearLogs()
        Thread.sleep(100)

        LogCatcher.i("VoiceInputService", "Model warmup breadcrumb test")
        LogCatcher.w("WhisperEngine", "Memory headroom warning test")
        Thread.sleep(150)

        // Simulate fresh process restart clearing in-memory ringBuffer without deleting disk active log
        val ringField = LogCatcher::class.java.getDeclaredField("ringBuffer").apply { isAccessible = true }
        val ring = ringField.get(LogCatcher) as MutableList<*>
        synchronized(ring) { ring.clear() }
        assertTrue(LogCatcher.getLogs().isEmpty())

        LogCatcher.init(context)
        Thread.sleep(200)
        val reloaded = LogCatcher.getLogs()
        assertTrue(reloaded.any { it.tag == "VoiceInputService" && it.message == "Model warmup breadcrumb test" })
        assertTrue(reloaded.any { it.tag == "WhisperEngine" && it.message == "Memory headroom warning test" })
    }

    @Test
    fun logCatcher_persistsStartupLifecycleWorkerAndProcessExitBreadcrumbs() {
        LogCatcher.init(context)
        LogCatcher.setEnabled(true)
        LogCatcher.clearLogs()
        Thread.sleep(100)

        LogCatcher.i("startup", "Starting test process")
        LogCatcher.i("LatinIME_Lifecycle", "IME window hidden (showing=false)")
        LogCatcher.i("WhisperWorkerService", "Worker registered in :voice (PID: 9999)")
        LogCatcher.w("ProcessExit", "Previous process exit: reason=LOW_MEMORY(3)")
        Thread.sleep(200)

        val ringField = LogCatcher::class.java.getDeclaredField("ringBuffer").apply { isAccessible = true }
        val ring = ringField.get(LogCatcher) as MutableList<*>
        synchronized(ring) { ring.clear() }
        assertTrue(LogCatcher.getLogs().isEmpty())

        LogCatcher.init(context)
        Thread.sleep(250)
        val reloaded = LogCatcher.getLogs()
        assertTrue(reloaded.any { it.tag == "startup" && it.message == "Starting test process" })
        assertTrue(reloaded.any { it.tag == "LatinIME_Lifecycle" && it.message == "IME window hidden (showing=false)" })
        assertTrue(reloaded.any { it.tag == "WhisperWorkerService" && it.message == "Worker registered in :voice (PID: 9999)" })
        assertTrue(reloaded.any { it.tag == "ProcessExit" && it.message == "Previous process exit: reason=LOW_MEMORY(3)" })
    }

    @Test
    fun logCatcher_recordsHistoricalProcessExitsSkippingExitSelfAndDeduplicating() {
        LogCatcher.init(context)
        LogCatcher.setEnabled(true)
        LogCatcher.clearLogs()
        Thread.sleep(100)

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val shadowAm = Shadows.shadowOf(am)

        val selfExit = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setProcessName(context.packageName)
            .setPid(1001)
            .setReason(ApplicationExitInfo.REASON_EXIT_SELF)
            .setTimestamp(1_700_000_000_100L)
            .build()
        val lmkdExit = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setProcessName(context.packageName)
            .setPid(1002)
            .setReason(ApplicationExitInfo.REASON_LOW_MEMORY)
            .setStatus(9)
            .setImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)
            .setPss(112L * 1024L)
            .setRss(240L * 1024L)
            .setDescription("isolated lmkd kill")
            .setTimestamp(1_700_000_005_000L)
            .build()
        val workerCrash = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setProcessName("${context.packageName}:voice")
            .setPid(1003)
            .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
            .setStatus(11)
            .setImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE)
            .setPss(80L * 1024L)
            .setRss(150L * 1024L)
            .setTimestamp(1_700_000_010_000L)
            .build()

        shadowAm.addApplicationExitInfo(workerCrash)
        shadowAm.addApplicationExitInfo(lmkdExit)
        shadowAm.addApplicationExitInfo(selfExit)

        LogCatcher.recordHistoricalProcessExits(context)

        val exitLogs = LogCatcher.getLogs().filter { it.tag == "ProcessExit" }
        assertEquals(2, exitLogs.size)
        assertFalse(exitLogs.any { it.message.contains("EXIT_SELF") })
        assertTrue(
            exitLogs[0].level == 'W' &&
                exitLogs[0].message.contains("reason=LOW_MEMORY(3)") &&
                exitLogs[0].message.contains("pssMB=112") &&
                exitLogs[0].message.contains("desc=isolated lmkd kill")
        )
        assertTrue(exitLogs[1].level == 'E' && exitLogs[1].message.contains("reason=CRASH_NATIVE(5)") && exitLogs[1].message.contains(":voice"))

        // Second invocation with identical timestamps must be deduplicated cleanly
        LogCatcher.recordHistoricalProcessExits(context)
        assertEquals(2, LogCatcher.getLogs().count { it.tag == "ProcessExit" })
    }
}
