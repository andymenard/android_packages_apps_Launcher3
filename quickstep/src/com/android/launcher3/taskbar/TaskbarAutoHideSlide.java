/*
 * Copyright (C) 2026 The LineageOS Project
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
package com.android.launcher3.taskbar;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.View;
import android.view.animation.PathInterpolator;

/**
 * Slides the auto hidden taskbar in from the screen's bottom edge and out over it. The taskbar's
 * window is a thin strip while hidden: it takes its full size before the bar slides in, and only
 * becomes the strip once the bar has slid out ({@code onHidden}). Used on the taskbar's own thread.
 *
 * It scrolls what the view draws and leaves the view in its place: a translated view is no longer
 * under the pointer for its parent, and the hidden bar missed the hover that shows it.
 *
 * SystemUI's StatusBarAutoHideSlide moves the status half of the single bar with the same durations
 * and curves: change them together.
 */
class TaskbarAutoHideSlide {
    private static final long SHOW_DURATION_MS = 220;
    private static final long HIDE_DURATION_MS = 180;

    private final View mView;
    private final Runnable mOnHidden;
    private ValueAnimator mAnimator;
    private boolean mIsHiding;

    TaskbarAutoHideSlide(View view, Runnable onHidden) {
        mView = view;
        mOnHidden = onHidden;
    }

    /** Whether the bar is on its way out, so its window still needs its full size. */
    boolean isHiding() {
        return mAnimator != null && mIsHiding;
    }

    /** Slides the bar in, from where a slide out left it, or else from {@code distance} below. */
    void show(int distance) {
        float from = mAnimator != null ? getOffset() : distance;
        start(false, from, 0, SHOW_DURATION_MS);
    }

    /** Slides the bar out by {@code distance}, from where it is now. */
    void hide(int distance) {
        start(true, getOffset(), distance, HIDE_DURATION_MS);
    }

    /** Stops a slide and puts the bar in its place, without calling {@code onHidden}. */
    void reset() {
        stop();
        setOffset(0);
    }

    private void start(boolean isHiding, float from, float to, long durationMs) {
        stop();
        mIsHiding = isHiding;
        setOffset(from);
        ValueAnimator animator = ValueAnimator.ofFloat(from, to);
        mAnimator = animator;
        animator.setDuration(durationMs);
        // Fast at first on the way in, gathering speed on the way out.
        animator.setInterpolator(isHiding
                ? new PathInterpolator(0.3f, 0f, 0.8f, 0.15f)
                : new PathInterpolator(0.05f, 0.7f, 0.1f, 1f));
        animator.addUpdateListener(a -> setOffset((float) a.getAnimatedValue()));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                // Not for a slide that stop() replaced: its end is not the bar's.
                if (mAnimator != animation) {
                    return;
                }
                mAnimator = null;
                if (isHiding) {
                    mOnHidden.run();
                }
            }
        });
        animator.start();
    }

    /** How far below its place the bar is drawn. */
    private float getOffset() {
        return -mView.getScrollY();
    }

    private void setOffset(float offset) {
        mView.setScrollY(-Math.round(offset));
    }

    private void stop() {
        ValueAnimator animator = mAnimator;
        mAnimator = null;
        if (animator != null) {
            animator.cancel();
        }
    }
}
