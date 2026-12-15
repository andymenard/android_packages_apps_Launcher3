/*
 * Copyright (C) 2026 The Android Open Source Project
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

import android.view.InputDevice
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/**
 * Touch handling of a window of Overview:
 * - drag: a mouse or touchpad button held while the pointer moves, or a finger held for a long
 *   press and then moved. Dropped on another desk's chip the window moves there; dragged up far or
 *   fast enough it closes; otherwise it goes back;
 * - close: a finger swiping the window up, as the cards of Overview are swiped away, or a drag up;
 * - menu: a finger held for a long press (moving it on then drags the window), or a right click.
 *
 * A tap or a click that does not move is left to the window's own click listener, and a finger
 * that moves sideways first is left to Overview, which scrolls.
 */
class WindowDragListener(
    /** Returns whether the window can be dragged: false leaves it as it is. */
    private val onDragStart: (View) -> Boolean,
    private val onDragMove: (View, dx: Float, dy: Float, rawX: Float, rawY: Float) -> Unit,
    /** [velocityY] in pixels per second, negative upwards. */
    private val onDragEnd:
        (View, rawX: Float, rawY: Float, dy: Float, velocityY: Float, isDropped: Boolean) -> Unit,
    /** Opens the window's menu at the finger or the pointer, given on the screen. */
    private val onLongPress: (View, rawX: Float, rawY: Float) -> Unit,
    /** Returns whether the window can be swiped away: false leaves it as it is. */
    private val onSwipeStart: (View) -> Boolean,
    private val onSwipeMove: (View, dy: Float) -> Unit,
    /** [velocityY] in pixels per second, negative upwards. */
    private val onSwipeEnd: (View, dy: Float, velocityY: Float, isCancelled: Boolean) -> Unit,
) : View.OnTouchListener {

    private var downX = 0f
    private var downY = 0f
    private var isDragging = false
    private var isSwiping = false
    private var isLongPressed = false
    /** False for a right or middle button press, which does not drag. */
    private var isArmed = false
    private var longPress: Runnable? = null
    private var velocityTracker: VelocityTracker? = null

    override fun onTouch(view: View, event: MotionEvent): Boolean {
        velocityTracker?.addMovement(event)
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> onDown(view, event)
            MotionEvent.ACTION_MOVE -> onMove(view, event)
            MotionEvent.ACTION_UP -> onFinish(view, event, isDropped = true)
            MotionEvent.ACTION_CANCEL -> onFinish(view, event, isDropped = false)
            else -> isDragging || isSwiping
        }
    }

    private fun onDown(view: View, event: MotionEvent): Boolean {
        downX = event.rawX
        downY = event.rawY
        isDragging = false
        isSwiping = false
        isLongPressed = false
        // Any press but a right or middle one drags: some pointers (a touchpad tap, a VM's tablet)
        // report no button at all for their main press.
        isArmed =
            !event.isButtonPressed(MotionEvent.BUTTON_SECONDARY) &&
                !event.isButtonPressed(MotionEvent.BUTTON_TERTIARY)
        velocityTracker?.recycle()
        velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
        if (event.isButtonPressed(MotionEvent.BUTTON_SECONDARY)) {
            // A right click, of a mouse or a touchpad: the menu, and the rest of the press is ours.
            isLongPressed = true
            view.parent?.requestDisallowInterceptTouchEvent(true)
            onLongPress(view, event.rawX, event.rawY)
            return true
        }
        if (isMouse(event)) {
            // A mouse drag is not a scroll of Overview: keep the window's events.
            view.parent?.requestDisallowInterceptTouchEvent(true)
            return false
        }
        longPress =
            Runnable { onLongPressTimeout(view) }
                .also { view.postDelayed(it, ViewConfiguration.getLongPressTimeout().toLong()) }
        return false
    }

    private fun onLongPressTimeout(view: View) {
        longPress = null
        isLongPressed = true
        // The press that opened the menu must not click the window when it ends, and Overview
        // must not scroll while the finger moves on to drag the window.
        view.isPressed = false
        view.cancelLongPress()
        view.parent?.requestDisallowInterceptTouchEvent(true)
        onLongPress(view, downX, downY)
    }

    private fun onMove(view: View, event: MotionEvent): Boolean {
        val dx = event.rawX - downX
        val dy = event.rawY - downY
        if (isDragging) {
            onDragMove(view, dx, dy, event.rawX, event.rawY)
            return true
        }
        if (isSwiping) {
            onSwipeMove(view, dy)
            return true
        }
        if (!isArmed) return isLongPressed
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop
        val isMoved = Math.hypot(dx.toDouble(), dy.toDouble()) > slop
        if (!isMoved) return isLongPressed
        if (isMouse(event) || isLongPressed) {
            startDrag(view)
            if (!isDragging) return isLongPressed
            onDragMove(view, dx, dy, event.rawX, event.rawY)
            return true
        }
        // The finger moved before the long press.
        cancelLongPress(view)
        val isSwipeUp = dy < 0 && abs(dy) > abs(dx)
        if (!isSwipeUp) {
            // Sideways or down: it is a scroll of Overview, not a swipe of the window.
            return false
        }
        startSwipe(view)
        if (!isSwiping) return false
        onSwipeMove(view, dy)
        return true
    }

    private fun onFinish(view: View, event: MotionEvent, isDropped: Boolean): Boolean {
        cancelLongPress(view)
        val velocityY =
            velocityTracker?.run {
                computeCurrentVelocity(1000)
                yVelocity
            } ?: 0f
        velocityTracker?.recycle()
        velocityTracker = null
        if (isSwiping) {
            isSwiping = false
            onSwipeEnd(view, event.rawY - downY, velocityY, !isDropped)
            return true
        }
        if (isDragging) {
            isDragging = false
            onDragEnd(view, event.rawX, event.rawY, event.rawY - downY, velocityY, isDropped)
            return true
        }
        // A finger lifted after a long press leaves the menu open, and does not open the window.
        return isLongPressed
    }

    private fun startDrag(view: View) {
        if (!onDragStart(view)) return
        isDragging = true
        // The press that started the drag must not click the window when it ends.
        view.isPressed = false
        view.cancelLongPress()
        view.parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun startSwipe(view: View) {
        if (!onSwipeStart(view)) return
        isSwiping = true
        // The swipe must not click the window when it ends, nor scroll Overview.
        view.isPressed = false
        view.cancelLongPress()
        view.parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun cancelLongPress(view: View) {
        longPress?.let(view::removeCallbacks)
        longPress = null
    }

    /** A mouse, or a touchpad moving the pointer: its finger is not on the screen. */
    private fun isMouse(event: MotionEvent) =
        event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE ||
            event.isFromSource(InputDevice.SOURCE_MOUSE)
}
