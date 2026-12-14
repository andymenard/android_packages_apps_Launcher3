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

package com.android.launcher3.taskbar.pc

import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.android.launcher3.R
import com.android.launcher3.popup.ArrowPopup
import com.android.launcher3.taskbar.TaskbarActivityContext
import com.android.launcher3.util.Themes
import com.android.launcher3.views.ActivityContext
import kotlin.math.max
import kotlin.math.min

/**
 * The popup a right click on the taskbar's empty area opens (#285), made as the taskbar's other
 * popups are: an [ArrowPopup] with the same rows, ripple and surface. With Transparency and blur on
 * the surface is the bar's glass: the palette's tone, translucent, over a blur of the screen.
 */
class PcBarContextMenuView<T : TaskbarActivityContext>
@JvmOverloads
constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    ArrowPopup<T>(context, attrs, defStyleAttr) {

    /** One row: its icon, its label and what a click does. */
    class Item(val iconRes: Int, val labelRes: Int, val onClick: () -> Unit)

    private val taskbarContext: TaskbarActivityContext = ActivityContext.lookupContext(context)
    private val cornerRadius = Themes.getDialogCornerRadius(context)
    private val minPaddingFromScreenEdge =
        resources.getDimension(R.dimen.taskbar_pinning_popup_menu_min_padding_from_screen_edge)
    private val gapPx = resources.getDimensionPixelSize(R.dimen.pc_bar_popup_gap)
    private var anchor: View? = null
    private var pointerX = 0f
    private var blur: BackgroundBlurDrawable? = null

    /** Runs once the menu is out of the window, however it got out. */
    var onGone: (() -> Unit)? = null

    override fun isOfType(type: Int): Boolean = type and TYPE_TASKBAR_PINNING_POPUP != 0

    /** The bar itself (not the taskbar's whole view, which also holds the gap under a floating bar). */
    override fun getTargetObjectLocation(outPos: Rect) {
        val anchor = anchor ?: return
        popupContainer.getDescendantRectRelativeToSelf(anchor, outPos)
        val pcBar = taskbarContext.pcBar ?: return
        outPos.top = outPos.bottom - pcBar.bottomGapPx - pcBar.barHeightPx
    }

    override fun onControllerInterceptTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.action == MotionEvent.ACTION_DOWN && !popupContainer.isEventOverView(this, ev)) {
            close(true)
        }
        return false
    }

    /** Fills the menu with [items] and ties it to [anchor], at [x] in it. */
    fun populate(anchor: View, x: Float, items: List<Item>): PcBarContextMenuView<T> {
        this.anchor = anchor
        pointerX = x
        val inflater = LayoutInflater.from(context)
        items.forEach { item ->
            val row = inflater.inflate(R.layout.pc_bar_context_menu_item, this, false)
            row.requireViewById<View>(R.id.pc_bar_menu_icon).setBackgroundResource(item.iconRes)
            row.requireViewById<TextView>(R.id.pc_bar_menu_label).setText(item.labelRes)
            row.setOnClickListener {
                close(true)
                item.onClick()
            }
            addView(row)
        }
        return this
    }

    /** The pointer's place centers the menu, kept inside the screen. */
    override fun orientAboutObject() {
        super.orientAboutObject()
        val centered = pointerX - measuredWidth / 2f
        val maxX = popupContainer.width - measuredWidth - minPaddingFromScreenEdge
        x = min(max(centered, minPaddingFromScreenEdge), maxX)
    }

    /** The pointer is on the bar: the menu opens above it, with no arrow to the bar's edge. */
    override fun addArrow() {
        super.addArrow()
        mArrow.visibility = INVISIBLE
    }

    /**
     * The popup keeps the arrow's room under it: take it back, so the menu sits [gapPx] above the
     * bar like the bar's other popups (the media popup), at every taskbar size.
     */
    override fun getExtraVerticalOffset(): Int = gapPx - mArrowHeight - mArrowOffsetVertical

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyGlass()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        blur?.setVisible(false, false)
        blur = null
        onGone?.invoke()
    }

    override fun setAlpha(alpha: Float) {
        super.setAlpha(alpha)
        blur?.alpha = Math.round(alpha * 255)
    }

    /** The frosted surface of the bar and the app library, when the bar is frosted. */
    private fun applyGlass() {
        if (taskbarContext.pcBar?.isGlass != true) return
        val root = viewRootImpl ?: return
        val blurLayer =
            root.createBackgroundBlurDrawable().apply {
                setBlurRadius(PcBar.glassBlurRadiusPx(context))
                setCornerRadius(cornerRadius)
            }
        val tint =
            GradientDrawable().apply {
                cornerRadius = this@PcBarContextMenuView.cornerRadius
                setColor(PcBar.glassPanelColor(context))
            }
        blur = blurLayer
        background = LayerDrawable(arrayOf(blurLayer, tint))
    }
}
