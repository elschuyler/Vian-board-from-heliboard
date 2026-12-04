// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard

import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.core.content.edit
import helium314.keyboard.event.Event
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.latin.CapsMode
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.R
import helium314.keyboard.latin.SuggestedWords
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo
import helium314.keyboard.latin.WordComposer
import helium314.keyboard.latin.database.VaultDao
import helium314.keyboard.latin.database.VaultEntry
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.inputlogic.InputLogic
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.suggestions.SuggestionStripView
import helium314.keyboard.latin.utils.LogCatcher
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.security.VaultSessionManager
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    shadows = [ShadowLocaleManagerCompat::class, ShadowInputMethodManager2::class]
)
class PrivacyVaultPillTest {

    @BeforeTest
    fun setUp() {
        ShadowInputMethodService.reset()
    }

    @Test
    fun matchesSuppressedVaultPhrase_preventsImmediateSelfRetrigger_includingLongPhrases() {
        assertFalse(LatinIME.matchesSuppressedVaultPhrase(null, "hello", null))
        assertFalse(LatinIME.matchesSuppressedVaultPhrase("", "hello", null))

        // Short exact or case-insensitive phrase right before cursor
        assertTrue(LatinIME.matchesSuppressedVaultPhrase("MySecret", "prefix MySecret", null))
        assertTrue(LatinIME.matchesSuppressedVaultPhrase("MySecret", "prefix mysecret", null))
        assertFalse(LatinIME.matchesSuppressedVaultPhrase("MySecret", "prefix mysecret ", null))
        assertFalse(LatinIME.matchesSuppressedVaultPhrase("MySecret", "prefix mysecret next", null))

        // Long phrase (>40 chars): getTextBeforeCursor(40, 0) only sees the last 40 chars
        val longPhrase = "0123456789_ABCDEFGHIJ_0123456789_KLMNOPQRST_END"
        val trailing40 = longPhrase.substring(longPhrase.length - 40)
        assertEquals(40, trailing40.length)
        assertTrue(LatinIME.matchesSuppressedVaultPhrase(longPhrase, trailing40, null))
        assertFalse(LatinIME.matchesSuppressedVaultPhrase(longPhrase, "${trailing40}x", null))

        // Typed word fallback match
        assertTrue(LatinIME.matchesSuppressedVaultPhrase("secret", null, "secret"))
        assertFalse(LatinIME.matchesSuppressedVaultPhrase("secret", null, "sec"))
    }

    @Test
    fun keyboardSwitcher_stealthPatternUnlock_restoresSuggestionStripAndAllowsRepeatedUnlocks() {
        val ime = Robolectric.setupService(LatinIME::class.java)
        ime.prefs().edit(commit = true) { clear() }
        VaultSessionManager.resetLockout(ime)
        VaultSessionManager.lockAll()
        assertTrue(VaultSessionManager.savePattern(ime, listOf(0, 1, 2, 5, 8)))

        val inputView = ime.onCreateInputView()
        ime.setInputView(inputView)
        val switcher = KeyboardSwitcher.getInstance()
        switcher.loadKeyboard(EditorInfo(), Settings.getValues(), 0, null, null)

        val suggestionStripView = inputView.findViewById<View>(R.id.suggestion_strip_view)
        val suggestionsStrip = inputView.findViewById<View>(R.id.suggestions_strip)

        // Show stealth pattern unlock for Privacy Vault pill #1
        var successCount = 0
        var cancelCount = 0
        switcher.showStealthPatternUnlock({ successCount++ }, { cancelCount++ })

        assertTrue(switcher.isShowingStealthPatternUnlock)
        assertEquals(View.VISIBLE, switcher.patternUnlockStrip.visibility)
        assertEquals(View.GONE, suggestionStripView.visibility)

        // Simulate successful unlock completion -> stopStealthPatternUnlock() before callback
        switcher.stopStealthPatternUnlock()

        assertFalse(switcher.isShowingPatternUnlock)
        assertEquals(View.GONE, switcher.patternUnlockStrip.visibility)
        assertEquals(View.VISIBLE, switcher.stripContainer.visibility)
        assertEquals(View.VISIBLE, suggestionStripView.visibility)
        assertEquals(View.VISIBLE, suggestionsStrip.visibility)
        assertEquals(View.VISIBLE, switcher.mainKeyboardView.visibility)

        // Subsequent stealth unlock (after session lock/expiry) must work identically
        switcher.showStealthPatternUnlock({ successCount++ }, { cancelCount++ })
        assertTrue(switcher.isShowingStealthPatternUnlock)
        assertEquals(View.VISIBLE, switcher.patternUnlockStrip.visibility)
        assertEquals(View.GONE, suggestionStripView.visibility)

        switcher.stopStealthPatternUnlock()
        assertFalse(switcher.isShowingPatternUnlock)
        assertEquals(View.GONE, switcher.patternUnlockStrip.visibility)
        assertEquals(View.VISIBLE, suggestionStripView.visibility)
        assertEquals(View.VISIBLE, suggestionsStrip.visibility)
        assertEquals(0, cancelCount)
    }

