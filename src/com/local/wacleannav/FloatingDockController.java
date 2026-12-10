package com.local.wacleannav;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import de.robv.android.xposed.XposedBridge;

final class FloatingDockController {

    private static final String TAG = "[WACleanNav] ";
    private static final String TARGET_PKG = "com.whatsapp";
    private static final int DOCK_TAG_ID = 0x7f0b7799;

    // WhatsApp TabsPager page order: 0=Chats(200), 1=Updates(300), 2=Communities(600), 3=Calls(400)
    static final int PAGE_CHATS = 0;
    static final int PAGE_UPDATES = 1;
    static final int PAGE_COMMUNITIES = 2;
    static final int PAGE_CALLS = 3;

    private static final PathInterpolator M3_FAST_SPATIAL = new PathInterpolator(0.2f, 0f, 0f, 1f);
    private static final ArgbEvaluator ARGB = new ArgbEvaluator();

    private final Activity activity;
    private final int idPagerHolder;
    private final int idPager;
    private final int idBottomNavContainer;
    private final int idBottomNav;
    private final int idFab;
    private final int idSearchFragmentHolder;
    private final int idSearchHolder;
    private final int idActionModeBar;

    private final int colorDockBg;
    private final int colorDockBorder;
    private final int colorPillActiveBg;
    private final int colorPillActiveFg;
    private final int colorPillInactiveFg;
    private final int colorFabBg;
    private final int colorFabFg;
    private final int colorScrimEnd;

    private FrameLayout overlayRoot;
    private LinearLayout pillContainer;
    private PillButton chatsPill;
    private PillButton callsPill;
    private FrameLayout fabContainer;
    private ImageView fabIconView;
    private GradientDrawable fabBgDrawable;

    private int currentPage = -1;
    private boolean dockHidden = false;
    private boolean scrollHidden = false;
    private boolean fabShown = true;
    private Drawable lastFabDrawable = null;
    private LinearLayout dockRow;
    private View scrimView;
    private float touchLastY = 0f;
    private float scrollAccumY = 0f;
    private boolean trackingScroll = false;

    // Crisp self-drawn vector icon drawable (no broken cloned StateListDrawables!)
    private static final class TabVectorDrawable extends Drawable {
        static final int ICON_CHATS = 1;
        static final int ICON_CALLS = 2;
        static final int ICON_NEW_CHAT = 3;
        static final int ICON_NEW_CALL = 4;

        private final int type;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();

        private int tintColor = Color.WHITE;
        private int dotColor = Color.BLACK;
        private float fillProgress = 0f; // 0 = outline, 1 = filled

        TabVectorDrawable(int type) {
            this.type = type;
            fillPaint.setStyle(Paint.Style.FILL);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            dotPaint.setStyle(Paint.Style.FILL);
        }

