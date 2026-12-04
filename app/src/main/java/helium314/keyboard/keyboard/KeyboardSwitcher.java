/*
 * Copyright (C) 2008 The Android Open Source Project
 * modified
 * SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
 */

package helium314.keyboard.keyboard;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AnimationUtils;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodSubtype;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import helium314.keyboard.event.Event;
import helium314.keyboard.keyboard.clipboard.ClipboardHistoryView;
import helium314.keyboard.keyboard.desktop.DesktopShortcutsView;
import helium314.keyboard.keyboard.emoji.EmojiPalettesView;
import helium314.keyboard.keyboard.internal.KeyboardState;
import helium314.keyboard.keyboard.internal.LayoutDirective;
import helium314.keyboard.keyboard.internal.ShiftMode;
import helium314.keyboard.keyboard.internal.keyboard_parser.EmojiParserKt;
import helium314.keyboard.latin.CapsMode;
import helium314.keyboard.latin.InputView;
import helium314.keyboard.latin.KeyboardWrapperView;
import helium314.keyboard.latin.LatinIME;
import helium314.keyboard.latin.R;
import helium314.keyboard.latin.RichInputMethodManager;
import helium314.keyboard.latin.RichInputMethodSubtype;
import helium314.keyboard.latin.settings.Settings;
import helium314.keyboard.latin.settings.SettingsKt;
import helium314.keyboard.latin.settings.SettingsValues;
import helium314.keyboard.latin.suggestions.SuggestionStripView;
import helium314.keyboard.latin.utils.CapsModeUtils;
import helium314.keyboard.latin.utils.DeviceProtectedUtils;
import helium314.keyboard.latin.utils.FloatingKeyboardUtils;
import helium314.keyboard.latin.utils.FoldableUtils;
import helium314.keyboard.latin.utils.KtxKt;
import helium314.keyboard.latin.utils.LanguageOnSpacebarUtils;
import helium314.keyboard.latin.utils.Log;
import helium314.keyboard.latin.utils.RecapitalizeMode;
import helium314.keyboard.latin.utils.ResourceUtils;
import helium314.keyboard.latin.utils.ScriptUtils;
import helium314.keyboard.latin.utils.SubtypeUtilsAdditional;
import helium314.keyboard.latin.utils.ToolbarMode;
import helium314.keyboard.latin.voice.VoiceInputView;
import helium314.keyboard.security.BiometricAuthTrampolineActivity;
import helium314.keyboard.security.PatternUnlockView;
import helium314.keyboard.security.VaultSessionManager;
import helium314.keyboard.security.vault.data.VaultEntryEntity;
import helium314.keyboard.security.vault.ui.ChosenEntryView;
import helium314.keyboard.security.vault.ui.SecurityVaultExplorerView;

public final class KeyboardSwitcher implements KeyboardState.SwitchActions {
    private static final String TAG = KeyboardSwitcher.class.getSimpleName();

    private InputView mCurrentInputView;
    private KeyboardWrapperView mKeyboardViewWrapper;
    private View mMainKeyboardFrame;
    private MainKeyboardView mKeyboardView;
    private EmojiPalettesView mEmojiPalettesView;
    private View mEmojiTabStripView;
    private LinearLayout mClipboardStripView;
    private HorizontalScrollView mClipboardStripScrollView;
    private LinearLayout mDesktopShortcutsStripView;
    private HorizontalScrollView mDesktopShortcutsStripScrollView;
    private LinearLayout mVoicePreviewStrip;
    private LinearLayout mPatternUnlockStrip;
    private SuggestionStripView mSuggestionStripView;
    private FrameLayout mStripContainer;
    private ClipboardHistoryView mClipboardHistoryView;
    private DesktopShortcutsView mDesktopShortcutsView;
    private PatternUnlockView mPatternUnlockView;
    private SecurityVaultExplorerView mSecurityVaultExplorerView;
    private ChosenEntryView mChosenEntryView;
    private VoiceInputView mVoiceInputView;
    private TextView mFakeToastView;
    private ImageView mBackgroundGatheringIndicator;
    private LatinIME mLatinIME;
    private RichInputMethodManager mRichImm;
    private boolean mIsHardwareAcceleratedDrawingEnabled;

    private KeyboardState mState;

    private KeyboardLayoutSet mKeyboardLayoutSet;

    private KeyboardTheme mKeyboardTheme;
    private Context mThemeContext;
    private int mCurrentUiMode;
    private int mCurrentOrientation;
    private int mCurrentDpi;
    private boolean mThemeNeedsReload;
    private boolean mPendingVoiceLaunch = false;
    private boolean mPendingPromptLaunch = false;
    private boolean mIsFloatingModalActive = false;
    private boolean mIsLoadingKeyboard = false;

    public boolean isFloatingModalActive() {
        return mIsFloatingModalActive;
    }

    public void setFloatingModalActive(boolean active) {
        setFloatingModalActiveInternal(active, true);
    }

    private void setFloatingModalActiveInternal(final boolean active, final boolean reload) {
        if (mIsFloatingModalActive == active) {
            return;
        }
        mIsFloatingModalActive = active;
        if (mThemeContext != null) {
            final SettingsValues current = Settings.getValues();
            Settings.getInstance().loadSettings(mThemeContext, current.mLocale, current.mInputAttributes);
        }
        if (mCurrentInputView != null) {
            KtxKt.updateSoftInputWindowLayoutParameters(mLatinIME, mCurrentInputView);
            if (active) {
                FloatingKeyboardUtils.setFloating(mCurrentInputView);
            } else if (!Settings.getValues().mIsHalfBoard) {
                FloatingKeyboardUtils.disableFloating(mCurrentInputView);
            }
        }
        setBackgroundGatheringIndicatorPosition();
        if (reload && !mIsLoadingKeyboard) {
            reloadKeyboard();
        }
    }

    public void toggleFloatingModal() {
        setFloatingModalActive(!mIsFloatingModalActive);
    }

    public void closeFloatingModal() {
        if (mIsFloatingModalActive) {
            setFloatingModalActiveInternal(false, true);
        }
    }

    public void setPendingVoiceLaunch(boolean pending) {
        mPendingVoiceLaunch = pending;
    }

    public boolean isPendingVoiceLaunch() {
        return mPendingVoiceLaunch;
    }

    public void setPendingPromptLaunch(boolean pending) {
        mPendingPromptLaunch = pending;
    }

    public boolean isPendingPromptLaunch() {
        return mPendingPromptLaunch;
    }

    @SuppressLint("StaticFieldLeak") // this is a keyboard, we want to keep it alive in background
    private static final KeyboardSwitcher sInstance = new KeyboardSwitcher();

    public static KeyboardSwitcher getInstance() {
        return sInstance;
    }

    private KeyboardSwitcher() {
        // Intentional empty constructor for singleton.
    }

    public static void init(final LatinIME latinIme) {
        sInstance.initInternal(latinIme);
    }

    private void initInternal(final LatinIME latinIme) {
        mLatinIME = latinIme;
        mRichImm = RichInputMethodManager.getInstance();
        mState = new KeyboardState(this);
        mIsHardwareAcceleratedDrawingEnabled = mLatinIME.enableHardwareAcceleration();
    }

    public void updateKeyboardTheme(@NonNull Context displayContext) {
        final boolean themeUpdated = updateKeyboardThemeAndContextThemeWrapper(
                displayContext, KeyboardTheme.getKeyboardTheme(displayContext));
        if (themeUpdated) {
            Settings settings = Settings.getInstance();
            settings.loadSettings(displayContext, settings.getCurrent().mLocale, settings.getCurrent().mInputAttributes);
            if (mKeyboardView != null)
                mLatinIME.setInputView(onCreateInputView(displayContext, mIsHardwareAcceleratedDrawingEnabled));
        } else if (mCurrentInputView != null && mLatinIME.hasSuggestionStripView()
                    == (Settings.getValues().mToolbarMode == ToolbarMode.HIDDEN || mLatinIME.isEmojiSearch())) {
            mLatinIME.updateSuggestionStripView(mCurrentInputView);
        }
    }