    @Test
    fun keyboardSwitcher_stealthPatternUnlock_cancelViaCloseSecondaryKeyboard_invokesOnCancelAndRestoresStrip() {
        val ime = Robolectric.setupService(LatinIME::class.java)
        ime.prefs().edit(commit = true) { clear() }
        VaultSessionManager.resetLockout(ime)
        VaultSessionManager.lockAll()
        assertTrue(VaultSessionManager.savePattern(ime, listOf(0, 1, 2, 5, 8)))

        val inputView = ime.onCreateInputView()
        ime.setInputView(inputView)
        val switcher = KeyboardSwitcher.getInstance()
        switcher.loadKeyboard(EditorInfo(), Settings.getValues(), 0, null, null)

        val suggestionStripView = inputView.findViewById<View>(R.id.suggestion_strip_view)
        val suggestionsStrip = inputView.findViewById<View>(R.id.suggestions_strip)

        var successCount = 0
        var cancelCount = 0
        switcher.showStealthPatternUnlock({ successCount++ }, { cancelCount++ })
        assertTrue(switcher.isShowingStealthPatternUnlock)

        switcher.closeSecondaryKeyboard()

        assertEquals(0, successCount)
        assertEquals(1, cancelCount)
        assertFalse(switcher.isShowingPatternUnlock)
        assertEquals(View.GONE, switcher.patternUnlockStrip.visibility)
        assertEquals(View.VISIBLE, suggestionStripView.visibility)
        assertEquals(View.VISIBLE, suggestionsStrip.visibility)
    }

    @Test
    fun keyboardSwitcher_liteMode_detachesPatternUnlockViewAfterStop() {
        val ime = Robolectric.setupService(LatinIME::class.java)
        ime.prefs().edit(commit = true) {
            clear()
            putBoolean(Settings.PREF_LITE_MODE, true)
        }
        Settings.getInstance().loadSettings(ime, Settings.getValues().mLocale, Settings.getValues().mInputAttributes)
        assertTrue(Settings.getValues().mLiteMode)

        val inputView = ime.onCreateInputView()
        ime.setInputView(inputView)
        val switcher = KeyboardSwitcher.getInstance()
        switcher.loadKeyboard(EditorInfo(), Settings.getValues(), 0, null, null)

        switcher.showStealthPatternUnlock({}, {})
        assertTrue(switcher.isShowingStealthPatternUnlock)

        switcher.stopStealthPatternUnlock()

        val field = KeyboardSwitcher::class.java.getDeclaredField("mPatternUnlockView").apply {
            isAccessible = true
        }
        assertNull(field.get(switcher), "mPatternUnlockView should be detached and nulled in Lite Mode")
        assertEquals(View.GONE, switcher.patternUnlockStrip.visibility)
        assertEquals(View.VISIBLE, inputView.findViewById<View>(R.id.suggestion_strip_view).visibility)
    }