        void setStyle(int tint, int cutoutColor, float progress) {
            this.tintColor = tint;
            this.dotColor = cutoutColor;
            this.fillProgress = progress;
            invalidateSelf();
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            if (w <= 0 || h <= 0) return;

            float s = Math.min(w, h) / 24f;
            canvas.save();
            canvas.translate(b.left + (w - 24f * s) * 0.5f, b.top + (h - 24f * s) * 0.5f);
            canvas.scale(s, s);

            boolean filled = fillProgress >= 0.5f;
            fillPaint.setColor(tintColor);
            strokePaint.setColor(tintColor);
            strokePaint.setStrokeWidth(2.0f);

            if (type == ICON_CHATS) {
                // Rounded Material 3 chat bubble
                path.reset();
                rect.set(2.5f, 3.5f, 21.5f, 18.0f);
                path.addRoundRect(rect, 4.2f, 4.2f, Path.Direction.CW);
                // Bottom-left speech tail
                path.moveTo(6.2f, 17.6f);
                path.lineTo(3.2f, 20.8f);
                path.lineTo(10.2f, 17.8f);
                path.close();

                if (filled) {
                    canvas.drawPath(path, fillPaint);
                    // Crisp horizontal message lines inside filled bubble
                    dotPaint.setColor(dotColor);
                    rect.set(7.0f, 8.2f, 17.0f, 10.0f);
                    canvas.drawRoundRect(rect, 0.9f, 0.9f, dotPaint);
                    rect.set(7.0f, 11.8f, 14.0f, 13.6f);
                    canvas.drawRoundRect(rect, 0.9f, 0.9f, dotPaint);
                } else {
                    // Clean outline bubble
                    path.reset();
                    path.moveTo(6.5f, 4.0f);
                    path.lineTo(17.5f, 4.0f);
                    path.quadTo(21.0f, 4.0f, 21.0f, 7.5f);
                    path.lineTo(21.0f, 14.0f);
                    path.quadTo(21.0f, 17.5f, 17.5f, 17.5f);
                    path.lineTo(8.5f, 17.5f);
                    path.lineTo(4.0f, 20.5f);
                    path.lineTo(4.8f, 16.5f);
                    path.quadTo(3.0f, 15.8f, 3.0f, 14.0f);
                    path.lineTo(3.0f, 7.5f);
                    path.quadTo(3.0f, 4.0f, 6.5f, 4.0f);
                    path.close();
                    canvas.drawPath(path, strokePaint);
                    canvas.drawLine(7.5f, 9.2f, 16.5f, 9.2f, strokePaint);
                    canvas.drawLine(7.5f, 12.8f, 13.5f, 12.8f, strokePaint);
                }
            } else if (type == ICON_NEW_CHAT) {
                // Crisp filled chat bubble with centered '+' cutout
                path.reset();
                rect.set(2.5f, 3.0f, 21.5f, 18.2f);
                path.addRoundRect(rect, 3.8f, 3.8f, Path.Direction.CW);
                path.moveTo(6.2f, 17.8f);
                path.lineTo(3.0f, 21.2f);
                path.lineTo(10.5f, 18.0f);
                path.close();
                canvas.drawPath(path, fillPaint);

                dotPaint.setColor(dotColor);
                rect.set(11.0f, 6.8f, 13.0f, 14.4f);
                canvas.drawRoundRect(rect, 0.9f, 0.9f, dotPaint);
                rect.set(8.2f, 9.6f, 15.8f, 11.6f);
                canvas.drawRoundRect(rect, 0.9f, 0.9f, dotPaint);
            } else if (type == ICON_NEW_CALL) {
                // Crisp filled phone handset with '+' badge top-right
                path.reset();
                path.moveTo(6.62f, 10.79f);
                path.cubicTo(8.06f, 13.62f, 10.38f, 15.94f, 13.21f, 17.38f);
                path.lineTo(15.41f, 15.18f);
                path.cubicTo(15.69f, 14.90f, 16.08f, 14.82f, 16.43f, 14.93f);
                path.cubicTo(17.55f, 15.30f, 18.75f, 15.50f, 20.0f, 15.50f);
                path.cubicTo(20.55f, 15.50f, 21.0f, 15.95f, 21.0f, 16.50f);
                path.lineTo(21.0f, 20.0f);
                path.cubicTo(21.0f, 20.55f, 20.55f, 21.0f, 20.0f, 21.0f);
                path.cubicTo(10.61f, 21.0f, 3.0f, 13.39f, 3.0f, 4.0f);
                path.cubicTo(3.0f, 3.45f, 3.45f, 3.0f, 4.0f, 3.0f);
                path.lineTo(7.5f, 3.0f);
                path.cubicTo(8.05f, 3.0f, 8.5f, 3.45f, 8.5f, 4.0f);
                path.cubicTo(8.5f, 5.25f, 8.70f, 6.45f, 9.07f, 7.57f);
                path.cubicTo(9.18f, 7.92f, 9.10f, 8.31f, 8.82f, 8.59f);
                path.close();
                canvas.drawPath(path, fillPaint);

                // '+' badge in upper-right
                rect.set(15.8f, 3.2f, 17.8f, 10.2f);
                canvas.drawRoundRect(rect, 0.9f, 0.9f, fillPaint);
                rect.set(13.3f, 5.7f, 20.3f, 7.7f);
                canvas.drawRoundRect(rect, 0.9f, 0.9f, fillPaint);
            } else {
                // Material 3 Phone handset path (24x24 viewport)
                path.reset();
                path.moveTo(6.62f, 10.79f);
                path.cubicTo(8.06f, 13.62f, 10.38f, 15.94f, 13.21f, 17.38f);
                path.lineTo(15.41f, 15.18f);
                path.cubicTo(15.69f, 14.90f, 16.08f, 14.82f, 16.43f, 14.93f);
                path.cubicTo(17.55f, 15.30f, 18.75f, 15.50f, 20.0f, 15.50f);
                path.cubicTo(20.55f, 15.50f, 21.0f, 15.95f, 21.0f, 16.50f);
                path.lineTo(21.0f, 20.0f);
                path.cubicTo(21.0f, 20.55f, 20.55f, 21.0f, 20.0f, 21.0f);
                path.cubicTo(10.61f, 21.0f, 3.0f, 13.39f, 3.0f, 4.0f);
                path.cubicTo(3.0f, 3.45f, 3.45f, 3.0f, 4.0f, 3.0f);
                path.lineTo(7.5f, 3.0f);
                path.cubicTo(8.05f, 3.0f, 8.5f, 3.45f, 8.5f, 4.0f);
                path.cubicTo(8.5f, 5.25f, 8.70f, 6.45f, 9.07f, 7.57f);
                path.cubicTo(9.18f, 7.92f, 9.10f, 8.31f, 8.82f, 8.59f);
                path.close();

                if (filled) {
                    canvas.drawPath(path, fillPaint);
                } else {
                    strokePaint.setStrokeWidth(1.9f);
                    canvas.drawPath(path, strokePaint);
                }
            }

            canvas.restore();
        }

