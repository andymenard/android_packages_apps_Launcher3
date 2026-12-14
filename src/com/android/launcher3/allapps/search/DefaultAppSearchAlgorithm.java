/*
 * Copyright (C) 2015 The Android Open Source Project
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
package com.android.launcher3.allapps.search;

import static com.android.launcher3.allapps.BaseAllAppsAdapter.VIEW_TYPE_EMPTY_SEARCH;
import static com.android.launcher3.util.Executors.THREAD_POOL_EXECUTOR;

import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.drawable.Drawable;
import android.mtp.MtpConstants;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.MediaStore;
import android.provider.MediaStore.Files.FileColumns;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.android.launcher3.LauncherAppState;
import com.android.launcher3.R;
import com.android.launcher3.allapps.BaseAllAppsAdapter.AdapterItem;
import com.android.launcher3.allapps.search.DefaultSearchAdapterProvider.Header;
import com.android.launcher3.allapps.search.DefaultSearchAdapterProvider.Result;
import com.android.launcher3.homescreenfiles.DesktopFileActions;
import com.android.launcher3.homescreenfiles.HomeScreenFilesUtils;
import com.android.launcher3.model.LinuxApps;
import com.android.launcher3.model.data.AppInfo;
import com.android.launcher3.search.SearchAlgorithm;
import com.android.launcher3.search.SearchCallback;
import com.android.launcher3.search.StringMatcherUtility;
import com.android.launcher3.util.LooperExecutor;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The default search implementation.
 */
public class DefaultAppSearchAlgorithm implements SearchAlgorithm<AdapterItem> {

    private static final String TAG = "DefaultAppSearchAlgorithm";
    private static final int MAX_RESULTS_COUNT = 5;

    // The Settings pages and files (#348) are looked for a moment after the typing stops.
    private static final long MORE_RESULTS_DELAY_MS = 150;

    private final LauncherAppState mAppState;
    private final Handler mResultHandler;
    private final boolean mAddNoResultsMessage;
    @Nullable private final MoreResults mMoreResults;
    private final Object mMoreResultsToken = new Object();

    // The latest query's results, on the main thread: a result of an older query is dropped.
    private volatile int mGeneration;
    @Nullable private ArrayList<AdapterItem> mFoundApps;
    @Nullable private List<AdapterItem> mFoundMore;

    public DefaultAppSearchAlgorithm(Context context, LooperExecutor uiExecutor) {
        this(context, uiExecutor, false);
    }

    public DefaultAppSearchAlgorithm(
            Context context, LooperExecutor uiExecutor, boolean addNoResultsMessage) {
        this(context, uiExecutor, addNoResultsMessage, false);
    }

    /**
     * @param searchMore whether the search also finds Settings pages and files, shown under the
     *                   apps with a title over each kind
     */
    public DefaultAppSearchAlgorithm(Context context, LooperExecutor uiExecutor,
            boolean addNoResultsMessage, boolean searchMore) {
        mAppState = LauncherAppState.getInstance(context);
        mResultHandler = new Handler(uiExecutor.getLooper());
        mAddNoResultsMessage = addNoResultsMessage;
        mMoreResults = searchMore ? new MoreResults(context) : null;
    }

    @Override
    public void cancel(boolean interruptActiveRequests) {
        if (interruptActiveRequests) {
            mGeneration++;
            mResultHandler.removeCallbacksAndMessages(null);
        }
    }

    @Override
    public void doSearch(String query, SearchCallback<AdapterItem> callback) {
        if (mMoreResults == null) {
            searchApps(query, result -> callback.onSearchResult(query, result));
            return;
        }
        int generation = ++mGeneration;
        mFoundApps = null;
        mFoundMore = mMoreResults.canSearch(query) ? null : Collections.emptyList();
        mResultHandler.removeCallbacksAndMessages(mMoreResultsToken);
        searchApps(query, result -> {
            if (generation == mGeneration) {
                mFoundApps = result;
                deliver(query, callback);
            }
        });
        if (mFoundMore == null) {
            mResultHandler.postAtTime(() -> searchMore(generation, query, callback),
                    mMoreResultsToken, SystemClock.uptimeMillis() + MORE_RESULTS_DELAY_MS);
        }
    }