    @Test
    @Config(
        sdk = [36],
        shadows = [ShadowLocaleManagerCompat::class, ShadowInputMethodManager2::class, ShadowInputMethodService::class]
    )
    fun inputLogic_commitPrivacyVaultEntry_replacesTriggerAndResetsComposingWord() {
        ShadowInputMethodService.reset()
        val ime = Robolectric.setupService(LatinIME::class.java)
        val editorInfo = EditorInfo().apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        ime.onStartInput(editorInfo, false)
        val inputView = ime.onCreateInputView()
        ime.setInputView(inputView)
        val switcher = KeyboardSwitcher.getInstance()
        switcher.loadKeyboard(editorInfo, Settings.getValues(), 0, null, null)

        val inputLogicField = LatinIME::class.java.getDeclaredField("mInputLogic").apply {
            isAccessible = true
        }
        val inputLogic = inputLogicField.get(ime) as InputLogic
        val composerField = InputLogic::class.java.getDeclaredField("mWordComposer").apply {
            isAccessible = true
        }
        val wordComposer = composerField.get(inputLogic) as WordComposer

        // Simulate typing a 3-letter vault trigger "sec"
        for (ch in "sec") {
            ime.onEvent(Event.createEventForCodePointFromUnknownSource(ch.code))
        }
        assertEquals("sec", ShadowInputMethodService.text)
        assertTrue(wordComposer.isComposingWord)

        // Commit Privacy Vault phrase replacing the 3-char trigger
        val phrase = "my secret vault"
        inputLogic.commitPrivacyVaultEntry(Settings.getValues(), phrase, 3, CapsMode.OFF)

        assertEquals(phrase, ShadowInputMethodService.text)
        assertEquals("", ShadowInputMethodService.composingText)
        assertFalse(wordComposer.isComposingWord, "WordComposer must be reset after committing vault entry")
        assertEquals("", wordComposer.typedWord)

        // Subsequent typing must append cleanly without deleting or mangling the committed phrase
        for (ch in " abc") {
            ime.onEvent(Event.createEventForCodePointFromUnknownSource(ch.code))
        }
        assertEquals("$phrase abc", ShadowInputMethodService.text)
    }

    @Test
    fun keyboardSwitcher_showStealthPatternUnlock_separatesSecurityAndPrivacySessions() {
        val ime = Robolectric.setupService(LatinIME::class.java)
        ime.prefs().edit(commit = true) { clear() }
        VaultSessionManager.resetLockout(ime)
        VaultSessionManager.lockAll()

        val privacyPattern = listOf(0, 1, 2, 5, 8)
        val securityPattern = listOf(2, 4, 6, 7, 8)
        assertTrue(VaultSessionManager.savePattern(ime, privacyPattern))
        VaultSessionManager.setSeparatePatternsEnabled(ime, true)
        assertTrue(VaultSessionManager.saveSecurityPattern(ime, securityPattern))

        val inputView = ime.onCreateInputView()
        ime.setInputView(inputView)
        val switcher = KeyboardSwitcher.getInstance()
        switcher.loadKeyboard(EditorInfo(), Settings.getValues(), 0, null, null)

        var unlockedSecurity = false
        switcher.showStealthPatternUnlock({ unlockedSecurity = true }, null, true)
        val patternViewField = KeyboardSwitcher::class.java.getDeclaredField("mPatternUnlockView").apply {
            isAccessible = true
        }
        val patternView = patternViewField.get(switcher)!!
        val handleMethod = patternView.javaClass.getDeclaredMethod("handlePatternEntered", List::class.java).apply {
            isAccessible = true
        }

        // Entering Privacy pattern while Security Vault unlock is active must fail
        handleMethod.invoke(patternView, privacyPattern)
        assertFalse(VaultSessionManager.isSecuritySessionValid())
        assertFalse(unlockedSecurity)

        // Entering Security pattern succeeds and unlocks Security session only
        VaultSessionManager.resetLockout(ime)
        handleMethod.invoke(patternView, securityPattern)
        org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertTrue(unlockedSecurity)
        assertTrue(VaultSessionManager.isSecuritySessionValid())
        assertFalse(VaultSessionManager.isPrivacySessionValid())
    }