        @Override public void setAlpha(int alpha) { fillPaint.setAlpha(alpha); strokePaint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter cf) { fillPaint.setColorFilter(cf); strokePaint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static final class PillButton {
        final int pageIndex;
        final int tabId;
        final LinearLayout root;
        final GradientDrawable bg;
        final ImageView icon;
        final TabVectorDrawable iconDrawable;
        final TextView label;
        final int measuredLabelWidth;
        float progress = 0f;
        boolean targetSelected = false;
        ValueAnimator animator;
        ValueAnimator cornerAnimator;

        PillButton(int pageIndex, int tabId, LinearLayout root, GradientDrawable bg,
                   ImageView icon, TabVectorDrawable iconDrawable, TextView label, int measuredLabelWidth) {
            this.pageIndex = pageIndex;
            this.tabId = tabId;
            this.root = root;
            this.bg = bg;
            this.icon = icon;
            this.iconDrawable = iconDrawable;
            this.label = label;
            this.measuredLabelWidth = measuredLabelWidth;
        }
    }

    FloatingDockController(Activity activity) {
        this.activity = activity;
        Resources res = activity.getResources();
        this.idPagerHolder = res.getIdentifier("pager_holder", "id", TARGET_PKG);
        this.idPager = res.getIdentifier("pager", "id", TARGET_PKG);
        this.idBottomNavContainer = res.getIdentifier("bottom_nav_container", "id", TARGET_PKG);
        this.idBottomNav = res.getIdentifier("bottom_nav", "id", TARGET_PKG);
        this.idFab = res.getIdentifier("fab", "id", TARGET_PKG);
        this.idSearchFragmentHolder = res.getIdentifier("search_fragment_holder", "id", TARGET_PKG);
        this.idSearchHolder = res.getIdentifier("search_holder", "id", TARGET_PKG);
        this.idActionModeBar = res.getIdentifier("action_mode_bar", "id", TARGET_PKG);

        int nightMode = res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        boolean isDark = (nightMode == Configuration.UI_MODE_NIGHT_YES);

        if (isDark) {
            this.colorDockBg = Color.parseColor("#16231D");
            this.colorDockBorder = Color.parseColor("#2A4236");
            this.colorPillActiveBg = Color.parseColor("#21C063");
            this.colorPillActiveFg = Color.parseColor("#061E11");
            this.colorPillInactiveFg = Color.parseColor("#D4E8DC");
            this.colorFabBg = Color.parseColor("#21C063");
            this.colorFabFg = Color.parseColor("#061E11");
            this.colorScrimEnd = Color.parseColor("#CC0B141A");
        } else {
            this.colorDockBg = Color.parseColor("#E3F6EA");
            this.colorDockBorder = Color.parseColor("#C5E7D2");
            this.colorPillActiveBg = Color.parseColor("#1DAA61");
            this.colorPillActiveFg = Color.WHITE;
            this.colorPillInactiveFg = Color.parseColor("#163D29");
            this.colorFabBg = Color.parseColor("#1DAA61");
            this.colorFabFg = Color.WHITE;
            this.colorScrimEnd = Color.parseColor("#CCF7F8FA");
        }
    }

    void ensureInstalled() {
        if (overlayRoot != null && overlayRoot.isAttachedToWindow()) {
            return;
        }
        if (idPagerHolder <= 0) return;
        View pagerHolder = activity.findViewById(idPagerHolder);
        if (pagerHolder == null) return;
        ViewParent parent = pagerHolder.getParent();
        if (!(parent instanceof FrameLayout)) return;
        FrameLayout hostFrame = (FrameLayout) parent;

        View existing = hostFrame.findViewById(DOCK_TAG_ID);
        if (existing != null) {
            hostFrame.removeView(existing);
        }

        buildDockViews(activity);

        FrameLayout.LayoutParams rootLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
        );
        hostFrame.addView(overlayRoot, rootLp);

        hideStockBottomContainer();
        ensureListBottomPadding();
        syncInitialState();
        XposedBridge.log(TAG + "Installed v3 smooth floating dock");
    }

