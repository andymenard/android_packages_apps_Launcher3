/*
 * Copyright (C) 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.launcher3.taskbar.allapps;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewRootImpl;

import androidx.annotation.Nullable;

import com.android.internal.graphics.drawable.BackgroundBlurDrawable;
import com.android.launcher3.R;
import com.android.launcher3.allapps.ActivityAllAppsContainerView;
import com.android.launcher3.taskbar.overlay.TaskbarOverlayContext;
import com.android.launcher3.taskbar.pc.PcBar;
import com.android.launcher3.util.WindowBlurState;

import java.util.Optional;

/** All apps container accessible from taskbar. */
public class TaskbarAllAppsContainerView extends
        ActivityAllAppsContainerView<TaskbarOverlayContext> {

    private @Nullable OnInvalidateHeaderListener mOnInvalidateHeaderListener;
    // The PC's floating panel: the screen behind it blurred, a blur region of the window.
    private @Nullable BackgroundBlurDrawable mSheetBlur;

    public TaskbarAllAppsContainerView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public TaskbarAllAppsContainerView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    void setOnInvalidateHeaderListener(OnInvalidateHeaderListener onInvalidateHeaderListener) {
        mOnInvalidateHeaderListener = onInvalidateHeaderListener;
    }

    @Override
    public void invalidateHeader() {
        super.invalidateHeader();
        Optional.ofNullable(mOnInvalidateHeaderListener).ifPresent(
                OnInvalidateHeaderListener::onInvalidateHeader);
    }

    @Override
    protected boolean isFloatingSheet() {
        return getResources().getBoolean(R.bool.desktop_form_factor);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        if (!isFloatingSheet()) {
            return;
        }
        // A floating panel opens from the taskbar button and the keyboard; it has no handle.
        findViewById(R.id.bottom_sheet_handle).setVisibility(GONE);
        findViewById(R.id.bottom_sheet_handle_area).setVisibility(GONE);
    }

    @Override
    public void setInsets(Rect insets) {
        super.setInsets(insets);
        if (!isFloatingSheet()) {
            return;
        }
        // The floating panel is exactly as wide as this view (TaskbarAllAppsController sizes it),
        // so the panel needs no side margins; the search field keeps the inner padding.
        setPadding(0, getPaddingTop(), 0, getPaddingBottom());
        int innerPadding =
                getResources().getDimensionPixelSize(R.dimen.taskbar_all_apps_sheet_inner_padding);
        MarginLayoutParams searchLp = (MarginLayoutParams) getSearchView().getLayoutParams();
        searchLp.topMargin = innerPadding;
        searchLp.setMarginStart(innerPadding);
        searchLp.setMarginEnd(innerPadding);
        getSearchView().setLayoutParams(searchLp);
    }

    /** The floating panel has glass whenever the taskbar has it: the same window blur state. */
    @Override
    protected boolean isBackgroundBlurEnabled() {
        return isFloatingSheet()
                ? WindowBlurState.getInstance(getContext()).getValue()
                : super.isBackgroundBlurEnabled();
    }

    /**
     * The floating panel is frosted like the taskbar (#248): the palette's tone, translucent, a
     * little denser than the bar for its text.
     */
    @Override
    protected int getBackgroundColorOverBlur() {
        return isFloatingSheet()
                ? PcBar.glassPanelColor(getContext())
                : super.getBackgroundColorOverBlur();
    }

    /**
     * The floating panel's blur region is made as soon as the panel is in its window, before its
     * first frame. A blur region only reaches the screen from the frame after the one that made it
     * or showed it, so one made while drawing (as before) left the first frames of the panel
     * without its blur: a flat, unblurred flash as the Start menu opened.
     */
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        ensureSheetBlur();
    }

    private @Nullable BackgroundBlurDrawable ensureSheetBlur() {
        if (mSheetBlur != null || !isFloatingSheet() || !isBackgroundBlurEnabled()) {
            return mSheetBlur;
        }
        ViewRootImpl root = getViewRootImpl();
        if (root == null) {
            return null;
        }
        mSheetBlur = root.createBackgroundBlurDrawable();
        mSheetBlur.setBlurRadius(PcBar.glassBlurRadiusPx(getContext()));
        updateSheetBlurAlpha();
        return mSheetBlur;
    }

    /**
     * The panel's alpha changed (it fades in and out): the blur follows it now, out of the draw,
     * so the blur region is shown or hidden on the same frame as the panel.
     */
    void updateSheetBlurAlpha() {
        if (mSheetBlur == null) {
            return;
        }
        View parent = (View) getParent();
        float alpha = getAlpha() * (parent != null ? parent.getAlpha() : 1f);
        mSheetBlur.setAlpha(Math.round(alpha * 255));
    }

    /** The floating panel blurs only the screen behind it (#248), and fades with the panel. */
    @Override
    protected void drawFloatingSheetBlur(Canvas canvas, RectF bounds, float[] radii) {
        BackgroundBlurDrawable blur = ensureSheetBlur();
        if (blur == null) {
            return;
        }
        // Path radii go clockwise from the top left; the drawable takes TL, TR, BL, BR.
        blur.setCornerRadius(radii[0], radii[2], radii[6], radii[4]);
        updateSheetBlurAlpha();
        blur.setBounds(Math.round(bounds.left), Math.round(bounds.top),
                Math.round(bounds.right), Math.round(bounds.bottom));
        blur.draw(canvas);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (mSheetBlur != null) {
            mSheetBlur.setVisible(false, false);
            mSheetBlur = null;
        }
    }

    @Override
    public boolean isInAllApps() {
        // All apps is always open
        return true;
    }

    interface OnInvalidateHeaderListener {
        void onInvalidateHeader();
    }
}