    @Suppress("UNCHECKED_CAST")
    private fun seedVaultCacheForTest(dao: VaultDao, entries: List<VaultEntry>) {
        val loadedField = VaultDao::class.java.getDeclaredField("isCacheLoaded").apply { isAccessible = true }
        val cacheField = VaultDao::class.java.getDeclaredField("cache").apply { isAccessible = true }
        val rebuildMethod = VaultDao::class.java.getDeclaredMethod("rebuildTriggersLocked", List::class.java)
            .apply { isAccessible = true }
        synchronized(dao) {
            loadedField.setBoolean(dao, true)
            val cache = cacheField.get(dao) as MutableList<VaultEntry>
            cache.clear()
            cache.addAll(entries)
            rebuildMethod.invoke(dao, cache)
        }
    }

    @Test
    fun vaultDao_last3AndLast4ShortcutMatching_requiresWordBoundary() {
        val ime = Robolectric.setupService(LatinIME::class.java)
        val dao = VaultDao.getInstance(ime)
        try {
            // "the " ends with "he ", which is mid-word ("t|he ") and must NOT trigger 3-char "he "
            seedVaultCacheForTest(
                dao,
                listOf(VaultEntry(id = 101L, shortcut = "he ", phrase = "helium secret phrase"))
            )
            assertFalse(dao.hasTriggerMatch("the "))
            assertNull(dao.findMatchForTextBeforeCursor("the "))
            assertNull(dao.findMatchForTextBeforeCursor("bathe "))

            // At real word boundary, "he " matches with replaceLength = 3
            assertTrue(dao.hasTriggerMatch("he "))
            assertEquals(101L, dao.findMatchForTextBeforeCursor("he ")?.first?.id)
            assertEquals(3, dao.findMatchForTextBeforeCursor("he ")?.second)
            assertEquals(101L, dao.findMatchForTextBeforeCursor("hi he ")?.first?.id)

            // 4-char shortcut "the " must not match inside "bathe ", only at boundary
            seedVaultCacheForTest(
                dao,
                listOf(VaultEntry(id = 102L, shortcut = "the ", phrase = "explicit four char shortcut"))
            )
            assertFalse(dao.hasTriggerMatch("bathe "))
            assertNull(dao.findMatchForTextBeforeCursor("bathe "))
            assertTrue(dao.hasTriggerMatch("the "))
            assertEquals(102L, dao.findMatchForTextBeforeCursor("the ")?.first?.id)
            assertEquals(4, dao.findMatchForTextBeforeCursor("hi the ")?.second)
        } finally {
            dao.clear()
        }
    }