    void hideStockBottomContainer() {
        if (idBottomNavContainer <= 0) return;
        View c = activity.findViewById(idBottomNavContainer);
        if (c != null && c.getVisibility() != View.GONE) {
            c.setVisibility(View.GONE);
        }
    }

    void ensureListBottomPadding() {
        View list = activity.findViewById(android.R.id.list);
        if (list instanceof ViewGroup) {
            int wantPad = dp(96);
            if (list.getPaddingBottom() < wantPad) {
                ((ViewGroup) list).setClipToPadding(false);
                list.setPadding(list.getPaddingLeft(), list.getPaddingTop(), list.getPaddingRight(), wantPad);
            }
        }
    }

    private void syncInitialState() {
        View pager = idPager > 0 ? activity.findViewById(idPager) : null;
        View stockFab = idFab > 0 ? activity.findViewById(idFab) : null;
        MainHook.registerTrackedViews(pager, stockFab, this);

        int page = readPagerPage();
        onPageChanged(page >= 0 ? page : PAGE_CHATS, false);

        if (stockFab != null) {
            boolean wantsVisible = (stockFab.getVisibility() == View.VISIBLE);
            suppressStockFab(stockFab);
            onStockFabVisibilityChanged(wantsVisible, false);
            applyFabIconForPage(currentPage, false);
        }
        updateDockVisibility();
    }

    void suppressStockFab(View stockFab) {
        if (stockFab == null) return;
        ViewGroup.LayoutParams lp = stockFab.getLayoutParams();
        boolean resized = false;
        if (lp != null && (lp.width != 0 || lp.height != 0)) {
            lp.width = 0;
            lp.height = 0;
            stockFab.setLayoutParams(lp);
            resized = true;
        }
        if (stockFab.getAlpha() != 0f) stockFab.setAlpha(0f);
        if (stockFab.getElevation() != 0f) stockFab.setElevation(0f);
        if (resized || stockFab.getWidth() > 0 || stockFab.getHeight() > 0) {
            stockFab.requestLayout();
        }
    }

    private int readPagerPage() {
        if (idPager <= 0) return PAGE_CHATS;
        View pager = activity.findViewById(idPager);
        if (pager == null || pager.getWidth() <= 0) return PAGE_CHATS;
        return Math.round((float) pager.getScrollX() / (float) pager.getWidth());
    }

    void onPagerScrolled(View pager, int scrollX) {
        if (overlayRoot == null || pager == null) return;
        int w = pager.getWidth();
        if (w <= 0) return;
        int page = Math.round((float) scrollX / (float) w);
        if (page != currentPage) {
            onPageChanged(page, true);
        }
        // When pager settles cleanly onto a page boundary, sync FAB icon & visibility
        if (Math.abs(scrollX - page * w) <= 2) {
            overlayRoot.postDelayed(new Runnable() {
                @Override
                public void run() {
                    refreshFabFromStock(true);
                    ensureListBottomPadding();
                }
            }, 60);
        }
    }

