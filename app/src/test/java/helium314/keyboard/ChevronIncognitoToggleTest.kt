// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard

import android.app.Activity
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ImageButton
import androidx.core.content.edit
import androidx.core.view.isVisible
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.InputAttributes
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.R
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.settings.setFloatingKeyboardEnabled
import helium314.keyboard.latin.suggestions.SuggestionStripView
import helium314.keyboard.latin.utils.TempIncognitoManager
import helium314.keyboard.latin.utils.ToolbarMode
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    shadows = [ShadowInputMethodManager2::class, ShadowProximityInfo::class, ShadowLooper::class]
)
class ChevronIncognitoToggleTest {
    private lateinit var latinIME: LatinIME
    private lateinit var hostController: ActivityController<Activity>
    private lateinit var inputView: View
    private lateinit var stripView: SuggestionStripView
    private lateinit var expandKey: ImageButton

    @BeforeTest
    fun setUp() {
        ShadowToast.reset()
        latinIME = Robolectric.setupService(LatinIME::class.java)
        TempIncognitoManager.onKeyboardClosed()
        setFloatingKeyboardEnabled(latinIME, false)
        latinIME.prefs().edit {
            putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, false)
            putString(Settings.PREF_TOOLBAR_MODE, ToolbarMode.EXPANDABLE.name)
        }
        reloadSettings(EditorInfo())
        inputView = KeyboardSwitcher.getInstance().onCreateInputView(latinIME, true)
        latinIME.updateSuggestionStripView(inputView)
        // Attach inputView to a Robolectric window so View.postDelayed runs on the MainLooper
        hostController = Robolectric.buildActivity(Activity::class.java).setup()
        hostController.get().setContentView(inputView)
        stripView = inputView.findViewById(R.id.suggestion_strip_view)
        expandKey = stripView.findViewById(R.id.suggestions_strip_toolbar_key)
        advanceMainLooperShort()
    }

    @AfterTest
    fun tearDown() {
        TempIncognitoManager.onKeyboardClosed()
        setFloatingKeyboardEnabled(latinIME, false)
        latinIME.prefs().edit {
            remove(Settings.PREF_ALWAYS_INCOGNITO_MODE)
            remove(Settings.PREF_TOOLBAR_MODE)
        }
        reloadSettings(EditorInfo())
        (inputView.parent as? ViewGroup)?.removeView(inputView)
        hostController.pause().stop().destroy()
        ShadowToast.reset()
    }

    @Test
    fun longPressChevron_togglesPersistentIncognitoOnAndOffAndUpdatesIcon() {
        assertFalse(Settings.getValues().mIncognitoModeEnabled)
        assertTrue(expandKey.isVisible)
        assertTrue(expandKey.isLongClickable)
        val chevronDrawable = expandKey.drawable
        assertNotNull(chevronDrawable)

        // Normal -> long press turns Incognito ON
        assertTrue(expandKey.performLongClick())
        advanceMainLooperShort()

        assertTrue(Settings.getInstance().isAlwaysIncognitoMode)
        assertTrue(Settings.getValues().mIncognitoModeEnabled)
        assertTrue(expandKey.isVisible)
        assertTrue(expandKey.isLongClickable)
        assertNotNull(expandKey.drawable)
        assertNotEquals(chevronDrawable, expandKey.drawable)

        // Incognito ON -> long press removes Incognito and restores chevron
        assertTrue(expandKey.performLongClick())
        advanceMainLooperShort()

        assertFalse(Settings.getInstance().isAlwaysIncognitoMode)
        assertFalse(Settings.getValues().mIncognitoModeEnabled)
        assertTrue(expandKey.isVisible)
        assertTrue(expandKey.isLongClickable)
        assertEquals(chevronDrawable, expandKey.drawable)
    }

    @Test
    fun longPressIncognitoIcon_clearsActiveTempIncognitoWithoutEnablingPersistentMode() {
        // Activate 2-minute temporary incognito (advance 50ms only, do NOT fast-forward 120s)
        latinIME.onCodeInput(KeyCode.INCOGNITO_TEMP_2MIN, 0, 0, false)
        advanceMainLooperShort()

        assertTrue(TempIncognitoManager.isActive)
        assertTrue(Settings.getInstance().isAlwaysIncognitoMode)
        assertTrue(Settings.getValues().mIncognitoModeEnabled)

        // Long-pressing the incognito icon must turn incognito OFF and keep it OFF
        assertTrue(expandKey.performLongClick())
        advanceMainLooperShort()

        assertFalse(TempIncognitoManager.isActive)
        assertFalse(Settings.getInstance().isAlwaysIncognitoMode)
        assertFalse(Settings.getValues().mIncognitoModeEnabled)
    }

    @Test
    fun longPressIncognitoIcon_whenEnforcedByAppNoLearning_showsToastAndLeavesUserPrefOff() {
        val noLearningEditor = EditorInfo().apply {
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        reloadSettings(noLearningEditor)
        stripView.updateKeys()

        assertFalse(Settings.getInstance().isAlwaysIncognitoMode)
        assertFalse(TempIncognitoManager.isActive)
        assertTrue(Settings.getValues().mIncognitoModeEnabled)
        assertTrue(expandKey.isVisible)
        assertTrue(expandKey.isLongClickable)

        assertTrue(expandKey.performLongClick())
        advanceMainLooperShort()

        assertFalse(Settings.getInstance().isAlwaysIncognitoMode)
        assertTrue(Settings.getValues().mIncognitoModeEnabled)
        assertEquals(
            latinIME.getString(R.string.incognito_enforced_by_app),
            ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun nonExpandableToolbarMode_allowsLongPressRemovalOnlyWhenUserIncognitoActive() {
        latinIME.prefs().edit {
            putString(Settings.PREF_TOOLBAR_MODE, ToolbarMode.TOOLBAR_KEYS.name)
            putBoolean(Settings.PREF_ALWAYS_INCOGNITO_MODE, true)
        }
        advanceMainLooperShort()
        stripView.updateKeys()

        assertEquals(View.VISIBLE, expandKey.visibility)
        assertFalse(expandKey.isClickable)
        assertFalse(expandKey.hasOnClickListeners())
        assertTrue(expandKey.isLongClickable)

        assertTrue(expandKey.performLongClick())
        advanceMainLooperShort()

        assertFalse(Settings.getInstance().isAlwaysIncognitoMode)
        assertEquals(View.GONE, expandKey.visibility)
        assertFalse(expandKey.isLongClickable)
    }

    @Test
    fun floatingMode_interceptsChevronTouchForDragWhileDockedAllowsLongPressToggle() {
        assertTrue(expandKey.performLongClick())
        advanceMainLooperShort()
        assertTrue(Settings.getInstance().isAlwaysIncognitoMode)

        // Reset back to normal docked state
        assertTrue(expandKey.performLongClick())
        advanceMainLooperShort()
        assertFalse(Settings.getInstance().isAlwaysIncognitoMode)

        setFloatingKeyboardEnabled(latinIME, true)
        reloadSettings(EditorInfo())
        stripView.updateKeys()

        val downFloating = MotionEvent.obtain(100L, 100L, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        val cancelFloating = MotionEvent.obtain(100L, 110L, MotionEvent.ACTION_CANCEL, 10f, 10f, 0)
        try {
            assertTrue(expandKey.dispatchTouchEvent(downFloating))
            assertTrue(expandKey.dispatchTouchEvent(cancelFloating))
        } finally {
            downFloating.recycle()
            cancelFloating.recycle()
        }
        assertFalse(Settings.getInstance().isAlwaysIncognitoMode)
    }

    private fun advanceMainLooperShort() {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
    }

    private fun reloadSettings(editorInfo: EditorInfo) {
        Settings.getInstance().loadSettings(
            latinIME,
            Locale.ENGLISH,
            InputAttributes(editorInfo, false, latinIME.packageName)
        )
    }
}
