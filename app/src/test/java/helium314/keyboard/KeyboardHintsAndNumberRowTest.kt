// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard

import android.view.inputmethod.EditorInfo
import androidx.core.content.edit
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.KeyboardElement
import helium314.keyboard.keyboard.KeyboardId
import helium314.keyboard.keyboard.KeyboardLayoutSet
import helium314.keyboard.keyboard.internal.KeyboardBuilder
import helium314.keyboard.keyboard.internal.KeyboardParams
import helium314.keyboard.keyboard.internal.UniqueKeysCache
import helium314.keyboard.latin.InputAttributes
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.RichInputMethodSubtype
import helium314.keyboard.latin.common.Constants.Separators
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.POPUP_KEYS_LAYOUT
import helium314.keyboard.latin.utils.POPUP_KEYS_NUMBER
import helium314.keyboard.latin.utils.POPUP_KEYS_ORDER_DEFAULT
import helium314.keyboard.latin.utils.SubtypeUtilsAdditional
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    shadows = [ShadowInputMethodManager2::class, ShadowProximityInfo::class]
)
class KeyboardHintsAndNumberRowTest {
    private val ime = Robolectric.setupService(LatinIME::class.java)
    private val subtype = SubtypeUtilsAdditional.createEmojiCapableAdditionalSubtype(Locale.ENGLISH, "qwerty", true)

    @AfterTest
    fun tearDown() {
        ime.prefs().edit {
            remove(Settings.PREF_POPUP_KEYS_HINT_ORDER)
            remove(Settings.PREF_POPUP_KEYS_ORDER)
            remove(Settings.PREF_SHOW_NUMBER_ROW)
        }
        reloadSettings()
    }

    @Test
    fun qwertyAlphabet_wKeyCornerHintIsBackslashAndPopupPreservesSlashAndBackslash() {
        reloadSettings()
        listOf(
            KeyboardElement.ALPHABET,
            KeyboardElement.ALPHABET_MANUAL_SHIFTED,
            KeyboardElement.ALPHABET_SHIFT_LOCKED
        ).forEach { element ->
            val kb = buildKeyboard(element, numberRowEnabled = true)
            val wKey = kb.sortedKeys.firstOrNull { it.label.equals("w", ignoreCase = true) }
            assertNotNull(wKey, "Expected w key in $element")
            assertEquals("\\", wKey.hintLabel, "Expected backslash corner hint on w key in $element")
            val popupLabels = wKey.popupKeys?.mapNotNull { it.mLabel } ?: emptyList()
            assertTrue("/" in popupLabels, "Expected / in w popup keys in $element: $popupLabels")
            assertTrue("\\" in popupLabels, "Expected \\ in w popup keys in $element: $popupLabels")
        }
    }

    @Test
    fun qwertyAlphabet_wKeyCornerHintRemainsBackslashWhenSymbolsHintPrecedesOrReplacesLayout() {
        // Case 1: Symbols hint comes before layout hint
        val symbolsFirstHints = listOf(
            "symbols" + Separators.KV + true,
            POPUP_KEYS_LAYOUT + Separators.KV + true,
            POPUP_KEYS_NUMBER + Separators.KV + false
        ).joinToString(Separators.ENTRY)
        ime.prefs().edit { putString(Settings.PREF_POPUP_KEYS_HINT_ORDER, symbolsFirstHints) }
        reloadSettings()

        val kb1 = buildKeyboard(KeyboardElement.ALPHABET, numberRowEnabled = true)
        val wKey1 = kb1.sortedKeys.first { it.label == "w" }
        val eKey1 = kb1.sortedKeys.first { it.label == "e" }
        assertEquals("\\", wKey1.hintLabel)
        assertEquals("|", eKey1.hintLabel)

        // Case 2: Layout hint disabled in hint order, only symbols enabled
        val symbolsOnlyHints = listOf(
            "symbols" + Separators.KV + true,
            POPUP_KEYS_LAYOUT + Separators.KV + false
        ).joinToString(Separators.ENTRY)
        ime.prefs().edit { putString(Settings.PREF_POPUP_KEYS_HINT_ORDER, symbolsOnlyHints) }
        reloadSettings()

        val kb2 = buildKeyboard(KeyboardElement.ALPHABET, numberRowEnabled = true)
        val wKey2 = kb2.sortedKeys.first { it.label == "w" }
        assertEquals("\\", wKey2.hintLabel)

        // Case 3: Layout popups disabled in popup order (drops layout from hint order), symbols enabled
        val noLayoutOrder = POPUP_KEYS_ORDER_DEFAULT.replace(
            POPUP_KEYS_LAYOUT + Separators.KV + true,
            POPUP_KEYS_LAYOUT + Separators.KV + false
        )
        ime.prefs().edit {
            putString(Settings.PREF_POPUP_KEYS_HINT_ORDER, Defaults.PREF_POPUP_KEYS_HINT_ORDER)
            putString(Settings.PREF_POPUP_KEYS_ORDER, noLayoutOrder)
        }
        reloadSettings()

        val kb3 = buildKeyboard(KeyboardElement.ALPHABET, numberRowEnabled = true)
        val wKey3 = kb3.sortedKeys.first { it.label == "w" }
        assertEquals("\\", wKey3.hintLabel)
    }

