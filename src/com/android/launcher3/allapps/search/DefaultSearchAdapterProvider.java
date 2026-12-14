/*
 * Copyright (C) 2021 The Android Open Source Project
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

import static com.android.launcher3.allapps.BaseAllAppsAdapter.VIEW_TYPE_PC_SEARCH_HEADER;
import static com.android.launcher3.allapps.BaseAllAppsAdapter.VIEW_TYPE_PC_SEARCH_RESULT;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.recyclerview.widget.RecyclerView;

import com.android.launcher3.ExtendedEditText;
import com.android.launcher3.R;
import com.android.launcher3.allapps.ActivityAllAppsContainerView;
import com.android.launcher3.allapps.AllAppsGridAdapter;
import com.android.launcher3.allapps.AlphabeticalAppsList;
import com.android.launcher3.allapps.BaseAllAppsAdapter;
import com.android.launcher3.allapps.BaseAllAppsAdapter.AdapterItem;
import com.android.launcher3.allapps.SearchUiManager;
import com.android.launcher3.touch.ItemClickHandler.ItemClickProxy;
import com.android.launcher3.util.Themes;
import com.android.launcher3.views.ActivityContext;

import java.util.List;

/**
 * Provides views for local search results.
 */
public class DefaultSearchAdapterProvider extends SearchAdapterProvider<ActivityContext> {

    public DefaultSearchAdapterProvider(ActivityContext launcher) {
        super(launcher);
    }

    /**
     * Binds a title or a row of the results besides the apps. The adapter binds the apps itself,
     * so the highlighted result is found by its position instead (findHighlightedView).
     */
    @Override
    public void onBindView(AllAppsGridAdapter.ViewHolder holder, int position) {
        ActivityAllAppsContainerView<?> appsView = mLauncher.getAppsView();
        if (appsView == null || appsView.getSearchResultList() == null) {
            return;
        }
        List<AdapterItem> items = appsView.getSearchResultList().getAdapterItems();
        AdapterItem item = position >= 0 && position < items.size() ? items.get(position) : null;
        if (item instanceof Header && holder.itemView instanceof TextView) {
            ((TextView) holder.itemView).setText(((Header) item).title);
        } else if (item instanceof Result && holder.itemView instanceof ResultView) {
            ((ResultView) holder.itemView).bind((Result) item);
        }
    }

    @Override
    public boolean isViewSupported(int viewType) {
        return viewType == VIEW_TYPE_PC_SEARCH_HEADER || viewType == VIEW_TYPE_PC_SEARCH_RESULT;
    }

    /** The titles and the rows take a whole row of the grid. */
    @Override
    public int getItemsPerRow(int viewType, int appsPerRow) {
        return isViewSupported(viewType) ? 1 : appsPerRow;
    }

    @Override
    public AllAppsGridAdapter.ViewHolder onCreateViewHolder(LayoutInflater layoutInflater,
            ViewGroup parent, int viewType) {
        Context context = parent.getContext();
        View view = viewType == VIEW_TYPE_PC_SEARCH_HEADER
                ? createHeaderView(context)
                : new ResultView(context, mLauncher.getItemOnClickListener());
        view.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return new AllAppsGridAdapter.ViewHolder(view);
    }

    private static TextView createHeaderView(Context context) {
        float dp = context.getResources().getDisplayMetrics().density;
        TextView title = new TextView(context);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        title.setTypeface(Typeface.create(Typeface.DEFAULT, 600, false));
        title.setTextColor(ColorUtils.setAlphaComponent(textColor(context), 0xB3));
        title.setPadding(Math.round(14 * dp), Math.round(14 * dp), Math.round(14 * dp),
                Math.round(4 * dp));
        title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        title.setAccessibilityHeading(true);
        return title;
    }

    private static int textColor(Context context) {
        return Themes.getAttrColor(context, android.R.attr.textColorPrimary);
    }

    /**
     * Opens the highlighted result with a click, as the mouse does: an app in the taskbar's All
     * Apps then starts the way the taskbar starts it, and All Apps closes.
     */
    @Override
    public boolean launchHighlightedItem() {
        View view = getHighlightedItem();
        return view != null && view.performClick();
    }

