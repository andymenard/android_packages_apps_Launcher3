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

import android.content.ComponentName
import android.content.Intent
import android.view.View
import com.android.launcher3.R
import com.android.launcher3.taskbar.TaskbarActivityContext
import com.android.launcher3.taskbar.pc.PcBarContextMenuView.Item

/**
 * The menu a right click on the taskbar's empty area opens (#285): the taskbar's settings and the
 * task manager. It is the taskbar's own popup (see [PcBarContextMenuView]).
 */
class PcBarContextMenu(private val context: TaskbarActivityContext) {
    private val items =
        listOf(
            Item(R.drawable.ic_pc_bar_menu_settings, R.string.pc_bar_menu_settings) {
                context.startActivity(taskbarSettingsIntent())
            },
            Item(R.drawable.ic_pc_bar_menu_task_manager, R.string.pc_bar_menu_task_manager) {
                context.startActivity(taskManagerIntent())
            },
        )

    /** Opens the menu over [anchor] at [x], the pointer's place in the anchor. */
    fun show(anchor: View, x: Float) {
        context.setTaskbarWindowFullscreen(true, TaskbarActivityContext.TASKBAR_WINDOW_TASKBAR_PINNING)
        anchor.post {
            val menu =
                context.layoutInflater.inflate(
                    R.layout.pc_bar_context_menu,
                    context.dragLayer,
                    false,
                ) as PcBarContextMenuView<*>
            menu.populate(anchor, x, items)
            menu.requestFocus()
            menu.addOnCloseCallback {
                context.setTaskbarWindowFullscreen(
                    false,
                    TaskbarActivityContext.TASKBAR_WINDOW_TASKBAR_PINNING,
                )
            }
            context.onPopupVisibilityChanged(true)
            menu.show()
        }
    }

    // Opened by its activity: the search trampoline only takes calls from Settings Intelligence.
    // The system page's activity is exported and shows the fragment its extra names.
    private fun taskbarSettingsIntent(): Intent =
        Intent()
            .setComponent(ComponentName(SETTINGS_PACKAGE, "$SETTINGS_PACKAGE.Settings\$SystemDashboardActivity"))
            .putExtra(EXTRA_SHOW_FRAGMENT, TASKBAR_FRAGMENT)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun taskManagerIntent(): Intent =
        Intent(Intent.ACTION_MAIN)
            .setComponent(ComponentName(TASK_MANAGER_PACKAGE, "$TASK_MANAGER_PACKAGE.MainActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private companion object {
        const val TASK_MANAGER_PACKAGE = "org.lineageos.pctaskmanager"
        const val SETTINGS_PACKAGE = "com.android.settings"
        const val EXTRA_SHOW_FRAGMENT = ":settings:show_fragment"
        const val TASKBAR_FRAGMENT = "com.android.settings.system.PcTaskbarFragment"
    }
}
