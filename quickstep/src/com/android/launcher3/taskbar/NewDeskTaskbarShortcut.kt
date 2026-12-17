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

package com.android.launcher3.taskbar

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.os.Process
import android.view.View
import com.android.launcher3.AbstractFloatingView
import com.android.launcher3.LauncherSettings.Favorites.ITEM_TYPE_APPLICATION
import com.android.launcher3.R
import com.android.launcher3.model.LinuxApps
import com.android.launcher3.model.data.ItemInfo
import com.android.launcher3.model.data.WorkspaceItemInfo
import com.android.launcher3.popup.SystemShortcut
import com.android.launcher3.util.Executors.UI_HELPER_EXECUTOR
import com.android.launcher3.views.ActivityContext
import com.android.quickstep.SystemUiProxy
import com.android.wm.shell.shared.desktopmode.DesktopModeTransitionSource

/**
 * PC: a menu item of the taskbar that puts an app on a new desk and switches to it. "Move to new
 * desk" takes the window [taskId] there; "Open in new desk", for an app without a window ([taskId]
 * null), starts the app there. Shell creates the desk.
 */
class NewDeskTaskbarShortcut<T>(
    target: T,
    itemInfo: ItemInfo?,
    originalView: View?,
    private val taskId: Int?,
    private val displayId: Int,
) :
    SystemShortcut<T>(
        R.drawable.ic_desktop_add,
        if (taskId != null) R.string.move_to_new_desk_taskbar
        else R.string.open_in_new_desk_taskbar,
        target,
        itemInfo,
        originalView,
    ) where T : Context?, T : ActivityContext? {

    override fun onClick(v: View?) {
        val context = mTarget as Context
        AbstractFloatingView.closeAllOpenViews(mTarget)
        val windowTaskId = taskId
        if (windowTaskId != null) {
            UI_HELPER_EXECUTOR.execute {
                SystemUiProxy.INSTANCE.get(context)
                    .moveTaskToNewDesk(windowTaskId, DesktopModeTransitionSource.TASKBAR)
            }
            return
        }
        val pendingIntent = buildPendingIntent(context, mItemInfo) ?: return
        // No launch animation of its own: the desk switch shows the change.
        val options = ActivityOptions.makeBasic().toBundle()
        UI_HELPER_EXECUTOR.execute {
            SystemUiProxy.INSTANCE.get(context)
                .startLaunchIntentInNewDesk(pendingIntent, options, displayId)
        }
    }

    companion object {
        /**
         * Whether "Open in new desk" can start the app of [item]: an app entry, not a Linux app
         * (those start through PcWayland's shortcuts) nor an app still being installed.
         */
        @JvmStatic
        fun canOpenInNewDesk(item: ItemInfo?): Boolean {
            if (item == null || item.itemType != ITEM_TYPE_APPLICATION) return false
            if (LinuxApps.shortcutIdOf(item) != null) return false
            if ((item as? WorkspaceItemInfo)?.isPromise == true) return false
            return item.intent?.component != null
        }

        private fun buildPendingIntent(context: Context, item: ItemInfo): PendingIntent? {
            val intent = Intent(item.intent ?: return null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (item.user == Process.myUserHandle()) {
                return PendingIntent.getActivity(
                    context,
                    /* requestCode= */ 0,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
                    /* options= */ null,
                )
            }
            val component = intent.component ?: return null
            return context
                .getSystemService(LauncherApps::class.java)
                ?.getMainActivityLaunchIntent(component, null, item.user)
        }
    }
}