    void onPageChanged(final int page, final boolean animate) {
        if (overlayRoot == null) return;
        setScrollHidden(false);
        if (page == currentPage) return;
        currentPage = page;

        setPillSelected(chatsPill, page == PAGE_CHATS, animate);
        setPillSelected(callsPill, page == PAGE_CALLS, animate);
        applyFabIconForPage(page, animate);
        ensureListBottomPadding();
        Runnable syncFab = new Runnable() {
            @Override
            public void run() {
                refreshFabFromStock(true);
                ensureListBottomPadding();
            }
        };
        overlayRoot.postDelayed(syncFab, 100);
        overlayRoot.postDelayed(syncFab, 350);
    }

    private void applyFabIconForPage(int page, boolean animate) {
        if (fabIconView == null) return;
        if (page == PAGE_CHATS || page == PAGE_CALLS) {
            TabVectorDrawable d = new TabVectorDrawable(
                    page == PAGE_CHATS ? TabVectorDrawable.ICON_NEW_CHAT : TabVectorDrawable.ICON_NEW_CALL);
            d.setStyle(colorFabFg, colorFabBg, 1f);
            fabIconView.setImageDrawable(d);
            if (animate) {
                fabIconView.animate().cancel();
                fabIconView.setScaleX(0.76f);
                fabIconView.setScaleY(0.76f);
                fabIconView.animate().scaleX(1f).scaleY(1f).setDuration(200)
                        .setInterpolator(new OvershootInterpolator(1.3f)).start();
            }
        }
    }

    void refreshFabDrawableFromStock() {
        refreshFabFromStock(false);
    }

    void refreshFabFromStock(boolean force) {
        if (idFab <= 0) return;
        View stockFab = activity.findViewById(idFab);
        if (stockFab == null) return;
        MainHook.registerTrackedViews(idPager > 0 ? activity.findViewById(idPager) : null, stockFab, this);
        suppressStockFab(stockFab);
        onStockFabVisibilityChanged(stockFab.getVisibility() == View.VISIBLE, true);
        // Only mirror stock drawable on non-Chats/Calls tabs (e.g. Updates Camera icon)
        if (currentPage != PAGE_CHATS && currentPage != PAGE_CALLS && stockFab instanceof ImageView) {
            onStockFabDrawableChanged(((ImageView) stockFab).getDrawable(), true, force);
        }
    }

    void onStockFabDrawableChanged(final Drawable drawable, final boolean animate) {
        onStockFabDrawableChanged(drawable, animate, false);
    }

    void onStockFabDrawableChanged(final Drawable drawable, final boolean animate, final boolean force) {
        if (fabIconView == null || drawable == null) return;
        if (currentPage == PAGE_CHATS || currentPage == PAGE_CALLS) return;
        if (!force && drawable == lastFabDrawable) return;
        boolean changed = (drawable != lastFabDrawable);
        lastFabDrawable = drawable;
        Drawable cur = drawable.getCurrent();
        if (cur == null) cur = drawable;
        if (cur.getConstantState() != null) {
            Drawable clone = cur.getConstantState().newDrawable(activity.getResources()).mutate();
            clone.setColorFilter(colorFabFg, PorterDuff.Mode.SRC_IN);
            fabIconView.setImageDrawable(clone);
            if (animate && changed) {
                fabIconView.animate().cancel();
                fabIconView.setScaleX(0.76f);
                fabIconView.setScaleY(0.76f);
                fabIconView.animate().scaleX(1f).scaleY(1f).setDuration(200)
                        .setInterpolator(new OvershootInterpolator(1.3f)).start();
            }
        }
    }

