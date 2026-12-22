/*
 * Copyright (C) 2023 The Android Open Source Project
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

import static android.view.MotionEvent.ACTION_HOVER_ENTER;
import static android.view.MotionEvent.ACTION_HOVER_EXIT;
import static android.view.MotionEvent.ACTION_HOVER_MOVE;
import static android.view.View.ALPHA;

import static com.android.launcher3.AbstractFloatingView.TYPE_ACTION_POPUP;
import static com.android.launcher3.AbstractFloatingView.TYPE_FOLDER;
import static com.android.launcher3.taskbar.TaskbarActivityContext.TASKBAR_WINDOW_HOVER_PREVIEW;
import static com.android.launcher3.taskbar.TaskbarAutohideSuspendController.FLAG_AUTOHIDE_SUSPEND_HOVERING_ICONS;
import static com.android.launcher3.util.Executors.UI_HELPER_EXECUTOR;

import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Outline;
import android.graphics.Rect;
import android.text.TextUtils;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.launcher3.AbstractFloatingView;
import com.android.launcher3.BubbleTextView;
import com.android.launcher3.R;
import com.android.launcher3.Utilities;
import com.android.launcher3.apppairs.AppPairIcon;
import com.android.launcher3.folder.FolderIcon;
import com.android.quickstep.SystemUiProxy;
import com.android.systemui.shared.recents.model.Task;
import com.android.launcher3.views.ArrowTipView;
import com.android.systemui.shared.recents.model.ThumbnailData;
import com.android.systemui.shared.system.ActivityManagerWrapper;
import com.android.wm.shell.shared.desktopmode.DesktopTaskToFrontReason;

import java.util.ArrayList;
import java.util.List;

/**
 * Controls showing a tooltip in the taskbar above each icon when it is hovered.
 */
public class TaskbarHoverToolTipController implements View.OnHoverListener {
    // Short duration to reveal tooltip, as it is positioned in the x/y via a post() call in
    // parallel with the open animation. An instant animation could show in the wrong location.
    private static final int HOVER_TOOL_TIP_REVEAL_DURATION = 15;
    // How long the pointer may stay outside both the icon and the preview before it closes.
    private static final int HOVER_PREVIEW_CLOSE_DELAY_MS = 300;
    // The thumbnails never shrink below this fraction of their preferred size.
    private static final float HOVER_PREVIEW_MIN_SCALE = 0.5f;

    // The controller whose preview is open, so moving to another icon replaces it.
    private static TaskbarHoverToolTipController sPreviewOwner;

    private final TaskbarActivityContext mActivity;
    private final ViewGroup mContainer;
    private final View mHoverView;
    private final ArrowTipView mHoverToolTipView;
    private final ArrowTipView mHoverPreviewView;
    private final Runnable mClosePreviewRunnable = this::closeHoverPreview;
    private final int mYOffset;
    // Bumped on every hover enter and exit, so a late thumbnail load can tell it is stale.
    private int mHoverGeneration;

    public TaskbarHoverToolTipController(TaskbarActivityContext activity, ViewGroup container,
            View hoverView) {
        mActivity = activity;
        mContainer = container;
        mHoverView = hoverView;

        ContextThemeWrapper arrowContextWrapper = new ContextThemeWrapper(mActivity,
                R.style.ArrowTipTaskbarStyle);
        mHoverToolTipView = new ArrowTipView(arrowContextWrapper, /* isPointingUp = */ false,
                R.layout.arrow_toast);
        int verticalPadding = arrowContextWrapper.getResources().getDimensionPixelSize(
                R.dimen.taskbar_tooltip_vertical_padding);
        int horizontalPadding = arrowContextWrapper.getResources().getDimensionPixelSize(
                R.dimen.taskbar_tooltip_horizontal_padding);
        mHoverToolTipView.findViewById(R.id.text).setPadding(horizontalPadding, verticalPadding,
                horizontalPadding, verticalPadding);
        mHoverToolTipView.setAlpha(0);
        mYOffset = arrowContextWrapper.getResources().getDimensionPixelSize(
                R.dimen.taskbar_tooltip_y_offset);

        AnimatorSet hoverOpenAnimator = new AnimatorSet();
        ObjectAnimator alphaOpenAnimator = ObjectAnimator.ofFloat(mHoverToolTipView, ALPHA, 0f, 1f);
        hoverOpenAnimator.play(alphaOpenAnimator);
        hoverOpenAnimator.setDuration(HOVER_TOOL_TIP_REVEAL_DURATION);
        mHoverToolTipView.setCustomOpenAnimation(hoverOpenAnimator);

        mHoverToolTipView.addOnLayoutChangeListener(
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    mHoverToolTipView.setPivotY(bottom);
                    mHoverToolTipView.setY(mContainer.getTop() - mYOffset - (bottom - top));
                });

