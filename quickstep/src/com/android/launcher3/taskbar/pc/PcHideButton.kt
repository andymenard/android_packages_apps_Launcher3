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

import android.provider.Settings
import android.widget.ImageView
import com.android.launcher3.R
import com.android.launcher3.taskbar.TaskbarActivityContext

/**
 * The button that hides a PC's taskbar, last of the bar's buttons, while Settings.Secure
 * pc_bar_hide_button is on (the taskbar is made again when it changes). It reuses the auto hide of
 * the taskbar (Settings.Secure pc_taskbar_autohide), not the top bar's: a click turns it on, and
 * the taskbar goes down to its strip at the screen's bottom edge. The pointer reaching the edge
 * brings the taskbar back, and then the same button turns auto hide off again to keep it shown.
 */
class PcHideButton(
    private val context: TaskbarActivityContext,
    private val view: ImageView,
) {
    init {
        val label = context.getString(if (context.isAutoHide) R.string.pc_show_bar else R.string.pc_hide_bar)
        view.contentDescription = label
        view.tooltipText = label
        view.setOnClickListener { toggleAutoHide() }
    }

    private fun toggleAutoHide() {
        val next = if (context.isAutoHide) 0 else 1
        // This display's own auto hide: the plain setting on the built-in display (#486).
        val key = PcDisplaySettings.keyOf(PcDisplaySettings.AUTO_HIDE, context.display)
        Settings.Secure.putInt(context.contentResolver, key, next)
    }

    companion object {
        @JvmStatic
        fun glyphOf(context: TaskbarActivityContext): Int =
            if (context.isAutoHide) R.drawable.ic_pc_bar_show else R.drawable.ic_pc_bar_hide
    }
}