    void onStockFabVisibilityChanged(final boolean visible, final boolean animate) {
        if (fabContainer == null) return;
        if (!animate) {
            fabShown = visible;
            fabContainer.setVisibility(visible ? View.VISIBLE : View.GONE);
            fabContainer.setAlpha(visible ? 1f : 0f);
            fabContainer.setScaleX(visible ? 1f : 0.65f);
            fabContainer.setScaleY(visible ? 1f : 0.65f);
            return;
        }
        if (visible == fabShown) return;
        fabShown = visible;
        fabContainer.animate().cancel();
        if (visible) {
            fabContainer.setVisibility(View.VISIBLE);
            fabContainer.setAlpha(0f);
            fabContainer.setScaleX(0.65f);
            fabContainer.setScaleY(0.65f);
            fabContainer.animate()
                    .alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(200)
                    .setInterpolator(new OvershootInterpolator(1.1f))
                    .withEndAction(null)
                    .start();
        } else {
            fabContainer.animate()
                    .alpha(0f).scaleX(0.65f).scaleY(0.65f)
                    .setDuration(140)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            if (!fabShown && fabContainer != null) {
                                fabContainer.setVisibility(View.GONE);
                            }
                        }
                    })
                    .start();
        }
    }

    void updateDockVisibility() {
        if (overlayRoot == null) return;
        boolean shouldHide = isViewActive(idSearchFragmentHolder)
                || isViewActive(idSearchHolder)
                || isViewActive(idActionModeBar);
        if (shouldHide == dockHidden) return;
        dockHidden = shouldHide;
        if (!shouldHide) {
            scrollHidden = false;
        }
        applyOverlayVisibility(true);
    }

    void setScrollHidden(boolean hidden) {
        if (overlayRoot == null || dockHidden) return;
        if (hidden == scrollHidden) return;
        scrollHidden = hidden;
        applyOverlayVisibility(true);
    }

    void onActivityTouchEvent(MotionEvent ev) {
        if (overlayRoot == null || dockHidden || ev == null) return;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            // Ignore touches starting on the dock itself
            int[] loc = new int[2];
            if (dockRow != null) {
                dockRow.getLocationOnScreen(loc);
                float rx = ev.getRawX();
                float ry = ev.getRawY();
                if (rx >= loc[0] && rx <= loc[0] + dockRow.getWidth()
                        && ry >= loc[1] && ry <= loc[1] + dockRow.getHeight()) {
                    trackingScroll = false;
                    return;
                }
            }
            touchLastY = ev.getRawY();
            scrollAccumY = 0f;
            trackingScroll = true;
        } else if (action == MotionEvent.ACTION_MOVE && trackingScroll) {
            float y = ev.getRawY();
            float dy = y - touchLastY; // negative = finger moving up (scrolling down list)
            touchLastY = y;

            // Reset accumulator on direction reversal for snappy response
            if ((dy < 0 && scrollAccumY > 0) || (dy > 0 && scrollAccumY < 0)) {
                scrollAccumY = 0f;
            }
            scrollAccumY += dy;

            if (!scrollHidden && scrollAccumY < -dp(24)) {
                if (canCurrentListScrollDown()) {
                    setScrollHidden(true);
                    scrollAccumY = 0f;
                }
            } else if (scrollHidden && scrollAccumY > dp(16)) {
                setScrollHidden(false);
                scrollAccumY = 0f;
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            trackingScroll = false;
            scrollAccumY = 0f;
        }
    }

    private boolean canCurrentListScrollDown() {
        View pager = idPager > 0 ? activity.findViewById(idPager) : null;
        if (pager != null && hasScrollableDownChild(pager)) {
            return true;
        }
        View list = activity.findViewById(android.R.id.list);
        return list != null && list.canScrollVertically(1);
    }

    private boolean hasScrollableDownChild(View v) {
        if (v == null || v.getVisibility() != View.VISIBLE) return false;
        if (v.canScrollVertically(1)) return true;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasScrollableDownChild(vg.getChildAt(i))) return true;
            }
        }
        return false;
    }

    private void applyOverlayVisibility(boolean animate) {
        if (overlayRoot == null) return;
        boolean hide = dockHidden || scrollHidden;
        overlayRoot.animate().cancel();
        if (!animate) {
            overlayRoot.setVisibility(hide ? View.GONE : View.VISIBLE);
            overlayRoot.setAlpha(hide ? 0f : 1f);
            overlayRoot.setTranslationY(hide ? dp(104) : 0f);
            return;
        }
        if (hide) {
            overlayRoot.animate()
                    .alpha(0f)
                    .translationY(dp(104))
                    .setDuration(190)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            if ((dockHidden || scrollHidden) && overlayRoot != null) {
                                overlayRoot.setVisibility(View.GONE);
                            }
                        }
                    })
                    .start();
        } else {
            overlayRoot.setVisibility(View.VISIBLE);
            overlayRoot.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(240)
                    .setInterpolator(M3_FAST_SPATIAL)
                    .withEndAction(null)
                    .start();
        }
    }

    private boolean isViewActive(int resId) {
        if (resId <= 0) return false;
        View v = activity.findViewById(resId);
        return v != null && v.getVisibility() == View.VISIBLE;
    }

    private void buildDockViews(Context ctx) {
        overlayRoot = new FrameLayout(ctx);
        overlayRoot.setId(DOCK_TAG_ID);
        overlayRoot.setClipChildren(false);
        overlayRoot.setClipToPadding(false);

        scrimView = new View(ctx);
        GradientDrawable scrimGrad = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] { Color.TRANSPARENT, colorScrimEnd }
        );
        scrimView.setBackground(scrimGrad);
        scrimView.setClickable(false);
        scrimView.setFocusable(false);
        overlayRoot.addView(scrimView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(88), Gravity.BOTTOM));

        dockRow = new LinearLayout(ctx);
        dockRow.setOrientation(LinearLayout.HORIZONTAL);
        dockRow.setGravity(Gravity.CENTER_VERTICAL);
        dockRow.setClipChildren(false);
        dockRow.setClipToPadding(false);

        pillContainer = new LinearLayout(ctx);
        pillContainer.setOrientation(LinearLayout.HORIZONTAL);
        pillContainer.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(6);
        pillContainer.setPadding(pad, pad, pad, pad);
        pillContainer.setElevation(dp(6));
        pillContainer.setClipToPadding(false);

        GradientDrawable dockBg = new GradientDrawable();
        dockBg.setShape(GradientDrawable.RECTANGLE);
        dockBg.setCornerRadius(dp(28));
        dockBg.setColor(colorDockBg);
        dockBg.setStroke(dp(1), colorDockBorder);
        pillContainer.setBackground(dockBg);

        chatsPill = createPillButton(ctx, PAGE_CHATS, 200, "Chats", TabVectorDrawable.ICON_CHATS);
        callsPill = createPillButton(ctx, PAGE_CALLS, 400, "Calls", TabVectorDrawable.ICON_CALLS);

        pillContainer.addView(chatsPill.root);
        LinearLayout.LayoutParams callsLp = (LinearLayout.LayoutParams) callsPill.root.getLayoutParams();
        callsLp.leftMargin = dp(4);
        pillContainer.addView(callsPill.root, callsLp);

        dockRow.addView(pillContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        fabContainer = new FrameLayout(ctx);
        fabContainer.setElevation(dp(6));
        fabContainer.setClickable(true);
        fabContainer.setFocusable(true);
        fabBgDrawable = new GradientDrawable();
        fabBgDrawable.setShape(GradientDrawable.RECTANGLE);
        fabBgDrawable.setCornerRadius(dp(28));
        fabBgDrawable.setColor(colorFabBg);
        fabContainer.setBackground(fabBgDrawable);

        fabIconView = new ImageView(ctx);
        fabIconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        fabContainer.addView(fabIconView, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));

        attachPressFeedback(fabContainer, fabBgDrawable, dp(28), dp(14), null);
        fabContainer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                triggerStockFab();
            }
        });

        LinearLayout.LayoutParams fabLp = new LinearLayout.LayoutParams(dp(56), dp(56));
        fabLp.leftMargin = dp(10);
        dockRow.addView(fabContainer, fabLp);

        FrameLayout.LayoutParams rowLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
        );
        rowLp.bottomMargin = dp(16);
        overlayRoot.addView(dockRow, rowLp);
    }

    private PillButton createPillButton(Context ctx, final int pageIndex, final int tabId,
                                        final String title, int iconType) {
        LinearLayout pill = new LinearLayout(ctx);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        pill.setClickable(true);
        pill.setFocusable(true);
        pill.setPadding(dp(13), 0, dp(13), 0);

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(22));
        bg.setColor(Color.TRANSPARENT);
        pill.setBackground(bg);

        pill.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));

        TabVectorDrawable vecDrawable = new TabVectorDrawable(iconType);
        vecDrawable.setStyle(colorPillInactiveFg, colorPillActiveBg, 0f);

        ImageView icon = new ImageView(ctx);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImageDrawable(vecDrawable);
        pill.addView(icon, new LinearLayout.LayoutParams(dp(22), dp(22)));

        TextView label = new TextView(ctx);
        label.setText(title);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        label.setTextColor(colorPillActiveFg);
        label.setSingleLine(true);
        label.setEllipsize(null);
        label.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        );
        int measuredW = label.getMeasuredWidth() + dp(2);

        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelLp.leftMargin = 0;
        label.setAlpha(0f);
        pill.addView(label, labelLp);

        final PillButton pb = new PillButton(pageIndex, tabId, pill, bg, icon, vecDrawable, label, measuredW);
        attachPressFeedback(pill, bg, dp(22), dp(14), pb);
        pill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                bounceIcon(pb.icon);
                onPageChanged(pageIndex, true);
                triggerStockTab(tabId);
            }
        });
        return pb;
    }

    private void setPillSelected(final PillButton pill, boolean selected, boolean animate) {
        if (pill.targetSelected == selected && (animate || pill.progress == (selected ? 1f : 0f))) {
            return;
        }
        pill.targetSelected = selected;
        final float target = selected ? 1f : 0f;

        if (pill.animator != null) {
            pill.animator.cancel();
            pill.animator = null;
        }

        if (!animate) {
            applyPillProgress(pill, target);
            return;
        }

        ValueAnimator va = ValueAnimator.ofFloat(pill.progress, target);
        va.setDuration(220);
        va.setInterpolator(M3_FAST_SPATIAL);
        va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                applyPillProgress(pill, (Float) animation.getAnimatedValue());
            }
        });
        pill.animator = va;
        va.start();
    }

    private void applyPillProgress(PillButton pill, float p) {
        pill.progress = p;

        int bgColor = (Integer) ARGB.evaluate(p, Color.TRANSPARENT, colorPillActiveBg);
        pill.bg.setColor(bgColor);

        int fgColor = (Integer) ARGB.evaluate(p, colorPillInactiveFg, colorPillActiveFg);
        pill.iconDrawable.setStyle(fgColor, colorPillActiveBg, p);

        int padH = Math.round(dp(12) + (dp(16) - dp(12)) * p);
        pill.root.setPadding(padH, 0, padH, 0);

        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) pill.label.getLayoutParams();
        int newW = Math.round(pill.measuredLabelWidth * p);
        int newMargin = Math.round(dp(7) * p);
        if (lp.width != newW || lp.leftMargin != newMargin) {
            lp.width = newW;
            lp.leftMargin = newMargin;
            pill.label.setLayoutParams(lp);
        }
        float alpha = Math.max(0f, Math.min(1f, (p - 0.15f) / 0.85f));
        pill.label.setAlpha(alpha);
    }

    private void attachPressFeedback(final View target, final GradientDrawable bg,
                                     final float restCornerPx, final float pressedCornerPx,
                                     final PillButton pillOpt) {
        target.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    v.animate().scaleX(0.90f).scaleY(0.90f).setDuration(80)
                            .setInterpolator(new DecelerateInterpolator()).start();
                    animateCorner(bg, restCornerPx, pressedCornerPx, 80, pillOpt);
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(170)
                            .setInterpolator(new OvershootInterpolator(1.2f)).start();
                    animateCorner(bg, pressedCornerPx, restCornerPx, 150, pillOpt);
                }
                return false;
            }
        });
    }

    private void animateCorner(final GradientDrawable bg, float from, float to, long durationMs, final PillButton pillOpt) {
        if (pillOpt != null && pillOpt.cornerAnimator != null) {
            pillOpt.cornerAnimator.cancel();
        }
        ValueAnimator va = ValueAnimator.ofFloat(from, to);
        va.setDuration(durationMs);
        va.setInterpolator(M3_FAST_SPATIAL);
        va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                bg.setCornerRadius((Float) animation.getAnimatedValue());
            }
        });
        if (pillOpt != null) pillOpt.cornerAnimator = va;
        va.start();
    }

    private void bounceIcon(View icon) {
        icon.animate().cancel();
        icon.setScaleX(0.86f);
        icon.setScaleY(0.86f);
        icon.animate().scaleX(1f).scaleY(1f).setDuration(200)
                .setInterpolator(new OvershootInterpolator(1.4f)).start();
    }

    private void triggerStockTab(int tabId) {
        if (idBottomNav <= 0) return;
        View bottomNav = activity.findViewById(idBottomNav);
        if (bottomNav == null) return;
        View tabView = bottomNav.findViewById(tabId);
        if (tabView != null) {
            tabView.performClick();
        }
    }

    private void triggerStockFab() {
        if (idFab <= 0) return;
        View stockFab = activity.findViewById(idFab);
        if (stockFab != null) {
            stockFab.performClick();
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                activity.getResources().getDisplayMetrics()
        ));
    }
}