        mHoverPreviewView = new HoverPreviewView(arrowContextWrapper);
        mHoverPreviewView.setOnHoverListener(this::onPreviewHover);
        mHoverPreviewView.setOnClosedCallback(this::onHoverPreviewClosed);
        mHoverPreviewView.setAlpha(0);
        AnimatorSet previewOpenAnimator = new AnimatorSet();
        previewOpenAnimator.play(ObjectAnimator.ofFloat(mHoverPreviewView, ALPHA, 0f, 1f));
        previewOpenAnimator.setDuration(HOVER_TOOL_TIP_REVEAL_DURATION);
        mHoverPreviewView.setCustomOpenAnimation(previewOpenAnimator);
        mHoverPreviewView.addOnLayoutChangeListener(
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    mHoverPreviewView.setPivotY(bottom);
                    mHoverPreviewView.setY(mContainer.getTop() - mYOffset - (bottom - top));
                });
        // The taskbar window grows to fullscreen when the preview opens, which moves the taskbar
        // down in it: the preview follows.
        mContainer.addOnLayoutChangeListener(
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    if (mHoverPreviewView.isOpen() && top != oldTop) {
                        mHoverPreviewView.setY(top - mYOffset - mHoverPreviewView.getHeight());
                    }
                });
    }

    @Override
    public boolean onHover(View v, MotionEvent event) {
        // If hover leaves a taskbar icon animate the tooltip closed. The preview stays until the
        // pointer has left both the icon and the preview.
        if (event.getAction() == ACTION_HOVER_EXIT) {
            mHoverGeneration++;
            mHoverToolTipView.close(/* animate= */ false);
            if (mHoverPreviewView.isOpen()) {
                schedulePreviewClose();
                return false;
            }
            mActivity.setAutohideSuspendFlag(FLAG_AUTOHIDE_SUSPEND_HOVERING_ICONS, false);
        } else if (event.getAction() == ACTION_HOVER_ENTER) {
            mHoverGeneration++;
            mActivity.setAutohideSuspendFlag(FLAG_AUTOHIDE_SUSPEND_HOVERING_ICONS, true);
            cancelPreviewClose();
            if (mHoverPreviewView.isOpen()) {
                return false;
            }
            maybeRevealHoverToolTip();
            maybeRevealHoverPreview();
        }
        return false;
    }

    private boolean onPreviewHover(View v, MotionEvent event) {
        int action = event.getAction();
        if (action == ACTION_HOVER_ENTER || action == ACTION_HOVER_MOVE) {
            cancelPreviewClose();
        } else if (action == ACTION_HOVER_EXIT) {
            schedulePreviewClose();
        }
        return false;
    }

    private void schedulePreviewClose() {
        mContainer.removeCallbacks(mClosePreviewRunnable);
        mContainer.postDelayed(mClosePreviewRunnable, HOVER_PREVIEW_CLOSE_DELAY_MS);
    }

    private void cancelPreviewClose() {
        mContainer.removeCallbacks(mClosePreviewRunnable);
    }

    private void closeHoverPreview() {
        cancelPreviewClose();
        mHoverPreviewView.close(/* animate= */ false);
    }

    /**
     * Gives back what the open preview took, whoever closed it: a click on an icon closes every
     * floating view, and the taskbar window stayed fullscreen, which kept an auto hidden taskbar
     * shown until another preview had opened and closed.
     */
    private void onHoverPreviewClosed() {
        cancelPreviewClose();
        mActivity.getControllers().taskbarInsetsController.setHoverPreviewView(null);
        mActivity.setTaskbarWindowFullscreen(false, TASKBAR_WINDOW_HOVER_PREVIEW);
        mActivity.setAutohideSuspendFlag(FLAG_AUTOHIDE_SUSPEND_HOVERING_ICONS, false);
        if (sPreviewOwner == this) {
            sPreviewOwner = null;
        }
    }

    private void maybeRevealHoverToolTip() {
        if (mHoverView == null) {
            return;
        }

        final String toolTipText = getToolTipText();
        if (TextUtils.isEmpty(toolTipText)) {
            return;
        }

        // Do not show tooltip if taskbar icons are transitioning to hotseat.
        if (mActivity.isIconAlignedWithHotseat()) {
            return;
        }
        if (mHoverView instanceof FolderIcon && !((FolderIcon) mHoverView).getIconVisible()) {
            return;
        }
        // Do not reveal if floating views such as folders or app pop-ups are open,
        // as these views will overlap and not look great.
        if (AbstractFloatingView.hasOpenView(mActivity, TYPE_FOLDER | TYPE_ACTION_POPUP)) {
            return;
        }

        Rect iconViewBounds = Utilities.getViewBounds(mHoverView);
        mHoverToolTipView.showAtLocation(toolTipText, iconViewBounds.centerX(),
                mContainer.getTop() - mYOffset, /* shouldAutoClose= */ false);
    }

    /**
     * Swaps the text tooltip for a preview with a thumbnail of each window of the hovered running
     * app, once the thumbnails are loaded.
     */
    private void maybeRevealHoverPreview() {
        if (!(mHoverView instanceof BubbleTextView btv)) {
            return;
        }
        final List<Task> tasks = mActivity.getControllers().taskbarRecentAppsController
                .getTasksOfTag(btv.getTag());
        if (tasks.isEmpty()) {
            return;
        }
        final int generation = mHoverGeneration;
        UI_HELPER_EXECUTOR.execute(() -> {
            List<PreviewItem> items = loadPreviewItems(tasks, btv.getText().toString());
            mHoverView.post(() -> {
                if (generation == mHoverGeneration && !items.isEmpty()) {
                    showHoverPreview(items);
                }
            });
        });
    }

    private List<PreviewItem> loadPreviewItems(List<Task> tasks, String appLabel) {
        ActivityManagerWrapper am = ActivityManagerWrapper.getInstance();
        List<PreviewItem> items = new ArrayList<>();
        for (Task task : tasks) {
            // A fresh snapshot of a visible window; the cached one when it cannot be taken
            // (a minimized window).
            ThumbnailData data = am.takeTaskThumbnail(task.key.id, /* lowResolution= */ false);
            if (data.getThumbnail() == null) {
                data = am.getTaskThumbnail(task.key.id, /* isLowResolution= */ false);
            }
            if (data.getThumbnail() == null) {
                data = am.getTaskThumbnail(task.key.id, /* isLowResolution= */ true);
            }
            if (data.getThumbnail() != null) {
                items.add(new PreviewItem(task.key.id, getWindowTitle(task, appLabel),
                        data.getThumbnail()));
            }
        }
        return items;
    }

    private String getWindowTitle(Task task, String appLabel) {
        if (!TextUtils.isEmpty(task.titleDescription)) {
            return task.titleDescription;
        }
        return TextUtils.isEmpty(task.title) ? appLabel : task.title;
    }

    private void showHoverPreview(List<PreviewItem> items) {
        if (AbstractFloatingView.hasOpenView(mActivity, TYPE_FOLDER | TYPE_ACTION_POPUP)) {
            return;
        }
        if (sPreviewOwner != null && sPreviewOwner != this) {
            sPreviewOwner.closeHoverPreview();
        }
        sPreviewOwner = this;
        fillPreviews(items);
        mHoverToolTipView.close(/* animate= */ false);
        Rect iconViewBounds = Utilities.getViewBounds(mHoverView);
        mActivity.getControllers().taskbarInsetsController.setHoverPreviewView(mHoverPreviewView);
        // The preview is taller than the taskbar window, which clipped it to a thin strip.
        mActivity.setTaskbarWindowFullscreen(true, TASKBAR_WINDOW_HOVER_PREVIEW);
        ((HoverPreviewView) mHoverPreviewView).showAbove(iconViewBounds.centerX(),
                mContainer.getTop() - mYOffset);
    }

    private void fillPreviews(List<PreviewItem> items) {
        Resources res = mActivity.getResources();
        int width = res.getDimensionPixelSize(R.dimen.taskbar_hover_preview_width);
        int maxHeight = res.getDimensionPixelSize(R.dimen.taskbar_hover_preview_max_height);
        int minCellWidth = res.getDimensionPixelSize(R.dimen.taskbar_hover_preview_min_cell_width);
        int spacing = res.getDimensionPixelSize(R.dimen.taskbar_hover_preview_spacing);
        int cardPadding = res.getDimensionPixelSize(R.dimen.taskbar_hover_preview_padding);

        // Each window keeps the aspect ratio of its snapshot: scale to fit the preferred box.
        int[][] sizes = new int[items.size()][2];
        int totalWidth = 0;
        for (int i = 0; i < items.size(); i++) {
            Bitmap bitmap = items.get(i).thumbnail;
            float scale = Math.min((float) width / bitmap.getWidth(),
                    (float) maxHeight / bitmap.getHeight());
            sizes[i][0] = Math.max(1, Math.round(bitmap.getWidth() * scale));
            sizes[i][1] = Math.max(1, Math.round(bitmap.getHeight() * scale));
            totalWidth += Math.max(sizes[i][0], Math.min(width, minCellWidth)) + 2 * spacing;
        }

        // Shrink all windows evenly when they do not fit the screen.
        int available = mActivity.getDragLayer().getWidth() - 2 * cardPadding
                - 2 * res.getDimensionPixelSize(R.dimen.widget_picker_education_tip_min_margin);
        float shrink = totalWidth <= available ? 1f
                : Math.max(HOVER_PREVIEW_MIN_SCALE, (float) available / totalWidth);

        LinearLayout previews = mHoverPreviewView.findViewById(R.id.previews);
        previews.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(mHoverPreviewView.getContext());
        for (int i = 0; i < items.size(); i++) {
            int w = Math.round(sizes[i][0] * shrink);
            int h = Math.round(sizes[i][1] * shrink);
            int cellWidth = Math.max(w, Math.round(Math.min(width, minCellWidth) * shrink));
            previews.addView(createPreviewItem(inflater, previews, items.get(i), w, h,
                    cellWidth));
        }
    }

    private View createPreviewItem(LayoutInflater inflater, ViewGroup parent, PreviewItem item,
            int thumbnailWidth, int thumbnailHeight, int cellWidth) {
        View view = inflater.inflate(R.layout.taskbar_hover_preview_item, parent, false);
        ((TextView) view.findViewById(R.id.title)).setText(item.title);

        float radius = mActivity.getResources().getDimension(
                R.dimen.taskbar_hover_preview_corner_radius);
        ImageView image = view.findViewById(R.id.thumbnail);
        image.setImageBitmap(item.thumbnail);
        image.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View outlineView, Outline outline) {
                outline.setRoundRect(0, 0, outlineView.getWidth(), outlineView.getHeight(),
                        radius);
            }
        });
        image.setClipToOutline(true);
        LinearLayout.LayoutParams imageParams = new LinearLayout.LayoutParams(thumbnailWidth,
                thumbnailHeight);
        imageParams.gravity = Gravity.CENTER_HORIZONTAL;
        image.setLayoutParams(imageParams);

        int padding = view.getPaddingLeft() + view.getPaddingRight();
        view.setLayoutParams(new LinearLayout.LayoutParams(cellWidth + padding,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        view.setOnHoverListener(this::onPreviewHover);
        view.setOnClickListener(v -> onPreviewItemClicked(item.taskId));
        return view;
    }

    private void onPreviewItemClicked(int taskId) {
        closeHoverPreview();
        // Blocking Shell call: off the main thread. Also restores the window if it is minimized.
        UI_HELPER_EXECUTOR.execute(() -> SystemUiProxy.INSTANCE.get(mActivity).showDesktopApp(
                taskId, /* transition= */ null, DesktopTaskToFrontReason.TASKBAR_TAP));
    }

    /** One window of the hovered app. */
    private static final class PreviewItem {
        final int taskId;
        final String title;
        final Bitmap thumbnail;

        PreviewItem(int taskId, String title, Bitmap thumbnail) {
            this.taskId = taskId;
            this.title = title;
            this.thumbnail = thumbnail;
        }
    }

    /** The preview card: takes pointer input instead of closing on the first touch. */
    private static final class HoverPreviewView extends ArrowTipView {
        HoverPreviewView(Context context) {
            super(context, /* isPointingUp= */ false, R.layout.taskbar_hover_preview);
        }

        @Override
        public boolean onControllerInterceptTouchEvent(MotionEvent ev) {
            // The windows in the card are clickable, so the touch must reach them.
            return false;
        }

        @Override
        protected boolean isFlipAllowed() {
            // The card always sits above the taskbar with the arrow on its bottom edge. It opens
            // while the taskbar window is still the thin strip and about to grow to fullscreen, so
            // measuring the room above the icon now would wrongly flip the arrow to the top edge.
            return false;
        }

        void showAbove(int arrowXCoord, int yCoord) {
            ViewGroup parent = mActivityContext.getDragLayer();
            if (parent.indexOfChild(this) < 0) {
                parent.addView(this);
                requestLayout();
            }
            showAtLocation(arrowXCoord, yCoord, yCoord,
                    getResources().getDimensionPixelSize(
                            R.dimen.widget_picker_education_tip_min_margin),
                    parent.getWidth(), parent.getHeight(), /* shouldAutoClose= */ false);
        }
    }

    private String getToolTipText() {
        if (mHoverView instanceof BubbleTextView btv) {
            return btv.getText().toString();
        } else if (mHoverView instanceof FolderIcon icon && icon.mInfo.title != null) {
            return icon.mInfo.title.toString();
        } else if (mHoverView instanceof AppPairIcon icon) {
            return icon.getTitleTextView().getText().toString();
        } else if (mHoverView instanceof TaskbarOverflowView icon) {
            return icon.getIsActive() ? null : icon.getTextForTooltipPopup();
        } else {
            return null;
        }
    }
}
