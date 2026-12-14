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

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.recyclerview.widget.RecyclerView;

import com.android.launcher3.ExtendedEditText;
import com.android.launcher3.allapps.ActivityAllAppsContainerView;
import com.android.launcher3.allapps.AllAppsGridAdapter;
import com.android.launcher3.allapps.AlphabeticalAppsList;
import com.android.launcher3.allapps.BaseAllAppsAdapter;
import com.android.launcher3.allapps.BaseAllAppsAdapter.AdapterItem;
import com.android.launcher3.allapps.SearchUiManager;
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

    @Override
    public void onBindView(AllAppsGridAdapter.ViewHolder holder, int position) {
        // Nothing: the adapter binds only the view types this provider supports, so the
        // highlighted result is found by its position instead (findHighlightedView).
    }

    @Override
    public boolean isViewSupported(int viewType) {
        return false;
    }

    @Override
    public AllAppsGridAdapter.ViewHolder onCreateViewHolder(LayoutInflater layoutInflater,
            ViewGroup parent, int viewType) {
        return null;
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
        return BaseAllAppsAdapter.isIconViewType(viewType);
    }

    @Nullable
    private static ExtendedEditText findInput(ActivityAllAppsContainerView<?> appsView) {
        SearchUiManager searchUi = appsView.getSearchUiManager();
        return searchUi == null ? null : searchUi.getEditText();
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