    @Override
    public View getHighlightedItem() {
        ActivityAllAppsContainerView<?> appsView = mLauncher.getAppsView();
        return appsView == null ? null : findHighlightedView(appsView);
    }

    @Override
    public void clearHighlightedItem() {
        // Nothing to clear: the highlighted result follows the results and the search box focus.
    }

    /**
     * Draws the highlight in the search results {@code rv} of {@code appsView}, and draws it again
     * when the search box gains or loses the focus.
     */
    public static void attachHighlight(ActivityAllAppsContainerView<?> appsView, RecyclerView rv) {
        rv.addItemDecoration(new Highlight(appsView));
        ExtendedEditText input = findInput(appsView);
        if (input != null) {
            input.addOnFocusChangeListener((v, hasFocus) -> rv.invalidate());
        }
    }

    /**
     * The view of the result Enter opens (#348), the first result that opens something, or null
     * while the search box does not have the focus (the arrow keys moved it to a result, which
     * Enter then opens itself) or nothing opens.
     */
    @Nullable
    public static View findHighlightedView(ActivityAllAppsContainerView<?> appsView) {
        ExtendedEditText input = findInput(appsView);
        if (input == null || !input.isFocused()) {
            return null;
        }
        AlphabeticalAppsList results = appsView.getSearchResultList();
        if (results == null || !results.hasSearchResults()) {
            return null;
        }
        int position = findHighlightedPosition(results.getAdapterItems());
        RecyclerView rv = appsView.getSearchRecyclerView();
        if (position < 0 || rv == null) {
            return null;
        }
        RecyclerView.ViewHolder holder = rv.findViewHolderForAdapterPosition(position);
        return holder == null ? null : holder.itemView;
    }