    private boolean updateKeyboardThemeAndContextThemeWrapper(final Context context, final KeyboardTheme keyboardTheme) {
        final Resources res = context.getResources();
        if (mThemeNeedsReload
                || mThemeContext == null
                || !keyboardTheme.equals(mKeyboardTheme)
                || mCurrentDpi != res.getDisplayMetrics().densityDpi
                || mCurrentOrientation != res.getConfiguration().orientation
                || (mCurrentUiMode & Configuration.UI_MODE_NIGHT_MASK) != (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                || !mThemeContext.getResources().equals(res)
                || Settings.getValues().mColors.haveColorsChanged(context)) {
            mThemeNeedsReload = false;
            mKeyboardTheme = keyboardTheme;
            mThemeContext = new ContextThemeWrapper(context, keyboardTheme.mStyleId);
            mCurrentUiMode = res.getConfiguration().uiMode;
            mCurrentOrientation = res.getConfiguration().orientation;
            mCurrentDpi = res.getDisplayMetrics().densityDpi;
            KeyboardLayoutSet.Companion.onKeyboardThemeChanged();
            return true;
        }
        return false;
    }

    public void loadKeyboard(final EditorInfo editorInfo, final SettingsValues settingsValues,
            final int currentAutoCapsState, @Nullable final RecapitalizeMode currentRecapitalizeState,
            KeyboardLayoutSet.InternalAction internalAction) {
        final KeyboardLayoutSet.Builder builder = new KeyboardLayoutSet.Builder(
                mThemeContext, editorInfo);
        final int keyboardWidth = ResourceUtils.getKeyboardWidth(mThemeContext, settingsValues);
        final int keyboardHeight = ResourceUtils.getKeyboardHeight(mThemeContext.getResources(), settingsValues);
        mKeyboardLayoutSet = builder.setKeyboardGeometry(keyboardWidth, keyboardHeight)
                .setSubtype(mRichImm.getCurrentSubtype())
                .setVoiceInputKeyEnabled(settingsValues.mShowsVoiceInputKey)
                .setNumberRowEnabled(settingsValues.mShowsNumberRow)
                .setNumberRowInSymbolsEnabled(settingsValues.mShowsNumberRowInSymbols)
                .setLanguageSwitchKeyEnabled(settingsValues.isLanguageSwitchKeyEnabled())
                .setEmojiKeyEnabled(settingsValues.mShowsEmojiKey)
                .setSplitLayoutEnabled(settingsValues.mIsSplitKeyboardEnabled)
                .setOneHandedModeEnabled(settingsValues.mOneHandedModeEnabled)
                .setInternalAction(internalAction)
                .build();
        mIsLoadingKeyboard = true;
        try {
            mState.onLoadKeyboard(currentAutoCapsState, currentRecapitalizeState, settingsValues.mOneHandedModeEnabled);
        } catch (KeyboardLayoutSet.Companion.KeyboardLayoutSetException e) {
            Log.e(TAG, "loading keyboard failed: " + e.getKeyboardId(), e.getCause());
            try {
                final InputMethodSubtype defaults = SubtypeUtilsAdditional.INSTANCE.createDefaultSubtype(mRichImm.getCurrentSubtypeLocale());
                mKeyboardLayoutSet = builder.setKeyboardGeometry(keyboardWidth, keyboardHeight)
                        .setSubtype(RichInputMethodSubtype.Companion.get(defaults))
                        .setNumberRowEnabled(settingsValues.mShowsNumberRow)
                        .setNumberRowInSymbolsEnabled(settingsValues.mShowsNumberRowInSymbols)
                        .setLanguageSwitchKeyEnabled(settingsValues.isLanguageSwitchKeyEnabled())
                        .setEmojiKeyEnabled(settingsValues.mShowsEmojiKey)
                        .build();
                mState.onLoadKeyboard(currentAutoCapsState, currentRecapitalizeState, false);
                showToast("error loading the keyboard, falling back to defaults", false);
            } catch (KeyboardLayoutSet.Companion.KeyboardLayoutSetException e2) {
                Log.e(TAG, "even fallback to defaults failed: " + e2.getKeyboardId(), e2.getCause());
            }
        } finally {
            mIsLoadingKeyboard = false;
        }
    }

    public void saveKeyboardState() {
        if (getKeyboard() != null || isShowingEmojiPalettes() || isShowingClipboardHistory()) {
            mState.onSaveKeyboardState();
        }
    }

    public void onHideWindow() {
        if (mKeyboardView != null) {
            mKeyboardView.onHideWindow();
        }
    }

    private void setKeyboard(final KeyboardElement keyboardElement, @NonNull final KeyboardSwitchState toggleState) {
        // with a hardware keyboard we might get here without ever calling onCreateInputView, so don't crash
        if (mKeyboardView == null) return;

        // Make {@link MainKeyboardView} visible and hide {@link EmojiPalettesView}.
        final SettingsValues currentSettingsValues = Settings.getValues();
        setMainKeyboardFrame(currentSettingsValues, toggleState);
        // TODO: pass this object to setKeyboard instead of getting the current values.
        final MainKeyboardView keyboardView = mKeyboardView;
        final Keyboard oldKeyboard = keyboardView.getKeyboard();
        final Keyboard newKeyboard = mKeyboardLayoutSet.getKeyboard(keyboardElement);
        keyboardView.setKeyboard(newKeyboard);
        mCurrentInputView.setKeyboardTopPadding(newKeyboard.mTopPadding);
        keyboardView.setKeyPreviewPopupEnabled(currentSettingsValues.mKeyPreviewPopupOn);
        keyboardView.updateShortcutKey(mRichImm.isShortcutImeReady());
        final boolean subtypeChanged = (oldKeyboard == null) || !newKeyboard.mId.getSubtype().equals(oldKeyboard.mId.getSubtype());
        final int languageOnSpacebarFormatType = LanguageOnSpacebarUtils.getLanguageOnSpacebarFormatType(newKeyboard.mId.getSubtype());
        final boolean hasMultipleEnabledIMEsOrSubtypes = mRichImm.hasMultipleEnabledIMEsOrSubtypes(true);
        keyboardView.startDisplayLanguageOnSpacebar(subtypeChanged, languageOnSpacebarFormatType, hasMultipleEnabledIMEsOrSubtypes);

        if (currentSettingsValues.needsToLookupSuggestions()
                                    && (currentSettingsValues.mInlineEmojiSearch || currentSettingsValues.mSuggestEmojis)) {
            EmojiParserKt.loadEmojiDefaultVersionsAndPopupSpecs(mThemeContext);
        }
    }

    @Nullable public Keyboard getKeyboard() {
        if (mKeyboardView != null) {
            return mKeyboardView.getKeyboard();
        }
        return null;
    }

    // TODO: Remove this method. Come up with a more comprehensive way to reset the keyboard layout
    // when a keyboard layout set doesn't get reloaded in LatinIME.onStartInputViewInternal().
    public void resetKeyboardStateToAlphabet(final int currentAutoCapsState,
            @Nullable final RecapitalizeMode currentRecapitalizeState) {
        mState.onResetKeyboardStateToAlphabet(currentAutoCapsState, currentRecapitalizeState);
    }

    public void onPressKey(int code, int pointerCount, int currentAutoCapsState,
            @Nullable RecapitalizeMode currentRecapitalizeState) {
        mState.onPressKey(code, pointerCount, currentAutoCapsState, currentRecapitalizeState);
    }

    public void onReleaseKey(final int code, final boolean withSliding,
            final int currentAutoCapsState, @Nullable final RecapitalizeMode currentRecapitalizeState) {
        mState.onReleaseKey(code, withSliding, currentAutoCapsState, currentRecapitalizeState);
    }

    public void onFinishSlidingInput(final int currentAutoCapsState,
            @Nullable final RecapitalizeMode currentRecapitalizeState) {
        mState.onFinishSlidingInput(currentAutoCapsState, currentRecapitalizeState);
    }

    // Implements {@link KeyboardState.SwitchActions}.
    @Override
    public void setAlphabetKeyboard(@NonNull ShiftMode shiftMode) {
        if (isShowingVoiceInput() || (mVoiceInputView != null && mVoiceInputView.isVoiceActive())) {
            if (DEBUG_ACTION) {
                Log.d(TAG, "setAlphabetKeyboard ignored while voice input is active");
            }
            return;
        }
        if (DEBUG_ACTION) {
            Log.d(TAG, "setAlphabetKeyboard");
        }
        setKeyboard(shiftMode.element, KeyboardSwitchState.OTHER);
    }

    public void closeSecondaryKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "closeSecondaryKeyboard");
        }
        if (mPatternUnlockView != null && mPatternUnlockView.isShowingPattern()) {
            mPatternUnlockView.dismissAndNotifyCancel();
        }
        PointerTracker.setKeyboardActionListener(mLatinIME.mKeyboardActionListener);
        setAlphabetKeyboard(ShiftMode.UNSHIFT);
    }

    public void closeVoiceInput() {
        closeVoiceInput("unspecified");
    }

    public void closeVoiceInput(@NonNull final String reason) {
        if (mVoiceInputView != null) {
            mVoiceInputView.stopVoiceInput(reason);
            mVoiceInputView.setVisibility(View.GONE);
        }
        if (mVoicePreviewStrip != null) {
            mVoicePreviewStrip.setVisibility(View.GONE);
        }
        closeSecondaryKeyboard();
    }

    // Implements {@link KeyboardState.SwitchActions}.
    @Override
    public void setSymbolsKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setSymbolsKeyboard");
        }
        setKeyboard(KeyboardElement.SYMBOLS, KeyboardSwitchState.OTHER);
    }

    // Implements {@link KeyboardState.SwitchActions}.
    @Override
    public void setSymbolsShiftedKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setSymbolsShiftedKeyboard");
        }
        setKeyboard(KeyboardElement.SYMBOLS_SHIFTED, KeyboardSwitchState.SYMBOLS_SHIFTED);
    }

    public boolean isImeSuppressedByHardwareKeyboard(
            @NonNull final SettingsValues settingsValues,
            @NonNull final KeyboardSwitchState toggleState) {
        return settingsValues.mHasHardwareKeyboard && toggleState == KeyboardSwitchState.HIDDEN;
    }

    private void setMainKeyboardFrame(
            @NonNull final SettingsValues settingsValues,
            @NonNull final KeyboardSwitchState toggleState) {
        final int visibility = isImeSuppressedByHardwareKeyboard(settingsValues, toggleState) ? View.GONE : View.VISIBLE;
        final int stripVisibility = mLatinIME.hasSuggestionStripView()? View.VISIBLE : View.GONE;
        mStripContainer.setVisibility(stripVisibility);
        PointerTracker.switchTo(mKeyboardView);
        PointerTracker.setKeyboardActionListener(mLatinIME.mKeyboardActionListener);
        mKeyboardView.setVisibility(visibility);
        // The visibility of {@link #mKeyboardView} must be aligned with {@link #MainKeyboardFrame}.
        // @see #getVisibleKeyboardView() and
        // @see LatinIME#onComputeInset(android.inputmethodservice.InputMethodService.Insets)
        mMainKeyboardFrame.setVisibility(visibility);
        mKeyboardViewWrapper.setVisibility(Settings.getInstance().readShowToolbarOnly() ? View.GONE : View.VISIBLE);
        if (mEmojiPalettesView != null && mEmojiPalettesView.getVisibility() == View.VISIBLE) {
            mEmojiPalettesView.setVisibility(View.GONE);
            mEmojiPalettesView.stopEmojiPalettes();
        }
        if (mEmojiTabStripView != null && mEmojiTabStripView.getVisibility() == View.VISIBLE) {
            mEmojiTabStripView.setVisibility(View.GONE);
        }
        if (mClipboardStripScrollView != null && mClipboardStripScrollView.getVisibility() == View.VISIBLE) {
            mClipboardStripScrollView.setVisibility(View.GONE);
        }
        mSuggestionStripView.setVisibility(stripVisibility);
        if (mClipboardHistoryView != null && mClipboardHistoryView.getVisibility() == View.VISIBLE) {
            mClipboardHistoryView.setVisibility(View.GONE);
            mClipboardHistoryView.stopClipboardHistory();
        }
        if (mDesktopShortcutsView != null && mDesktopShortcutsView.getVisibility() == View.VISIBLE) {
            mDesktopShortcutsView.setVisibility(View.GONE);
            mDesktopShortcutsView.stopDesktopShortcuts();
        }
        if (mDesktopShortcutsStripScrollView != null && mDesktopShortcutsStripScrollView.getVisibility() == View.VISIBLE) {
            mDesktopShortcutsStripScrollView.setVisibility(View.GONE);
        }
        if (mVoicePreviewStrip != null && mVoicePreviewStrip.getVisibility() == View.VISIBLE) {
            mVoicePreviewStrip.setVisibility(View.GONE);
        }
        if (mPatternUnlockStrip != null && mPatternUnlockStrip.getVisibility() == View.VISIBLE) {
            mPatternUnlockStrip.setVisibility(View.GONE);
        }
        if (mPatternUnlockView != null && mPatternUnlockView.getVisibility() == View.VISIBLE) {
            mPatternUnlockView.setVisibility(View.GONE);
            mPatternUnlockView.stopPatternUnlock();
        }
        if (mVoiceInputView != null && (mVoiceInputView.getVisibility() == View.VISIBLE || mVoiceInputView.isVoiceActive())) {
            mVoiceInputView.setVisibility(View.GONE);
            mVoiceInputView.stopVoiceInput("switch_to_main");
        }
        if (mSecurityVaultExplorerView != null && mSecurityVaultExplorerView.getVisibility() == View.VISIBLE) {
            mSecurityVaultExplorerView.setVisibility(View.GONE);
            mSecurityVaultExplorerView.stopExplorer();
        }
        if (mChosenEntryView != null && mChosenEntryView.getVisibility() == View.VISIBLE) {
            mChosenEntryView.setVisibility(View.GONE);
            mChosenEntryView.stopChosenEntry();
        }
        if (settingsValues.mLiteMode) {
            enforceLiteModeSingleModal(null);
        }
        syncImeSecureFlag();
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private <T extends View> T inflateOptionalModal(final int layoutResId) {
        if (mKeyboardViewWrapper == null || mThemeContext == null) {
            return null;
        }
        final View view = LayoutInflater.from(mThemeContext).inflate(layoutResId, mKeyboardViewWrapper, false);
        final int clipboardIndex = mKeyboardViewWrapper.indexOfChild(mClipboardHistoryView);
        if (clipboardIndex >= 0) {
            mKeyboardViewWrapper.addView(view, clipboardIndex + 1);
        } else {
            mKeyboardViewWrapper.addView(view);
        }
        return (T) view;
    }

    private void detachOptionalModal(@Nullable final View modalView) {
        if (modalView == null) {
            return;
        }
        if (modalView.getParent() instanceof ViewGroup parent) {
            parent.removeView(modalView);
        }
    }

    private void enforceLiteModeSingleModal(@Nullable final View activeModalView) {
        if (!Settings.getValues().mLiteMode) {
            return;
        }
        if (activeModalView != mEmojiPalettesView && mEmojiPalettesView != null) {
            mEmojiPalettesView.stopEmojiPalettes();
            mEmojiPalettesView.clearKeyboardCache();
            mEmojiPalettesView.setVisibility(View.GONE);
            detachOptionalModal(mEmojiPalettesView);
            mEmojiPalettesView = null;
        }
        if (activeModalView != mClipboardHistoryView && mClipboardHistoryView != null && mClipboardHistoryView.getVisibility() == View.VISIBLE) {
            mClipboardHistoryView.stopClipboardHistory();
            mClipboardHistoryView.setVisibility(View.GONE);
        }
        if (activeModalView != mDesktopShortcutsView && mDesktopShortcutsView != null) {
            mDesktopShortcutsView.stopDesktopShortcuts();
            mDesktopShortcutsView.setVisibility(View.GONE);
            detachOptionalModal(mDesktopShortcutsView);
            mDesktopShortcutsView = null;
        }
        if (activeModalView != mPatternUnlockView && mPatternUnlockView != null) {
            mPatternUnlockView.stopPatternUnlock();
            mPatternUnlockView.setVisibility(View.GONE);
            detachOptionalModal(mPatternUnlockView);
            mPatternUnlockView = null;
        }
        if (activeModalView != mVoiceInputView && mVoiceInputView != null) {
            if (mVoiceInputView.isVoiceActive()) {
                mVoiceInputView.stopVoiceInput("lite_mode_single_modal");
            }
            mVoiceInputView.setVisibility(View.GONE);
            detachOptionalModal(mVoiceInputView);
            mVoiceInputView = null;
        }
        if (activeModalView != mSecurityVaultExplorerView && mSecurityVaultExplorerView != null) {
            mSecurityVaultExplorerView.stopExplorer();
            mSecurityVaultExplorerView.setVisibility(View.GONE);
            detachOptionalModal(mSecurityVaultExplorerView);
            mSecurityVaultExplorerView = null;
        }
        if (activeModalView != mChosenEntryView && mChosenEntryView != null) {
            mChosenEntryView.stopChosenEntry();
            mChosenEntryView.setVisibility(View.GONE);
            detachOptionalModal(mChosenEntryView);
            mChosenEntryView = null;
        }
    }

    // Implements {@link KeyboardState.SwitchActions}.
    @Override
    public void setEmojiKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setEmojiKeyboard");
        }
        mMainKeyboardFrame.setVisibility(View.VISIBLE);
        // The visibility of {@link #mKeyboardView} must be aligned with {@link #MainKeyboardFrame}.
        // @see #getVisibleKeyboardView() and
        // @see LatinIME#onComputeInset(android.inputmethodservice.InputMethodService.Insets)
        mKeyboardView.setVisibility(View.GONE);
        mSuggestionStripView.setVisibility(View.GONE);
        mStripContainer.setVisibility(getSecondaryStripVisibility());
        mClipboardStripScrollView.setVisibility(View.GONE);
        if (mDesktopShortcutsStripScrollView != null) {
            mDesktopShortcutsStripScrollView.setVisibility(View.GONE);
        }
        if (mVoicePreviewStrip != null) {
            mVoicePreviewStrip.setVisibility(View.GONE);
        }
        if (mPatternUnlockStrip != null) {
            mPatternUnlockStrip.setVisibility(View.GONE);
        }
        mEmojiTabStripView.setVisibility(View.VISIBLE);
        mClipboardHistoryView.setVisibility(View.GONE);
        mClipboardHistoryView.stopClipboardHistory();
        if (mDesktopShortcutsView != null) {
            mDesktopShortcutsView.setVisibility(View.GONE);
            mDesktopShortcutsView.stopDesktopShortcuts();
        }
        if (mPatternUnlockView != null) {
            mPatternUnlockView.setVisibility(View.GONE);
            mPatternUnlockView.stopPatternUnlock();
        }
        if (mVoiceInputView != null && (mVoiceInputView.getVisibility() == View.VISIBLE || mVoiceInputView.isVoiceActive())) {
            mVoiceInputView.setVisibility(View.GONE);
            mVoiceInputView.stopVoiceInput("switch_to_emoji");
        }
        if (mEmojiPalettesView == null) {
            mEmojiPalettesView = inflateOptionalModal(R.layout.emoji_palettes_view);
            if (mEmojiPalettesView != null) {
                mEmojiPalettesView.setHardwareAcceleratedDrawingEnabled(mIsHardwareAcceleratedDrawingEnabled);
                mEmojiPalettesView.setKeyboardActionListener(mLatinIME.mKeyboardActionListener);
            }
        }
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.startEmojiPalettes(mKeyboardView.getKeyVisualAttribute(),
                    mLatinIME.getCurrentInputEditorInfo(), mLatinIME.mKeyboardActionListener);
            mEmojiPalettesView.setVisibility(View.VISIBLE);
            enforceLiteModeSingleModal(mEmojiPalettesView);
        }
        syncImeSecureFlag();
    }

    // Implements {@link KeyboardState.SwitchActions}.
    @Override
    public void setClipboardKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setClipboardKeyboard");
        }
        mMainKeyboardFrame.setVisibility(View.VISIBLE);
        // The visibility of {@link #mKeyboardView} must be aligned with {@link #MainKeyboardFrame}.
        // @see #getVisibleKeyboardView() and
        // @see LatinIME#onComputeInset(android.inputmethodservice.InputMethodService.Insets)
        mKeyboardView.setVisibility(View.GONE);
        mEmojiTabStripView.setVisibility(View.GONE);
        mSuggestionStripView.setVisibility(View.GONE);
        mStripContainer.setVisibility(getSecondaryStripVisibility());
        if (mDesktopShortcutsStripScrollView != null) {
            mDesktopShortcutsStripScrollView.setVisibility(View.GONE);
        }
        if (mVoicePreviewStrip != null) {
            mVoicePreviewStrip.setVisibility(View.GONE);
        }
        if (mPatternUnlockStrip != null) {
            mPatternUnlockStrip.setVisibility(View.GONE);
        }
        mClipboardStripScrollView.post(() -> mClipboardStripScrollView.fullScroll(HorizontalScrollView.FOCUS_RIGHT));
        mClipboardStripScrollView.setVisibility(View.VISIBLE);
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.setVisibility(View.GONE);
        }
        mClipboardHistoryView.startClipboardHistory(mLatinIME.getClipboardHistoryManager(), mKeyboardView.getKeyVisualAttribute(),
                mLatinIME.getCurrentInputEditorInfo(), mLatinIME.mKeyboardActionListener);
        mClipboardHistoryView.setVisibility(View.VISIBLE);
        if (mDesktopShortcutsView != null) {
            mDesktopShortcutsView.setVisibility(View.GONE);
            mDesktopShortcutsView.stopDesktopShortcuts();
        }
        if (mPatternUnlockView != null) {
            mPatternUnlockView.setVisibility(View.GONE);
            mPatternUnlockView.stopPatternUnlock();
        }
        if (mVoiceInputView != null && (mVoiceInputView.getVisibility() == View.VISIBLE || mVoiceInputView.isVoiceActive())) {
            mVoiceInputView.setVisibility(View.GONE);
            mVoiceInputView.stopVoiceInput("switch_to_clipboard");
        }
        enforceLiteModeSingleModal(mClipboardHistoryView);
        syncImeSecureFlag();
    }

    @Override
    public void setPromptKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setPromptKeyboard");
        }
        mMainKeyboardFrame.setVisibility(View.VISIBLE);
        mKeyboardView.setVisibility(View.GONE);
        mEmojiTabStripView.setVisibility(View.GONE);
        mSuggestionStripView.setVisibility(View.GONE);
        mStripContainer.setVisibility(getSecondaryStripVisibility());
        if (mDesktopShortcutsStripScrollView != null) {
            mDesktopShortcutsStripScrollView.setVisibility(View.GONE);
        }
        if (mVoicePreviewStrip != null) {
            mVoicePreviewStrip.setVisibility(View.GONE);
        }
        if (mPatternUnlockStrip != null) {
            mPatternUnlockStrip.setVisibility(View.GONE);
        }
        mClipboardStripScrollView.post(() -> mClipboardStripScrollView.fullScroll(HorizontalScrollView.FOCUS_RIGHT));
        mClipboardStripScrollView.setVisibility(View.VISIBLE);
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.setVisibility(View.GONE);
        }
        if (mDesktopShortcutsView != null) {
            mDesktopShortcutsView.setVisibility(View.GONE);
            mDesktopShortcutsView.stopDesktopShortcuts();
        }
        if (mVoiceInputView != null && (mVoiceInputView.getVisibility() == View.VISIBLE || mVoiceInputView.isVoiceActive())) {
            mVoiceInputView.setVisibility(View.GONE);
            mVoiceInputView.stopVoiceInput("switch_to_prompt");
        }
        if (mClipboardHistoryView != null) {
            mClipboardHistoryView.startPromptHistory(
                    mLatinIME.mKeyboardActionListener,
                    mKeyboardView.getKeyVisualAttribute(),
                    mLatinIME.getCurrentInputEditorInfo(),
                    promptText -> {
                        mLatinIME.onTextInput(promptText);
                        return kotlin.Unit.INSTANCE;
                    }
            );
            mClipboardHistoryView.setVisibility(View.VISIBLE);
        }
        enforceLiteModeSingleModal(mClipboardHistoryView);
        syncImeSecureFlag();
    }

    @Override
    public void setDesktopShortcutsKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setDesktopShortcutsKeyboard");
        }
        mMainKeyboardFrame.setVisibility(View.VISIBLE);
        mKeyboardView.setVisibility(View.GONE);
        mEmojiTabStripView.setVisibility(View.GONE);
        mSuggestionStripView.setVisibility(View.GONE);
        mStripContainer.setVisibility(getSecondaryStripVisibility());
        mClipboardStripScrollView.setVisibility(View.GONE);
        if (mVoicePreviewStrip != null) {
            mVoicePreviewStrip.setVisibility(View.GONE);
        }
        if (mPatternUnlockStrip != null) {
            mPatternUnlockStrip.setVisibility(View.GONE);
        }
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.setVisibility(View.GONE);
        }
        mClipboardHistoryView.setVisibility(View.GONE);
        mClipboardHistoryView.stopClipboardHistory();
        if (mPatternUnlockView != null) {
            mPatternUnlockView.stopPatternUnlock();
            mPatternUnlockView.setVisibility(View.GONE);
        }
        if (mVoiceInputView != null && (mVoiceInputView.getVisibility() == View.VISIBLE || mVoiceInputView.isVoiceActive())) {
            mVoiceInputView.setVisibility(View.GONE);
            mVoiceInputView.stopVoiceInput("switch_to_shortcuts");
        }
        if (mDesktopShortcutsStripScrollView != null) {
            mDesktopShortcutsStripScrollView.post(() -> mDesktopShortcutsStripScrollView.fullScroll(HorizontalScrollView.FOCUS_RIGHT));
            mDesktopShortcutsStripScrollView.setVisibility(View.VISIBLE);
        }
        if (mDesktopShortcutsView == null) {
            mDesktopShortcutsView = inflateOptionalModal(R.layout.desktop_shortcuts_view);
        }
        if (mDesktopShortcutsView != null) {
            mLatinIME.flushComposingTextForDesktopShortcuts();
            mDesktopShortcutsView.startDesktopShortcuts(
                    mLatinIME.mKeyboardActionListener,
                    mKeyboardView.getKeyVisualAttribute(),
                    mLatinIME.getCurrentInputEditorInfo(),
                    mLatinIME::getCurrentInputConnection,
                    mLatinIME::getCurrentInputEditorInfo,
                    mLatinIME::flushComposingTextForDesktopShortcuts
            );
            mDesktopShortcutsView.setVisibility(View.VISIBLE);
            enforceLiteModeSingleModal(mDesktopShortcutsView);
        }
        syncImeSecureFlag();
    }

    @Override
    public void setNumpadKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setNumpadKeyboard");
        }
        setKeyboard(KeyboardElement.NUMPAD, KeyboardSwitchState.OTHER);
    }

    @Override
    public void setDpadKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setDpadKeyboard");
        }
        setKeyboard(KeyboardElement.DPAD, KeyboardSwitchState.OTHER);
    }

    @Override
    public void toggleLayout(@NonNull LayoutDirective.Utility layout, int autoCapsFlags, @Nullable RecapitalizeMode recapitalizeMode) {
        mState.toggleLayout(layout, autoCapsFlags, recapitalizeMode);
    }

    @Override
    public void onLongPressAlphaSymbolForNumpad() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "onLongPressAlphaSymbol");
        }
        showSecurityVaultExplorerWithAuth();
    }

    public void showSecurityVaultExplorerWithAuth() {
        if (!VaultSessionManager.INSTANCE.isPatternSet(mLatinIME)) {
            showFakeToast("Set up Pattern in Settings > Security", 2000);
            return;
        }
        if (VaultSessionManager.INSTANCE.isSecuritySessionValid()) {
            setSecurityVaultExplorerKeyboard();
            return;
        }
        final VaultSessionManager.UnlockMethod primaryMethod = VaultSessionManager.INSTANCE.getPrimaryUnlockMethod(mLatinIME);
        final Runnable onUnlock = () -> {
            VaultSessionManager.INSTANCE.startSecuritySession(mLatinIME);
            setSecurityVaultExplorerKeyboard();
        };

        if (primaryMethod == VaultSessionManager.UnlockMethod.BIOMETRIC ||
            primaryMethod == VaultSessionManager.UnlockMethod.DEVICE_PIN) {
            final String mode = primaryMethod == VaultSessionManager.UnlockMethod.DEVICE_PIN
                ? BiometricAuthTrampolineActivity.MODE_DEVICE_PIN
                : BiometricAuthTrampolineActivity.MODE_BIOMETRIC;
            BiometricAuthTrampolineActivity.Companion.launch(
                mLatinIME,
                mode,
                BiometricAuthTrampolineActivity.VAULT_SECURITY,
                (success, isBackupRequested) -> {
                    if (success) {
                        onUnlock.run();
                    } else if (isBackupRequested) {
                        // Fall back to backup unlock method (Pattern or Device PIN)
                        final VaultSessionManager.UnlockMethod backupMethod = VaultSessionManager.INSTANCE.getBackupUnlockMethod(mLatinIME);
                        if (backupMethod == VaultSessionManager.UnlockMethod.DEVICE_PIN && primaryMethod != VaultSessionManager.UnlockMethod.DEVICE_PIN) {
                            BiometricAuthTrampolineActivity.Companion.launch(
                                mLatinIME,
                                BiometricAuthTrampolineActivity.MODE_DEVICE_PIN,
                                BiometricAuthTrampolineActivity.VAULT_SECURITY,
                                (pinSuccess, pinBackup) -> {
                                    if (pinSuccess) {
                                        onUnlock.run();
                                    } else {
                                        triggerPatternFallback(onUnlock);
                                    }
                                    return kotlin.Unit.INSTANCE;
                                }
                            );
                        } else {
                            triggerPatternFallback(onUnlock);
                        }
                    }
                    return kotlin.Unit.INSTANCE;
                }
            );
            return;
        }

        triggerPatternFallback(onUnlock);
    }

    private void triggerPatternFallback(Runnable onUnlock) {
        final boolean isStealth = DeviceProtectedUtils.getSharedPreferences(mLatinIME)
                .getBoolean("pref_vault_stealth_gatekeeper", true);
        showPatternUnlockView(onUnlock, isStealth);
    }

    public void showStealthPatternUnlock(@NonNull final Runnable onUnlockSuccess, @Nullable final Runnable onCancel) {
        showStealthPatternUnlock(onUnlockSuccess, onCancel, false);
    }

    public void showStealthPatternUnlock(@NonNull final Runnable onUnlockSuccess, @Nullable final Runnable onCancel, final boolean isSecurityVault) {
        setAlphabetKeyboard(ShiftMode.UNSHIFT);
        showPatternUnlockView(onUnlockSuccess, onCancel, true, isSecurityVault);
    }

    public void stopStealthPatternUnlock() {
        if (mPatternUnlockView != null) {
            mPatternUnlockView.stopPatternUnlock();
            mPatternUnlockView.setVisibility(View.GONE);
            if (Settings.getValues().mLiteMode) {
                detachOptionalModal(mPatternUnlockView);
                mPatternUnlockView = null;
            }
        }
        if (mPatternUnlockStrip != null) {
            mPatternUnlockStrip.setVisibility(View.GONE);
        }
        final boolean hasSecondaryModal = isShowingEmojiPalettes()
                || isShowingClipboardHistory()
                || isShowingPromptHistory()
                || isShowingDesktopShortcuts()
                || isShowingVoiceInput()
                || isShowingSecurityVaultExplorer()
                || isShowingChosenEntry();
        if (!hasSecondaryModal) {
            final int stripVisibility = (mLatinIME != null && mLatinIME.hasSuggestionStripView())
                    ? View.VISIBLE : View.GONE;
            if (mStripContainer != null) {
                mStripContainer.setVisibility(stripVisibility);
            }
            if (mSuggestionStripView != null) {
                mSuggestionStripView.setVisibility(stripVisibility);
            }
            if (!Settings.getValues().mHasHardwareKeyboard) {
                if (mMainKeyboardFrame != null) {
                    mMainKeyboardFrame.setVisibility(View.VISIBLE);
                }
                if (mKeyboardView != null) {
                    mKeyboardView.setVisibility(View.VISIBLE);
                }
            }
            if (mKeyboardView != null && mLatinIME != null) {
                PointerTracker.switchTo(mKeyboardView);
                PointerTracker.setKeyboardActionListener(mLatinIME.mKeyboardActionListener);
            }
        }
        syncImeSecureFlag();
    }

    public boolean isShowingStealthPatternUnlock() {
        return mPatternUnlockView != null && mPatternUnlockView.isShowingPattern() && mPatternUnlockView.isStealth();
    }

    public void showVaultUnlock(String targetVault, Runnable onUnlockSuccess) {
        final boolean isStealth = DeviceProtectedUtils.getSharedPreferences(mLatinIME)
                .getBoolean("pref_vault_stealth_gatekeeper", true);
        final boolean isSecurityVault = targetVault == null || !targetVault.equals(BiometricAuthTrampolineActivity.VAULT_PRIVACY);
        final VaultSessionManager.UnlockMethod primaryMethod = VaultSessionManager.INSTANCE.getPrimaryUnlockMethod(mLatinIME);
        if (primaryMethod == VaultSessionManager.UnlockMethod.BIOMETRIC ||
            primaryMethod == VaultSessionManager.UnlockMethod.DEVICE_PIN) {
            final String mode = primaryMethod == VaultSessionManager.UnlockMethod.DEVICE_PIN
                ? BiometricAuthTrampolineActivity.MODE_DEVICE_PIN
                : BiometricAuthTrampolineActivity.MODE_BIOMETRIC;
            BiometricAuthTrampolineActivity.Companion.launch(
                mLatinIME,
                mode,
                targetVault,
                (success, isBackupRequested) -> {
                    if (success) {
                        if (onUnlockSuccess != null) onUnlockSuccess.run();
                    } else if (isBackupRequested) {
                        final VaultSessionManager.UnlockMethod backupMethod = VaultSessionManager.INSTANCE.getBackupUnlockMethod(mLatinIME);
                        if (backupMethod == VaultSessionManager.UnlockMethod.DEVICE_PIN && primaryMethod != VaultSessionManager.UnlockMethod.DEVICE_PIN) {
                            BiometricAuthTrampolineActivity.Companion.launch(
                                mLatinIME,
                                BiometricAuthTrampolineActivity.MODE_DEVICE_PIN,
                                targetVault,
                                (pinSuccess, pinBackup) -> {
                                    if (pinSuccess) {
                                        if (onUnlockSuccess != null) onUnlockSuccess.run();
                                    } else {
                                        showPatternUnlockView(onUnlockSuccess, isStealth, isSecurityVault);
                                    }
                                    return kotlin.Unit.INSTANCE;
                                }
                            );
                        } else {
                            showPatternUnlockView(onUnlockSuccess, isStealth, isSecurityVault);
                        }
                    }
                    return kotlin.Unit.INSTANCE;
                }
            );
            return;
        }
        showPatternUnlockView(onUnlockSuccess, isStealth, isSecurityVault);
    }

    public void showPatternUnlockView(Runnable onUnlockSuccess) {
        final boolean isStealth = DeviceProtectedUtils.getSharedPreferences(mLatinIME)
                .getBoolean("pref_vault_stealth_gatekeeper", true);
        showPatternUnlockView(onUnlockSuccess, isStealth, true);
    }

    public void showPatternUnlockView(Runnable onUnlockSuccess, boolean isStealth) {
        showPatternUnlockView(onUnlockSuccess, isStealth, true);
    }

    public void showPatternUnlockView(Runnable onUnlockSuccess, boolean isStealth, boolean isSecurityVault) {
        showPatternUnlockView(onUnlockSuccess, null, isStealth, isSecurityVault);
    }

    public void showPatternUnlockView(Runnable onUnlockSuccess, @Nullable Runnable onCancel, boolean isStealth, boolean isSecurityVault) {
        if (mPatternUnlockView == null) {
            mPatternUnlockView = inflateOptionalModal(R.layout.pattern_unlock_view);
        }
        if (mPatternUnlockView == null) return;
        mMainKeyboardFrame.setVisibility(View.VISIBLE);
        if (isStealth) {
            mKeyboardView.setVisibility(View.VISIBLE);
        } else {
            mKeyboardView.setVisibility(View.GONE);
        }
        mEmojiTabStripView.setVisibility(View.GONE);
        mSuggestionStripView.setVisibility(View.GONE);
        mStripContainer.setVisibility(View.VISIBLE);
        mClipboardStripScrollView.setVisibility(View.GONE);
        if (mDesktopShortcutsStripScrollView != null) {
            mDesktopShortcutsStripScrollView.setVisibility(View.GONE);
        }
        if (mVoicePreviewStrip != null) {
            mVoicePreviewStrip.setVisibility(View.GONE);
        }
        if (mPatternUnlockStrip != null) {
            mPatternUnlockStrip.setVisibility(View.VISIBLE);
        }
        if (mSecurityVaultExplorerView != null) {
            mSecurityVaultExplorerView.stopExplorer();
            mSecurityVaultExplorerView.setVisibility(View.GONE);
        }
        if (mChosenEntryView != null) {
            mChosenEntryView.stopChosenEntry();
            mChosenEntryView.setVisibility(View.GONE);
        }
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.setVisibility(View.GONE);
        }
        mClipboardHistoryView.setVisibility(View.GONE);
        mClipboardHistoryView.stopClipboardHistory();
        if (mDesktopShortcutsView != null) {
            mDesktopShortcutsView.stopDesktopShortcuts();
            mDesktopShortcutsView.setVisibility(View.GONE);
        }
        if (mVoiceInputView != null && (mVoiceInputView.getVisibility() == View.VISIBLE || mVoiceInputView.isVoiceActive())) {
            mVoiceInputView.setVisibility(View.GONE);
            mVoiceInputView.stopVoiceInput("switch_to_pattern");
        }
        if (mPatternUnlockView == null) return;
        mPatternUnlockView.startPatternUnlock(
                mLatinIME.mKeyboardActionListener,
                mKeyboardView != null ? mKeyboardView.getKeyVisualAttribute() : null,
                isStealth,
                isSecurityVault,
                () -> {
                    if (onUnlockSuccess != null) {
                        stopStealthPatternUnlock();
                        if (!isStealth && Settings.getValues().mHasHardwareKeyboard) {
                            setAlphabetKeyboard(ShiftMode.UNSHIFT);
                        }
                        onUnlockSuccess.run();
                    } else {
                        setAlphabetKeyboard(ShiftMode.UNSHIFT);
                    }
                    return kotlin.Unit.INSTANCE;
                },
                onCancel != null ? () -> {
                    onCancel.run();
                    return kotlin.Unit.INSTANCE;
                } : null
        );
        mPatternUnlockView.setVisibility(View.VISIBLE);
        enforceLiteModeSingleModal(mPatternUnlockView);
        syncImeSecureFlag();
    }


    public void setSecurityVaultExplorerKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setSecurityVaultExplorerKeyboard");
        }
        mMainKeyboardFrame.setVisibility(View.VISIBLE);
        mKeyboardView.setVisibility(View.GONE);
        mEmojiTabStripView.setVisibility(View.GONE);
        mSuggestionStripView.setVisibility(View.GONE);
        mStripContainer.setVisibility(View.GONE);
        mClipboardStripScrollView.setVisibility(View.GONE);
        if (mDesktopShortcutsStripScrollView != null) {
            mDesktopShortcutsStripScrollView.setVisibility(View.GONE);
        }
        if (mVoicePreviewStrip != null) {
            mVoicePreviewStrip.setVisibility(View.GONE);
        }
        if (mPatternUnlockStrip != null) {
            mPatternUnlockStrip.setVisibility(View.GONE);
        }
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.setVisibility(View.GONE);
            mEmojiPalettesView.stopEmojiPalettes();
        }
        mClipboardHistoryView.setVisibility(View.GONE);
        mClipboardHistoryView.stopClipboardHistory();
        if (mDesktopShortcutsView != null) {
            mDesktopShortcutsView.setVisibility(View.GONE);
            mDesktopShortcutsView.stopDesktopShortcuts();
        }
        if (mPatternUnlockView != null) {
            mPatternUnlockView.setVisibility(View.GONE);
            mPatternUnlockView.stopPatternUnlock();
        }
        if (mVoiceInputView != null && (mVoiceInputView.getVisibility() == View.VISIBLE || mVoiceInputView.isVoiceActive())) {
            mVoiceInputView.setVisibility(View.GONE);
            mVoiceInputView.stopVoiceInput("switch_to_vault");
        }
        if (mChosenEntryView != null && mChosenEntryView.getVisibility() == View.VISIBLE) {
            mChosenEntryView.setVisibility(View.GONE);
            mChosenEntryView.stopChosenEntry();
        }
        if (mSecurityVaultExplorerView == null) {
            mSecurityVaultExplorerView = inflateOptionalModal(R.layout.security_vault_explorer_view);
        }
        if (mSecurityVaultExplorerView == null) return;
        final EditorInfo editorInfo = mLatinIME.getCurrentInputEditorInfo();
        mSecurityVaultExplorerView.startExplorer(
                mLatinIME.mKeyboardActionListener,
                editorInfo,
                mKeyboardView != null ? mKeyboardView.getKeyVisualAttribute() : null
        );
        mSecurityVaultExplorerView.setVisibility(View.VISIBLE);
        enforceLiteModeSingleModal(mSecurityVaultExplorerView);
        syncImeSecureFlag();
    }

    public void setChosenEntryKeyboard(@NonNull VaultEntryEntity entry) {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setChosenEntryKeyboard");
        }
        mMainKeyboardFrame.setVisibility(View.VISIBLE);
        mKeyboardView.setVisibility(View.GONE);
        mEmojiTabStripView.setVisibility(View.GONE);
        mSuggestionStripView.setVisibility(View.GONE);
        mStripContainer.setVisibility(View.GONE);
        mClipboardStripScrollView.setVisibility(View.GONE);
        if (mDesktopShortcutsStripScrollView != null) {
            mDesktopShortcutsStripScrollView.setVisibility(View.GONE);
        }
        if (mVoicePreviewStrip != null) {
            mVoicePreviewStrip.setVisibility(View.GONE);
        }
        if (mPatternUnlockStrip != null) {
            mPatternUnlockStrip.setVisibility(View.GONE);
        }
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.setVisibility(View.GONE);
            mEmojiPalettesView.stopEmojiPalettes();
        }
        mClipboardHistoryView.setVisibility(View.GONE);
        mClipboardHistoryView.stopClipboardHistory();
        if (mDesktopShortcutsView != null) {
            mDesktopShortcutsView.setVisibility(View.GONE);
            mDesktopShortcutsView.stopDesktopShortcuts();
        }
        if (mPatternUnlockView != null) {
            mPatternUnlockView.setVisibility(View.GONE);
            mPatternUnlockView.stopPatternUnlock();
        }
        if (mVoiceInputView != null && (mVoiceInputView.getVisibility() == View.VISIBLE || mVoiceInputView.isVoiceActive())) {
            mVoiceInputView.setVisibility(View.GONE);
            mVoiceInputView.stopVoiceInput("switch_to_chosen_entry");
        }
        if (mSecurityVaultExplorerView != null && mSecurityVaultExplorerView.getVisibility() == View.VISIBLE) {
            mSecurityVaultExplorerView.setVisibility(View.GONE);
            mSecurityVaultExplorerView.stopExplorer();
        }
        if (mChosenEntryView == null) {
            mChosenEntryView = inflateOptionalModal(R.layout.chosen_entry_view);
        }
        if (mChosenEntryView == null) return;
        final EditorInfo editorInfo = mLatinIME.getCurrentInputEditorInfo();
        mChosenEntryView.bindEntry(
                entry,
                mLatinIME.mKeyboardActionListener,
                editorInfo,
                mKeyboardView != null ? mKeyboardView.getKeyVisualAttribute() : null
        );
        mChosenEntryView.setVisibility(View.VISIBLE);
        enforceLiteModeSingleModal(mChosenEntryView);
        syncImeSecureFlag();
    }

    public void closeSecurityVaultExplorer(boolean lock) {
        if (lock) {
            VaultSessionManager.INSTANCE.lockSecurity();
        }
        if (mSecurityVaultExplorerView != null) {
            mSecurityVaultExplorerView.stopExplorer();
            mSecurityVaultExplorerView.setVisibility(View.GONE);
        }
        PointerTracker.setKeyboardActionListener(mLatinIME.mKeyboardActionListener);
        setAlphabetKeyboard(ShiftMode.UNSHIFT);
        syncImeSecureFlag();
    }

    public void closeChosenEntry(boolean lock) {
        if (lock) {
            VaultSessionManager.INSTANCE.lockSecurity();
        }
        if (mChosenEntryView != null) {
            mChosenEntryView.stopChosenEntry();
            mChosenEntryView.setVisibility(View.GONE);
        }
        PointerTracker.setKeyboardActionListener(mLatinIME.mKeyboardActionListener);
        setAlphabetKeyboard(ShiftMode.UNSHIFT);
        syncImeSecureFlag();
    }

    public void setVoiceInputKeyboard() {
        if (DEBUG_ACTION) {
            Log.d(TAG, "setVoiceInputKeyboard");
        }
        mMainKeyboardFrame.setVisibility(View.VISIBLE);
        mKeyboardView.setVisibility(View.GONE);
        mEmojiTabStripView.setVisibility(View.GONE);
        mSuggestionStripView.setVisibility(View.GONE);
        mStripContainer.setVisibility(View.VISIBLE);
        if (mVoicePreviewStrip != null) {
            mVoicePreviewStrip.setVisibility(View.VISIBLE);
        }
        if (mPatternUnlockStrip != null) {
            mPatternUnlockStrip.setVisibility(View.GONE);
        }
        mClipboardStripScrollView.setVisibility(View.GONE);
        if (mDesktopShortcutsStripScrollView != null) {
            mDesktopShortcutsStripScrollView.setVisibility(View.GONE);
        }
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.setVisibility(View.GONE);
            mEmojiPalettesView.stopEmojiPalettes();
        }
        mClipboardHistoryView.setVisibility(View.GONE);
        mClipboardHistoryView.stopClipboardHistory();
        if (mDesktopShortcutsView != null) {
            mDesktopShortcutsView.setVisibility(View.GONE);
            mDesktopShortcutsView.stopDesktopShortcuts();
        }
        if (mPatternUnlockView != null) {
            mPatternUnlockView.setVisibility(View.GONE);
            mPatternUnlockView.stopPatternUnlock();
        }
        if (mVoiceInputView == null) {
            mVoiceInputView = inflateOptionalModal(R.layout.voice_input_view);
            if (mVoiceInputView != null) {
                mVoiceInputView.setHardwareAcceleratedDrawingEnabled(mIsHardwareAcceleratedDrawingEnabled);
            }
        }
        if (mVoiceInputView != null) {
            mVoiceInputView.setVisibility(View.VISIBLE);
            mVoiceInputView.startVoiceInput(mLatinIME.getCurrentInputEditorInfo(), mLatinIME.mKeyboardActionListener);
        }
        enforceLiteModeSingleModal(mVoiceInputView);
        syncImeSecureFlag();
    }

    public enum KeyboardSwitchState {
        HIDDEN(null),
        SYMBOLS_SHIFTED(KeyboardElement.SYMBOLS_SHIFTED),
        EMOJI(KeyboardElement.EMOJI_RECENTS),
        CLIPBOARD(KeyboardElement.CLIPBOARD),
        PROMPT(KeyboardElement.CLIPBOARD_BOTTOM_ROW),
        DESKTOP_SHORTCUTS(KeyboardElement.CLIPBOARD_BOTTOM_ROW),
        VOICE(null),
        OTHER(null);

        final KeyboardElement mKeyboardElement;

        KeyboardSwitchState(KeyboardElement keyboardElement) {
            mKeyboardElement = keyboardElement;
        }
    }

    public KeyboardSwitchState getKeyboardSwitchState() {
        boolean hidden = !isShowingEmojiPalettes() && !isShowingClipboardHistory() && !isShowingPromptHistory() && !isShowingDesktopShortcuts() && !isShowingPatternUnlock() && !isShowingVoiceInput() && !isShowingSecurityVaultExplorer() && !isShowingChosenEntry()
                && (mKeyboardLayoutSet == null
                || mKeyboardView == null
                || !mKeyboardView.isShown());
        if (hidden) {
            return KeyboardSwitchState.HIDDEN;
        } else if (isShowingVoiceInput()) {
            return KeyboardSwitchState.VOICE;
        } else if (isShowingEmojiPalettes()) {
            return KeyboardSwitchState.EMOJI;
        } else if (isShowingClipboardHistory()) {
            return KeyboardSwitchState.CLIPBOARD;
        } else if (isShowingPromptHistory()) {
            return KeyboardSwitchState.PROMPT;
        } else if (isShowingDesktopShortcuts()) {
            return KeyboardSwitchState.DESKTOP_SHORTCUTS;
        } else if (isShowingKeyboardId(KeyboardElement.SYMBOLS_SHIFTED)) {
            return KeyboardSwitchState.SYMBOLS_SHIFTED;
        }
        return KeyboardSwitchState.OTHER;
    }

    public void onToggleKeyboard(@NonNull final KeyboardSwitchState toggleState) {
        KeyboardSwitchState currentState = getKeyboardSwitchState();
        Log.w(TAG, "onToggleKeyboard() : Current = " + currentState + " : Toggle = " + toggleState);
        if (currentState == toggleState) {
            if (currentState == KeyboardSwitchState.VOICE) {
                closeVoiceInput("toggle_off");
            } else {
                setAlphabetKeyboard(ShiftMode.UNSHIFT);
            }
            mLatinIME.stopShowingInputView();
            mLatinIME.hideWindow();
        } else {
            mLatinIME.startShowingInputView(true);
            if (toggleState == KeyboardSwitchState.EMOJI) {
                setEmojiKeyboard();
            } else if (toggleState == KeyboardSwitchState.CLIPBOARD) {
                setClipboardKeyboard();
            } else if (toggleState == KeyboardSwitchState.PROMPT) {
                setPromptKeyboard();
            } else if (toggleState == KeyboardSwitchState.DESKTOP_SHORTCUTS) {
                setDesktopShortcutsKeyboard();
            } else if (toggleState == KeyboardSwitchState.VOICE) {
                setVoiceInputKeyboard();
            } else {
                if (mEmojiPalettesView != null) {
                    mEmojiPalettesView.stopEmojiPalettes();
                    mEmojiPalettesView.setVisibility(View.GONE);
                }

                mClipboardHistoryView.stopClipboardHistory();
                mClipboardHistoryView.setVisibility(View.GONE);

                if (mDesktopShortcutsView != null) {
                    mDesktopShortcutsView.stopDesktopShortcuts();
                    mDesktopShortcutsView.setVisibility(View.GONE);
                }
                if (mDesktopShortcutsStripScrollView != null) {
                    mDesktopShortcutsStripScrollView.setVisibility(View.GONE);
                }

                mMainKeyboardFrame.setVisibility(View.VISIBLE);
                mKeyboardView.setVisibility(View.VISIBLE);
                // todo: this doesn't tell KeyboardState that this mode has been set.
                //  example: if you press physical alt the more symbols keyboard will appear,
                //  but if you then do 2 D-pad space swipes it'll return to alpha instead
                //  because KeyboardState thinks the `mode` is alphabet when doing the
                //  initial toggle.
                setKeyboard(toggleState.mKeyboardElement, toggleState);
            }
        }
    }

    // Future method for requesting an updating to the shift state.
    @Override
    public void requestUpdatingShiftState(final int autoCapsFlags, @Nullable final RecapitalizeMode recapitalizeMode) {
        if (DEBUG_ACTION) {
            Log.d(TAG, "requestUpdatingShiftState: "
                    + " autoCapsFlags=" + CapsModeUtils.flagsToString(autoCapsFlags)
                    + " recapitalizeMode=" + recapitalizeMode);
        }
        mState.onUpdateShiftState(autoCapsFlags, recapitalizeMode);
    }

    // Implements {@link KeyboardState.SwitchActions}.
    @Override
    public void startDoubleTapShiftKeyTimer() {
        if (DEBUG_TIMER_ACTION) {
            Log.d(TAG, "startDoubleTapShiftKeyTimer");
        }
        final MainKeyboardView keyboardView = getMainKeyboardView();
        if (keyboardView != null) {
            keyboardView.startDoubleTapShiftKeyTimer();
        }
    }

    // Implements {@link KeyboardState.SwitchActions}.
    @Override
    public void cancelDoubleTapShiftKeyTimer() {
        if (DEBUG_TIMER_ACTION) {
            Log.d(TAG, "cancelDoubleTapShiftKeyTimer");
        }
        final MainKeyboardView keyboardView = getMainKeyboardView();
        if (keyboardView != null) {
            keyboardView.cancelDoubleTapShiftKeyTimer();
        }
    }

    // Implements {@link KeyboardState.SwitchActions}.
    @Override
    public void setOneHandedModeEnabled(boolean enabled) {
        setOneHandedModeEnabled(enabled, false);
    }

    public void setOneHandedModeEnabled(boolean enabled, boolean force) {
        if (!force && mKeyboardViewWrapper.getOneHandedModeEnabled() == enabled) {
            return;
        }
        final Settings settings = Settings.getInstance();
        mKeyboardViewWrapper.setOneHandedModeEnabled(enabled);
        mKeyboardViewWrapper.setOneHandedGravity(settings.getCurrent().mOneHandedModeGravity);

        // oneHandeMode is always disabled when floating, and we shouldn't mess up the setting
        if (enabled != settings.getCurrent().mOneHandedModeEnabled)
            settings.writeOneHandedModeEnabled(enabled);
        reloadKeyboard();
    }

    // Implements {@link KeyboardState.SwitchActions}.
    @Override
    public void switchOneHandedMode() {
        mKeyboardViewWrapper.switchOneHandedModeSide();
        Settings.getInstance().writeOneHandedModeGravity(mKeyboardViewWrapper.getOneHandedGravity());
    }

    @Override
    public void setFloatingKeyboardEnabled(boolean enabled) {
        if (!mIsLoadingKeyboard) {
            setFloatingBoardEnabled(enabled);
        }
    }

    @Override
    public void setFloatingBoardEnabled(boolean enabled) {
        if (enabled && Settings.getValues().mIsHalfBoard) {
            setHalfBoardEnabledInternal(false, false);
        }
        setFloatingModalActiveInternal(enabled, true);
    }

    @Override
    public void setHalfBoardEnabled(boolean enabled) {
        setHalfBoardEnabledInternal(enabled, true);
    }

    private void setHalfBoardEnabledInternal(boolean enabled, boolean reload) {
        if (enabled && mIsFloatingModalActive) {
            setFloatingModalActiveInternal(false, false);
        }
        if (mThemeContext != null) {
            SettingsKt.setHalfBoardEnabled(mThemeContext, enabled);
            Settings.getInstance().loadSettings(mThemeContext, Settings.getValues().mLocale, Settings.getValues().mInputAttributes);
        }
        if (enabled && mKeyboardViewWrapper != null && mKeyboardViewWrapper.getOneHandedModeEnabled()) {
            mKeyboardViewWrapper.setOneHandedModeEnabled(false);
        }
        if (mCurrentInputView != null) {
            KtxKt.updateSoftInputWindowLayoutParameters(mLatinIME, mCurrentInputView);
            if (enabled) FloatingKeyboardUtils.setHalfBoard(mCurrentInputView);
            else FloatingKeyboardUtils.disableHalfBoard(mCurrentInputView);
        }
        setBackgroundGatheringIndicatorPosition();
        if (reload && !mIsLoadingKeyboard) {
            reloadKeyboard();
        }
    }

    public void toggleSplitKeyboardMode() {
        final Settings settings = Settings.getInstance();
        settings.writeSplitKeyboardEnabled(
            !settings.getCurrent().mIsSplitKeyboardEnabled,
            mCurrentOrientation == Configuration.ORIENTATION_LANDSCAPE,
            FoldableUtils.INSTANCE.isFolded()
        );
        setOneHandedModeEnabled(settings.getCurrent().mOneHandedModeEnabled, true);
        reloadKeyboard();
    }

    public void reloadKeyboard() {
        if (mCurrentInputView == null || mIsLoadingKeyboard)
            return;
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.clearKeyboardCache();
        }
        reloadMainKeyboard();
    }

    public void reloadMainKeyboard() {
        // Reload the entire keyboard, and switch to the previous layout
        final boolean isOwnDialogInput = mLatinIME != null
                && mLatinIME.getCurrentInputEditorInfo() != null
                && mLatinIME.getCurrentInputEditorInfo().packageName != null
                && mLatinIME.getCurrentInputEditorInfo().packageName.equals(mLatinIME.getPackageName());
        final boolean wasEmoji = isShowingEmojiPalettes();
        final boolean wasClipboard = isShowingClipboardHistory();
        final boolean wasPrompt = isShowingPromptHistory() || mPendingPromptLaunch;
        final boolean wasDesktopShortcuts = isShowingDesktopShortcuts();
        final boolean wasVoice = isShowingVoiceInput() || mPendingVoiceLaunch;
        loadKeyboard(mLatinIME.getCurrentInputEditorInfo(), Settings.getValues(),
                mLatinIME.getCurrentAutoCapsState(), mLatinIME.getCurrentRecapitalizeState(), null);
        if (isOwnDialogInput) {
            closeVoiceInput("reload_own_dialog");
            return;
        }
        if (wasEmoji) {
            setEmojiKeyboard();
        } else if (wasClipboard) {
            setClipboardKeyboard();
        } else if (wasPrompt) {
            setPromptKeyboard();
        } else if (wasDesktopShortcuts) {
            setDesktopShortcutsKeyboard();
        } else if (wasVoice) {
            if (!isShowingVoiceInput()) {
                setVoiceInputKeyboard();
            } else if (mVoiceInputView != null) {
                mVoiceInputView.requestLayout();
            }
        }
    }

    /**
     * Displays a toast message.
     *
     * @param text The text to display in the toast message.
     * @param briefToast If true, the toast duration will be short; otherwise, it will last longer.
     */
    public void showToast(final String text, final boolean briefToast){
        // In API 32 and below, toasts can be shown without a notification permission.
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            final int toastLength = briefToast ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG;
            final Toast toast = Toast.makeText(mLatinIME, text, toastLength);
            toast.setGravity(Gravity.CENTER, 0, 0);
            toast.show();
        } else {
            final int toastLength = briefToast ? 2000 : 3500;
            showFakeToast(text, toastLength);
        }
    }

    private static int getSecondaryStripVisibility() {
        return Settings.getValues().isSecondaryStripVisible()? View.VISIBLE : View.GONE;
    }

    // Displays a toast-like message with the provided text for a specified duration.
    private void showFakeToast(final String text, final int timeMillis) {
        if (mFakeToastView.getVisibility() == View.VISIBLE) return;

        final Drawable appIcon = mFakeToastView.getCompoundDrawables()[0];
        if (appIcon != null) {
            final int bound = mFakeToastView.getLineHeight();
            appIcon.setBounds(0, 0, bound, bound);
            mFakeToastView.setCompoundDrawables(appIcon, null, null, null);
        }
        mFakeToastView.setText(text);
        mFakeToastView.setVisibility(View.VISIBLE);
        mFakeToastView.bringToFront();
        mFakeToastView.startAnimation(AnimationUtils.loadAnimation(mLatinIME, R.anim.fade_in));

        mFakeToastView.postDelayed(() -> {
            mFakeToastView.startAnimation(AnimationUtils.loadAnimation(mLatinIME, R.anim.fade_out));
            mFakeToastView.setVisibility(View.GONE);
        }, timeMillis);
    }

    public void setBackgroundGatheringIndicator(boolean enabled, boolean hasData, boolean saving) {
        if (mCurrentInputView == null) return;
        mBackgroundGatheringIndicator.setVisibility(enabled ? View.VISIBLE : View.GONE);
        if (!enabled) return;
        mBackgroundGatheringIndicator.setImageResource(hasData ? R.drawable.btn_keyboard_key_action_normal_lxx_base : R.drawable.ring);
        setBackgroundGatheringIndicatorPosition();
        if (!saving) return;
        mBackgroundGatheringIndicator.setImageTintList(ColorStateList.valueOf(0xff00a000));
        mBackgroundGatheringIndicator.postDelayed(() -> mBackgroundGatheringIndicator.setImageTintList(ColorStateList.valueOf(0xffa00000)), 1500);
    }

    private void setBackgroundGatheringIndicatorPosition() {
        if (mBackgroundGatheringIndicator == null || mBackgroundGatheringIndicator.getVisibility() != View.VISIBLE) return;
        if (mBackgroundGatheringIndicator.getLayoutParams() instanceof ViewGroup.MarginLayoutParams margin) {
            Keyboard kb = mKeyboardView.getKeyboard();
            if (kb != null)
                margin.topMargin = kb.mOccupiedHeight - KtxKt.dpToPx(16, mCurrentInputView.getResources());
            mBackgroundGatheringIndicator.setLayoutParams(mBackgroundGatheringIndicator.getLayoutParams());
        }
    }

    // Implements {@link KeyboardState.SwitchActions}.
    @Override
    public boolean popDoubleTapShiftKeyTimer() {
        if (DEBUG_TIMER_ACTION) {
            Log.d(TAG, "isInDoubleTapShiftKeyTimeout");
        }
        final MainKeyboardView keyboardView = getMainKeyboardView();
        return keyboardView != null && keyboardView.popDoubleTapShiftKeyTimer();
    }

    /**
     * Updates state machine to figure out when to automatically switch back to the previous mode.
     */
    public void onEvent(final Event event, final int currentAutoCapsState,
            @Nullable final RecapitalizeMode currentRecapitalizeState) {
        mState.onEvent(event, currentAutoCapsState, currentRecapitalizeState);
    }

    public boolean isShowingKeyboardId(@NonNull KeyboardElement... keyboardElements) {
        if (mKeyboardView == null || !mKeyboardView.isShown()) {
            return false;
        }
        final Keyboard keyboard = mKeyboardView.getKeyboard();
        if (keyboard == null) // may happen when using hardware keyboard
            return false;
        KeyboardElement activeKeyboardId = keyboard.mId.getElement();
        for (KeyboardElement keyboardElement : keyboardElements) {
            if (activeKeyboardId == keyboardElement) {
                return true;
            }
        }
        return false;
    }

    public boolean isShowingEmojiPalettes() {
        return mEmojiPalettesView != null && mEmojiPalettesView.isShown();
    }

    public boolean isShowingClipboardHistory() {
        return mClipboardHistoryView != null && mClipboardHistoryView.isShowingClipboard();
    }

    public boolean isShowingPromptHistory() {
        return mClipboardHistoryView != null && mClipboardHistoryView.isShowingPrompt();
    }

    public boolean isShowingDesktopShortcuts() {
        return mDesktopShortcutsView != null && mDesktopShortcutsView.isShown();
    }

    public boolean isShowingPatternUnlock() {
        return mPatternUnlockView != null && mPatternUnlockView.isShown();
    }

    public boolean isShowingVoiceInput() {
        return mVoiceInputView != null && mVoiceInputView.isShown();
    }

    public boolean isShowingSecurityVaultExplorer() {
        return mSecurityVaultExplorerView != null && mSecurityVaultExplorerView.isShown();
    }

    public boolean isShowingChosenEntry() {
        return mChosenEntryView != null && mChosenEntryView.isShown();
    }

    public void syncImeSecureFlag() {
        if (mLatinIME == null) return;
        final android.app.Dialog dialog = mLatinIME.getWindow();
        if (dialog == null) return;
        final android.view.Window window = dialog.getWindow();
        if (window == null) return;

        final boolean isSecurityModalVisible =
                (mSecurityVaultExplorerView != null && mSecurityVaultExplorerView.getVisibility() == View.VISIBLE)
                || (mChosenEntryView != null && mChosenEntryView.getVisibility() == View.VISIBLE)
                || (mPatternUnlockView != null && mPatternUnlockView.getVisibility() == View.VISIBLE);
        final boolean shouldSecure = isSecurityModalVisible
                && VaultSessionManager.INSTANCE.isBlockScreenshotsEnabled(mLatinIME);
        if (shouldSecure) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    public VoiceInputView getVoiceInputView() {
        return mVoiceInputView;
    }

    public boolean isShowingPopupKeysPanel() {
        if (isShowingEmojiPalettes() || isShowingClipboardHistory() || isShowingPromptHistory() || isShowingDesktopShortcuts() || isShowingPatternUnlock() || isShowingVoiceInput() || isShowingSecurityVaultExplorer() || isShowingChosenEntry()) {
            return false;
        }
        return mKeyboardView.isShowingPopupKeysPanel();
    }

    public boolean isShowingStripContainer() {
        return mStripContainer.isShown();
    }

    public EmojiPalettesView getEmojiPalettesView() {
        return mEmojiPalettesView;
    }

    public View getVisibleKeyboardView() {
        if (isShowingVoiceInput()) {
            return mVoiceInputView;
        } else if (isShowingEmojiPalettes()) {
            return mEmojiPalettesView;
        } else if (isShowingClipboardHistory() || isShowingPromptHistory()) {
            return mClipboardHistoryView;
        } else if (isShowingDesktopShortcuts()) {
            return mDesktopShortcutsView;
        } else if (isShowingPatternUnlock()) {
            return mPatternUnlockView;
        } else if (isShowingSecurityVaultExplorer()) {
            return mSecurityVaultExplorerView;
        } else if (isShowingChosenEntry()) {
            return mChosenEntryView;
        }
        return mKeyboardView;
    }

    public View getWrapperView() {
        return mKeyboardViewWrapper;
    }

    public View getEmojiTabStrip() {
        return mEmojiTabStripView;
    }

    public LinearLayout getClipboardStrip() {
        return mClipboardStripView;
    }

    public LinearLayout getPromptStrip() {
        return mClipboardStripView;
    }

    public LinearLayout getDesktopShortcutsStrip() {
        return mDesktopShortcutsStripView;
    }

    public LinearLayout getVoicePreviewStrip() {
        return mVoicePreviewStrip;
    }

    public LinearLayout getPatternUnlockStrip() {
        return mPatternUnlockStrip;
    }

    public MainKeyboardView getMainKeyboardView() {
        return mKeyboardView;
    }

    public FrameLayout getStripContainer() { return mStripContainer; }

    public void deallocateMemory() {
        if (mIsFloatingModalActive) {
            closeFloatingModal();
        }
        if (mKeyboardView != null) {
            mKeyboardView.cancelAllOngoingEvents();
            mKeyboardView.deallocateMemory();
        }
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.stopEmojiPalettes();
            mEmojiPalettesView.clearKeyboardCache();
            mEmojiPalettesView.setVisibility(View.GONE);
            detachOptionalModal(mEmojiPalettesView);
            mEmojiPalettesView = null;
        }
        if (mClipboardHistoryView != null) {
            mClipboardHistoryView.stopClipboardHistory();
        }
        if (mDesktopShortcutsView != null) {
            mDesktopShortcutsView.stopDesktopShortcuts();
            mDesktopShortcutsView.setVisibility(View.GONE);
            detachOptionalModal(mDesktopShortcutsView);
            mDesktopShortcutsView = null;
        }
        if (mPatternUnlockView != null) {
            mPatternUnlockView.stopPatternUnlock();
            mPatternUnlockView.setVisibility(View.GONE);
            detachOptionalModal(mPatternUnlockView);
            mPatternUnlockView = null;
        }
        if (mSecurityVaultExplorerView != null) {
            mSecurityVaultExplorerView.stopExplorer();
            mSecurityVaultExplorerView.setVisibility(View.GONE);
            detachOptionalModal(mSecurityVaultExplorerView);
            mSecurityVaultExplorerView = null;
        }
        if (mChosenEntryView != null) {
            mChosenEntryView.stopChosenEntry();
            mChosenEntryView.setVisibility(View.GONE);
            detachOptionalModal(mChosenEntryView);
            mChosenEntryView = null;
        }
        if (mVoiceInputView != null) {
            mVoiceInputView.stopVoiceInput("deallocate_memory");
            mVoiceInputView.setVisibility(View.GONE);
            detachOptionalModal(mVoiceInputView);
            mVoiceInputView = null;
        }
        KeyboardLayoutSet.Companion.trimMemory(true);
    }

    public void trimMemory() {
        if (mEmojiPalettesView != null) {
            mEmojiPalettesView.clearKeyboardCache();
            if (mEmojiPalettesView.getVisibility() != View.VISIBLE) {
                mEmojiPalettesView.stopEmojiPalettes();
                detachOptionalModal(mEmojiPalettesView);
                mEmojiPalettesView = null;
            }
        }
        if (mDesktopShortcutsView != null) {
            if (mDesktopShortcutsView.getVisibility() != View.VISIBLE) {
                mDesktopShortcutsView.stopDesktopShortcuts();
                detachOptionalModal(mDesktopShortcutsView);
                mDesktopShortcutsView = null;
            }
        }
        if (mPatternUnlockView != null) {
            if (mPatternUnlockView.getVisibility() != View.VISIBLE) {
                mPatternUnlockView.stopPatternUnlock();
                detachOptionalModal(mPatternUnlockView);
                mPatternUnlockView = null;
            }
        }
        if (mVoiceInputView != null) {
            if (mVoiceInputView.getVisibility() == View.VISIBLE) {
                mVoiceInputView.trimBackendOnMemoryPressure();
            } else {
                if (!mVoiceInputView.hasPendingFlush()) {
                    mVoiceInputView.stopVoiceInput("trim_memory_hidden");
                }
                detachOptionalModal(mVoiceInputView);
                mVoiceInputView = null;
            }
        }
        if (mSecurityVaultExplorerView != null && mSecurityVaultExplorerView.getVisibility() != View.VISIBLE) {
            mSecurityVaultExplorerView.stopExplorer();
            detachOptionalModal(mSecurityVaultExplorerView);
            mSecurityVaultExplorerView = null;
        }
        if (mChosenEntryView != null && mChosenEntryView.getVisibility() != View.VISIBLE) {
            mChosenEntryView.stopChosenEntry();
            detachOptionalModal(mChosenEntryView);
            mChosenEntryView = null;
        }
        KeyboardLayoutSet.Companion.trimMemory(false);
    }

    @SuppressLint("InflateParams")
    public View onCreateInputView(@NonNull Context displayContext, boolean isHardwareAcceleratedDrawingEnabled) {
        Log.d(TAG, "create new input view");
        mIsHardwareAcceleratedDrawingEnabled = isHardwareAcceleratedDrawingEnabled;
        if (mKeyboardView != null) {
            mKeyboardView.closing();
        }
        PointerTracker.clearOldViewData();
        SharedPreferences prefs = KtxKt.prefs(displayContext);
        if (mSuggestionStripView != null)
            prefs.unregisterOnSharedPreferenceChangeListener(mSuggestionStripView);
        if (mClipboardHistoryView != null)
            prefs.unregisterOnSharedPreferenceChangeListener(mClipboardHistoryView);
        if (mThemeNeedsReload) // necessary in some cases (e.g. theme switch) when mThemeNeedsReload is set before first keyboard load
            Settings.getInstance().loadSettings(displayContext, Settings.getValues().mLocale, Settings.getValues().mInputAttributes);

        updateKeyboardThemeAndContextThemeWrapper(displayContext, KeyboardTheme.getKeyboardTheme(displayContext));
        mCurrentInputView = (InputView)LayoutInflater.from(mThemeContext).inflate(R.layout.input_view, null);
        mMainKeyboardFrame = mCurrentInputView.findViewById(R.id.main_keyboard_frame);
        mEmojiPalettesView = null;
        mClipboardHistoryView = mCurrentInputView.findViewById(R.id.clipboard_history_view);
        mDesktopShortcutsView = null;
        mPatternUnlockView = null;
        mSecurityVaultExplorerView = null;
        mChosenEntryView = null;
        mVoiceInputView = null;
        mFakeToastView = mCurrentInputView.findViewById(R.id.fakeToast);

        mKeyboardViewWrapper = mCurrentInputView.findViewById(R.id.keyboard_view_wrapper);
        mKeyboardViewWrapper.setKeyboardActionListener(mLatinIME.mKeyboardActionListener);
        mKeyboardView = mCurrentInputView.findViewById(R.id.keyboard_view);
        mKeyboardView.setHardwareAcceleratedDrawingEnabled(isHardwareAcceleratedDrawingEnabled);
        mKeyboardView.setKeyboardActionListener(mLatinIME.mKeyboardActionListener);
        mClipboardHistoryView.setHardwareAcceleratedDrawingEnabled(isHardwareAcceleratedDrawingEnabled);
        mClipboardHistoryView.setKeyboardActionListener(mLatinIME.mKeyboardActionListener);
        mEmojiTabStripView = mCurrentInputView.findViewById(R.id.emoji_tab_strip);
        mClipboardStripView = mCurrentInputView.findViewById(R.id.clipboard_strip);
        mClipboardStripScrollView = mCurrentInputView.findViewById(R.id.clipboard_strip_scroll_view);
        mDesktopShortcutsStripView = mCurrentInputView.findViewById(R.id.desktop_shortcuts_strip);
        mDesktopShortcutsStripScrollView = mCurrentInputView.findViewById(R.id.desktop_shortcuts_strip_scroll_view);
        mSuggestionStripView = mCurrentInputView.findViewById(R.id.suggestion_strip_view);
        mVoicePreviewStrip = mCurrentInputView.findViewById(R.id.voice_preview_strip);
        mPatternUnlockStrip = mCurrentInputView.findViewById(R.id.pattern_unlock_strip);
        mStripContainer = mCurrentInputView.findViewById(R.id.strip_container);
        mBackgroundGatheringIndicator = mCurrentInputView.findViewById(R.id.backgroundGatheringIndicator);

        prefs.registerOnSharedPreferenceChangeListener(mSuggestionStripView);
        prefs.registerOnSharedPreferenceChangeListener(mClipboardHistoryView);
        PointerTracker.switchTo(mKeyboardView);
        return mCurrentInputView;
    }

    public CapsMode getKeyboardCapsMode() {
        Keyboard keyboard = getKeyboard();
        if (keyboard == null) {
            return CapsMode.OFF;
        }
        return keyboard.mId.getElement().getCapsMode();
    }

    public String getCurrentKeyboardScript() {
        if (null == mKeyboardLayoutSet) {
            return ScriptUtils.SCRIPT_UNKNOWN;
        }
        return mKeyboardLayoutSet.getScript();
    }

    public void switchToSubtype(InputMethodSubtype subtype) {
        mLatinIME.switchToSubtype(subtype);
    }

    // used for debug
    public String getLocaleAndConfidenceInfo() {
        return mLatinIME.getLocaleAndConfidenceInfo();
    }

    public LatinIME getLatinIME() {
        return mLatinIME;
    }

    /** Marks the theme as outdated. The theme will be reloaded next time the keyboard is shown.
     *  If the keyboard is currently showing, theme will be reloaded immediately. */
    public void setThemeNeedsReload() {
        mThemeNeedsReload = true;
        if (mLatinIME == null || !mLatinIME.isInputViewShown())
            return; // will be reloaded right before showing IME

        // Hide and show IME, showing will trigger the reload.
        // Reloading while IME is shown is glitchy, and hiding / showing is so fast the user shouldn't notice.
        mLatinIME.hideWindow();
        try {
            mLatinIME.showWindow(true);
        } catch (IllegalStateException e) {
            // in tests isInputViewShown returns true, but showWindow throws "IllegalStateException: Window token is not set yet."
        }
    }
}