    private void searchApps(String query, Consumer<ArrayList<AdapterItem>> onResult) {
        mAppState.getModel().enqueueModelUpdateTask((taskController, dataModel, apps) ->  {
            ArrayList<AdapterItem> result = getTitleMatchResult(mAppState.getContext(), apps.data,
                    query);
            if (mAddNoResultsMessage && result.isEmpty()) {
                result.add(getEmptyMessageAdapterItem(query));
            }
            mResultHandler.post(() -> onResult.accept(result));
        });
    }

    /** Looks for the Settings pages and files off the main thread. */
    private void searchMore(int generation, String query, SearchCallback<AdapterItem> callback) {
        THREAD_POOL_EXECUTOR.execute(() -> {
            if (generation != mGeneration) {
                return;
            }
            List<AdapterItem> more;
            try {
                more = mMoreResults.find(query);
            } catch (RuntimeException e) {
                // The apps still show, and "No apps found" when there are none.
                Log.w(TAG, "Unable to search beyond the apps", e);
                more = Collections.emptyList();
            }
            List<AdapterItem> found = more;
            mResultHandler.post(() -> {
                if (generation == mGeneration) {
                    mFoundMore = found;
                    deliver(query, callback);
                }
            });
        });
    }

    /**
     * Shows the apps as soon as they are found, and the Settings pages and files under them when
     * those are found too. "No apps found" waits for them, so it does not flash before them, and
     * goes away when they found something.
     */
    private void deliver(String query, SearchCallback<AdapterItem> callback) {
        if (mFoundApps == null) {
            return;
        }
        boolean noApps = mFoundApps.isEmpty() || (mFoundApps.size() == 1
                && mFoundApps.get(0).viewType == VIEW_TYPE_EMPTY_SEARCH);
        if (mFoundMore == null) {
            if (!noApps) {
                callback.onSearchResult(query, new ArrayList<>(mFoundApps));
            }
            return;
        }
        ArrayList<AdapterItem> results = new ArrayList<>();
        if (!noApps || mFoundMore.isEmpty()) {
            results.addAll(mFoundApps);
        }
        results.addAll(mFoundMore);
        callback.onSearchResult(query, results);
    }

    private static AdapterItem getEmptyMessageAdapterItem(String query) {
        AdapterItem item = new AdapterItem(VIEW_TYPE_EMPTY_SEARCH);
        // Add a place holder info to propagate the query
        AppInfo placeHolder = new AppInfo();
        placeHolder.title = query;
        item.itemInfo = placeHolder;
        return item;
    }

    /**
     * Filters {@link AppInfo}s matching specified query
     */
    @AnyThread
    public static ArrayList<AdapterItem> getTitleMatchResult(Context context, List<AppInfo> apps,
            String query) {
        // Do an intersection of the words in the query and each title, and filter out all the
        // apps that don't match all of the words in the query.
        final String queryTextLower = query.toLowerCase();
        final ArrayList<AdapterItem> result = new ArrayList<>();
        StringMatcherUtility.StringMatcher matcher =
                StringMatcherUtility.StringMatcher.getInstance();

        int resultCount = 0;
        int total = apps.size();
        UserManager userManager = UserManager.get(context);
        for (int i = 0; i < total && resultCount < MAX_RESULTS_COUNT; i++) {
            AppInfo info = apps.get(i);
            if (userManager.isQuietModeEnabled(info.user)) {
                continue;
            }
            if (StringMatcherUtility.matches(queryTextLower, info.title.toString(), matcher)
                    || LinuxApps.matchesKeywords(info, queryTextLower)) {
                result.add(AdapterItem.asApp(info));
                resultCount++;
            }
        }
        return result;
    }
    /**
     * The results besides the apps (#348): the Settings pages and the files whose names match.
     * The Settings app's search index is private to Settings Intelligence, and its results open
     * only through a trampoline that takes calls from Settings itself or Settings Intelligence,
     * so the pages here are the ones the Settings app opens for its public actions, by their
     * names in the Settings app. The files come from the media store, which the launcher reads
     * as the manager of all files (the desktop's files need it too).
     */
    private static final class MoreResults {

        private static final int MIN_QUERY_LENGTH = 2;
        private static final int MAX_SETTINGS = 4;
        private static final int MAX_FILES = 5;