    private static int findHighlightedPosition(List<AdapterItem> items) {
        for (int i = 0; i < items.size(); i++) {
            if (isLaunchable(items.get(i).viewType)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isLaunchable(int viewType) {
        return BaseAllAppsAdapter.isIconViewType(viewType)
                || viewType == VIEW_TYPE_PC_SEARCH_RESULT;
    }

    @Nullable
    private static ExtendedEditText findInput(ActivityAllAppsContainerView<?> appsView) {
        SearchUiManager searchUi = appsView.getSearchUiManager();
        return searchUi == null ? null : searchUi.getEditText();
    }

    /** The title over the results of one kind besides the apps: Settings, Files. */
    public static final class Header extends AdapterItem {
        final CharSequence title;

        public Header(CharSequence title) {
            super(VIEW_TYPE_PC_SEARCH_HEADER);
            this.title = title;
        }

        @Override
        public boolean isSameAs(AdapterItem other) {
            return other instanceof Header && TextUtils.equals(((Header) other).title, title);
        }

        @Override
        public boolean isContentSame(AdapterItem other) {
            return isSameAs(other);
        }
    }

    /**
     * A Settings page or a file found by the search: a click, or Enter while it is highlighted,
     * opens it. In the taskbar's All Apps the click also closes All Apps.
     */
    public static final class Result extends AdapterItem implements ItemClickProxy {
        final String key;
        final CharSequence title;
        @Nullable final CharSequence subtitle;
        @Nullable final Drawable icon;
        final Intent intent;

        /** {@code key} names the result across searches: the page's or the file's address. */
        public Result(String key, CharSequence title, @Nullable CharSequence subtitle,
                @Nullable Drawable icon, Intent intent) {
            super(VIEW_TYPE_PC_SEARCH_RESULT);
            this.key = key;
            this.title = title;
            this.subtitle = subtitle;
            this.icon = icon;
            this.intent = intent;
        }

        @Override
        public boolean isSameAs(AdapterItem other) {
            return other instanceof Result && TextUtils.equals(((Result) other).key, key);
        }

        @Override
        public boolean isContentSame(AdapterItem other) {
            return isSameAs(other) && TextUtils.equals(((Result) other).title, title)
                    && TextUtils.equals(((Result) other).subtitle, subtitle);
        }

        @Override
        public void onItemClicked(View view) {
            Context context = view.getContext();
            if (context.getPackageManager().resolveActivity(intent,
                    PackageManager.MATCH_DEFAULT_ONLY) == null) {
                Toast.makeText(context, R.string.desktop_files_no_app, Toast.LENGTH_SHORT).show();
                return;
            }
            ActivityContext.lookupContext(context).startActivitySafely(
                    view, new Intent(intent), null);
        }
    }

    /** A result's row: its icon, its name and, below it, where it is. */
    private static final class ResultView extends LinearLayout {
        private static final float RADIUS_DP = Highlight.RADIUS_DP;
        private static final float INSET_DP = Highlight.INSET_DP;

        private final ImageView mIcon;
        private final TextView mTitle;
        private final TextView mSubtitle;

        ResultView(Context context, View.OnClickListener onClick) {
            super(context);
            float dp = context.getResources().getDisplayMetrics().density;
            int text = textColor(context);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(Math.round(52 * dp));
            setPadding(Math.round(14 * dp), Math.round(8 * dp), Math.round(14 * dp),
                    Math.round(8 * dp));
            setFocusable(true);
            setClickable(true);
            setOnClickListener(onClick);

            // Hover, press and focus: a rounded wash the shape of the highlight.
            GradientDrawable mask = new GradientDrawable();
            mask.setColor(Color.WHITE);
            mask.setCornerRadius(RADIUS_DP * dp);
            int inset = Math.round(INSET_DP * dp);
            setBackground(new RippleDrawable(
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(text, 0x29)), null,
                    new InsetDrawable(mask, inset)));

            mIcon = new ImageView(context);
            mIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int iconSize = Math.round(30 * dp);
            LayoutParams iconLp = new LayoutParams(iconSize, iconSize);
            iconLp.setMarginEnd(Math.round(14 * dp));
            addView(mIcon, iconLp);

            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(VERTICAL);
            mTitle = new TextView(context);
            mTitle.setSingleLine(true);
            mTitle.setEllipsize(TextUtils.TruncateAt.END);
            mTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            mTitle.setTextColor(text);
            texts.addView(mTitle);
            mSubtitle = new TextView(context);
            mSubtitle.setSingleLine(true);
            mSubtitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            mSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            mSubtitle.setTextColor(ColorUtils.setAlphaComponent(text, 0x99));
            texts.addView(mSubtitle);
            addView(texts, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        }

        void bind(Result result) {
            setTag(result);
            mIcon.setImageDrawable(result.icon);
            mTitle.setText(result.title);
            mSubtitle.setText(result.subtitle);
            mSubtitle.setVisibility(TextUtils.isEmpty(result.subtitle) ? GONE : VISIBLE);
        }
    }

    /**
     * The result Enter opens, on a tinted background, so it shows before Enter is pressed and
     * Enter opens it at once instead of first moving the focus to it.
     */
    private static final class Highlight extends RecyclerView.ItemDecoration {

        private static final int FILL_ALPHA = 0x38;
        private static final float RADIUS_DP = 14;
        private static final float INSET_DP = 2;

        private final ActivityAllAppsContainerView<?> mAppsView;
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private final float mRadius;
        private final float mInset;

        Highlight(ActivityAllAppsContainerView<?> appsView) {
            mAppsView = appsView;
            Context context = appsView.getContext();
            float density = context.getResources().getDisplayMetrics().density;
            mRadius = RADIUS_DP * density;
            mInset = INSET_DP * density;
            int accent = Themes.getAttrColor(context, android.R.attr.colorAccent);
            mPaint.setColor(ColorUtils.setAlphaComponent(accent, FILL_ALPHA));
        }

        @Override
        public void onDraw(@NonNull Canvas c, @NonNull RecyclerView parent,
                @NonNull RecyclerView.State state) {
            View view = findHighlightedView(mAppsView);
            if (view == null || view.getParent() != parent) {
                return;
            }
            mRect.set(view.getLeft() + mInset, view.getY() + mInset,
                    view.getRight() - mInset, view.getY() + view.getHeight() - mInset);
            // Fades with the result while the search results animate in.
            mPaint.setAlpha(Math.round(FILL_ALPHA * view.getAlpha()));
            c.drawRoundRect(mRect, mRadius, mRadius, mPaint);
        }
    }
}
