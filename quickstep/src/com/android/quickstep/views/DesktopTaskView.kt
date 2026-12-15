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
package com.android.quickstep.views

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.Rect.intersects
import android.graphics.RectF
import android.util.AttributeSet
import android.util.FloatProperty
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Display.INVALID_DISPLAY
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ancestors
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import com.android.internal.jank.Cuj.CUJ_LAUNCHER_APP_LAUNCH_FROM_RECENTS
import com.android.launcher3.AbstractFloatingView
import com.android.launcher3.R
import com.android.launcher3.dagger.ActivityContextComponent
import com.android.launcher3.logging.StatsLogManager.LauncherEvent.IGNORE
import com.android.launcher3.statehandlers.DesktopVisibilityController
import com.android.launcher3.statehandlers.DesktopVisibilityController.Companion.INACTIVE_DESK_ID
import com.android.launcher3.testing.TestLogging
import com.android.launcher3.testing.shared.TestProtocol
import com.android.launcher3.util.KFloatProperty
import com.android.launcher3.util.RunnableList
import com.android.launcher3.util.SplitConfigurationOptions
import com.android.launcher3.util.Themes
import com.android.launcher3.util.TransformingTouchDelegate
import com.android.launcher3.util.ViewPool
import com.android.launcher3.util.rects.lerpRect
import com.android.launcher3.util.rects.set
import com.android.launcher3.views.OptionsPopupView
import com.android.launcher3.views.OptionsPopupView.OptionItem
import com.android.quickstep.BaseContainerInterface
import com.android.quickstep.DesktopFullscreenDrawParams
import com.android.quickstep.FullscreenDrawParams
import com.android.quickstep.RemoteTargetGluer.RemoteTargetHandle
import com.android.quickstep.TaskOverlayFactory
import com.android.quickstep.TaskShortcutFactory
import com.android.quickstep.ViewUtils.addAccessibleChildToList
import com.android.quickstep.recents.domain.model.TaskLayoutConfig.DesktopLayoutConfig
import com.android.quickstep.recents.domain.model.TaskLayoutState.DesktopTaskLayoutState
import com.android.quickstep.recents.domain.model.TaskPosition.Hidden
import com.android.quickstep.recents.domain.model.TaskPosition.Rendered
import com.android.quickstep.recents.domain.usecase.DesktopLayoutUtils
import com.android.quickstep.recents.ui.viewmodel.TaskData
import com.android.quickstep.task.thumbnail.TaskContentView
import com.android.quickstep.task.thumbnail.TaskThumbnailView
import com.android.quickstep.util.DesktopTask
import com.android.quickstep.util.RecentsOrientedState
import com.android.quickstep.util.getRemoteTargetHandle
import com.android.systemui.shared.recents.model.Task
import com.android.systemui.shared.system.InteractionJankMonitorWrapper
import com.android.wm.shell.shared.desktopmode.DesktopModeTransitionSource
import kotlin.math.abs
import kotlin.math.roundToInt