        private static final String[] SETTINGS_ACTIONS = {
                Settings.ACTION_WIFI_SETTINGS,
                "android.settings.NETWORK_PROVIDER_SETTINGS",
                "android.settings.WIFI_SAVED_NETWORK_SETTINGS",
                Settings.ACTION_BLUETOOTH_SETTINGS,
                "android.settings.BLUETOOTH_PAIRING_SETTINGS",
                Settings.ACTION_AIRPLANE_MODE_SETTINGS,
                Settings.ACTION_VPN_SETTINGS,
                "android.settings.TETHER_SETTINGS",
                Settings.ACTION_DATA_USAGE_SETTINGS,
                Settings.ACTION_CAST_SETTINGS,
                Settings.ACTION_NFC_SETTINGS,
                Settings.ACTION_DISPLAY_SETTINGS,
                "android.settings.DARK_THEME_SETTINGS",
                Settings.ACTION_NIGHT_DISPLAY_SETTINGS,
                "android.settings.REDUCE_BRIGHT_COLORS_SETTINGS",
                "android.settings.SCREEN_TIMEOUT_SETTINGS",
                Settings.ACTION_AUTO_ROTATE_SETTINGS,
                Settings.ACTION_DREAM_SETTINGS,
                Settings.ACTION_SOUND_SETTINGS,
                "android.settings.NOTIFICATION_HISTORY",
                "android.settings.NOTIFICATION_SETTINGS",
                "android.settings.CONVERSATION_SETTINGS",
                Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS,
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Settings.ACTION_USAGE_ACCESS_SETTINGS,
                "android.settings.SPECIAL_ACCESS_SETTINGS",
                Intent.ACTION_POWER_USAGE_SUMMARY,
                "android.settings.BATTERY_SAVER_SETTINGS",
                Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
                Settings.ACTION_SECURITY_SETTINGS,
                Settings.ACTION_PRIVACY_SETTINGS,
                Settings.ACTION_LOCATION_SOURCE_SETTINGS,
                "android.settings.LOCK_SCREEN_SETTINGS",
                "android.settings.USER_SETTINGS",
                Settings.ACTION_SYNC_SETTINGS,
                Settings.ACTION_ACCESSIBILITY_SETTINGS,
                Settings.ACTION_CAPTIONING_SETTINGS,
                "android.settings.TEXT_READING_SETTINGS",
                "android.settings.MAGNIFICATION_SETTINGS",
                "android.settings.COLOR_INVERSION_SETTINGS",
                Settings.ACTION_LOCALE_SETTINGS,
                Settings.ACTION_REGIONAL_PREFERENCES_SETTINGS,
                Settings.ACTION_HARD_KEYBOARD_SETTINGS,
                Settings.ACTION_INPUT_METHOD_SETTINGS,
                Settings.ACTION_USER_DICTIONARY_SETTINGS,
                Settings.ACTION_VOICE_INPUT_SETTINGS,
                Settings.ACTION_DATE_SETTINGS,
                Settings.ACTION_PRINT_SETTINGS,
                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                Settings.ACTION_DEVICE_INFO_SETTINGS,
        };
        // The taskbar's page, which has no action (PcBarContextMenu opens it the same way).
        private static final String PC_TASKBAR_SETTINGS = ".Settings$PcTaskbarSettingsActivity";

        // MediaStore.Files.FileColumns.FORMAT, hidden: a folder's format is an association.
        private static final String COLUMN_FORMAT = "format";

        private final Context mContext;
        private final String mPrivateSpaceLabel;
        @Nullable private volatile SettingsPages mSettingsPages;

        MoreResults(Context context) {
            mContext = context;
            mPrivateSpaceLabel = context.getString(R.string.private_space_label);
        }

        /** Short queries and the private space's name (which opens it) look for apps only. */
        boolean canSearch(String query) {
            String trimmed = query.trim();
            return trimmed.length() >= MIN_QUERY_LENGTH
                    && !trimmed.equalsIgnoreCase(mPrivateSpaceLabel);
        }

        @WorkerThread
        List<AdapterItem> find(String query) {
            String trimmed = query.trim();
            ArrayList<AdapterItem> items = new ArrayList<>();
            addSection(items, R.string.all_apps_search_settings, findSettings(trimmed));
            addSection(items, R.string.all_apps_search_files, findFiles(trimmed));
            return items;
        }

        private void addSection(List<AdapterItem> items, int titleRes, List<Result> results) {
            if (!results.isEmpty()) {
                items.add(new Header(mContext.getString(titleRes)));
                items.addAll(results);
            }
        }

