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
import android.view.Display

/**
 * The size of a PC's taskbar (Settings.Secure pc_taskbar_size, Settings > System > Taskbar): 0 is
 * normal, 1 is large (1.25x) and 2 is larger (1.5x). Each display keeps its own (PcDisplaySettings,
 * #486). SystemUI's PcBarSettings and the shell's DisplayLayout keep the same table: change them
 * together.
 */
object PcBarSize {
    const val SETTING = "pc_taskbar_size"

    private val SCALES = mapOf(0 to 1f, 1 to 1.25f, 2 to 1.5f)

    /**
     * The size of [display]. The setting of the user this launcher runs as. Not USER_CURRENT:
     * while another user is in front (the login screen's system user) that needs
     * INTERACT_ACROSS_USERS_FULL and threw.
     */
    @JvmStatic
    fun read(context: Context, display: Display?): Int =
        PcDisplaySettings.readInt(context, SETTING, display, 0)

    @JvmStatic fun scaleOf(level: Int): Float = SCALES[level] ?: 1f
}