/** TaskView that contains all tasks that are part of the desktop. */
class DesktopTaskView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    TaskView(
        context,
        attrs,
        type = TaskViewType.DESKTOP,
        thumbnailFullscreenParams = DesktopFullscreenDrawParams(context),
    ) {
    private val desktopTask: DesktopTask?
        get() = groupTask as? DesktopTask

    val deskId
        get() = desktopTask?.deskId ?: DesktopVisibilityController.INACTIVE_DESK_ID

    val selectedTaskId: Int?
        get() =
            taskContainers
                .firstOrNull { it.taskContentView.isFocused || it.taskContentView.isHovered }
                ?.task
                ?.key
                ?.id

    private val contentViewFullscreenParams = FullscreenDrawParams(context)

    private val taskContentViewPool =
        ViewPool<TaskContentView>(
            context,
            this,
            R.layout.task_content_view,
            VIEW_POOL_MAX_SIZE,
            VIEW_POOL_INITIAL_SIZE,
        )

    private val tempPointF = PointF()
    private val lastComputedTaskSize = Rect()
    private lateinit var iconView: IconAppChipView
    private lateinit var iconTouchDelegate: TransformingTouchDelegate
    private lateinit var contentView: DesktopTaskContentView
    private lateinit var backgroundView: View
    private lateinit var clearAllButton: Button
    private lateinit var addDeskButton: AddDesktopButton
    /** Add desktop and Clear all, at the top right corner of the desk, below the status bar. */
    private lateinit var deskButtons: LinearLayout
    /** The other desks, shown while a window is dragged, to drop it on one. */
    private lateinit var deskDropStrip: DeskDropStrip
    private var draggedContainer: TaskContainer? = null
    private val dragRestTranslation = PointF()

    /** Each window has its own, so that two fingers on two windows do not mix their gestures. */
    private fun createWindowDragListener() =
        WindowDragListener(
            ::onWindowDragStart,
            ::onWindowDragMove,
            ::onWindowDragEnd,
            ::onWindowLongPress,
            ::onWindowSwipeStart,
            ::onWindowSwipeMove,
            ::onWindowSwipeEnd,
        )
    private var swipedContainer: TaskContainer? = null
    private val swipeRestTranslation = PointF()

    /**
     * Controls the gradual transition from the default positions to the organized non-overlapping
     * positions.
     */
    var explodeProgress = 0.0f
        set(value) {
            field = value
            positionTaskWindows()
            if (::deskButtons.isInitialized) {
                deskButtons.alpha = value
                deskButtons.isInvisible = value <= 0f
            }
        }

    /**
     * When a task is removed, this controls the gradual transition from the previous organized task
     * positions to the new.
     */
    private var taskRemoveProgress = 0.0f
        set(value) {
            field = value
            positionTaskWindows()
        }

    private var taskRemoveAnimator: ObjectAnimator? = null

    // The id of the task that is being reordered to the front. This is used to animate the task
    // properly when it is minimized.
    private var taskIdReorderToFront: Int? = null

    var remoteTargetHandles: Array<RemoteTargetHandle>? = null
        set(value) {
            field = value
            if (value != null) {
                positionTaskWindows()
            }
        }

    override val displayId: Int
        get() = desktopTask?.displayId ?: INVALID_DISPLAY

    override fun initialiseInjectables(component: ActivityContextComponent) {
        component.inject(this)
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        contentView =
            findViewById<DesktopTaskContentView>(R.id.desktop_content).apply {
                // The desk is the screen itself in Overview: square edges, no card behind the
                // windows, which sit on Overview's background (the blurred or dimmed wallpaper).
                cornerRadius = 0f
                backgroundView = findViewById(R.id.background)
                backgroundView.background = null
            }
        val deskMargin = resources.getDimensionPixelSize(R.dimen.overview_desk_margin)
        deskButtons =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                alpha = 0f
                isInvisible = true
            }
        addDeskButton = createAddDeskButton()
        deskButtons.addView(addDeskButton)
        clearAllButton = createClearAllButton()
        val clearAllParams =
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        clearAllParams.marginStart = deskMargin / 2
        deskButtons.addView(clearAllButton, clearAllParams)
        val deskButtonsParams =
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        deskButtonsParams.gravity = Gravity.TOP or Gravity.END
        deskButtonsParams.topMargin = deskMargin
        deskButtonsParams.marginEnd = deskMargin
        addView(deskButtons, deskButtonsParams)
        deskDropStrip = DeskDropStrip(context)
        val dropStripParams =
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dropStripParams.gravity = Gravity.TOP or Gravity.START
        dropStripParams.topMargin = deskMargin
        dropStripParams.marginStart = deskMargin
        addView(deskDropStrip, dropStripParams)
    }

    /**
     * Lifts the window to follow the pointer, and shows the other desks, if any, to drop it on.
     * Dragged up far or fast enough, it closes when let go (as a finger swipe does).
     */
    private fun onWindowDragStart(window: View): Boolean {
        val recentsView = recentsView ?: return false
        val container = taskContainers.firstOrNull { it.taskContentView === window } ?: return false
        if (!window.isFocusable || swipedContainer != null) return false
        val desks = recentsView.desktopTaskViews
        val otherDesks =
            desks.withIndex().filter { it.value.deskId != deskId }.map { it.value.deskId to it.index + 1 }
        // The window's menu, opened by the long press that started the drag, makes way.
        closeWindowMenu()
        if (otherDesks.isNotEmpty()) {
            deskDropStrip.setDesks(otherDesks)
            deskDropStrip.show(true)
        }
        draggedContainer = container
        dragRestTranslation.set(window.translationX, window.translationY)
        window.animate().cancel()
        window.translationZ = resources.getDimension(R.dimen.overview_desk_margin)
        return true
    }

    private fun onWindowDragMove(window: View, dx: Float, dy: Float, rawX: Float, rawY: Float) {
        if (draggedContainer == null) return
        window.translationX = dragRestTranslation.x + dx
        window.translationY = dragRestTranslation.y + dy
        window.alpha = getDismissAlpha(window, dy)
        deskDropStrip.highlight(deskDropStrip.findDeskAt(rawX, rawY))
    }

    private fun onWindowDragEnd(
        window: View,
        rawX: Float,
        rawY: Float,
        dy: Float,
        velocityY: Float,
        isDropped: Boolean,
    ) {
        val container = draggedContainer ?: return
        draggedContainer = null
        val targetDeskId = if (isDropped) deskDropStrip.findDeskAt(rawX, rawY) else INACTIVE_DESK_ID
        // Let go by a desk's chip, the window missed it: it goes back rather than closing.
        val isByDeskChips = deskDropStrip.isInRow(rawY)
        deskDropStrip.highlight(INACTIVE_DESK_ID)
        deskDropStrip.show(false)
        window.translationZ = 0f
        if (targetDeskId != INACTIVE_DESK_ID && targetDeskId != deskId) {
            recentsView?.moveTaskToDesk(container, targetDeskId) {}
            return
        }
        val isClosing = isDropped && !isByDeskChips && isDismissGesture(window, dy, velocityY)
        if (isClosing) {
            animateWindowAway(window, container, dragRestTranslation.y)
            return
        }
        window
            .animate()
            .translationX(dragRestTranslation.x)
            .translationY(dragRestTranslation.y)
            .alpha(1f)
            .setDuration(SWIPE_SETTLE_DURATION_MS)
            .withEndAction { positionTaskWindows() }
    }

    /** A window swiped up follows the finger, and closes when let go far or fast enough. */
    private fun onWindowSwipeStart(window: View): Boolean {
        val container = taskContainers.firstOrNull { it.taskContentView === window } ?: return false
        if (!window.isFocusable || swipedContainer != null || draggedContainer != null) return false
        swipedContainer = container
        swipeRestTranslation.set(window.translationX, window.translationY)
        window.animate().cancel()
        return true
    }

    private fun onWindowSwipeMove(window: View, dy: Float) {
        if (swipedContainer?.taskContentView !== window) return
        // Up it follows the finger; down it barely moves, as there is nothing to do that way.
        val offset = if (dy < 0) dy else dy * SWIPE_DOWN_RESISTANCE
        window.translationY = swipeRestTranslation.y + offset
        window.alpha = getDismissAlpha(window, offset)
    }

    private fun onWindowSwipeEnd(window: View, dy: Float, velocityY: Float, isCancelled: Boolean) {
        val container = swipedContainer ?: return
        swipedContainer = null
        if (isCancelled || !isDismissGesture(window, dy, velocityY)) {
            window
                .animate()
                .translationY(swipeRestTranslation.y)
                .alpha(1f)
                .setDuration(SWIPE_SETTLE_DURATION_MS)
                .withEndAction { positionTaskWindows() }
            return
        }
        animateWindowAway(window, container, swipeRestTranslation.y)
    }

    /** Up past half the window's height, or flung up: the same for a finger, mouse or touchpad. */
    private fun isDismissGesture(window: View, dy: Float, velocityY: Float): Boolean {
        val flingVelocity = resources.displayMetrics.density * SWIPE_FLING_VELOCITY_DP
        return dy < 0 && (getSwipeProgress(window, dy) >= 1f || velocityY < -flingVelocity)
    }

    /** The window fades a little as it goes up toward closing. */
    private fun getDismissAlpha(window: View, dy: Float) =
        1f - (getSwipeProgress(window, dy) * SWIPE_FADE).coerceIn(0f, SWIPE_FADE)

    /** Off the top of the screen, then the window closes as with its close button. */
    private fun animateWindowAway(window: View, container: TaskContainer, restTranslationY: Float) {
        val windowBottom = window.top + window.height * window.scaleY + restTranslationY
        window
            .animate()
            .translationY(restTranslationY - windowBottom)
            .alpha(0f)
            .setDuration(SWIPE_SETTLE_DURATION_MS)
            .withEndAction { closeWindow(container) }
    }

    /** How far the window is swiped up, 1 at the distance that closes it when let go. */
    private fun getSwipeProgress(window: View, offset: Float): Float {
        val closeDistance =
            maxOf(
                window.height * window.scaleY * SWIPE_CLOSE_FRACTION,
                resources.getDimension(R.dimen.task_dismiss_detach_threshold),
            )
        return -offset / closeDistance
    }

    /** Closes the window of [container], if it is still on this desk. */
    private fun closeWindow(container: TaskContainer) {
        if (container !in taskContainers) return
        val window = container.taskContentView
        if (window.hasFocus()) {
            // Keep the keyboard on the desk, so Delete can close the next window too.
            moveFocusOffClosingWindow(window)
        }
        recentsView?.dismissTask(container.task.key.id, /* removeTask= */ true)
    }

    /** A long press of a finger, or a right click, opens the window's menu where it was. */
    private fun onWindowLongPress(window: View, rawX: Float, rawY: Float) {
        val container = taskContainers.firstOrNull { it.taskContentView === window } ?: return
        val dragLayer = this.container.dragLayer
        val dragLayerLocation = IntArray(2)
        dragLayer.getLocationOnScreen(dragLayerLocation)
        val x = rawX - dragLayerLocation[0]
        val y = rawY - dragLayerLocation[1]
        showWindowMenu(container, RectF(x, y, x, y))
    }

    /**
     * Opens the menu of the focused window (the Menu key, or Shift+F10), at its center.
     * Returns false when no window of this desk has the keyboard focus.
     */
    fun showFocusedWindowMenu(focused: View): Boolean {
        val window = findFocusedWindow(focused) ?: return false
        val container = taskContainers.firstOrNull { it.taskContentView === window } ?: return false
        val bounds = Rect()
        this.container.dragLayer.getDescendantRectRelativeToSelf(window, bounds)
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        val menu = showWindowMenu(container, RectF(x, y, x, y)) ?: return false
        // The keyboard goes into the menu: the arrows pick an item, Enter runs it.
        menu.post { menu.requestFocus() }
        return true
    }

    /** The window's own menu: App info, Screenshot when the window has one, and Close. */
    private fun showWindowMenu(container: TaskContainer, anchor: RectF): View? {
        val recentsView = recentsView ?: return null
        if (!container.taskContentView.isFocusable || recentsView.isSplitSelectionActive) {
            return null
        }
        closeWindowMenu()
        val activityContext = this.container
        val shortcuts =
            listOf(TaskShortcutFactory.APP_INFO, TaskShortcutFactory.SCREENSHOT).flatMap {
                it.getShortcuts(activityContext, container).orEmpty()
            }
        val items =
            shortcuts.map { shortcut ->
                OptionItem(context, shortcut.labelResId, shortcut.iconResId, IGNORE) { view ->
                    shortcut.onClick(view)
                    true
                }
            } +
                OptionItem(
                    context,
                    R.string.header_close_icon_description,
                    R.drawable.ic_remove_task_option,
                    IGNORE,
                ) {
                    closeWindow(container)
                    true
                }
        OptionsPopupView.showNoReturn(activityContext, anchor, items, /* shouldAddArrow= */ false)
        return AbstractFloatingView.getTopOpenViewWithType(
            activityContext,
            AbstractFloatingView.TYPE_OPTIONS_POPUP,
        )
    }

    private fun closeWindowMenu() {
        AbstractFloatingView.closeOpenViews(
            container,
            /* animate= */ true,
            AbstractFloatingView.TYPE_OPTIONS_POPUP,
        )
    }

    /** Whether [ev] is over one of the windows shown on this desk, which take their own swipes. */
    fun isEventOverWindow(ev: MotionEvent): Boolean =
        taskContainers.any {
            it.taskContentView.isFocusable &&
                container.dragLayer.isEventOverView(it.taskContentView, ev)
        }

    /**
     * Add desktop beside the desk's Clear all, instead of the one beside the first card, which a
     * full screen desk pushes off screen. Shown while Overview can make another desk.
     */
    private fun createAddDeskButton(): AddDesktopButton =
        (LayoutInflater.from(context)
                .inflate(R.layout.overview_add_desktop_button, deskButtons, false)
                as AddDesktopButton)
            .apply {
                id = NO_ID
                setOnClickListener { recentsView?.createDesk() }
                isVisible = false
            }

    /** Shows Add desktop while the carousel's one would show, that is while a desk can be made. */
    fun updateDeskButtons() {
        if (!::addDeskButton.isInitialized) return
        addDeskButton.isVisible = recentsView?.addDeskButton?.isInvisible == false
    }

    /** Keeps the desk's buttons below the status bar, which the desk, the whole screen, is under. */
    private fun updateDeskButtonsMargin() {
        deskButtons.updateLayoutParams<LayoutParams> { topMargin = getDeskButtonsTop() }
        deskDropStrip.updateLayoutParams<LayoutParams> { topMargin = getDeskButtonsTop() }
    }

    /** Where the desk's buttons start: below the status bar, which the desk is under. */
    private fun getDeskButtonsTop(): Int {
        val deskMargin = resources.getDimensionPixelSize(R.dimen.overview_desk_margin)
        val statusBarHeight = container.deviceProfile.insets.top
        return (statusBarHeight - lastComputedTaskSize.top).coerceAtLeast(0) + deskMargin
    }

    /**
     * The room from the top of the screen that the windows leave free, so that the desk's buttons
     * never sit over a window or its close button, however small the screen is.
     */
    private fun getDeskButtonsBand(): Int {
        val deskMargin = resources.getDimensionPixelSize(R.dimen.overview_desk_margin)
        val buttonHeight = resources.getDimensionPixelSize(R.dimen.add_desktop_button_size)
        return getDeskButtonsTop() + buttonHeight + deskMargin
    }

    /**
     * Clear all at the top right corner of the desk, which fills the screen, instead of the one
     * after the last card, which a full screen desk pushes off screen.
     */
    private fun createClearAllButton(): Button {
        val buttonStyle = TypedValue()
        context.theme.resolveAttribute(R.attr.overviewActionButtonStyle, buttonStyle, true)
        // No default button style, as for the Clear all of the cards: the overlay styles it.
        return Button(ContextThemeWrapper(context, buttonStyle.resourceId), null, 0, 0).apply {
            setText(R.string.recents_clear_all)
            background = Themes.getAttrDrawable(context, R.attr.addDesktopButtonBackgroundDrawable)
            // Shown and faded with [deskButtons], which holds it: its own alpha and visibility
            // stay as they are, or it never shows.
            setOnClickListener { recentsView?.dismissAllTasks() }
        }
    }

    private fun positionTaskWindows(updateLayout: Boolean = false) {
        if (taskContainers.isEmpty()) {
            return
        }
        val (widthScale, heightScale) = getScreenScaleFactors()
        taskContainers.forEach { taskContainer ->
            val taskId = taskContainer.task.key.id
            val taskContentView = taskContainer.taskContentView
            val desktopTaskLayoutState =
                viewModel.getTaskLayoutState<DesktopTaskLayoutState>(taskId) ?: return@forEach

            val fullscreenPosition = desktopTaskLayoutState.fullscreenPosition
            val overviewTaskPosition = desktopTaskLayoutState.overviewPosition
            val oldOverviewTaskPosition = desktopTaskLayoutState.oldOverviewPosition

            val renderedInOverview: Boolean = overviewTaskPosition is Rendered
            val renderedInFullscreen: Boolean = fullscreenPosition is Rendered
            val isObscured = fullscreenPosition is Hidden
            val isMinimized = taskContainer.task.isMinimized
            val fullScreenTaskBound =
                if (fullscreenPosition is Rendered) {
                    fullscreenPosition.bounds
                } else {
                    taskContainer.task.appBounds
                }
            val overviewTaskBounds =
                if (overviewTaskPosition is Rendered) {
                    overviewTaskPosition.bounds
                } else {
                    DesktopLayoutUtils.createPlaceholderBounds(getDesktopLayoutConfig())
                }

            val currentTaskBounds =
                TEMP_OVERVIEW_TASK_POSITION.apply {
                    // When removing a task, interpolate between its old organized bounds and
                    // [overviewTaskBounds].
                    val prevOverviewTaskBounds = (oldOverviewTaskPosition as? Rendered)?.bounds

                    if (prevOverviewTaskBounds != null) {
                        lerpRect(prevOverviewTaskBounds, overviewTaskBounds, taskRemoveProgress)
                    } else {
                        set(overviewTaskBounds)
                    }

                    // If the task is minimized but not being launched, we can just fade it in.
                    // Otherwise, we need to translate it from its actual position on the
                    // desktop.
                    val shouldAnimateFromDesktop =
                        (!isMinimized && !isObscured) || taskId == taskIdReorderToFront
                    if (shouldAnimateFromDesktop) {
                        lerpRect(fullScreenTaskBound, this, explodeProgress)
                    }
                }

            remoteTargetHandles?.getRemoteTargetHandle(taskId)?.let { remoteTargetHandle ->
                val fromRect =
                    TEMP_FROM_RECTF.apply {
                        set(fullScreenTaskBound)
                        scale(widthScale)
                        offset(
                            lastComputedTaskSize.left.toFloat(),
                            lastComputedTaskSize.top.toFloat(),
                        )
                    }
                val toRect =
                    TEMP_TO_RECTF.apply {
                        // Same per-axis scale as the frame in [updateLayout], so the live window
                        // lands exactly on its frame when the tile is not the screen's aspect.
                        set(currentTaskBounds)
                        left *= widthScale
                        right *= widthScale
                        top *= heightScale
                        bottom *= heightScale
                        offset(
                            lastComputedTaskSize.left.toFloat(),
                            lastComputedTaskSize.top.toFloat(),
                        )
                    }
                val transform = Matrix()
                transform.setRectToRect(fromRect, toRect, Matrix.ScaleToFit.FILL)
                remoteTargetHandle.taskViewSimulator.setTaskRectTransform(transform)
                remoteTargetHandle.taskViewSimulator.apply(remoteTargetHandle.transformParams)

                // The cards draw the windows' snapshots, so the live windows stay hidden.
                val targetAlpha = 0f
                remoteTargetHandle.transformParams.setTargetAlpha(targetAlpha)
            }

            taskContentView.setTaskHeaderAlpha(if (renderedInOverview) explodeProgress else 0f)

            taskContentView.alpha =
                when {
                    renderedInFullscreen && !renderedInOverview -> 1f - explodeProgress
                    !renderedInFullscreen && renderedInOverview -> explodeProgress
                    renderedInFullscreen || taskId == taskIdReorderToFront -> 1f
                    else -> 0f
                }

            val overviewTaskLeft = overviewTaskBounds.left * widthScale
            val overviewTaskTop = overviewTaskBounds.top * heightScale
            val overviewTaskWidth = overviewTaskBounds.width() * widthScale
            val overviewTaskHeight = overviewTaskBounds.height() * heightScale

            if (updateLayout) {
                // Position the task to the same position as it would be on the desktop
                taskContentView.updateLayoutParams<LayoutParams> {
                    gravity = Gravity.LEFT or Gravity.TOP
                    width = overviewTaskWidth.toInt()
                    height = overviewTaskHeight.toInt()
                    leftMargin = overviewTaskLeft.toInt()
                    topMargin = overviewTaskTop.toInt()
                }

                // The taskContentView and its descendant close button should only be focusable
                // if the task is actually visible. Note that disabling the view also makes
                // it not hoverable.
                taskContentView.isHoverable = renderedInOverview
                taskContentView.isFocusable = renderedInOverview
                taskContentView.descendantFocusability =
                    if (renderedInOverview) FOCUS_BEFORE_DESCENDANTS else FOCUS_BLOCK_DESCENDANTS
            }

            // When exploded view is disabled, these scale factors will be 1.0. This secondary
            // scale factor is needed because a scale transform is applied to the thumbnail.
            val thumbnailScaleWidth =
                overviewTaskBounds.width().toFloat() / currentTaskBounds.width()
            val thumbnailScaleHeight =
                overviewTaskBounds.height().toFloat() / currentTaskBounds.height()
            val screenRect = getScreenRect()
            val contentOutlineBounds =
                if (intersects(currentTaskBounds, screenRect))
                    Rect(currentTaskBounds).apply {
                        intersectUnchecked(screenRect)
                        // Offset to 0,0 to transform into TaskThumbnailView's coordinate
                        // system.
                        offset(-currentTaskBounds.left, -currentTaskBounds.top)
                        left = (left * widthScale * thumbnailScaleWidth).roundToInt()
                        top = (top * heightScale * thumbnailScaleHeight).roundToInt()
                        right = (right * widthScale * thumbnailScaleWidth).roundToInt()
                        bottom = (bottom * heightScale * thumbnailScaleHeight).roundToInt()
                    }
                else null

            taskContentView.outlineBounds = contentOutlineBounds

            val currentTaskLeft = currentTaskBounds.left * widthScale
            val currentTaskTop = currentTaskBounds.top * heightScale
            val currentTaskWidth = currentTaskBounds.width() * widthScale
            val currentTaskHeight = currentTaskBounds.height() * heightScale
            // During the animation, apply translation and scale such that the view is transformed
            // to where we want, without triggering layout.
            taskContentView.apply {
                pivotX = 0.0f
                pivotY = 0.0f
                translationX = currentTaskLeft - overviewTaskLeft
                translationY = currentTaskTop - overviewTaskTop
                scaleX = if (overviewTaskWidth != 0f) currentTaskWidth / overviewTaskWidth else 1f
                scaleY =
                    if (overviewTaskHeight != 0f) currentTaskHeight / overviewTaskHeight else 1f
            }
        }
    }

    /** Updates this desktop task to the gives task list defined in `tasks` */
    fun bind(
        desktopTask: DesktopTask,
        orientedState: RecentsOrientedState,
        taskOverlayFactory: TaskOverlayFactory,
    ) {
        this.groupTask = desktopTask
        // Minimized tasks are shown in Overview when exploded view is enabled.
        val tasks = desktopTask.tasks
        if (DEBUG) {
            val sb = StringBuilder()
            sb.append("bind tasks=").append(tasks.size).append("\n")
            tasks.forEach { sb.append(" key=${it.key}\n") }
            Log.d(TAG, sb.toString())
        }

        iconView =
            (findViewById<IconAppChipView>(R.id.icon)).apply {
                setIcon(
                    this,
                    ResourcesCompat.getDrawable(
                        context.resources,
                        R.drawable.ic_desktop_with_bg,
                        context.theme,
                    ),
                )
                setText(resources.getText(R.string.recent_task_desktop))
                // No "Desktop" chip: the desk fills the screen and needs no label.
                flexSplitAlpha = 0f
            }
        iconTouchDelegate = TransformingTouchDelegate(iconView)

        val backgroundViewIndex = contentView.indexOfChild(backgroundView)
        taskContainers =
            tasks.map { task ->
                val taskContentView = taskContentViewPool.view
                // The icon badge and the title draw past the window's bottom edge.
                taskContentView.clipChildren = false
                contentView.addView(taskContentView, backgroundViewIndex + 1)
                val snapshotView = taskContentView.findViewById<TaskThumbnailView>(R.id.snapshot)
                taskContentView.setOnClickListener { launchWindow(task) }
                taskContentView.setOnTouchListener(createWindowDragListener())
                // Desktop tasks should have their own accessibility nodes so specific
                // actions can be performed on them.
                taskContentView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES

                TaskContainer(
                    this,
                    task,
                    taskContentView,
                    snapshotView,
                    iconView,
                    iconTouchDelegate,
                    SplitConfigurationOptions.STAGE_POSITION_UNDEFINED,
                    digitalWellBeingToast = null,
                    taskOverlayFactory,
                )
            }
        onBind(orientedState, taskOverlayFactory)
    }

    override fun onBind(
        orientedState: RecentsOrientedState,
        taskOverlayFactory: TaskOverlayFactory,
    ) {
        super.onBind(orientedState, taskOverlayFactory)
    }

    override fun onRecycle() {
        super.onRecycle()
        explodeProgress = 0.0f
        taskRemoveProgress = 0.0f
        visibility = VISIBLE
        taskContainers.forEach { removeAndRecycleThumbnailView(it) }
        remoteTargetHandles = null
        taskIdReorderToFront = null
        swipedContainer = null
        draggedContainer = null
    }

    @SuppressLint("RtlHardcoded")
    override fun updateTaskSize(lastComputedTaskSize: Rect, lastComputedGridTaskSize: Rect) {
        super.updateTaskSize(lastComputedTaskSize, lastComputedGridTaskSize)
        this.lastComputedTaskSize.set(lastComputedTaskSize)

        updateDeskButtonsMargin()
        updateDeskButtons()
        updateTaskPositions()
    }

    override fun setIconState(container: TaskContainer, state: TaskData?) {
        container.snapshotView.contentDescription = (state as? TaskData.Data)?.titleDescription
    }

    // thumbnailView is laid out differently and is handled in onMeasure
    override fun updateThumbnailSize() {}

    override fun getThumbnailBounds(bounds: Rect, relativeToDragLayer: Boolean) {
        if (relativeToDragLayer) {
            container.dragLayer.getDescendantRectRelativeToSelf(contentView, bounds)
        } else {
            bounds.set(contentView)
        }
    }

    /**
     * Launches the desktop task and activate the task with [taskIdToReorderToFront] if it's
     * provided and already on the desktop. It will exit Overview to desktop and activate the
     * according new task afterwards if applicable.
     */
    fun launchTaskWithDesktopController(
        animated: Boolean,
        taskIdToReorderToFront: Int? = null,
    ): RunnableList? {
        val recentsView = recentsView ?: return null
        // A window shown here but not on the desk in Shell (a full screen app, or a window left
        // outside any desk) would open as it is, full screen: it moves into the desk instead.
        val offDeskTask =
            desktopTask?.let { desk ->
                desk.tasks.firstOrNull {
                    it.key.id == taskIdToReorderToFront && !desk.isOnDesk(it)
                }
            }
        if (offDeskTask != null) {
            return moveTaskIntoDesk(offDeskTask)
        }
        if (deskId == DesktopVisibilityController.INACTIVE_DESK_ID) {
            // A desk made only for Overview has no desk to open: its background goes home.
            recentsView.startHome()
            return null
        }
        TestLogging.recordEvent(
            TestProtocol.SEQUENCE_MAIN,
            "launchDesktopFromRecents",
            taskIds.contentToString(),
        )
        val endCallback = RunnableList()
        val desktopController = recentsView.desktopRecentsController
        checkNotNull(desktopController) { "recentsController is null" }

        if (taskIdToReorderToFront != null) {
            taskIdReorderToFront = taskIdToReorderToFront
        }
        val launchDesktopFromRecents = {
            InteractionJankMonitorWrapper.begin(/* v= */ this, CUJ_LAUNCHER_APP_LAUNCH_FROM_RECENTS)
            desktopController.launchDesktopFromRecents(this, animated, taskIdToReorderToFront) {
                endCallback.add {
                    InteractionJankMonitorWrapper.end(CUJ_LAUNCHER_APP_LAUNCH_FROM_RECENTS)
                }
                endCallback.executeAllAndDestroy()
            }
        }
        if (desktopTask?.tasks?.none { !it.isMinimized } == true) {
            recentsView.switchToScreenshot {
                recentsView.finishRecentsAnimation(
                    /* toHome= */ true,
                    /* shouldPip= */ false,
                    launchDesktopFromRecents,
                )
            }
        } else {
            launchDesktopFromRecents()
        }
        Log.d(
            TAG,
            "launchTaskWithDesktopController: ${taskIds.contentToString()}, withRemoteTransition: $animated",
        )

        // Callbacks get run from recentsView for case when recents animation already running
        recentsView.addSideTaskLaunchCallback(endCallback)
        return endCallback
    }

    override fun launchAsStaticTile() = launchTaskWithDesktopController(animated = true)

    /** Opens a window of Overview as a window of the active desk, as the taskbar does. */
    private fun launchWindow(task: Task) {
        launchTaskWithDesktopController(animated = true, task.key.id)
    }

    /**
     * Opens [task], shown among the windows but not on the desk in Shell, as a freeform window of
     * the display's active desk (Shell makes one if there is none), with the desk's other windows.
     */
    private fun moveTaskIntoDesk(task: Task): RunnableList? {
        val recentsView = recentsView ?: return null
        val taskContainer =
            taskContainers.firstOrNull { it.task.key.id == task.key.id } ?: return null
        val endCallback = RunnableList()
        Log.d(TAG, "moveTaskIntoDesk: ${task.key.id}")
        recentsView.moveTaskToDesktop(taskContainer, DesktopModeTransitionSource.RECENTS) {
            endCallback.executeAllAndDestroy()
        }
        return endCallback
    }

    override fun launchWithoutAnimation(
        isQuickSwitch: Boolean,
        callback: (launched: Boolean) -> Unit,
    ) = launchTaskWithDesktopController(animated = false)?.add { callback(true) } ?: callback(false)

    // Return true when Task cannot be launched as fullscreen (i.e. in split select state) to skip
    // putting DesktopTaskView to split as it's not supported.
    override fun confirmSecondSplitSelectApp(): Boolean =
        recentsView?.canLaunchFullscreenTask() != true

    override fun getTaskIcons(): Sequence<Pair<IconAppChipView, TransformingTouchDelegate>> =
        sequenceOf(iconView to iconTouchDelegate)

    override fun getContainerForIconView(appChip: IconAppChipView) = null

    override fun onFullscreenProgressChanged(fullscreenProgress: Float) {
        backgroundView.alpha = 1 - fullscreenProgress
        updateSettledProgressFullscreen(fullscreenProgress)
    }

    override fun updateFullscreenParams() {
        super.updateFullscreenParams()
        updateFullscreenParams(contentViewFullscreenParams)
        contentView.cornerRadius = 0f
    }

    override fun addChildrenForAccessibility(outChildren: ArrayList<View>) {
        super.addChildrenForAccessibility(outChildren)
        addAccessibleChildToList(iconView, outChildren)
        addAccessibleChildToList(backgroundView, outChildren)
    }

    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
        if (!isAttachedToWindow) {
            return
        }

        // Manually control focus order.
        // 1. Add this view itself if it is focusable, visible and enabled.
        if (isFocusable && isVisible && isEnabled) {
            views.add(this)
        }

        // 2. Add the icon view.
        iconView.addFocusables(views, direction, focusableMode)

        // 3. Add the individual task thumbnails in top-to-bottom, left-to-right tabbing order.
        taskContainers
            .asSequence()
            .map { it.taskContentView }
            .sortedWith(compareBy({ it.top }, { it.left }))
            .forEach { taskContentView ->
                taskContentView.addFocusables(views, direction, focusableMode)
            }

        // 4. Add desktop and Clear all, at the top right corner.
        if (deskButtons.isVisible) {
            deskButtons.addFocusables(views, direction, focusableMode)
        }
    }

    /** Returns whether [focused] is one of this desk's windows or inside one (its close button). */
    fun isWindowFocused(focused: View) = findFocusedWindow(focused) != null

    /**
     * Moves the keyboard focus to the nearest window of this desk in [direction] (one of
     * [View.FOCUS_LEFT], [View.FOCUS_RIGHT], [View.FOCUS_UP], [View.FOCUS_DOWN]), as in a grid.
     * With the desk itself focused, Down, or any arrow when [enterWithAnyArrow], focuses its first
     * window. Returns false when no window lies that way, so Overview moves between cards as before.
     */
    fun moveWindowFocus(focused: View, direction: Int, enterWithAnyArrow: Boolean): Boolean {
        val windows = taskContainers.map { it.taskContentView }.filter { it.isFocusable }
        val current = findFocusedWindow(focused)
        val canEnter = enterWithAnyArrow || direction == FOCUS_DOWN
        val target =
            when {
                current != null -> findWindowInDirection(current, windows, direction)
                canEnter -> windows.minWithOrNull(compareBy({ it.top }, { it.left }))
                else -> null
            }
        return target?.requestFocus() ?: false
    }

    /** Moves the focus off [window], which is closing, to a window beside it, or to the desk. */
    fun moveFocusOffClosingWindow(window: View) {
        val windows = taskContainers.map { it.taskContentView }.filter { it.isFocusable }
        val next =
            CLOSING_WINDOW_FOCUS_ORDER.firstNotNullOfOrNull {
                findWindowInDirection(window, windows, it)
            }
        (next ?: this).requestFocus()
    }

    private fun findFocusedWindow(focused: View): TaskContentView? =
        taskContainers
            .map { it.taskContentView }
            .firstOrNull { it === focused || focused.ancestors.any { parent -> parent === it } }

    /**
     * Picks the window whose center lies in [direction] from [from]'s center, preferring the ones
     * in line with it (same row for Left/Right, same column for Up/Down) over closer ones.
     */
    private fun findWindowInDirection(from: View, windows: List<View>, direction: Int): View? {
        val axis = ARROW_AXES[direction] ?: return null
        val fromCenter = getWindowCenter(from)
        return windows
            .asSequence()
            .filter { it !== from }
            .map { it to getWindowCenter(it) }
            .filter { (_, center) -> axis.isAhead(fromCenter, center) }
            .minByOrNull { (_, center) -> axis.distance(fromCenter, center) }
            ?.first
    }

    private fun getWindowCenter(window: View) =
        PointF((window.left + window.right) / 2f, (window.top + window.bottom) / 2f)

    /** Direction of an arrow key: what counts as ahead, and how far a window is that way. */
    private class ArrowAxis(
        val isAhead: (from: PointF, to: PointF) -> Boolean,
        val major: (from: PointF, to: PointF) -> Float,
        val minor: (from: PointF, to: PointF) -> Float,
    ) {
        // Being off the line weighs more than being far along it, so Right stays in the row.
        fun distance(from: PointF, to: PointF) = major(from, to) + 3 * minor(from, to)
    }

    fun removeTaskFromExplodedView(taskId: Int) {
        // Remove the task's [taskContainer] and its associated Views.
        val taskContainer = getTaskContainerById(taskId) ?: return
        removeAndRecycleThumbnailView(taskContainer)
        taskContainer.destroy()
        taskContainers = taskContainers.filterNot { it == taskContainer }

        // If this task has a live window, then hide it.
        // TODO(b/413120214) The dismissed view should fade out.
        remoteTargetHandles?.getRemoteTargetHandle(taskId)?.let {
            it.taskViewSimulator.setTaskRectTransform(Matrix().apply { postScale(0.0f, 0.0f) })
            it.taskViewSimulator.apply(it.transformParams)
        }

        // TODO(b/413130378) Nicer handling of multiple quick task dismissals.
        taskRemoveAnimator?.cancel()
        taskRemoveAnimator =
            ObjectAnimator.ofFloat(this, TASK_REMOVE_PROGRESS, 0f, 1f).apply {
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animator: Animator) {
                            taskRemoveAnimator = null
                        }
                    }
                )
                start()
            }

        updateTaskPositions(taskId)
    }

    private fun removeAndRecycleThumbnailView(taskContainer: TaskContainer) {
        contentView.removeView(taskContainer.taskContentView)
        taskContentViewPool.recycle(taskContainer.taskContentView)
    }

    private fun updateTaskPositions(dismissedTaskId: Int? = null) {
        val layoutConfig = getDesktopLayoutConfig()
        viewModel.updateTasksLayouts(taskContainers.map { it.task }, layoutConfig, dismissedTaskId)
        positionTaskWindows(updateLayout = true)
    }

    private fun getDesktopLayoutConfig(): DesktopLayoutConfig {
        val (widthScale, heightScale) = getScreenScaleFactors()
        val res = context.resources
        val buttonsBand = getDeskButtonsBand()
        return DesktopLayoutConfig(
            desktopBounds = getScreenRect(),
            topBottomMarginOneRow =
                (maxOf(
                        res.getDimensionPixelSize(R.dimen.desktop_top_bottom_margin_one_row),
                        buttonsBand,
                    ) / heightScale)
                    .toInt(),
            topMarginMultiRows =
                (maxOf(
                        res.getDimensionPixelSize(R.dimen.desktop_top_margin_multi_rows),
                        buttonsBand,
                    ) / heightScale)
                    .toInt(),
            bottomMarginMultiRows =
                (res.getDimensionPixelSize(R.dimen.desktop_bottom_margin_multi_rows) / heightScale)
                    .toInt(),
            leftRightMarginOneRow =
                (res.getDimensionPixelSize(R.dimen.desktop_left_right_margin_one_row) / widthScale)
                    .toInt(),
            leftRightMarginMultiRows =
                (res.getDimensionPixelSize(R.dimen.desktop_left_right_margin_multi_rows) /
                        widthScale)
                    .toInt(),
            horizontalPaddingBetweenTasks =
                (res.getDimensionPixelSize(R.dimen.desktop_horizontal_padding_between_tasks) /
                        widthScale)
                    .toInt(),
            verticalPaddingBetweenTasks =
                (res.getDimensionPixelSize(R.dimen.desktop_vertical_padding_between_tasks) /
                        heightScale)
                    .toInt(),
            minTaskWidth =
                (res.getDimensionPixelSize(R.dimen.desktop_min_task_width) / widthScale).toInt(),
            maxRows = res.getInteger(R.integer.desktop_layout_max_rows),
            // Never larger than the window is on the desktop.
            maxTaskScale = 1f,
            keepDesktopArrangement = true,
        )
    }

    /**
     * Calculates the scale factors for the desktop task view's width and height. This is determined
     * by comparing the available task view dimensions (after accounting for margins like
     * [thumbnailTopMarginPx]) against the total screen dimensions.
     *
     * @return A [Pair] where the first value is the scale factor for width and the second is for
     *   height.
     */
    private fun getScreenScaleFactors(): Pair<Float, Float> {
        val taskViewWidth = layoutParams.width
        val taskViewHeight = layoutParams.height

        val screenRect = getScreenRect()
        val widthScale = taskViewWidth / screenRect.width().toFloat()
        val heightScale = taskViewHeight / screenRect.height().toFloat()

        return Pair(widthScale, heightScale)
    }

    /** Returns the dimensions of the screen. */
    private fun getScreenRect(): Rect {
        BaseContainerInterface.getTaskDimension(container.deviceProfile, tempPointF)
        return Rect(0, 0, tempPointF.x.toInt(), tempPointF.y.toInt())
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        contentViewFullscreenParams.updateCornerRadius(context)
    }

    companion object {
        private const val TAG = "DesktopTaskView"
        private const val DEBUG = false
        private const val VIEW_POOL_MAX_SIZE = 5

        // As DesktopTaskView is inflated in background, use initialSize=0 to avoid initPool.
        private const val VIEW_POOL_INITIAL_SIZE = 0

        // Temporaries used for various purposes to avoid allocations.
        private val TEMP_OVERVIEW_TASK_POSITION = Rect()
        private val TEMP_FROM_RECTF = RectF()
        private val TEMP_TO_RECTF = RectF()
        private val TASK_REMOVE_PROGRESS: FloatProperty<DesktopTaskView> =
            KFloatProperty(DesktopTaskView::taskRemoveProgress)

        // A window swiped up closes when let go past this share of its height, or flung up.
        private const val SWIPE_CLOSE_FRACTION = 0.5f
        private const val SWIPE_FLING_VELOCITY_DP = 1000f
        private const val SWIPE_DOWN_RESISTANCE = 0.2f
        private const val SWIPE_FADE = 0.5f
        private const val SWIPE_SETTLE_DURATION_MS = 200L

        private val CLOSING_WINDOW_FOCUS_ORDER =
            listOf(View.FOCUS_RIGHT, View.FOCUS_LEFT, View.FOCUS_DOWN, View.FOCUS_UP)
        private val HORIZONTAL_DISTANCE = { from: PointF, to: PointF -> abs(to.x - from.x) }
        private val VERTICAL_DISTANCE = { from: PointF, to: PointF -> abs(to.y - from.y) }
        private val ARROW_AXES =
            mapOf(
                View.FOCUS_LEFT to
                    ArrowAxis({ from, to -> to.x < from.x }, HORIZONTAL_DISTANCE, VERTICAL_DISTANCE),
                View.FOCUS_RIGHT to
                    ArrowAxis({ from, to -> to.x > from.x }, HORIZONTAL_DISTANCE, VERTICAL_DISTANCE),
                View.FOCUS_UP to
                    ArrowAxis({ from, to -> to.y < from.y }, VERTICAL_DISTANCE, HORIZONTAL_DISTANCE),
                View.FOCUS_DOWN to
                    ArrowAxis({ from, to -> to.y > from.y }, VERTICAL_DISTANCE, HORIZONTAL_DISTANCE),
            )
    }
}