        private List<Result> findSettings(String query) {
            String key = normalize(query);
            if (key.isEmpty()) {
                return Collections.emptyList();
            }
            List<SettingsPage> starting = new ArrayList<>();
            List<SettingsPage> containing = new ArrayList<>();
            try {
                for (SettingsPage page : getSettingsPages()) {
                    if (page.key().startsWith(key)) {
                        starting.add(page);
                    } else if (page.key().contains(key)) {
                        containing.add(page);
                    }
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to search the Settings pages", e);
                return Collections.emptyList();
            }
            starting.addAll(containing);
            List<Result> results = new ArrayList<>();
            for (SettingsPage page : starting) {
                if (results.size() == MAX_SETTINGS) {
                    break;
                }
                results.add(new Result("settings:" + page.component().flattenToShortString(),
                        page.name(), null, page.icon() == null ? null : page.icon().newDrawable(),
                        new Intent(page.intent())));
            }
            return results;
        }

        /** The Settings pages, read again when the language changes. */
        private List<SettingsPage> getSettingsPages() {
            String locales = mContext.getResources().getConfiguration().getLocales()
                    .toLanguageTags();
            SettingsPages pages = mSettingsPages;
            if (pages == null || !pages.locales().equals(locales)) {
                pages = new SettingsPages(locales, readSettingsPages());
                mSettingsPages = pages;
            }
            return pages.pages();
        }

        private List<SettingsPage> readSettingsPages() {
            PackageManager pm = mContext.getPackageManager();
            ResolveInfo home = pm.resolveActivity(new Intent(Settings.ACTION_SETTINGS),
                    PackageManager.MATCH_SYSTEM_ONLY);
            if (home == null) {
                return Collections.emptyList();
            }
            String settings = home.activityInfo.packageName;
            CharSequence appName = home.activityInfo.applicationInfo.loadLabel(pm);
            Map<ComponentName, SettingsPage> pages = new LinkedHashMap<>();
            for (String action : SETTINGS_ACTIONS) {
                ResolveInfo info = pm.resolveActivity(new Intent(action).setPackage(settings),
                        PackageManager.MATCH_DEFAULT_ONLY);
                if (info != null) {
                    addSettingsPage(pages, pm, appName, info.activityInfo, new Intent(action));
                }
            }
            try {
                ActivityInfo taskbar = pm.getActivityInfo(
                        new ComponentName(settings, settings + PC_TASKBAR_SETTINGS), 0);
                if (taskbar.exported && taskbar.isEnabled()) {
                    addSettingsPage(pages, pm, appName, taskbar, new Intent());
                }
            } catch (PackageManager.NameNotFoundException e) {
                // No taskbar page in this Settings app.
            }
            return new ArrayList<>(pages.values());
        }

        /** Adds a page by its own name; a page named as the Settings app is its home, left out. */
        private static void addSettingsPage(Map<ComponentName, SettingsPage> pages,
                PackageManager pm, CharSequence appName, ActivityInfo info, Intent intent) {
            ComponentName component = new ComponentName(info.packageName, info.name);
            CharSequence name = info.loadLabel(pm);
            if (pages.containsKey(component) || TextUtils.isEmpty(name)
                    || TextUtils.equals(name, appName)) {
                return;
            }
            String key = normalize(name);
            for (SettingsPage page : pages.values()) {
                if (page.key().equals(key)) {
                    return;
                }
            }
            Drawable icon = info.loadIcon(pm);
            pages.put(component, new SettingsPage(name.toString(), key, component,
                    intent.setComponent(component),
                    icon == null ? null : icon.getConstantState()));
        }

        private List<Result> findFiles(String query) {
            if (!Environment.isExternalStorageManager()) {
                return Collections.emptyList();
            }
            String[] projection = {FileColumns._ID, FileColumns.DISPLAY_NAME,
                    FileColumns.MIME_TYPE, FileColumns.RELATIVE_PATH, FileColumns.DATA,
                    FileColumns.VOLUME_NAME, COLUMN_FORMAT};
            Bundle args = new Bundle();
            // Not hidden files, not in hidden folders, not the apps' own Android folder.
            args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                    FileColumns.DISPLAY_NAME + " LIKE ? ESCAPE '\\'"
                    + " AND " + FileColumns.DISPLAY_NAME + " NOT LIKE ?"
                    + " AND (" + FileColumns.RELATIVE_PATH + " IS NULL OR ("
                    + FileColumns.RELATIVE_PATH + " NOT LIKE ? AND "
                    + FileColumns.RELATIVE_PATH + " NOT LIKE ? AND "
                    + FileColumns.RELATIVE_PATH + " NOT LIKE ?))");
            args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[] {
                    "%" + escapeLike(query) + "%", ".%", ".%", "%/.%", "Android/%"});
            args.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                    FileColumns.DATE_MODIFIED + " DESC");
            args.putInt(ContentResolver.QUERY_ARG_LIMIT, MAX_FILES);

