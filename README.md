# Launcher3 for LineageOS for PCs

LineageOS's Launcher3 with the desktop form factor changes of LineageOS for PCs (branch `pc`). The
commits on top of `lineage-24.0` describe each change; this file covers the ones that need a word on
their design.

## The desktop

On the desktop form factor the home screen is a computer's desktop: it holds the files of the user's
Desktop folder and the apps the user sends there, never apps by themselves.

- **Files**: AOSP's home screen files (`show_files_on_home_screen`) on the running user's
  `Desktop/` folder of the shared storage (user 10 under HSUM), turned on by asking for
  `MANAGE_EXTERNAL_STORAGE` (a preinstalled app gets it at install). The media store reports every change,
  so files saved, renamed or deleted by any app show at once. Clicks open with the default app; folders
  open in the Files app (PcFiles).
- **Menus**: a file has Open, Open with, Copy, Cut, Rename, Show in Files and Move to trash; the empty
  desktop has New folder, Paste, Arrange by name, Change wallpaper and Home settings; an app on the
  desktop has its usual menu with Remove from desktop.
- **Send to desktop**: in the menu of every app the taskbar lists (pinned, running, its app list and
  search) and of the launcher's All Apps. Dragging an app from the taskbar's app list onto the desktop
  also places it.
- **No apps by themselves**: installs add nothing (the "Add app icons to home screen" setting is gone),
  and the app icons earlier builds put there are taken off once, and after a restore.
- **Drag and drop and clipboard**: files dragged from the Files app move in (copied from other volumes),
  other apps' files are copied in, desktop files drag out to other apps. Copy and Cut use Android's
  clipboard with the mode in the clip's extras, as PcFiles does, so files go both ways.
- **Trash icon**: the desktop starts with a Trash icon, put there once (and again after a restore) when the
  Files app (PcFiles) offers its "Trash" entry (`AddTrashToDesktopTask`, `DesktopTrashIcon`). It is an app
  icon like any other (Remove from desktop takes it off, "Send to desktop" in All Apps brings it back): a click
  opens a Files window on the Trash, and its menu has Empty trash, which opens the Trash in Files with the
  usual confirmation. It is also a drop target, lit like a folder while a drag is over it: files dragged from the
  Files app go to the Trash (the Files app's `TrashService`, asked with the dropped URIs, guarded by the signature
  permission `org.lineageos.pcfiles.permission.TRASH_ITEMS`), desktop files are moved to the Trash with an Undo, and
  an app icon of the desktop is taken off the desktop with an Undo (`DesktopTrashIcon.willAccept`/`drop`).
- **Trash**: the freedesktop.org trash at the volume's root, the one PcFiles shows.
- **Selection**: a box drawn with the mouse, Ctrl+click, Shift+click, Ctrl+A; Copy, Cut, Move to trash
  and Delete act on the whole selection. Keys: Ctrl+C, Ctrl+X, Ctrl+V, Delete, F2, Esc.
- **Grid**: rows and columns by display size (`res/xml/grid_size_desktop.xml`), cells near 96dp, 48dp
  icons; a new page only when the first is full.

Known limits: a drop cannot tell Ctrl or Shift (within the shared storage files move, from elsewhere
they are copied), and only the icon under the pointer moves when a selection is dragged.

## Touch swipes on the desktop

