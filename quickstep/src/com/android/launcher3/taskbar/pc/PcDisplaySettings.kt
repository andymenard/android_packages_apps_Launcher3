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
import android.net.Uri
import android.provider.Settings
import android.view.Display
import java.util.Locale

/**
 * The taskbar's options that each display keeps on its own (#486): the auto hide
 * ([AUTO_HIDE]), the size ([PcBarSize.SETTING]) and how many pinned apps it shows
 * ([PcBar.PINNED_LIMIT]), all Settings.Secure integers.
 *
 * The built-in display keeps the plain name, so what was set before stays. Any other display adds
 * its uniqueId, which stays the same across boots and plugs, unlike its displayId. A display with
 * no value of its own takes the plain one. SystemUI's PcBarSettings, the shell's DisplayLayout and
 * Settings' PcTaskbarDisplays build the same names: change them together.
 */
object PcDisplaySettings {
    /** Auto hide of the taskbar, off when unset. SystemUI's PcBarSettings keeps the name. */
    const val AUTO_HIDE = "pc_taskbar_autohide"

    private val NOT_IN_KEY = Regex("[^a-z0-9_]")

    /** The Settings.Secure name of the option [name] for [display]. */
    @JvmStatic
    fun keyOf(name: String, display: Display?): String {
        val uniqueId =
            display?.takeIf { it.displayId != Display.DEFAULT_DISPLAY }?.uniqueId ?: return name
        return "${name}_${uniqueId.lowercase(Locale.ROOT).replace(NOT_IN_KEY, "_")}"
    }

    /**
     * The option [name] of [display]: its own value, else the plain one, else [default]. The
     * setting of the user this launcher runs as (not USER_CURRENT, see [PcBarSize.read]).
     */
    @JvmStatic
    fun readInt(context: Context, name: String, display: Display?, default: Int): Int {
        val resolver = context.contentResolver
        val own = Settings.Secure.getString(resolver, keyOf(name, display))?.toIntOrNull()
        return own ?: Settings.Secure.getInt(resolver, name, default)
    }

    /** Whether the Settings.Secure [uri] is the option [name] of some display. */
    @JvmStatic
    fun isOptionUri(uri: Uri?, name: String): Boolean {
        val key = uri?.lastPathSegment ?: return false
        return key == name || key.startsWith("${name}_")
    }
}
