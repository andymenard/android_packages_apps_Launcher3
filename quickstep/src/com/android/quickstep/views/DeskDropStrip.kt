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

import android.content.Context
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.android.launcher3.R
import com.android.launcher3.statehandlers.DesktopVisibilityController.Companion.INACTIVE_DESK_ID

/**
 * The other desks of Overview, as glass chips at the top of the screen, shown while a window is
 * dragged: a window dropped on a chip moves to that desk.
 */
class DeskDropStrip(context: Context) : LinearLayout(context) {

    private val chips = mutableMapOf<Int, TextView>()
    private val chipBounds = Rect()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        alpha = 0f
        isVisible = false
    }

    /** Shows a chip for each of [desks], pairs of the desk's id and its number among the desks. */
    fun setDesks(desks: List<Pair<Int, Int>>) {
        removeAllViews()
        chips.clear()
        val gap = resources.getDimensionPixelSize(R.dimen.overview_desk_margin) / 2
        desks.forEach { (deskId, number) ->
            val chip = createChip(number)
            chips[deskId] = chip
            addView(
                chip,
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = gap },
            )
        }
    }

    private fun createChip(number: Int) =
        TextView(context).apply {
            text = context.getString(R.string.overview_desk_drop_label, number)
            setBackgroundResource(R.drawable.overview_desk_chip_background)
            setTextColor(context.getColor(R.color.materialColorOnSurface))
            textSize = 14f
            maxLines = 1
            gravity = Gravity.CENTER
            val horizontal = resources.getDimensionPixelSize(R.dimen.overview_actions_button_horizontal_padding)
            setPadding(horizontal, 0, horizontal, 0)
            minHeight = resources.getDimensionPixelSize(R.dimen.add_desktop_button_size)
        }

    fun show(isShown: Boolean) {
        if (isShown) isVisible = true
        animate().alpha(if (isShown) 1f else 0f).setDuration(FADE_MS).withEndAction {
            if (!isShown) isVisible = false
        }
    }

    /** The id of the desk whose chip is under the screen point, or [INACTIVE_DESK_ID]. */
    fun findDeskAt(rawX: Float, rawY: Float): Int =
        chips.entries.firstOrNull { (_, chip) -> isOver(chip, rawX, rawY) }?.key ?: INACTIVE_DESK_ID

    /**
     * Whether the screen point is in the strip's row, around its chips: a window let go there
     * missed a chip, and goes back instead of closing.
     */
    fun isInRow(rawY: Float): Boolean {
        if (!isVisible) return false
        val location = IntArray(2)
        getLocationOnScreen(location)
        return rawY <= location[1] + height * 2f
    }

    /** Outlines the chip of [deskId], which the dragged window is over. */
    fun highlight(deskId: Int) = chips.forEach { (id, chip) -> chip.isActivated = id == deskId }

    private fun isOver(chip: View, rawX: Float, rawY: Float): Boolean {
        val location = IntArray(2)
        chip.getLocationOnScreen(location)
        chipBounds.set(location[0], location[1], location[0] + chip.width, location[1] + chip.height)
        return chipBounds.contains(rawX.toInt(), rawY.toInt())
    }

    private companion object {
        const val FADE_MS = 150L
    }
}
