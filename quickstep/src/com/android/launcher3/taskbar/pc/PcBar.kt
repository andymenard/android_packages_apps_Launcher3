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

import android.app.ActivityTaskManager
import android.app.TaskStackListener
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.database.ContentObserver
import android.os.RemoteException
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.android.launcher3.BubbleTextView
import com.android.launcher3.DeviceProfile
import com.android.launcher3.R
import com.android.app.animation.Interpolators
import com.android.launcher3.model.data.TaskItemInfo
import com.android.launcher3.taskbar.TaskbarActivityContext
import com.android.launcher3.taskbar.customization.TaskbarContainer
import com.android.launcher3.util.Executors.UI_HELPER_EXECUTOR
import com.android.launcher3.util.Executors.getTaskbarUiThread
import com.android.launcher3.util.WindowBlurState
import com.android.launcher3.views.IconButtonView
import com.android.quickstep.util.SingleTask
import com.android.systemui.shared.system.ActivityManagerWrapper
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The look of a PC's taskbar (desktop form factor): the sizes, colors and places of the concept
 * approved for the bars, for each [PcBarMode]. The taskbar's own classes ask it where they would
 * otherwise use the phone and tablet values, so the PC's look stays in this package.
 *
 * The bar is the taskbar's own color (taskbar_background), which follows the wallpaper, as it did
 * before the PC's look (#248). With Transparency and blur on ([isGlass]) it is frosted instead: the
 * palette's secondary tone, translucent, with only the screen behind the bar blurred.
 */
