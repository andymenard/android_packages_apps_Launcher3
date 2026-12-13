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

import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration

/**
 * Drags a window of Overview: a mouse or touchpad button held while the pointer moves, or a finger
 * held for a long press and then moved. A tap or a click that does not move is left to the window's
 * own click listener.
 */
class WindowDragListener(
    /** Returns whether the window can be dragged: false leaves it as it is. */
    private val onDragStart: (View) -> Boolean,
    private val onDragMove: (View, dx: Float, dy: Float, rawX: Float, rawY: Float) -> Unit,
    private val onDragEnd: (View, rawX: Float, rawY: Float, isDropped: Boolean) -> Unit,
) : View.OnTouchListener {

    private var downX = 0f
    private var downY = 0f
    private var isDragging = false
    private var longPress: Runnable? = null

    override fun onTouch(view: View, event: MotionEvent): Boolean =
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> onDown(view, event)
            MotionEvent.ACTION_MOVE -> onMove(view, event)
            MotionEvent.ACTION_UP -> onFinish(view, event, isDropped = true)
            MotionEvent.ACTION_CANCEL -> onFinish(view, event, isDropped = false)
            else -> isDragging
        }

    private fun onDown(view: View, event: MotionEvent): Boolean {
        downX = event.rawX
        downY = event.rawY
        isDragging = false
        if (event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
            // A mouse drag is not a scroll of Overview: keep the window's events.
            view.parent?.requestDisallowInterceptTouchEvent(true)
            return false
        }
        longPress = Runnable { startDrag(view) }.also {
            view.postDelayed(it, ViewConfiguration.getLongPressTimeout().toLong())
        }
        return false
    }

    private fun onMove(view: View, event: MotionEvent): Boolean {
        if (isDragging) {
            onDragMove(view, event.rawX - downX, event.rawY - downY, event.rawX, event.rawY)
            return true
        }
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop
        val isMoved = Math.hypot((event.rawX - downX).toDouble(), (event.rawY - downY).toDouble()) > slop
        if (!isMoved) return false
        if (event.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE) {
            // The finger moved before the long press: it is a scroll, not a drag.
            cancelLongPress(view)
            return false
        }
        startDrag(view)
        if (!isDragging) return false
        onDragMove(view, event.rawX - downX, event.rawY - downY, event.rawX, event.rawY)
        return true
    }

    private fun onFinish(view: View, event: MotionEvent, isDropped: Boolean): Boolean {
        cancelLongPress(view)
        if (!isDragging) return false
        isDragging = false
        onDragEnd(view, event.rawX, event.rawY, isDropped)
        return true
    }

    private fun startDrag(view: View) {
        if (!onDragStart(view)) return
        isDragging = true
        // The press that started the drag must not click the window when it ends.
        view.isPressed = false
        view.cancelLongPress()
        view.parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun cancelLongPress(view: View) {
        longPress?.let(view::removeCallbacks)
        longPress = null
    }
}
