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

import static android.os.Trace.TRACE_TAG_APP;

import static com.android.app.animation.Interpolators.EMPHASIZED;
import static com.android.app.animation.Interpolators.FAST_OUT_SLOW_IN;
import static com.android.launcher3.Utilities.shouldReduceWorkspaceBlurUsage;
import static com.android.launcher3.util.Executors.getTaskbarUiThread;

import android.animation.Animator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.Trace;
import android.util.AttributeSet;
import android.util.Log;
import android.view.CrossWindowBlurListeners;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.ViewRootImpl;
import android.view.animation.Interpolator;
import android.window.OnBackInvokedDispatcher;

import androidx.annotation.Nullable;

import com.android.launcher3.DeviceProfile;
import com.android.launcher3.Insettable;
import com.android.launcher3.R;
import com.android.launcher3.anim.AnimatorListeners;
import com.android.launcher3.anim.PendingAnimation;
import com.android.launcher3.taskbar.TaskbarUiState;
import com.android.launcher3.taskbar.allapps.TaskbarAllAppsViewController.TaskbarAllAppsCallbacks;
import com.android.launcher3.taskbar.overlay.TaskbarOverlayContext;
import com.android.launcher3.util.Themes;
import com.android.launcher3.views.AbstractSlideInView;

import java.util.function.Consumer;