class PcBar(
    private val context: TaskbarActivityContext,
    val mode: PcBarMode,
    isNavAtStartSetting: Boolean,
    isFloatingSetting: Boolean = true,
    isAttachSetting: Boolean = false,
    isOpaqueSetting: Boolean = false,
) {

    private val density = context.resources.displayMetrics.density

    private fun px(dp: Float): Int = (dp * density).roundToInt()

    /**
     * Taskbar size (Settings.Secure pc_taskbar_size): the bar, its buttons, icons and lines grow by
     * this factor. Read when the taskbar is made, which TaskbarManagerImpl does again when it
     * changes.
     */
    val sizeLevel = PcBarSize.read(context, context.display)
    private val sizeScale = PcBarSize.scaleOf(sizeLevel)

    private fun scaled(dp: Int): Int = (dp * sizeScale).roundToInt()

    private val isClassic = mode == PcBarMode.CLASSIC

    /**
     * Back, Home, Overview and the phone at the bar's start (left, right in RTL): the single bar's
     * place, and a choice of the two bars (Settings.Secure pc_nav_buttons_start, #249).
     */
    val isNavAtStart =
        mode == PcBarMode.SINGLE || (mode.hasNavSideChoice && isNavAtStartSetting)

    private val isRtl: Boolean
        get() = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL

    /** The buttons' side on the screen, which a dock lays out in screen coordinates. */
    private val isNavOnLeft: Boolean
        get() = isNavAtStart != isRtl

    val barHeightPx = px(mode.barHeightDp * sizeScale)

    /**
     * Whether the bar floats above the screen's edge (Settings.Secure pc_bar_floating, on when
     * unset): off, the single bar and the docks sit on the edge with no gap.
     */
    private val isFloating = mode.isFloating && isFloatingSetting

    /** The gap a floating bar keeps from the edge, which the window and the profile make room for. */
    private val maxGapPx = if (isFloating) px(mode.bottomGapDp.toFloat()) else 0

    /**
     * Settings.Secure pc_bar_attach_maximized: the floating bar sits on the edge while the focused
     * window is maximized ([ATTACHED_KEY], written by the shell), and floats again after.
     */
    private val attachesWhenMaximized = isFloating && isAttachSetting

    // 1 while the bar floats, 0 once it sits on the edge (always, when it does not float): the gap and the side insets follow it.
    private var gapProgress = if (isFloating && !(attachesWhenMaximized && readAttached())) 1f else 0f
    private var gapTarget = gapProgress
    private var gapAnimator: ValueAnimator? = null

    /** The gap under the bar now. */
    val bottomGapPx: Int
        get() = (maxGapPx * gapProgress).roundToInt()

    /** Space the taskbar takes at the screen's bottom: the bar and its largest gap. */
    val taskbarHeightPx: Int
        get() = barHeightPx + maxGapPx

    /**
     * Where the bubble bar's bottom sits, from the screen's bottom: above the bar and its largest
     * gap. In AOSP it shares the taskbar's row beside the buttons, but the bar has no free room
     * (buttons, apps and status from edge to edge), so there it covered Back, Home and Overview
     * (#357). The shell opens the expanded bubble above it.
     */
    val bubbleBarBottomPx: Int
        get() = taskbarHeightPx + px(8f)

    /**
     * What the apps are told to leave out of the taskbar's height: the gap, at all times while the
     * bar attaches. The shell's maximize bounds and its test for a maximized window both come from
     * these insets: reporting the gap only while attached made a maximized window stop being
     * maximized (62 dp up, 56 dp up, 62 dp up...) and the bar bounce. Now they are the bar's alone.
     */
    val insetsReductionPx: Int
        get() = if (attachesWhenMaximized) maxGapPx else 0

    // The floating single bar's room from the screen's sides, while it floats.
    private val maxSideInsetPx = if (mode == PcBarMode.SINGLE && isFloating) px(10f) else 0

    private val sideInsetPx: Int
        get() = (maxSideInsetPx * gapProgress).roundToInt()
    private val cornerRadiusPx = px(16f).toFloat()
    private val paddingPx = px(if (isClassic) 6f else 8f)

    /**
     * Room before the classic layout's Start button: its pill starts as far from the left edge as
     * the last button's glyph (Overview) ends from the right edge, so both ends of the bar breathe
     * the same. A getter: the buttons' sizes are set further down.
     */
    val classicStartInsetPx: Int
        get() {
            if (!isClassic) return 0
            val glyphRoom = paddingPx + (navButtonSizePx - px(NAV_GLYPH_VISIBLE_DP)) / 2
            return max(paddingPx, glyphRoom - tileMarginPx - appsPillInsetPx)
        }

    private val contextMenu by lazy { PcBarContextMenu(context) }

    /** The menu of a right click on the bar's empty area, at [x] in [anchor] (#285). */
    fun showContextMenu(anchor: View, x: Float) = contextMenu.show(anchor, x)
    // Between the groups of a dock: a gap, a 1 dp line with 4 dp on each side, a gap.
    private val groupGapPx = px(6f)
    private val dividerSlotPx = px(9f)
    private val dividerHeightPx = px(24f * sizeScale).toFloat()
    private val lineWidthPx = max(1, px(1f)).toFloat()
    private val shadowBlurPx = px(18f).toFloat()
    private val shadowOffsetPx = px(6f).toFloat()

    /** App buttons: a 46 dp tile holding a 30 dp icon (40 and 22 in the classic layout). */
    val tileSizeDp = scaled(if (isClassic) 40 else 46)

    /**
     * Size of the icon bitmap whose visible part is 30 dp. The classic layout's is 22 dp, a little
     * more than the Start glyph: at 26 dp the icons looked too big on its lower bar (#164).
     */
    val iconSpecDp = scaled(if (isClassic) 24 else 33)
    val iconSizePx = px(iconSpecDp.toFloat())

    /** Half of the space between two app buttons. */
    val tileMarginPx = px(if (isClassic) 2f else 1f)
    private val tileRadiusPx = px(if (isClassic) 10f else 12f).toFloat()
    private val markHeightPx = px(3f).toFloat()
    private val markShortPx = px(6f).toFloat()
    private val markLongPx = px(16f).toFloat()
    private val markMaterialLongPx = px(14f).toFloat()
    private val markBottomPx = px(if (isClassic) 2f else 3f).toFloat()

    private val tilePx = px(tileSizeDp.toFloat())

    val dividerButtonWidthPx = dividerSlotPx

    /**
     * The apps button: an app button's tile with the Start glyph on a pill, then a line that sets
     * it apart from the apps (#248).
     */
    val appsButtonWidthPx = tilePx + dividerSlotPx
    val appsButtonHeightPx = tilePx

    /** The end of the apps button that holds its line: the glyph centers on the pill before it. */
    val appsButtonLineSlotPx = dividerSlotPx
    // The Start glyph is smaller than an app icon, inside its pill with room around it: at an app
    // icon's size it touched the pill's edges and its magnifier was cut off.
    private val startGlyphVisualDp = (if (isClassic) 20f else 22f) * sizeScale
    // The Start glyph (ic_taskbar_all_apps_start) fills about 81% of its box.
    val appsGlyphSizePx = px(startGlyphVisualDp / START_GLYPH_FILL)
    // The pill is an app button's hover tile, 3 dp inside the button.
    private val appsPillInsetPx = px(3f)

    /**
     * Background of the apps button: the pill behind the Start glyph, in the buttons' color or
     * [activatedColor] (the palette's accent) while the app list is open, and the line between it
     * and the apps when the taskbar has some ([hasApps]).
     */
    fun createAppsButtonBackground(activatedColor: Int, hasApps: Boolean): Drawable {
        val inset = appsPillInsetPx
        val pill =
            GradientDrawable().apply {
                setColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_activated), intArrayOf()),
                        intArrayOf(activatedColor, chipColor),
                    )
                )
                cornerRadius = tileRadiusPx
            }
        val line = CenterLineDrawable(lineColor, lineWidthPx, dividerHeightPx)
        val layers = if (hasApps) arrayOf<Drawable>(pill, line) else arrayOf<Drawable>(pill)
        return LayerDrawable(layers).apply {
            setLayerInsetRelative(0, inset, inset, inset + appsButtonLineSlotPx, inset)
            if (hasApps) setLayerInsetRelative(1, tilePx, 0, 0, 0)
        }
    }

    // Back, Home and Overview are tiles like the apps, spaced like them, on the same center line.
    private val navGroupHeightPx = tilePx
    private val navButtonSizePx = tilePx
    private val navButtonGapPx = tileMarginPx * 2
    private val classicNavPaddingPx = px(4f)

    /**
     * Frosted (Settings.Secure pc_ui_blur, with the system's window blurs on): read when the taskbar
     * is made, which TaskbarManagerImpl does again when it changes.
     */
    val isGlass: Boolean = context.isPcGlassEnabled()

    /**
     * Settings.Secure pc_bar_opaque_maximized: the frosted bar turns opaque while the focused
     * window is maximized ([ATTACHED], written by the shell), as dash-to-panel does, and frosted
     * again after. Without the frost it is opaque already.
     */
    private val opaqueWhenMaximized = isGlass && isOpaqueSetting

    // 0 while the frosted bar is see through, 1 once it is opaque.
    private var opaqueProgress = if (opaqueWhenMaximized && readAttached()) 1f else 0f
    private var opaqueTarget = opaqueProgress
    private var opaqueAnimator: ValueAnimator? = null

    // The taskbar's own color, from the wallpaper (light or dark with the theme), or frosted.
    val surfaceColor =
        if (isGlass) glassColor(context) else context.getColor(R.color.taskbar_background)
    // On the frosted bar the lines and pills are the text color, see through, so the bar's tone
    // shows in them.
    private val glassInk = context.getColor(R.color.pc_bar_text)
    val lineColor =
        if (isGlass) ColorUtils.setAlphaComponent(glassInk, GLASS_LINE_ALPHA)
        else context.getColor(R.color.pc_bar_line)
    val chipColor =
        if (isGlass) ColorUtils.setAlphaComponent(glassInk, GLASS_CHIP_ALPHA)
        else context.getColor(R.color.pc_bar_chip)
    val chipHoverColor =
        if (isGlass) ColorUtils.setAlphaComponent(glassInk, GLASS_CHIP_HOVER_ALPHA)
        else context.getColor(R.color.pc_bar_chip_hover)
    val textColor = context.getColor(R.color.pc_bar_text)
    val mutedColor = context.getColor(R.color.pc_bar_muted)
    val accentColor = context.getColor(R.color.pc_bar_accent)
    val accentSoftColor = context.getColor(R.color.pc_bar_accent_soft)

    // The classic layout's app buttons follow Google's Material look (#164): the palette's primary
    // for the marks, and the state layers of a Material icon button (on surface at 8% and 12%).
    private val materialPrimary = context.getColor(R.color.materialColorPrimary)
    private val materialMinimized = context.getColor(R.color.materialColorOnSurfaceVariant)
    private val materialOnSurface = context.getColor(R.color.materialColorOnSurface)
    private val materialHoverColor =
        ColorUtils.setAlphaComponent(materialOnSurface, MATERIAL_HOVER_ALPHA)
    private val materialPressedColor =
        ColorUtils.setAlphaComponent(materialOnSurface, MATERIAL_PRESSED_ALPHA)

    /**
     * Behind the buttons: their pill, or the bar itself in the classic layout. Opaque: the phone
     * button's dot cuts its ring out of the glyph with it.
     */
    val navBackgroundColor =
        ColorUtils.setAlphaComponent(
            if (isClassic) surfaceColor
            else ColorUtils.compositeColors(chipColor, surfaceColor),
            0xFF,
        )

    // The screen behind the frosted bar, blurred: a blur region of the taskbar's window.
    private var barBlur: BackgroundBlurDrawable? = null
    private val barBlurRadiusPx = px(GLASS_BLUR_DP)
    private val shadowPath = Path()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = lineWidthPx
            color = lineColor
        }
    private val barRect = RectF()

    // Dock: where the bar's ends and the lines between its groups are, from the last layout.
    private var dockLeft = 0f
    private var dockRight = 0f
    private val dividerXs = FloatArray(2)
    private var dividerCount = 0
    private var publishedStatusEnd = Int.MIN_VALUE
    private var publishedAppsRight = Int.MIN_VALUE

    /**
     * Whether the point ([x], [y]) of a window [viewHeight] tall is over the bar. Auto hide counts
     * only the dock itself: the window spans the screen's width, and its empty sides would keep a
     * dock shown. Any other layout is its window's width, and answers true.
     */
    fun isOverBar(x: Float, y: Float, viewHeight: Int): Boolean {
        if (!mode.isDock || dockRight <= dockLeft) return true
        return x in dockLeft..dockRight && y >= viewHeight - bottomGapPx - barHeightPx
    }

    /**
     * Whether [x] in the taskbar view is within the bar's width. A dock is only its pill: the
     * window's empty sides show the screen behind it and are not the bar, so a right click there
     * does not open the bar's menu (#313). Any other layout spans the window, and answers true.
     */
    fun isWithinBar(x: Float): Boolean =
        !mode.isDock || dockRight <= dockLeft || x in dockLeft..dockRight

    /** The dock's left and right edges in the taskbar view, or null in any other layout. */
    val dockSpan: IntRange?
        get() =
            if (!mode.isDock || dockRight <= dockLeft) null
            else floor(dockLeft).toInt()..ceil(dockRight).toInt()

    private var taskbarView: View? = null
    private var navContainer: View? = null
    private var lastNavWidth = 0
    private var lastNavRoomPx = -1

    // ---- Pinned apps ----

    // Settings.Secure pc_taskbar_pinned_limit, and the count that fits for Automatic.
    private var pinnedLimitSetting = readPinnedLimit(context)
    private var roomPinnedLimit = DEFAULT_PINNED_LIMIT

    /**
     * How many pinned apps the bar shows, the overflow folder that holds the rest included: the
     * user's choice ([PINNED_LIMIT]), or as many as fit in the bar's room for Automatic. It was 10
     * before it was a setting (#357), the desktop grid's numHotseatIcons.
     */
    val pinnedLimit: Int
        get() = if (pinnedLimitSetting == PINNED_LIMIT_AUTO) roomPinnedLimit else pinnedLimitSetting

    /** Reads [PINNED_LIMIT] again; true when the bar now shows another number of pinned apps. */
    fun onPinnedLimitSettingChanged(): Boolean {
        val old = pinnedLimit
        pinnedLimitSetting = readPinnedLimit(context)
        return pinnedLimit != old
    }

    /**
     * The taskbar counted room for [count] pinned apps (TaskbarView); true when Automatic now shows
     * another number of them. One at least: the folder alone.
     */
    fun setRoomPinnedLimit(count: Int): Boolean {
        val old = pinnedLimit
        roomPinnedLimit = max(1, count)
        return pinnedLimit != old
    }

    /**
     * Width the taskbar's icons can take on a bar [barWidthPx] wide, the apps button and the line
     * before the running apps included, without reaching the bar's other parts: the buttons (Back,
     * Home, Overview, CapivaConnect's and the hide button) and SystemUI's status area where it
     * shares the row and the launcher knows its width (the classic layout, the single bar's dock).
     * - A dock centers the icons, the buttons and the status together, a gap and a line between
     *   them, and keeps its padding inside the screen.
     * - The classic layout starts the icons after the Start button's room, the status and the
     *   buttons at the other end.
     * - The two bars and the single bar center the icons on the screen: the side with more taken
     *   counts on both sides. The single bar's status area makes way for the icons itself (its
     *   media chip shrinks, QuickActionChipsContainer).
     */
    fun getIconsRoomPx(barWidthPx: Int): Int {
        val nav = navRoomPx()
        val status = context.classicStatusWidthPx
        val room =
            when {
                mode.isDock ->
                    barWidthPx - groupWidth(nav) - groupWidth(statusWidthPx) - paddingPx * 4
                isClassic -> barWidthPx - classicStartInsetPx - partRoom(nav + status)
                else -> barWidthPx - 2 * max(partRoom(nav), partRoom(status))
            }
        return max(0, room)
    }

    // A part at the bar's end: its room from the screen's side, the part and a gap before the icons.
    private fun partRoom(width: Int): Int =
        if (width > 0) maxSideInsetPx + paddingPx + width + paddingPx else 0

    /**
     * The buttons' width for [getIconsRoomPx]: as laid out, or before their first layout what their
     * sizes ask (see [styleNavButtons]). Hidden for a moment or not, so the count stays put.
     */
    private fun navRoomPx(): Int {
        val container = navContainer as? ViewGroup ?: return 0
        if (!context.hasNavButtons()) return 0
        if (container.width > 0) return container.width
        var width = container.paddingStart + container.paddingEnd
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child.visibility == View.GONE) continue
            val params = child.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
            width += max(0, params.width) + params.marginStart + params.marginEnd
        }
        return width
    }

    /** CapivaConnect's button ([PcPhoneButton]), first of the buttons, when the taskbar has it. */
    var phoneButton: View? = null

    /** The hide button ([PcHideButton]), last of the buttons, when the taskbar has it. */
    var hideButton: View? = null

    /**
     * The keyboard switcher, among the buttons right before the hide button. It is gone while the
     * keyboard has one layout only (NavbarButtonsViewController), so the buttons close up.
     */
    var imeButton: View? = null

    // The app buttons styled here, to draw them again when the focused task changes.
    private val tiles = Collections.newSetFromMap(WeakHashMap<BubbleTextView, Boolean>())
    private var focusedTaskId = INVALID_TASK_ID
    private var isListeningToFocus = false
    private val focusListener =
        object : TaskStackListener() {
            override fun onTaskFocusChanged(taskId: Int, focused: Boolean) {
                getTaskbarUiThread().execute { setFocusedTask(taskId, focused) }
            }
        }

    /** The taskbar's own device profile: its height is the bar's and the gap's. */
    fun applyTaskbarHeight(deviceProfile: DeviceProfile) {
        val profile = deviceProfile.taskbarProfile
        if (profile.height == 0 || profile.height == taskbarHeightPx) return
        deviceProfile.taskbarProfile = profile.copy(height = taskbarHeightPx)
    }

    /** Top of the app buttons in the taskbar view, centered on the bar above the gap. */
    fun getIconTopPx(viewHeight: Int, iconHeight: Int): Int =
        viewHeight - bottomGapPx - barHeightPx + (barHeightPx - iconHeight) / 2

    // ---- Background ----

    /** Draws the bar on the taskbar window's [canvas], [alpha] being the taskbar's background's. */
    fun drawBackground(canvas: Canvas, alpha: Int) {
        if (alpha == 0) return
        val bottom = (canvas.height - bottomGapPx).toFloat()
        val top = bottom - barHeightPx
        fillPaint.color = surfaceColor
        // Paint.alpha replaces the color's own: the glass tone is see-through, so scale it instead.
        // It goes up to opaque while a maximized window asks for it.
        val surfaceAlpha = Color.alpha(surfaceColor)
        val barAlpha = surfaceAlpha + ((255 - surfaceAlpha) * opaqueProgress).roundToInt()
        fillPaint.alpha = barAlpha * alpha / 255
        linePaint.alpha = Color.alpha(lineColor) * alpha / 255
        if (!mode.isDock && (!isFloating || gapProgress <= 0f)) {
            fillPaint.clearShadowLayer()
            barRect.set(0f, top, canvas.width.toFloat(), bottom)
            drawBlur(canvas, 0f, alpha)
            canvas.drawRect(0f, top, canvas.width.toFloat(), bottom, fillPaint)
            // The frosted bar has no hairline on top: the blur already sets it apart.
            if (isGlass) return
            val lineY = top + lineWidthPx / 2
            canvas.drawLine(0f, lineY, canvas.width.toFloat(), lineY, linePaint)
            return
        }
        if (mode.isDock) {
            if (dockRight <= dockLeft) return
            barRect.set(dockLeft, top, dockRight, bottom)
        } else {
            barRect.set(sideInsetPx.toFloat(), top, (canvas.width - sideInsetPx).toFloat(), bottom)
        }
        // The corners and the shadow fade out as the bar settles on the edge.
        val radius = cornerRadiusPx * gapProgress
        // A short shadow under the bar (0 6 18 at 22% of black). The frosted bar would show its own
        // shadow through: only the part outside the bar is drawn, then the blur and the tone.
        if (gapProgress > 0f) {
            fillPaint.setShadowLayer(
                shadowBlurPx,
                0f,
                shadowOffsetPx,
                Color.argb((SHADOW_ALPHA * alpha * gapProgress).roundToInt(), 0, 0, 0),
            )
        }
        if (isGlass) {
            if (gapProgress > 0f) {
                shadowPath.rewind()
                shadowPath.addRoundRect(barRect, radius, radius, Path.Direction.CW)
                canvas.save()
                canvas.clipOutPath(shadowPath)
                canvas.drawRoundRect(barRect, radius, radius, fillPaint)
                canvas.restore()
            }
            fillPaint.clearShadowLayer()
            drawBlur(canvas, radius, alpha)
        }
        canvas.drawRoundRect(barRect, radius, radius, fillPaint)
        fillPaint.clearShadowLayer()
        // The frosted bar has no outline, only the lines between its groups.
        if (!isGlass) {
            val half = lineWidthPx / 2
            barRect.inset(half, half)
            canvas.drawRoundRect(barRect, max(0f, radius - half), max(0f, radius - half), linePaint)
        }
        val lineTop = top + (barHeightPx - dividerHeightPx) / 2
        for (i in 0 until dividerCount) {
            canvas.drawLine(dividerXs[i], lineTop, dividerXs[i], lineTop + dividerHeightPx, linePaint)
        }
    }

    /**
     * The blur behind the frosted bar, in [barRect] with [radius] corners. A blur region follows
     * where it is drawn on each frame, and goes away on a frame that does not draw it (the bar
     * hidden).
     */
    private fun drawBlur(canvas: Canvas, radius: Float, alpha: Int) {
        if (!isGlass) return
        val blur =
            barBlur
                ?: context.dragLayer.viewRootImpl?.createBackgroundBlurDrawable()?.also {
                    it.setBlurRadius(barBlurRadiusPx)
                    barBlur = it
                }
                ?: return
        blur.setCornerRadius(radius)
        blur.alpha = alpha
        blur.setBounds(
            barRect.left.roundToInt(),
            barRect.top.roundToInt(),
            barRect.right.roundToInt(),
            barRect.bottom.roundToInt(),
        )
        blur.draw(canvas)
    }

    // ---- Dock layout ----

    /**
     * The room the buttons take in the dock: nothing while none of them is shown (gesture
     * navigation without them, or all hidden), so no gap is left where they would be.
     */
    private fun navWidth(): Int {
        val container = navContainer as? ViewGroup ?: return 0
        if (container.visibility != View.VISIBLE || !context.hasNavButtons()) return 0
        val isAnyShown =
            (0 until container.childCount).any {
                val child = container.getChildAt(it)
                child.visibility == View.VISIBLE && child.alpha > 0f
            }
        return if (isAnyShown) container.width else 0
    }

    private val groupJointPx: Int
        get() = groupGapPx * 2 + dividerSlotPx

    private val statusWidthPx: Int
        get() = if (mode == PcBarMode.SINGLE_DOCK) context.classicStatusWidthPx else 0

    /** A group after the apps, with the line before it, or nothing when it is empty. */
    private fun groupWidth(width: Int): Int = if (width > 0) width + groupJointPx else 0

    /** What comes before the apps in a dock: the buttons, when they are on the left. */
    private fun leftExtra(): Int = if (isNavOnLeft) groupWidth(navWidth()) else 0

    /** What follows the apps in a dock: the status area (single bar), then the buttons. */
    private fun rightExtra(): Int =
        groupWidth(statusWidthPx) + if (isNavOnLeft) 0 else groupWidth(navWidth())

    /**
     * How far the apps move right of the screen's center: in a dock the whole group (apps, status
     * and buttons) is centered, not only the apps.
     */
    fun getIconsCenterShiftPx(): Int = if (mode.isDock) (leftExtra() - rightExtra()) / 2 else 0

    /**
     * The apps were laid out from [iconsLeft] to [iconsRight]: the dock's ends, its lines, the
     * buttons and SystemUI's status window follow them.
     */
    fun onIconsLaidOut(view: View, iconsLeft: Int, iconsRight: Int) {
        taskbarView = view
        followAttach()
        if (mode == PcBarMode.SINGLE) publishAppsRight(view, iconsRight)
        if (!mode.isDock) return
        var count = 0
        val dividerCenter = groupGapPx + dividerSlotPx / 2f
        var start = iconsLeft
        var end = iconsRight
        if (statusWidthPx > 0) {
            dividerXs[count++] = end + dividerCenter
            end += groupWidth(statusWidthPx)
            publishStatusEnd(view.width - end)
        }
        val nav = navWidth()
        if (nav > 0 && isNavOnLeft) {
            dividerXs[count++] = start - dividerCenter
            start -= groupWidth(nav)
            placeNav(start)
        } else if (nav > 0) {
            dividerXs[count++] = end + dividerCenter
            placeNav(end + groupJointPx)
            end += groupWidth(nav)
        }
        dockLeft = (start - paddingPx).toFloat()
        dockRight = (end + paddingPx).toFloat()
        dividerCount = count
        context.dragLayer.invalidate()
    }

    // The dock's buttons start here; a margin, since the bubble bar's code owns their translation.
    private var navStartPx = 0

    private fun placeNav(left: Int) {
        val nav = navContainer ?: return
        // The margin counts from the bar's start: the right edge in RTL.
        val parentWidth = (nav.parent as? View)?.width ?: return
        val marginStart = if (isRtl) parentWidth - left - nav.width else left
        if (navStartPx == marginStart) return
        navStartPx = marginStart
        val params = nav.layoutParams as? FrameLayout.LayoutParams ?: return
        params.marginStart = marginStart
        nav.post { nav.layoutParams = params }
    }

    /**
     * SystemUI's status window ends where the dock's status area ends: it reads the distance from
     * the screen's right edge (Settings.System pc_dock_status_end_px, one per display: the dock is
     * centered, so its end is another distance on each screen, #283).
     */
    private fun publishStatusEnd(endPx: Int) {
        if (endPx == publishedStatusEnd) return
        publishedStatusEnd = endPx
        Settings.System.putInt(context.contentResolver, dockStatusEndKey(context.displayId), endPx)
    }

    /**
     * The single bar keeps its apps centered while SystemUI's status area grows from the bar's
     * right end toward them: SystemUI reads where on the screen the icons end (Settings.System
     * pc_single_bar_apps_right_px, one per display) and its media chip keeps clear of them.
     */
    private fun publishAppsRight(view: View, iconsRight: Int) {
        val origin = IntArray(2).also(view::getLocationOnScreen)
        val rightPx = origin[0] + iconsRight
        if (rightPx == publishedAppsRight) return
        publishedAppsRight = rightPx
        Settings.System.putInt(
            context.contentResolver,
            singleBarAppsRightKey(context.displayId),
            rightPx,
        )
    }

    // ---- Navigation buttons ----

    /** Where the group of Back, Home and Overview sits in the taskbar. */
    fun applyNavContainerParams(params: FrameLayout.LayoutParams) {
        // A dock places the buttons next to its apps with a margin from the start.
        val isAtStart = isNavAtStart || mode.isDock
        params.height = navGroupHeightPx
        // Centered on the bar, which sits the gap above the window's bottom.
        params.bottomMargin = bottomGapPx + (barHeightPx - navGroupHeightPx) / 2
        params.gravity = (if (isAtStart) Gravity.START else Gravity.END) or Gravity.BOTTOM
        params.marginStart =
            when {
                mode.isDock -> navStartPx
                isNavAtStart -> sideInsetPx + paddingPx
                else -> 0
            }
        params.marginEnd = if (isAtStart) 0 else paddingPx
    }

    /** The buttons in one pill, or after a line in the classic layout, with the concept's glyphs. */
    fun styleNavButtons(container: LinearLayout) {
        attachNavContainer(container)
        phoneButton?.let { placeFirst(container, it) }
        hideButton?.let { placeLast(container, it) }
        imeButton?.let { placeBeforeHide(container, it) }
        if (isClassic) {
            container.background = LeftLineDrawable(lineColor, lineWidthPx)
            container.setPaddingRelative(classicNavPaddingPx * 2, 0, 0, 0)
        } else {
            container.background =
                GradientDrawable().apply {
                    setColor(chipColor)
                    cornerRadius = navGroupHeightPx / 2f
                }
            container.setPadding(0, 0, 0, 0)
        }
        for (i in 0 until container.childCount) {
            val button = container.getChildAt(i)
            val params = button.layoutParams as LinearLayout.LayoutParams
            params.width = navButtonSizePx
            params.height = navButtonSizePx
            params.marginStart = if (i == 0) 0 else navButtonGapPx
            params.marginEnd = 0
            params.gravity = Gravity.CENTER_VERTICAL
            button.layoutParams = params
            val glyph =
                when (button.id) {
                    R.id.back -> R.drawable.ic_pc_bar_back
                    R.id.home -> R.drawable.ic_pc_bar_home
                    R.id.recent_apps -> R.drawable.ic_pc_bar_overview
                    R.id.pc_phone_hub_button -> R.drawable.ic_pc_bar_phone
                    R.id.pc_hide_bar_button -> PcHideButton.glyphOf(context)
                    else -> 0
                }
            if (glyph != 0) (button as? ImageView)?.setImageResource(glyph)
        }
    }

    // The layout of the 3 buttons puts back only them: the phone goes back in front.
    private fun placeFirst(container: LinearLayout, button: View) {
        if (container.indexOfChild(button) == 0) return
        (button.parent as? ViewGroup)?.removeView(button)
        container.addView(button, 0)
    }

    // Same for the hide button: it goes back after Overview.
    private fun placeLast(container: LinearLayout, button: View) {
        if (container.indexOfChild(button) == container.childCount - 1) return
        (button.parent as? ViewGroup)?.removeView(button)
        container.addView(button)
    }

    // The keyboard switcher goes after Overview, before the hide button. Last but for it, so the
    // gap before it goes with it when it is gone.
    private fun placeBeforeHide(container: LinearLayout, button: View) {
        val hide = hideButton?.takeIf { it.parent === container }
        val index = if (hide != null) container.indexOfChild(hide) else container.childCount
        val current = container.indexOfChild(button)
        if (current >= 0 && current == index - 1) return
        (button.parent as? ViewGroup)?.removeView(button)
        container.addView(button, if (hide != null) container.indexOfChild(hide) else container.childCount)
    }

    private fun attachNavContainer(container: View) {
        if (navContainer === container) return
        navContainer = container
        // A dock places the apps around the buttons' width: lay them out again when it changes.
        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val width = navWidth()
            if (mode.isDock && width != lastNavWidth) {
                lastNavWidth = width
                taskbarView?.requestLayout()
            }
            // The icons' room follows the buttons' width (Automatic pinned apps, the running apps'
            // overflow): counted again after this layout pass, which must not add or remove views.
            val room = navRoomPx()
            if (room != lastNavRoomPx) {
                lastNavRoomPx = room
                container.post {
                    if (!context.isDestroyed) {
                        context.controllers.taskbarViewController.onPcBarRoomChanged()
                    }
                }
            }
        }
    }

    // ---- Divider ----

    /** The line between the apps button and the apps: 1 dp wide, 24 dp tall. */
    fun styleDivider(divider: IconButtonView) {
        divider.setIconDrawable(ColorDrawable(Color.TRANSPARENT))
        divider.background = CenterLineDrawable(lineColor, lineWidthPx, dividerHeightPx)
        divider.backgroundTintList = null
        divider.setPadding(0, 0, 0, 0)
        divider.width = dividerButtonWidthPx
        divider.height = px(tileSizeDp.toFloat())
    }

    // ---- App buttons ----

    /** An app button joining the taskbar: the concept's icon size, tile and marks. */
    fun styleAppIcon(child: View) {
        if (child !is BubbleTextView || child is TaskbarContainer) return
        child.setIconSize(iconSizePx)
        if (child.background !is TileDrawable) child.background = TileDrawable(child)
        tiles += child
        listenToFocus()
    }

    private fun taskIdOf(icon: BubbleTextView): Int =
        when (val tag = icon.tag) {
            is TaskItemInfo -> tag.taskId
            is SingleTask -> tag.task.key.id
            else -> INVALID_TASK_ID
        }

    private fun isFocused(icon: BubbleTextView): Boolean =
        focusedTaskId != INVALID_TASK_ID && taskIdOf(icon) == focusedTaskId

    private fun setFocusedTask(taskId: Int, focused: Boolean) {
        val newId =
            when {
                focused -> taskId
                taskId == focusedTaskId -> INVALID_TASK_ID
                else -> return
            }
        if (newId == focusedTaskId) return
        focusedTaskId = newId
        tiles.forEach { it.invalidate() }
    }

    /** Follows the focused task; the first value is the top task when the taskbar starts. */
    private fun listenToFocus() {
        if (isListeningToFocus) return
        isListeningToFocus = true
        UI_HELPER_EXECUTOR.execute {
            try {
                ActivityTaskManager.getService().registerTaskStackListener(focusListener)
            } catch (e: RemoteException) {
                Log.w(TAG, "No task focus changes", e)
            }
            val top = ActivityManagerWrapper.getInstance().getRunningTask()?.taskId
            if (top != null) getTaskbarUiThread().execute { setFocusedTask(top, true) }
        }
    }

    // ---- Floating bar that attaches to the edge ----

    private fun readAttached(): Boolean =
        Settings.System.getInt(context.contentResolver, attachedKey(context.displayId), 0) != 0

    private var isFollowingAttach = false
    private val attachObserver =
        object : ContentObserver(getTaskbarUiThread().handler) {
            override fun onChange(selfChange: Boolean) = onAttachedChanged()
        }

    /** Follows the shell's report of a maximized window (once, from the first layout). */
    private fun followAttach() {
        if (!(attachesWhenMaximized || opaqueWhenMaximized) || isFollowingAttach) return
        isFollowingAttach = true
        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor(attachedKey(context.displayId)),
            false,
            attachObserver,
        )
        onAttachedChanged()
    }

    private fun onAttachedChanged() {
        val isAttached = readAttached()
        if (attachesWhenMaximized) animateGap(if (isAttached) 0f else 1f)
        if (opaqueWhenMaximized) animateOpacity(if (isAttached) 1f else 0f)
    }

    /** The floating bar goes to the edge ([target] 0) or floats again (1). */
    private fun animateGap(target: Float) {
        if (target == gapTarget) return
        gapTarget = target
        gapAnimator?.cancel()
        gapAnimator =
            ValueAnimator.ofFloat(gapProgress, target).apply {
                duration = ATTACH_DURATION_MS
                interpolator = Interpolators.EMPHASIZED
                addUpdateListener {
                    gapProgress = it.animatedValue as Float
                    applyGap()
                }
                start()
            }
    }

    /** The frosted bar turns opaque ([target] 1) or see through again (0), with the gap's motion. */
    private fun animateOpacity(target: Float) {
        if (target == opaqueTarget) return
        opaqueTarget = target
        opaqueAnimator?.cancel()
        opaqueAnimator =
            ValueAnimator.ofFloat(opaqueProgress, target).apply {
                duration = ATTACH_DURATION_MS
                interpolator = Interpolators.EMPHASIZED
                addUpdateListener {
                    opaqueProgress = it.animatedValue as Float
                    context.dragLayer.invalidate()
                }
                start()
            }
    }

    /** The bar is drawn, and its apps and buttons are placed, with the gap of the moment. */
    private fun applyGap() {
        taskbarView?.requestLayout()
        navContainer?.let { nav ->
            (nav.layoutParams as? FrameLayout.LayoutParams)?.let {
                applyNavContainerParams(it)
                nav.requestLayout()
            }
        }
        context.dragLayer.invalidate()
    }

    fun onDestroy() {
        gapAnimator?.cancel()
        opaqueAnimator?.cancel()
        if (isFollowingAttach) {
            isFollowingAttach = false
            context.contentResolver.unregisterContentObserver(attachObserver)
        }
        barBlur?.setVisible(false, false)
        barBlur = null
        if (!isListeningToFocus) return
        UI_HELPER_EXECUTOR.execute {
            try {
                ActivityTaskManager.getService().unregisterTaskStackListener(focusListener)
            } catch (e: RemoteException) {
                Log.w(TAG, "Task focus listener not removed", e)
            }
        }
    }

    /** How an app button draws its background and the mark under its icon. */
    private interface TileLook {
        /** The background in [rect], for the button's state, or nothing. */
        fun drawTile(
            canvas: Canvas,
            rect: RectF,
            paint: Paint,
            focused: Boolean,
            hovered: Boolean,
            pressed: Boolean,
        )

        fun markWidth(running: BubbleTextView.RunningAppState, focused: Boolean): Float

        fun markColor(running: BubbleTextView.RunningAppState, focused: Boolean): Int
    }

    /**
     * The concept's look: a tile while the app has the focus or the pointer is over it, and a mark
     * short and grey for an open app, long in the accent color for the focused one.
     */
    private inner class ConceptTileLook : TileLook {
        override fun drawTile(
            canvas: Canvas,
            rect: RectF,
            paint: Paint,
            focused: Boolean,
            hovered: Boolean,
            pressed: Boolean,
        ) {
            if (!focused && !hovered) return
            paint.color = if (focused) chipColor else chipHoverColor
            canvas.drawRoundRect(rect, tileRadiusPx, tileRadiusPx, paint)
        }

        override fun markWidth(running: BubbleTextView.RunningAppState, focused: Boolean) =
            if (focused) markLongPx else markShortPx

        override fun markColor(running: BubbleTextView.RunningAppState, focused: Boolean) =
            if (focused) accentColor else mutedColor
    }

    /**
     * The classic layout's look: Google's Material one, as the taskbar had before the concept
     * (#164). No tile behind the focused app, a round state layer under the pointer and while
     * pressed, and a pill in the palette's primary color, short for an open app and long for the
     * focused one, grey for a minimized one.
     */
    private inner class MaterialTileLook : TileLook {
        override fun drawTile(
            canvas: Canvas,
            rect: RectF,
            paint: Paint,
            focused: Boolean,
            hovered: Boolean,
            pressed: Boolean,
        ) {
            if (!pressed && !hovered) return
            paint.color = if (pressed) materialPressedColor else materialHoverColor
            val radius = minOf(rect.width(), rect.height()) / 2
            canvas.drawCircle(rect.centerX(), rect.centerY(), radius, paint)
        }

        override fun markWidth(running: BubbleTextView.RunningAppState, focused: Boolean) =
            if (focused) markMaterialLongPx else markShortPx

        override fun markColor(running: BubbleTextView.RunningAppState, focused: Boolean) =
            if (running == BubbleTextView.RunningAppState.MINIMIZED && !focused) materialMinimized
            else materialPrimary
    }

    private val tileLook: TileLook = if (isClassic) MaterialTileLook() else ConceptTileLook()

    /** Background of an app button: its [tileLook]'s background, and the mark under the icon. */
    private inner class TileDrawable(private val icon: BubbleTextView) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var isHovered = false
        private var isPressed = false

        override fun draw(canvas: Canvas) {
            val focused = isFocused(icon)
            val b = bounds
            rect.set(b)
            tileLook.drawTile(canvas, rect, paint, focused, isHovered, isPressed)
            val state = icon.runningAppState
            if (state == null || state == BubbleTextView.RunningAppState.NOT_RUNNING) return
            val width = tileLook.markWidth(state, focused)
            paint.color = tileLook.markColor(state, focused)
            val bottom = b.bottom - markBottomPx
            val radius = markHeightPx / 2
            canvas.drawRoundRect(
                b.exactCenterX() - width / 2,
                bottom - markHeightPx,
                b.exactCenterX() + width / 2,
                bottom,
                radius,
                radius,
                paint,
            )
        }

        override fun isStateful() = true

        override fun onStateChange(state: IntArray): Boolean {
            val hovered = state.contains(android.R.attr.state_hovered)
            val pressed = state.contains(android.R.attr.state_pressed)
            if (hovered == isHovered && pressed == isPressed) return false
            isHovered = hovered
            isPressed = pressed
            return true
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** A vertical line at the center of the bounds. */
    private class CenterLineDrawable(color: Int, width: Float, private val height: Float) :
        Drawable() {
        private val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                strokeWidth = width
            }

        override fun draw(canvas: Canvas) {
            val x = bounds.exactCenterX()
            val top = bounds.exactCenterY() - height / 2
            canvas.drawLine(x, top, x, top + height, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** A vertical line along the left edge of the bounds. */
    private class LeftLineDrawable(color: Int, private val width: Float) : Drawable() {
        private val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                strokeWidth = width
            }

        override fun draw(canvas: Canvas) {
            val x = bounds.left + width / 2
            canvas.drawLine(x, bounds.top.toFloat(), x, bounds.bottom.toFloat(), paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val TAG = "PcBar"
        private const val INVALID_TASK_ID = -1
        private const val SHADOW_ALPHA = 0.22f
        private const val ATTACH_DURATION_MS = 220L
        private const val START_GLYPH_FILL = 0.81f
        // The visible width of the buttons' glyphs (ic_pc_bar_overview's square with its stroke,
        // in its 20 dp box), which the buttons draw unscaled in the middle of their tiles.
        private const val NAV_GLYPH_VISIBLE_DP = 11.5f

        // Material state layers: on surface at 8% under the pointer, 12% while pressed.
        private const val MATERIAL_HOVER_ALPHA = 0x14
        private const val MATERIAL_PRESSED_ALPHA = 0x1F

        // The frosted bar and app library: the same tones and blur as SystemUI's top bar and
        // shade panels (desktop/PcBarColors.kt, PcGlassSurface and PcGlassBlurRadius): change both
        // together. The library, like the shade panels, is a little denser for its text.
        private const val GLASS_ALPHA_LIGHT = 0.60f
        private const val GLASS_ALPHA_DARK = 0.55f
        private const val GLASS_PANEL_ALPHA_LIGHT = 0.70f
        private const val GLASS_PANEL_ALPHA_DARK = 0.65f
        private const val GLASS_BLUR_DP = 48f
        private const val GLASS_LINE_ALPHA = 0x29
        private const val GLASS_CHIP_ALPHA = 0x14
        private const val GLASS_CHIP_HOVER_ALPHA = 0x24

        /** The frosted bar's tone: the palette's secondary tone, translucent, light or dark. */
        private fun glassColor(context: Context): Int =
            glassColor(context, GLASS_ALPHA_LIGHT, GLASS_ALPHA_DARK)

        /** The frosted app library's tone: the bar's, a little denser. */
        @JvmStatic
        fun glassPanelColor(context: Context): Int =
            glassColor(context, GLASS_PANEL_ALPHA_LIGHT, GLASS_PANEL_ALPHA_DARK)

        /** The blur radius behind the frosted bar and app library, in pixels. */
        @JvmStatic
        fun glassBlurRadiusPx(context: Context): Int =
            (GLASS_BLUR_DP * context.resources.displayMetrics.density).roundToInt()

        private fun glassColor(context: Context, alphaLight: Float, alphaDark: Float): Int {
            val nightMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val isDark = nightMode == Configuration.UI_MODE_NIGHT_YES
            val tone =
                if (isDark) android.R.color.system_accent2_900
                else android.R.color.system_accent2_50
            val alpha = if (isDark) alphaDark else alphaLight
            return ColorUtils.setAlphaComponent(context.getColor(tone), (alpha * 255).roundToInt())
        }

        /**
         * Whether a PC's taskbar is frosted: the launcher's window blur state, which already holds
         * Transparency and blur (pc_ui_blur), Reduce blur effects and battery saver.
         */
        private fun Context.isPcGlassEnabled(): Boolean = WindowBlurState.getInstance(this).value

        /**
         * Settings.Secure, Settings > System > Taskbar: how many pinned apps the bar shows before
         * the rest go into the overflow folder, 10 when unset, or [PINNED_LIMIT_AUTO] for as many
         * as fit ([pinnedLimit]). Settings' PcTaskbarPinnedLimitPreferenceController offers 10, 15,
         * 20 and Automatic: change both together.
         */
        const val PINNED_LIMIT = "pc_taskbar_pinned_limit"
        const val PINNED_LIMIT_AUTO = 0
        const val DEFAULT_PINNED_LIMIT = 10

        /**
         * The limit of the taskbar's display, which each display keeps (PcDisplaySettings, #486).
         * The setting of the user this launcher runs as (not USER_CURRENT, see [PcBarSize.read]).
         * A value below Automatic is taken as unset.
         */
        @JvmStatic
        fun readPinnedLimit(context: Context): Int =
            PcDisplaySettings.readInt(context, PINNED_LIMIT, context.display, DEFAULT_PINNED_LIMIT)
                .takeIf { it >= PINNED_LIMIT_AUTO } ?: DEFAULT_PINNED_LIMIT

        /**
         * Settings.System, written by the shell: 1 while the focused window of the display is
         * maximized (SystemUI's PcBarSettings.ATTACHED keeps the same name).
         */
        const val ATTACHED = "pc_bar_attached"

        fun attachedKey(displayId: Int): String = keyOfDisplay(ATTACHED, displayId)

        /** Settings.System, read by SystemUI: see [publishStatusEnd]. */
        const val DOCK_STATUS_END = "pc_dock_status_end_px"

        fun dockStatusEndKey(displayId: Int): String = keyOfDisplay(DOCK_STATUS_END, displayId)

        /** Settings.System, read by SystemUI: see [publishAppsRight]. */
        const val SINGLE_BAR_APPS_RIGHT = "pc_single_bar_apps_right_px"

        fun singleBarAppsRightKey(displayId: Int): String =
            keyOfDisplay(SINGLE_BAR_APPS_RIGHT, displayId)

        /**
         * Settings.System, read by SystemUI: width in pixels of the classic layout's 3 buttons with
         * the space after them (NavbarButtonsViewController). SystemUI's status area sits before
         * them on the same display.
         */
        const val NAV_WIDTH = "pc_nav_width_px"

        @JvmStatic
        fun navWidthKey(displayId: Int): String = keyOfDisplay(NAV_WIDTH, displayId)

        /**
         * Settings.Secure, written by SystemUI: width in pixels of its status area in the classic
         * layout and the single bar's dock, which the icons keep clear of.
         */
        const val STATUS_WIDTH = "pc_status_width_px"

        @JvmStatic
        fun statusWidthKey(displayId: Int): String = keyOfDisplay(STATUS_WIDTH, displayId)

        /**
         * Settings.System, read by SystemUI: 1 while an auto hidden taskbar is shown over the apps.
         * The single bar's status half of the same display follows it.
         */
        const val BAR_REVEALED = "pc_bar_revealed"

        @JvmStatic
        fun barRevealedKey(displayId: Int): String = keyOfDisplay(BAR_REVEALED, displayId)

        /**
         * Settings.System, read by SystemUI: 1 while a window fills the screen of the taskbar's
         * display. The auto hidden top bar hides only then, as the taskbar does (SystemUI's
         * PcBarSettings.WINDOW_FILLS_SCREEN keeps the same name).
         */
        const val WINDOW_FILLS_SCREEN = "pc_window_fills_screen"

        @JvmStatic
        fun windowFillsScreenKey(displayId: Int): String =
            keyOfDisplay(WINDOW_FILLS_SCREEN, displayId)

        /**
         * Settings.System, written by SystemUI's status window of the single bar:
         * [STATUS_EXIT_POINTER_ON] while the pointer is over it, else the time the pointer left it,
         * so each exit is a change.
         */
        const val STATUS_EXIT = "pc_bar_status_exit"
        const val STATUS_EXIT_POINTER_ON = 0L

        @JvmStatic
        fun statusExitKey(displayId: Int): String = keyOfDisplay(STATUS_EXIT, displayId)

        /**
         * Settings.System, read by SystemUI: the time the taskbar's window of another display was
         * added. There the taskbar is a navigation bar panel, in the layer of the single bar's
         * status window, and the window added last covers the other: the status window goes back
         * on top when it changes (#486).
         */
        const val TASKBAR_ADDED = "pc_taskbar_added"

        @JvmStatic
        fun taskbarAddedKey(displayId: Int): String = keyOfDisplay(TASKBAR_ADDED, displayId)

        /**
         * The built-in display keeps the plain key; any other display's key ends with its id.
         * SystemUI's PcBarSettings builds the same keys.
         */
        private fun keyOfDisplay(name: String, displayId: Int): String =
            if (displayId == Display.DEFAULT_DISPLAY) name else "${name}_$displayId"
    }
}