    @Test
    @Config(
        sdk = [36],
        shadows = [ShadowLocaleManagerCompat::class, ShadowInputMethodManager2::class, ShadowInputMethodService::class]
    )
    fun setSuggestions_ignoresNextWordPredictions_preservesActiveTypingAndLogsZeroPii() {
        ShadowInputMethodService.reset()
        val ime = Robolectric.setupService(LatinIME::class.java)
        val editorInfo = EditorInfo().apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        ime.onStartInput(editorInfo, false)
        val inputView = ime.onCreateInputView()
        ime.setInputView(inputView)
        val switcher = KeyboardSwitcher.getInstance()
        switcher.loadKeyboard(editorInfo, Settings.getValues(), 0, null, null)

        LogCatcher.init(ime)
        LogCatcher.setEnabled(true)
        LogCatcher.clearLogs()

        val dao = VaultDao.getInstance(ime)
        val externalVisibleField = SuggestionStripView::class.java.getDeclaredField("isExternalSuggestionVisible")
            .apply { isAccessible = true }
        val stripView = inputView.findViewById<SuggestionStripView>(R.id.suggestion_strip_view)

        try {
            val secretPhrase = "house 42 maple street"
            seedVaultCacheForTest(
                dao,
                listOf(VaultEntry(id = 201L, shortcut = "", phrase = secretPhrase))
            )

            // 1. User typed "the " -> dictionary emits INPUT_STYLE_PREDICTION with bigram guess "house"
            ShadowInputMethodService.text = "the "
            ShadowInputMethodService.selectionStart = 4
            ShadowInputMethodService.selectionEnd = 4

            val predictedHouse = SuggestedWordInfo(
                "house",
                "",
                100,
                SuggestedWordInfo.KIND_PREDICTION,
                Dictionary.PhonyDictionary(Dictionary.TYPE_USER_HISTORY),
                SuggestedWordInfo.NOT_AN_INDEX,
                SuggestedWordInfo.NOT_A_CONFIDENCE
            )
            val predictionSuggestions = SuggestedWords(
                arrayListOf(predictedHouse),
                null,
                null,
                false,
                false,
                false,
                SuggestedWords.INPUT_STYLE_PREDICTION,
                SuggestedWords.NOT_A_SEQUENCE_NUMBER
            )
            ime.setSuggestions(predictionSuggestions)

            assertFalse(
                externalVisibleField.getBoolean(stripView),
                "Next-word prediction 'house' after 'the ' must NOT awaken Privacy Vault pill"
            )
            assertFalse(
                LogCatcher.getLogs().any { it.tag == "PrivacyVault" && it.message.contains("Privacy vault pill shown") },
                "No PrivacyVault pill display log should be emitted for ignored prediction"
            )

            // 2. Active typing "hous" -> INPUT_STYLE_TYPING MUST still show the Privacy Vault pill
            ShadowInputMethodService.text = "the hous"
            ShadowInputMethodService.selectionStart = 8
            ShadowInputMethodService.selectionEnd = 8
            val typedHous = SuggestedWordInfo(
                "hous",
                "",
                0,
                SuggestedWordInfo.KIND_TYPED,
                Dictionary.DICTIONARY_USER_TYPED,
                SuggestedWordInfo.NOT_AN_INDEX,
                SuggestedWordInfo.NOT_A_CONFIDENCE
            )
            val completionHouse = SuggestedWordInfo(
                "house",
                "",
                100,
                SuggestedWordInfo.KIND_CORRECTION,
                Dictionary.PhonyDictionary(Dictionary.TYPE_MAIN),
                SuggestedWordInfo.NOT_AN_INDEX,
                SuggestedWordInfo.NOT_A_CONFIDENCE
            )
            val typingSuggestions = SuggestedWords(
                arrayListOf(typedHous, completionHouse),
                null,
                typedHous,
                false,
                false,
                false,
                SuggestedWords.INPUT_STYLE_TYPING,
                SuggestedWords.NOT_A_SEQUENCE_NUMBER
            )
            ime.setSuggestions(typingSuggestions)

            assertTrue(
                externalVisibleField.getBoolean(stripView),
                "Active typing 'hous' must preserve Privacy Vault pill display"
            )
            val pillLog = LogCatcher.getLogs().firstOrNull {
                it.tag == "PrivacyVault" && it.message.contains("Privacy vault pill shown")
            }
            assertNotNull(pillLog, "Expected zero-PII PrivacyVault pill breadcrumb in LogCatcher")
            assertTrue(pillLog.message.contains("entryId=201"))
            assertFalse(pillLog.message.contains(secretPhrase), "LogCatcher entry must never contain vault phrase PII")
            assertFalse(pillLog.message.contains("hous"), "LogCatcher entry must never contain typed prefix PII")
        } finally {
            dao.clear()
        }
    }