/** Wrapper for taskbar all apps with slide-in behavior. */
public class TaskbarAllAppsSlideInView extends AbstractSlideInView<TaskbarOverlayContext>
        implements Insettable, DeviceProfile.OnDeviceProfileChangeListener {
    private static final String TAG = "TaskbarAllAppsSlideInView";

    /**
     * The desktop's floating panel opens and closes like the PC's other panels at the bars
     * (SystemUI's PcPanelMotion, PcClipboard's PanelMotion): 300 ms on the notification shade's
     * curve, rising taskbar_all_apps_sheet_slide_distance out of the taskbar while it fades in.
     * Change them together.
     */
    private static final int FLOATING_PANEL_DURATION_MS = 300;

    private final Handler mHandler;
    private final int mMaxBlurRadius;
    private final Consumer<Boolean> mWindowBlurListener = blursEnabled -> {
        // Window blurs came back or went away: give the window its radius again.
        this.mAppliedBlurRadius = -1;
        invalidate();
    };

    private TaskbarAllAppsContainerView mAppsView;

    /** Outline of the floating panel, for its shadow: the visible part of the apps view. */
    private final ViewOutlineProvider mFloatingPanelOutline = new ViewOutlineProvider() {
        @Override
        public void getOutline(View view, Outline outline) {
            View panel = mAppsView.getVisibleContainerView();
            int left = mAppsView.getLeft() + panel.getLeft();
            int top = mAppsView.getTop() + panel.getTop() + (int) mAppsView.getTranslationY();
            outline.setRoundRect(left, top, left + panel.getWidth(), top + panel.getHeight(),
                    Themes.getDialogCornerRadius(getContext()));
        }
    };
    /**
     * Clip of the floating panel's list: it reaches the panel's bottom edge, and a square clip
     * left the apps cut straight across the panel's rounded bottom corners (#444). The top runs
     * a radius above the list, so only the bottom corners are round.
     */
    private final ViewOutlineProvider mFloatingListOutline = new ViewOutlineProvider() {
        @Override
        public void getOutline(View view, Outline outline) {
            float radius = Themes.getDialogCornerRadius(getContext());
            outline.setRoundRect(0, -(int) radius, view.getMeasuredWidth(),
                    view.getMeasuredHeight() + getBottomOffsetPx(), radius);
        }
    };
    private float mShiftRange;
    private int mBlurRadius;
    // The window blur radius last given to the overlay window; -1 before the first frame.
    private int mAppliedBlurRadius = -1;
    private @Nullable Runnable mShowOnFullyAttachedToWindowRunnable;

    // Initialized in init.
    private TaskbarAllAppsCallbacks mAllAppsCallbacks;
    private TaskbarUiState mTaskbarUiState;

    public TaskbarAllAppsSlideInView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public TaskbarAllAppsSlideInView(Context context, AttributeSet attrs,
            int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mHandler = new Handler(Looper.myLooper());
        // The desktop's floating panel blurs only the screen behind it (TaskbarAllAppsContainerView
        // #drawFloatingSheetBlur), not the whole screen around it (#248).
        mMaxBlurRadius = shouldReduceWorkspaceBlurUsage(context) || isFloatingPanel()
                ? 0
                : getResources().getDimensionPixelSize(R.dimen.max_depth_blur_radius_enhanced);
    }

    void init(TaskbarAllAppsCallbacks callbacks, TaskbarUiState taskbarUiState) {
        mAllAppsCallbacks = callbacks;
        mTaskbarUiState = taskbarUiState;
    }

    /** Opens the all apps view. */
    void show(boolean animate) {
        if (mIsOpen || mOpenCloseAnimation.getAnimationPlayer().isRunning()) {
            return;
        }
        mIsOpen = true;
        mTaskbarUiState.setTaskbarAllAppsOpen(true);

        addOnAttachStateChangeListener(new OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                removeOnAttachStateChangeListener(this);
                // Wait for view and its descendants to be fully attached before starting open.
                mShowOnFullyAttachedToWindowRunnable = () -> showOnFullyAttachedToWindow(animate);
                mHandler.post(mShowOnFullyAttachedToWindowRunnable);
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                removeOnAttachStateChangeListener(this);
            }
        });
        attachToContainer();
    }

    private void showOnFullyAttachedToWindow(boolean animate) {
        if (mActivityContext.isAllAppsBackgroundBlurEnabled()) {
            ViewRootImpl overlayVri = mActivityContext.getRootView().getViewRootImpl();
            if (overlayVri == null) {
                Log.w(TAG, "overlayVRI is null, cannot notifyRendererOfExpensiveFrame()");
            } else {
                Trace.instantForTrack(TRACE_TAG_APP, TAG, "notifyRendererForGpuLoadUp");
                overlayVri.notifyRendererForGpuLoadUp("opening taskbar all apps");
                overlayVri.notifyRendererOfExpensiveFrame();
            }
        }
        mAllAppsCallbacks.onAllAppsTransitionStart(true);

        boolean isAnimatingToAllApps = mAllAppsCallbacks.isStateTransitionToAllAppsInProgress();
        if (animate || isAnimatingToAllApps) {
            // For any animation (potentially user-controlled), ensure the listeners are registered.
            setUpOpenAnimation(getOpenDuration());
        } else {
            // If we are not animating, we can jump to the end state.
            mAllAppsCallbacks.onAllAppsTransitionEnd(true);
            setTranslationShift(TRANSLATION_SHIFT_OPENED);
            mBlurRadius = mMaxBlurRadius;
            return;
        }

        // If an animation was requested, start it.
        if (animate) {
            Animator animator = mOpenCloseAnimation.getAnimationPlayer();
            animator.setInterpolator(getIdleInterpolator());
            animator.addListener(AnimatorListeners.forEndCallback(() -> {
                if (mIsOpen) {
                    mAllAppsCallbacks.onAllAppsTransitionEnd(true);
                }
            }));
            animator.start();
        }
    }

    @Override
    protected void onOpenCloseAnimationPending(PendingAnimation animation) {
        final boolean isOpening = mToTranslationShift == TRANSLATION_SHIFT_OPENED;
        mAllAppsCallbacks.onAllAppsAnimationPending(animation, isOpening);
    }

    /** The apps container inside this view. */
    TaskbarAllAppsContainerView getAppsView() {
        return mAppsView;
    }

    @Override
    protected void handleClose(boolean animate) {
        if (mShowOnFullyAttachedToWindowRunnable != null) {
            mHandler.removeCallbacks(mShowOnFullyAttachedToWindowRunnable);
            mShowOnFullyAttachedToWindowRunnable = null;
        }
        if (mIsOpen) {
            mAllAppsCallbacks.onAllAppsTransitionStart(false);
        }
        handleClose(animate, getCloseDuration());
        mTaskbarUiState.setTaskbarAllAppsOpen(false);
    }

    @Override
    protected void onCloseComplete() {
        mAllAppsCallbacks.onAllAppsTransitionEnd(false);
        super.onCloseComplete();
    }

    @Override
    protected Interpolator getIdleInterpolator() {
        return isFloatingPanel() ? FAST_OUT_SLOW_IN : EMPHASIZED;
    }

    private long getOpenDuration() {
        return isFloatingPanel() ? FLOATING_PANEL_DURATION_MS : mAllAppsCallbacks.getOpenDuration();
    }

    private long getCloseDuration() {
        return isFloatingPanel() ? FLOATING_PANEL_DURATION_MS : mAllAppsCallbacks.getCloseDuration();
    }

    @Override
    protected boolean isOfType(int type) {
        return (type & TYPE_TASKBAR_ALL_APPS) != 0;
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        mAppsView = findViewById(R.id.apps_view);
        mContent = mAppsView;

        // Setup header protection for search bar, if enabled.
        mAppsView.setOnInvalidateHeaderListener(this::invalidate);

        DeviceProfile dp = mActivityContext.getDeviceProfile();
        setShiftRange(dp.getAllAppsProfile().getShiftRange());

        if (isFloatingPanel()) {
            setOutlineProvider(mFloatingPanelOutline);
            setElevation(getResources().getDimensionPixelSize(
                    R.dimen.taskbar_all_apps_sheet_elevation));
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mActivityContext.addOnDeviceProfileChangeListener(this);
        mAppsView.getAppsRecyclerViewContainer().setOutlineProvider(
                isFloatingPanel() ? mFloatingListOutline : mViewOutlineProvider);
        mAppsView.getAppsRecyclerViewContainer().setClipToOutline(true);
        OnBackInvokedDispatcher dispatcher = findOnBackInvokedDispatcher();
        if (dispatcher != null) {
            dispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this);
        }
        CrossWindowBlurListeners.getInstance()
                .addListener(getTaskbarUiThread(), mWindowBlurListener);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        mActivityContext.removeOnDeviceProfileChangeListener(this);
        mAppsView.getAppsRecyclerViewContainer().setOutlineProvider(null);
        mAppsView.getAppsRecyclerViewContainer().setClipToOutline(false);
        OnBackInvokedDispatcher dispatcher = findOnBackInvokedDispatcher();
        if (dispatcher != null) {
            dispatcher.unregisterOnBackInvokedCallback(this);
        }
        CrossWindowBlurListeners.getInstance().removeListener(mWindowBlurListener);
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        // We should call drawOnScrimWithBottomOffset() rather than drawOnScrimWithScale(). Because
        // for taskbar all apps, the scrim view is a child view of AbstractSlideInView. Thus scaling
        // down in AbstractSlideInView#onScaleProgressChanged() with SCALE_PROPERTY has already
        // done the job - there is no need to re-apply scale effect here. But it also means we need
        // to pass extra bottom offset to background scrim to fill the bottom gap during predictive
        // back swipe.
        mAppsView.drawOnScrimWithBottomOffset(canvas, getBottomOffsetPx());
        // A transaction for the window's blur only when its radius changes, not on every frame
        // (the floating panel keeps it at 0 and blurs only behind itself).
        if (mBlurRadius != mAppliedBlurRadius) {
            mAppliedBlurRadius = mBlurRadius;
            mActivityContext.getOverlayController().setBackgroundBlurRadius(mBlurRadius);
        }
        super.dispatchDraw(canvas);
    }

    @Override
    protected void setTranslationShift(float shift) {
        super.setTranslationShift(shift);
        mBlurRadius = (int) (mMaxBlurRadius * (1 - shift));
        setScrimAlpha(1 - shift);
        if (isFloatingPanel()) {
            // The floating panel fades in while it slides up a short distance.
            setAlpha(1 - shift);
            mAppsView.updateSheetBlurAlpha();
            invalidateOutline();
            updateContentLayer(shift);
        }
    }

    /**
     * While the floating panel moves and fades, its apps are drawn once into a layer that each
     * frame only moves and fades, instead of the whole list being drawn again every frame (#370).
     * Its layer goes once the panel is fully open or closed, so the list scrolls and changes as
     * usual.
     */
    private void updateContentLayer(float shift) {
        int layerType = shift > TRANSLATION_SHIFT_OPENED && shift < TRANSLATION_SHIFT_CLOSED
                ? LAYER_TYPE_HARDWARE
                : LAYER_TYPE_NONE;
        if (mAppsView.getLayerType() != layerType) {
            mAppsView.setLayerType(layerType, null);
        }
    }

    /**
     * The floating panel fades by drawing its glass and its apps' layer with its alpha, not through
     * an offscreen copy of the whole panel each frame (#370). That also keeps the shadow out from
     * under the glass while it fades, as it is once open.
     */
    @Override
    public boolean hasOverlappingRendering() {
        return !isFloatingPanel();
    }

    /** Whether All Apps is the desktop's floating panel above the taskbar. */
    private boolean isFloatingPanel() {
        return getResources().getBoolean(R.bool.desktop_form_factor);
    }

    @Override
    protected int getBottomOffsetPx() {
        return DesktopAllAppsSheetGeometry.backgroundBottomOffset(
                isFloatingPanel(), super.getBottomOffsetPx());
    }

    public void setAnimationPlayFraction(float progress) {
        mOpenCloseAnimation.setPlayFraction(progress);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        setTranslationShift(mTranslationShift);
    }

    @Override
    protected int getScrimColor(Context context) {
        // The desktop stays visible around the floating panel: no scrim (-1).
        if (context.getResources().getBoolean(R.bool.desktop_form_factor)) {
            return -1;
        }
        return Themes.getAttrColor(context, R.attr.allAppsScrimColor);
    }

    @Override
    public boolean onControllerInterceptTouchEvent(MotionEvent ev) {
        if (ev.getAction() == MotionEvent.ACTION_DOWN) {
            mNoIntercept = !mAppsView.shouldContainerScroll(ev)
                    || getTopOpenViewWithType(
                            mActivityContext, TYPE_TOUCH_CONTROLLER_NO_INTERCEPT) != null;
        }
        return super.onControllerInterceptTouchEvent(ev);
    }

    @Override
    public void setInsets(Rect insets) {
        mAppsView.setInsets(insets);
    }

    @Override
    public void onDeviceProfileChanged(DeviceProfile dp) {
        setShiftRange(dp.getAllAppsProfile().getShiftRange());
        setTranslationShift(TRANSLATION_SHIFT_OPENED);
        mBlurRadius = mMaxBlurRadius;
    }

    private void setShiftRange(float shiftRange) {
        mShiftRange = shiftRange;
    }

    @Override
    protected float getShiftRange() {
        if (isFloatingPanel()) {
            return getResources().getDimensionPixelSize(
                    R.dimen.taskbar_all_apps_sheet_slide_distance);
        }
        return mShiftRange;
    }

    @Override
    protected boolean isEventOverContent(MotionEvent ev) {
        return getPopupContainer().isEventOverView(mAppsView.getVisibleContainerView(), ev);
    }

    @Override
    protected boolean isOpeningAnimationRunning() {
        return super.isOpeningAnimationRunning()
                || mAllAppsCallbacks.isStateTransitionToAllAppsInProgress();
    }

    /**
     * In taskbar all apps search mode, we should scale down content inside all apps, rather
     * than the whole all apps bottom sheet, to indicate we will navigate back within the all apps.
     */
    @Override
    public boolean shouldAnimateContentViewInBackSwipe() {
        return mAllAppsCallbacks.canHandleSearchBackInvoked();
    }

    @Override
    protected void onUserSwipeToDismissProgressChanged() {
        super.onUserSwipeToDismissProgressChanged();
        mAppsView.setClipChildren(!mIsDismissInProgress);
        mAppsView.getAppsRecyclerViewContainer().setClipChildren(!mIsDismissInProgress);
    }

    @Override
    public void onBackInvoked() {
        if (mAllAppsCallbacks.handleSearchBackInvoked()) {
            // We need to scale back taskbar all apps if we navigate back within search inside all
            // apps
            post(this::animateSwipeToDismissProgressToStart);
        } else {
            super.onBackInvoked();
        }
    }
}