Panels open only from the screen edges (issue #243). Down from the top edge: the notifications on the
left half, the quick settings on the right half (the status window of SystemUI; with no status bar on
top, `StatusBarTouchController` takes a status bar's height at the top). Up from the bottom edge: All
Apps. On a PC with the 3 buttons a touch swipe up that starts on the taskbar opens its All Apps, as the
button does (`TaskbarDragLayerController`); without a taskbar the launcher's All Apps opens from the
system's bottom gesture height (`PortraitStatesTouchController`). A vertical swipe that starts on the
empty desktop opens nothing, so icons can still be selected and dragged. Touchpad scrolls are unchanged.

## The Start menu's motion

On a PC the taskbar's All Apps (the Start menu) is a floating panel. It rises 48 dp out of the taskbar
while it fades in and goes back the same way as it closes, over 300 ms on the notification shade's
curve (`TaskbarAllAppsSlideInView`), like the PC's other panels at the bars (SystemUI's
`PcPanelMotion`, PcClipboard's `PanelMotion`). Change them together.

While it moves, its apps are drawn once into a hardware layer that each frame only moves and fades,
and the panel fades without an offscreen copy of itself (`hasOverlappingRendering` is false), so the
frosted menu opens as smoothly as SystemUI's frosted panels (#370). The blur radius stays fixed; only
the blur region's alpha follows the fade.

## Three finger swipe up on the desktop

With the desktop showing (an active desk on the display), a three finger swipe up on the touchpad
follows the fingers: the desktop shrinks toward Overview and its windows spread out side by side
(exploded desktop view) as the fingers move. Lifting the fingers finishes the Overview or puts the
desktop back, by distance and speed. It is the swipe up handler of the navigation bar gesture
(`AbsSwipeUpHandler`); `TrackpadDesktopOverviewInputConsumer` (chosen in `InputConsumerUtils`) only
measures the swipe against the touchpad, not against pixels, so it feels the same on every touchpad:
the fingers must travel 4% of the touchpad before the direction counts, and 45% of its height takes
the swipe all the way to Overview (the gesture offsets of the touch event, a fraction of the
touchpad). `AbsSwipeUpHandler.updateDeskExplodeProgress` ties the spreading of the windows to the
swipe. In tablet mode (no active desk) and the other directions (down for the notification shade)
nothing changes.

A swipe up while Overview is open (three fingers, or a finger from the bottom edge) goes back to the
desk, as the Home key does there (`NavBarToHomeTouchController.returnToDesktop`, `RecentsView.startHome`).
It used to finish the recents animation to home, which deactivates the desk: Overview and the desk's
windows went away together and the next swipes found no desk to open Overview from (#351).

The swipe from the desktop to Overview is tracked over the distance the window's bottom moves to reach
the desk in Overview (`LayoutUtils.getShelfTrackingDistance`). As the desk in Overview is the screen
above the taskbar, that distance is the taskbar's height, and 0 when the launcher's device profile
counts no taskbar height (a transient taskbar); then the pinned taskbar's height is used. A length of
0 made a fling compute its start from infinity, the end animation set NaN, and Launcher stayed in its
background state with the recents animation running: Overview vanished, the windows did not answer,
and three finger swipes did nothing until a click on the desk (#351). `AbsSwipeUpHandler` logs one
`handleNormalGestureEnd` line per swipe with the end target, shift, drag length and fling. With a third
party home app the swipe opens the Overview of `RecentsActivity` (`FallbackActivityInterface`,
`FallbackWindowInterface`), which computes the same distance and gets the same fallback
(`LayoutUtils.getSwipeUpTrackingDistance`, #391).

Overview keeps every window of the active desk inside the Desktop card. A freeform window that the
recents list reports on its own (Shell lists it before the desk knows it) is folded into the desk of
its display when the list is built (`RecentTasksList`), and a running window of the desk never gets a
stub card of its own beside the Desktop (`RecentsViewUtils.getRunningTaskViewFromGroupTaskInfo`).

Overview shows the windows the way GNOME's activities overview does: no cards, every window of the
display laid out together on the screen above the taskbar, on the wallpaper blurred where the GPU
supports window blur and dimmed with a plain scrim where it does not (`overviewScrimColorFallback`).
The desk in Overview is the screen itself (`BaseContainerInterface.calculateLargeTileSize`), with no
frame and no "Desktop" chip. Full screen apps are listed among the windows of the display's active
desk, or of a desk made only for Overview when the display has none
(`RecentsViewUtils.foldFullscreenTasksIntoDesks`, `DesktopTask.offDeskTaskIds`). A click on one of
them, or on a stray freeform window folded in by `RecentTasksList`, moves it into the active desk as a
freeform window, with the desk's other windows, as the taskbar does (`RecentsView.moveTaskToDesktop`);
closing the desk closes them too. The windows keep the desktop's arrangement
(`DesktopLayoutConfig.keepDesktopArrangement`): rows from top to bottom, each row left to right as on
the desktop, a larger window stays larger, and none is shown larger than it is on the screen
(`maxTaskScale`). Each window has its app icon as a badge on its bottom edge; the title under it and
the close button at its top right corner show while the window is hovered or focused
(`TaskHeaderView.setHighlighted`). Add desktop and Clear all sit at the top right corner of the
screen, below the status bar; the carousel's own buttons, laid out beside the desk and off screen,
are hidden and the carousel does not scroll to its Clear all (`RecentsViewUtils.updateCarouselButtonsForDesks`).
The desk has no focus or hover border, as it is the whole screen. Overview at its full screen scale
has no scale to resist when the swipe goes on past it (`AnimatorControllerWithResistance`). Any swipe up
into Overview from the desktop or a full screen app spreads the windows with the fingers. Other desks
stay off screen, beside this one.

A window can be dragged to another desk: hold the mouse or touchpad button and move, or long press with a
finger and move (`WindowDragListener`). While it is lifted, the other desks show as glass chips at the top left
(`DeskDropStrip`; a desk made only for Overview is not one); dropped on a chip, the window moves to that desk
and Shell activates it (`RecentsView.moveTaskToDesk`, `IDesktopMode.moveTaskToDesk`). Dropped anywhere else,
or on its own desk, it goes back. A plain click still opens the window.

Each window closes on its own, as the cards did (#357): swipe it up with a finger and let go past half its
height, or fling it, and it flies off and closes; let go before that and it goes back
(`DesktopTaskView.onWindowSwipeEnd`). With a mouse or touchpad, holding the button and dragging the
window does the same: the window follows the pointer, and let go up past half its height, or flung up, it
closes; let go on another desk's chip it moves there; let go by the chips (missed) or anywhere else it goes
back (`DesktopTaskView.onWindowDragEnd`). The swipe on a window is the window's, not the desk's: the card
dismiss controller leaves it alone (`TaskViewDismissTouchController`, `DesktopTaskView.isEventOverWindow`),
so it never closes the whole desk; a swipe on the desk's empty background behaves as before. A long press
with a finger, a right click of the mouse or touchpad, or the Menu key (or Shift+F10) on a focused window
opens the window's menu where it was pressed: App info, Screenshot when the window has one, and Close
(`DesktopTaskView.showWindowMenu`, the launcher's options popup). After a long press, moving the finger
on closes the menu and drags the window to another desk, as above. With a mouse or touchpad the close button
shows at the window's top right corner while the pointer is over it, and Clear all at the top right closes
every window.

The arrow keys move the focus between the windows of the desk, as in a grid
(`DesktopTaskView.moveWindowFocus`); Down, or any arrow when the desk is the only card, enters the
desk; past the last window Left and Right go on to the next card. Enter opens the focused window and
Delete closes it, the focus moving to the window beside it.

## Bubbles

The **Bubble** item of an app's menu (home, All Apps, taskbar; turned on by vendor/pc/ui's flag values,
#357) opens the app as a bubble. In AOSP the bubble bar shares the taskbar's row beside the 3 buttons;
a PC's bar has no free room there (buttons, apps and status from edge to edge), so the bubble bar sits
just above the bar in every layout, on home as in apps (`PcBar.bubbleBarBottomPx`,
`PersistentBubbleStashController`), and the shell opens the expanded bubble above it. The bar's
buttons and apps do not move for it. With auto hide it shows and hides with the bar, and the bar stays
shown while a bubble is open or the pointer is over the bubble bar.

## Pinned apps on the taskbar

A PC's taskbar shows up to 10 pinned apps by default, the last place being a folder with the rest
(the pinned apps' overflow button, `TaskbarOverflowView`). Settings > System > Taskbar > Pinned apps on
the taskbar picks 10, 15, 20 or Automatic (Settings.Secure `pc_taskbar_pinned_limit`: 10 when unset,
0 for Automatic, read by `PcBar.pinnedLimit` through `TaskbarSpecsEvaluator.numShownHotseatIcons`).
The bar follows a change at once (`TaskbarManagerImpl` observes the key). Up to 24 apps can be pinned
(the desktop grid's `numExtendedHotseatIcons`).

Automatic shows as many pinned apps as fit in the bar's room, leaving room for the Start button, the
running apps' line and one running app (or the running apps' overflow button). The room is the bar's
width less its other parts (`PcBar.getIconsRoomPx`): the buttons (Back, Home, Overview, CapivaConnect's
and the hide button, as laid out); the status area where the launcher knows its width (the classic
layout and the single bar's dock, SystemUI's `pc_status_width_px`); the classic layout's room before
Start. The two bars and the single bar center the icons, so the side with more taken counts twice; a
dock centers the icons, buttons and status together. The single bar's status area makes way for the
icons itself (its media chip shrinks). The same room sets when the running apps go into their overflow
button (`TaskbarView.calculatePcMaxNumIcons`), and both are counted again when the buttons or the
status area change width. A fixed 15 or 20 is the user's choice and can reach the other parts on a
narrow screen.

## Linux apps

The Linux apps of the containers (PcTerminal and PcWayland, `packages/apps/PcWayland`) show as apps of
their own: in All Apps, in the taskbar's launcher panel and in search, with their own label and icon;
a click opens them, and they pin to the taskbar and the desktop like any app.

How: Android lists only activities, and an app cannot add activities at run time, so PcWayland
publishes each Linux app as a dynamic shortcut with the category
`org.lineageos.pcwayland.category.LINUX_APP`. `model/LinuxApps.kt` turns each such shortcut into an
app entry (`LinuxAppInfo`):

- loaded with the other apps (`LoaderTask.loadAllApps`) and again when PcWayland's shortcuts change or
  its package updates (`ModelLauncherCallbacks`, `LinuxAppsChangedTask`);
- started through `LauncherApps.startShortcut` (`ActivityContext.startActivitySafely`, and the
  taskbar's own launch path, where looking up a recent task by package would pick any Linux window);
- pinned as the shortcut itself (a deep shortcut item, which the model pins in ShortcutManager).
- its icon, when reloaded later (high-res, themed, icon cache updates), comes again from the shortcut
  (`IconCache.getTitleAndIcon` and `updateTitleAndIcon`), and its label stays the shortcut's. The
  activity lookup would give PcWayland's own name and icon, since the entry's intent names a holder
  activity (#368).

PcWayland's launcher activities only hold the shortcuts (ShortcutManager takes a limited number per
activity), so `AppFilter` hides them. Shortcuts were chosen over a content provider or a service of
PcWayland's: the launcher already reads, caches, pins and launches shortcuts, and the platform checks
who may do so.

Known limits: the taskbar groups running windows by package, so every Linux window counts as one running
app there; an app pinned from All Apps is a shortcut, so the menu of its All Apps entry offers "Pin"
again.

## Tests

`tests/multivalentTests/src/com/android/launcher3/model/LinuxAppsTest.kt` (Launcher3's multivalent
tests). Without a build, the change was compiled against a previous build's classpath (the kotlinc and
javac inputs of `Launcher3QuickStepLib`) and `LinuxAppsTest` run on the host with JUnit.

## Credits

Built on [Launcher3](https://android.googlesource.com/platform/packages/apps/Launcher3/) of the
[Android Open Source Project](https://source.android.com/) and [LineageOS](https://lineageos.org/).