            PackageManager pm = mContext.getPackageManager();
            Map<String, Drawable.ConstantState> icons = new HashMap<>();
            List<Result> results = new ArrayList<>();
            try (Cursor c = mContext.getContentResolver().query(
                    MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), projection, args,
                    null)) {
                while (c != null && c.moveToNext() && results.size() < MAX_FILES) {
                    Result result = readFile(c, pm, icons);
                    if (result != null) {
                        results.add(result);
                    }
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to search the files", e);
            }
            return results;
        }

        @Nullable
        private Result readFile(Cursor c, PackageManager pm,
                Map<String, Drawable.ConstantState> icons) {
            long id = c.getLong(0);
            String name = c.getString(1);
            String mimeType = c.getString(2);
            String folder = c.getString(3);
            String path = c.getString(4);
            String volume = c.getString(5);
            boolean isFolder = c.getInt(6) == MtpConstants.FORMAT_ASSOCIATION;
            if (TextUtils.isEmpty(name) || volume == null) {
                return null;
            }
            Intent intent;
            if (isFolder) {
                // A folder opens in the Files app.
                if (path == null || !DesktopFileActions.isFilesAppInstalled(mContext)) {
                    return null;
                }
                intent = DesktopFileActions.buildShowInFilesIntent(path, null);
            } else {
                // A file opens in its app, as a file on the desktop does.
                Uri uri = ContentUris.withAppendedId(MediaStore.Files.getContentUri(volume), id);
                intent = new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, mimeType)
                        .addFlags(HomeScreenFilesUtils.LAUNCH_INTENT_DEFAULT_FLAGS);
            }
            String iconKey = isFolder ? "folder" : String.valueOf(mimeType);
            Drawable.ConstantState icon = icons.computeIfAbsent(iconKey,
                    k -> findAppIcon(pm, intent));
            String where = folder == null ? null : folder.replaceAll("/+$", "");
            return new Result("file:" + volume + "/" + id, name, where,
                    icon == null ? null : icon.newDrawable(), intent);
        }

        /** The icon of the app that opens {@code intent}, or of the first one when none is set. */
        @Nullable
        private static Drawable.ConstantState findAppIcon(PackageManager pm, Intent intent) {
            ResolveInfo info = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
            if (info != null && "android".equals(info.activityInfo.packageName)) {
                // The chooser: several apps open it.
                info = null;
                for (ResolveInfo app : pm.queryIntentActivities(intent,
                        PackageManager.MATCH_DEFAULT_ONLY)) {
                    if (!"android".equals(app.activityInfo.packageName)) {
                        info = app;
                        break;
                    }
                }
            }
            Drawable icon = info != null ? info.loadIcon(pm) : pm.getDefaultActivityIcon();
            return icon == null ? null : icon.getConstantState();
        }

        private static String escapeLike(String text) {
            return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        }

        /** Lower case letters and digits only, without accents: "Wi‑Fi" and "wifi" match. */
        private static String normalize(CharSequence text) {
            String plain = Normalizer.normalize(text, Normalizer.Form.NFD)
                    .replaceAll("\\p{M}+", "")
                    .toLowerCase(Locale.ROOT);
            StringBuilder key = new StringBuilder(plain.length());
            for (int i = 0; i < plain.length(); i++) {
                char ch = plain.charAt(i);
                if (Character.isLetterOrDigit(ch)) {
                    key.append(ch);
                }
            }
            return key.toString();
        }

        private record SettingsPage(String name, String key, ComponentName component,
                Intent intent, @Nullable Drawable.ConstantState icon) {}

        private record SettingsPages(String locales, List<SettingsPage> pages) {}
    }
}