    @Test
    fun symbolsLayout_preservesForwardSlashOnRow1Col2() {
        reloadSettings()
        val symbolsWithoutNumberRow = buildKeyboard(
            KeyboardElement.SYMBOLS,
            numberRowEnabled = false,
            numberRowInSymbols = false
        )
        val topSymbolRow = symbolsWithoutNumberRow.sortedKeys
            .filter { it.label != null }
            .groupBy { it.y }
            .toSortedMap()
            .values
            .first()
        assertEquals("/", topSymbolRow[1].label)

        val symbolsWithNumberRow = buildKeyboard(
            KeyboardElement.SYMBOLS,
            numberRowEnabled = true,
            numberRowInSymbols = true
        )
        val secondRow = symbolsWithNumberRow.sortedKeys
            .filter { it.label != null }
            .groupBy { it.y }
            .toSortedMap()
            .values
            .elementAt(1)
        assertEquals("/", secondRow[1].label)
    }

    @Test
    fun numberRow_staysDigitsAcrossNormalShiftAndCapsLockWithPopupsIntact() {
        reloadSettings()
        val expectedDigits = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
        listOf(
            KeyboardElement.ALPHABET,
            KeyboardElement.ALPHABET_AUTOMATIC_SHIFTED,
            KeyboardElement.ALPHABET_MANUAL_SHIFTED,
            KeyboardElement.ALPHABET_SHIFT_LOCKED
        ).forEach { element ->
            val kb = buildKeyboard(element, numberRowEnabled = true)
            val rowsByY = kb.sortedKeys.filter { it.label != null }.groupBy { it.y }.toSortedMap()
            val numberRowKeys = rowsByY.values.first()
            assertEquals(expectedDigits, numberRowKeys.map { it.label }, "Number row changed in $element")

            val key1Popups = numberRowKeys[0].popupKeys?.mapNotNull { it.mLabel } ?: emptyList()
            val key0Popups = numberRowKeys[9].popupKeys?.mapNotNull { it.mLabel } ?: emptyList()
            assertTrue("¹" in key1Popups && "½" in key1Popups, "Expected superscript/fraction popups on 1 in $element: $key1Popups")
            assertTrue("⁰" in key0Popups && "∅" in key0Popups, "Expected superscript/symbol popups on 0 in $element: $key0Popups")
        }
    }

    private fun reloadSettings() {
        val editorInfo = EditorInfo()
        Settings.getInstance().loadSettings(ime, Locale.ENGLISH, InputAttributes(editorInfo, false, ime.packageName))
    }

    private fun buildKeyboard(
        element: KeyboardElement,
        numberRowEnabled: Boolean,
        numberRowInSymbols: Boolean = false
    ): Keyboard {
        val layoutParams = KeyboardLayoutSet.Params().apply {
            editorInfo = EditorInfo()
            this.subtype = RichInputMethodSubtype.get(this@KeyboardHintsAndNumberRowTest.subtype)
            keyboardWidth = 1080
            keyboardHeight = 600
            this.numberRowEnabled = numberRowEnabled
            this.numberRowInSymbols = numberRowInSymbols
        }
        val id = KeyboardId(element, layoutParams)
        val builder = KeyboardBuilder(ime, KeyboardParams(UniqueKeysCache.NO_CACHE))
        builder.load(id)
        return builder.build()
    }
}