    @Test
    fun vaultDao_option1Bii_triggersOnlyOnShortcutOrStartOfPhrase_countsSpacesAndRejectsMiddleWords() {
        val ime = Robolectric.setupService(LatinIME::class.java)
        val dao = VaultDao.getInstance(ime)
        try {
            seedVaultCacheForTest(
                dao,
                listOf(
                    VaultEntry(id = 301L, shortcut = "hom", phrase = "42 maple street"),
                    VaultEntry(id = 302L, shortcut = "", phrase = "there is a key")
                )
            )

            // Middle words in "42 maple street" must NEVER trigger
            assertFalse(dao.hasTriggerMatch("map"))
            assertFalse(dao.hasTriggerMatch("maple"))
            assertFalse(dao.hasTriggerMatch("str"))
            assertFalse(dao.hasTriggerMatch("street"))
            assertNull(dao.findMatchForTextBeforeCursor("maple"))
            assertNull(dao.findMatchForTextBeforeCursor("my maple"))
            assertNull(dao.findMatchForTextBeforeCursor("street"))
            assertNull(dao.findMatchingEntryForWord("maple"))
            assertNull(dao.findMatchingEntryForWord("street"))

            // Start-of-phrase counts spaces as characters and continues past char 4 while matching
            assertTrue(dao.hasTriggerMatch("42 m"))
            val match4 = dao.findMatchForTextBeforeCursor("42 m")
            assertEquals(301L, match4?.first?.id)
            assertEquals(4, match4?.second)

            assertTrue(dao.hasTriggerMatch("hi 42 ma"))
            val match6 = dao.findMatchForTextBeforeCursor("hi 42 ma")
            assertEquals(301L, match6?.first?.id)
            assertEquals(5, match6?.second)

            // Diverging past char 4 immediately clears the match
            assertNull(dao.findMatchForTextBeforeCursor("hi 42 mz"))
            assertNull(dao.findMatchForTextBeforeCursor("hi 42 maple avenue"))

            // Trailing space after "the" must NOT be trimmed to match "there is a key"
            assertNull(dao.findMatchForTextBeforeCursor("the "))
            assertNull(dao.findMatchingEntryForWord("the "))

            // Shortcut "hom" matches on exact/prefix, disappears if trailing space doesn't match shortcut
            assertEquals(301L, dao.findMatchForTextBeforeCursor("hom")?.first?.id)
            assertEquals(3, dao.findMatchForTextBeforeCursor("hom")?.second)
            assertNull(dao.findMatchForTextBeforeCursor("hom "))
        } finally {
            dao.clear()
        }
    }

    @Test
    @Config(
        sdk = [36],
        shadows = [ShadowLocaleManagerCompat::class, ShadowInputMethodManager2::class, ShadowInputMethodService::class]
    )
    fun setSuggestions_ignoresDictionaryCorrectionsNotTypedByUser() {
        ShadowInputMethodService.reset()
        val ime = Robolectric.setupService(LatinIME::class.java)
        val editorInfo = EditorInfo().apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        ime.onStartInput(editorInfo, false)
        val inputView = ime.onCreateInputView()
        ime.setInputView(inputView)
        KeyboardSwitcher.getInstance().loadKeyboard(editorInfo, Settings.getValues(), 0, null, null)

        val dao = VaultDao.getInstance(ime)
        val externalVisibleField = SuggestionStripView::class.java.getDeclaredField("isExternalSuggestionVisible")
            .apply { isAccessible = true }
        val stripView = inputView.findViewById<SuggestionStripView>(R.id.suggestion_strip_view)

        try {
            seedVaultCacheForTest(
                dao,
                listOf(VaultEntry(id = 304L, shortcut = "", phrase = "house 42 maple street"))
            )

            // User typed typo "houx" and dictionary suggests "house" -> must NOT show Privacy Vault pill
            ShadowInputMethodService.text = "houx"
            ShadowInputMethodService.selectionStart = 4
            ShadowInputMethodService.selectionEnd = 4
            val typedHoux = SuggestedWordInfo(
                "houx",
                "",
                0,
                SuggestedWordInfo.KIND_TYPED,
                Dictionary.DICTIONARY_USER_TYPED,
                SuggestedWordInfo.NOT_AN_INDEX,
                SuggestedWordInfo.NOT_A_CONFIDENCE
            )
            val correctionHouse = SuggestedWordInfo(
                "house",
                "",
                100,
                SuggestedWordInfo.KIND_CORRECTION,
                Dictionary.PhonyDictionary(Dictionary.TYPE_MAIN),
                SuggestedWordInfo.NOT_AN_INDEX,
                SuggestedWordInfo.NOT_A_CONFIDENCE
            )
            val typoSuggestions = SuggestedWords(
                arrayListOf(typedHoux, correctionHouse),
                null,
                typedHoux,
                false,
                true,
                false,
                SuggestedWords.INPUT_STYLE_TYPING,
                SuggestedWords.NOT_A_SEQUENCE_NUMBER
            )
            ime.setSuggestions(typoSuggestions)

            assertFalse(
                externalVisibleField.getBoolean(stripView),
                "Dictionary correction 'house' for typo 'houx' must NOT show Privacy Vault pill"
            )
        } finally {
            dao.clear()
        }
    }
}
