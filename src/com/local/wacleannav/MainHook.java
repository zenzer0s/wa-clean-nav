package com.local.wacleannav;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.graphics.drawable.Drawable;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static final String TARGET_PKG = "com.whatsapp";
    private static final String TAG = "[WACleanNav] ";

    private static final int TAB_ID_UPDATES = 300;      // 0x12c
    private static final int TAB_ID_COMMUNITIES = 600;  // 0x258

    private static final int MENU_ID_UPDATES = 0x7f0b7701;
    private static final int MENU_ID_COMMUNITIES = 0x7f0b7702;

    private static final Map<Activity, FloatingDockController> DOCK_CONTROLLERS =
            Collections.synchronizedMap(new WeakHashMap<Activity, FloatingDockController>());
    private static final java.util.Set<View> SUPPRESSED_FABS =
            Collections.newSetFromMap(new WeakHashMap<View, Boolean>());
    private static final Map<View, FloatingDockController> FAB_TO_DOCK =
            Collections.synchronizedMap(new WeakHashMap<View, FloatingDockController>());
    private static final Map<View, FloatingDockController> PAGER_TO_DOCK =
            Collections.synchronizedMap(new WeakHashMap<View, FloatingDockController>());

    private static final java.util.Set<Class<?>> HOOKED_FAB_CLASSES =
            Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Class<?>, Boolean>());
    private static final java.util.Set<Class<?>> HOOKED_PAGER_CLASSES =
            Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Class<?>, Boolean>());

    static void registerTrackedViews(View pager, View stockFab, FloatingDockController dock) {
        if (pager != null && dock != null) {
            PAGER_TO_DOCK.put(pager, dock);
            hookPagerSwipeLazily(pager.getClass());
        }
        if (stockFab != null && dock != null) {
            SUPPRESSED_FABS.add(stockFab);
            FAB_TO_DOCK.put(stockFab, dock);
            hookFabMeasureLazily(stockFab.getClass());
        }
    }

    private static void hookPagerSwipeLazily(Class<?> pagerCls) {
        Class<?> cur = pagerCls;
        while (cur != null && !cur.getName().startsWith("android.")) {
            if (HOOKED_PAGER_CLASSES.add(cur)) {
                XC_MethodHook blockSwipe = new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (PAGER_TO_DOCK.containsKey(param.thisObject)) {
                            param.setResult(Boolean.FALSE);
                        }
                    }
                };
                try {
                    XposedHelpers.findAndHookMethod(cur, "onInterceptTouchEvent",
                            android.view.MotionEvent.class, blockSwipe);
                    XposedBridge.log(TAG + "Hooked swipe-lock (intercept) on " + cur.getName());
                } catch (Throwable ignored) {}
                try {
                    XposedHelpers.findAndHookMethod(cur, "onTouchEvent",
                            android.view.MotionEvent.class, blockSwipe);
                    XposedBridge.log(TAG + "Hooked swipe-lock (touch) on " + cur.getName());
                } catch (Throwable ignored) {}
            }
            cur = cur.getSuperclass();
        }
    }

    private static void hookFabMeasureLazily(Class<?> fabCls) {
        Class<?> cur = fabCls;
        while (cur != null && cur != View.class && cur != Object.class) {
            if (HOOKED_FAB_CLASSES.add(cur)) {
                try {
                    XposedHelpers.findAndHookMethod(cur, "onMeasure", int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (SUPPRESSED_FABS.contains(param.thisObject)) {
                                XposedHelpers.callMethod(param.thisObject, "setMeasuredDimension", 0, 0);
                                param.setResult(null);
                            }
                        }
                    });
                    XposedBridge.log(TAG + "Hooked zero-measure on " + cur.getName());
                } catch (Throwable ignored) {}
            }
            cur = cur.getSuperclass();
        }
    }

    private static int sIdBottomNav = -1;
    private static int sIdBottomNavContainer = -1;
    private static int sIdPager = -1;
    private static int sIdToolbar = -1;
    private static int sIdExtendedMiniFab = -1;
    private static int sIdFab = -1;
    private static int sIdSearchFragmentHolder = -1;
    private static int sIdSearchHolder = -1;
    private static int sIdActionModeBar = -1;
    private static int sIdSearchText = -1;
    private static int sIdSearchBarInner = -1;

    private static boolean sLoggedMenu = false;

    private static void hookDisableSecureFlag() {
        try {
            final int flagSecure = android.view.WindowManager.LayoutParams.FLAG_SECURE;
            XposedHelpers.findAndHookMethod(
                    android.view.Window.class, "setFlags", int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int flags = (Integer) param.args[0];
                            int mask = (Integer) param.args[1];
                            param.args[0] = flags & ~flagSecure;
                            param.args[1] = mask & ~flagSecure;
                        }
                    });
            XposedHelpers.findAndHookMethod(
                    android.view.Window.class, "addFlags", int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int flags = (Integer) param.args[0];
                            int stripped = flags & ~flagSecure;
                            param.args[0] = stripped;
                            if (stripped == 0) {
                                param.setResult(null);
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(
                    android.view.SurfaceView.class, "setSecure", boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Boolean.TRUE.equals(param.args[0])) {
                                param.args[0] = Boolean.FALSE;
                            }
                        }
                    });
            XposedBridge.log(TAG + "Hooked screenshot unlock (Window FLAG_SECURE + SurfaceView.setSecure)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hookDisableSecureFlag error: " + t);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log(TAG + "v5 Loaded in " + lpparam.packageName + " (process=" + lpparam.processName + ")");

        // 0a. Allow screenshots everywhere (strip FLAG_SECURE on Window & SurfaceView)
        if (TARGET_PKG.equals(lpparam.processName)) {
            hookDisableSecureFlag();
        }

        // 0b. Anti-Revoke + Anti-View-Once (runs in main process even on background wakeups)
        if (TARGET_PKG.equals(lpparam.processName)) {
            final ClassLoader waClassLoader = lpparam.classLoader;
            final String apkPath = lpparam.appInfo != null ? lpparam.appInfo.sourceDir : null;
            try {
                XposedHelpers.findAndHookMethod(
                        android.app.Instrumentation.class,
                        "callApplicationOnCreate",
                        android.app.Application.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    android.app.Application app = (android.app.Application) param.args[0];
                                    if (app != null && TARGET_PKG.equals(app.getPackageName())) {
                                        String src = apkPath != null ? apkPath : app.getApplicationInfo().sourceDir;
                                        AntiRevokeController.initOnApplicationCreate(app, waClassLoader, src);
                                    }
                                } catch (Throwable t) {
                                    XposedBridge.log(t);
                                }
                            }
                        });
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
        }

        Class<?> homeCls = XposedHelpers.findClassIfExists("com.whatsapp.home.ui.HomeActivity", lpparam.classLoader);
        if (homeCls == null) {
            homeCls = XposedHelpers.findClassIfExists("com.whatsapp.HomeActivity", lpparam.classLoader);
        }
        final Class<?> extendedMiniFabCls = XposedHelpers.findClassIfExists(
                "com.whatsapp.home.ExtendedMiniFab", lpparam.classLoader);

        // 1. Hook Activity.onResume
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        final Activity activity = (Activity) param.thisObject;
                        if (!isHomeActivity(activity)) return;
                        initIds(activity.getResources());
                        FloatingDockController dock = DOCK_CONTROLLERS.get(activity);
                        if (dock == null) {
                            dock = new FloatingDockController(activity);
                            DOCK_CONTROLLERS.put(activity, dock);
                            XposedBridge.log(TAG + "Attached to " + activity.getClass().getName());
                        }
                        final FloatingDockController finalDock = dock;
                        finalDock.ensureInstalled();
                        finalDock.setScrollHidden(false);
                        hideMetaAiFab(activity);
                        cleanSearchBarMetaAi(activity);
                        injectIntoToolbarMenu(activity);
                        View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
                        if (decor != null) {
                            decor.post(new Runnable() {
                                @Override
                                public void run() {
                                    finalDock.ensureInstalled();
                                    finalDock.hideStockBottomContainer();
                                    finalDock.ensureListBottomPadding();
                                    finalDock.refreshFabDrawableFromStock();
                                    hideMetaAiFab(activity);
                                    cleanSearchBarMetaAi(activity);
                                    injectIntoToolbarMenu(activity);
                                }
                            });
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        // 2. Track exact page transitions directly via TabsPager.onScrollChanged (100% accurate on tap/swipe/3-dots/Back!)
        try {
            XposedHelpers.findAndHookMethod(View.class, "onScrollChanged",
                    int.class, int.class, int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            View v = (View) param.thisObject;
                            FloatingDockController dock = PAGER_TO_DOCK.get(v);
                            if (dock == null && sIdPager > 0 && v.getId() == sIdPager) {
                                Activity act = unwrapActivity(v.getContext());
                                dock = act != null ? DOCK_CONTROLLERS.get(act) : null;
                            }
                            if (dock != null) {
                                dock.onPagerScrolled(v, (Integer) param.args[0]);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        // 3. Visibility hooks: keep Meta AI GONE, stock bottom bar GONE, stock FAB INVISIBLE (mirrored to Companion FAB!)
        try {
            XposedHelpers.findAndHookMethod(View.class, "setVisibility", int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    View v = (View) param.thisObject;
                    int vis = (Integer) param.args[0];

                    if (extendedMiniFabCls != null && extendedMiniFabCls.isInstance(v)) {
                        if (isMetaAiFab(v) && vis != View.GONE) {
                            param.args[0] = View.GONE;
                        }
                        return;
                    }

                    int id = v.getId();
                    if (id == View.NO_ID) return;

                    if (sIdBottomNavContainer > 0 && id == sIdBottomNavContainer && vis != View.GONE) {
                        Activity act = unwrapActivity(v.getContext());
                        if (act != null && DOCK_CONTROLLERS.containsKey(act)) {
                            param.args[0] = View.GONE;
                        }
                        return;
                    }

                    // Track & suppress stock WDSFab lazily even if inflated after onResume
                    if (SUPPRESSED_FABS.contains(v) || (sIdFab > 0 && id == sIdFab)) {
                        FloatingDockController dock = FAB_TO_DOCK.get(v);
                        if (dock == null) {
                            Activity act = unwrapActivity(v.getContext());
                            dock = act != null ? DOCK_CONTROLLERS.get(act) : null;
                        }
                        if (dock != null) {
                            registerTrackedViews(null, v, dock);
                            dock.suppressStockFab(v);
                            dock.onStockFabVisibilityChanged(vis == View.VISIBLE, true);
                        }
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    View v = (View) param.thisObject;
                    int id = v.getId();
                    if (id == View.NO_ID) return;

                    if ((sIdSearchFragmentHolder > 0 && id == sIdSearchFragmentHolder)
                            || (sIdSearchHolder > 0 && id == sIdSearchHolder)
                            || (sIdActionModeBar > 0 && id == sIdActionModeBar)) {
                        Activity act = unwrapActivity(v.getContext());
                        FloatingDockController dock = act != null ? DOCK_CONTROLLERS.get(act) : null;
                        if (dock != null) {
                            dock.updateDockVisibility();
                        }
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        // 4. Mirror stock WDSFab icon updates into Companion FAB
        try {
            XC_MethodHook fabIconHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    ImageView iv = (ImageView) param.thisObject;
                    if (SUPPRESSED_FABS.contains(iv) || (sIdFab > 0 && iv.getId() == sIdFab)) {
                        FloatingDockController dock = FAB_TO_DOCK.get(iv);
                        if (dock == null) {
                            Activity act = unwrapActivity(iv.getContext());
                            dock = act != null ? DOCK_CONTROLLERS.get(act) : null;
                        }
                        if (dock != null) {
                            registerTrackedViews(null, iv, dock);
                            dock.suppressStockFab(iv);
                            dock.onStockFabDrawableChanged(iv.getDrawable(), true);
                        }
                    }
                }
            };
            XposedHelpers.findAndHookMethod(ImageView.class, "setImageDrawable", Drawable.class, fabIconHook);
            XposedHelpers.findAndHookMethod(ImageView.class, "setImageResource", int.class, fabIconHook);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        // 5. Scroll-aware auto-hide dock via ViewGroup.dispatchTouchEvent on TabsPager
        try {
            XposedHelpers.findAndHookMethod(android.view.ViewGroup.class, "dispatchTouchEvent", MotionEvent.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    FloatingDockController dock = PAGER_TO_DOCK.get(param.thisObject);
                    if (dock != null && param.args != null && param.args[0] instanceof MotionEvent) {
                        dock.onActivityTouchEvent((MotionEvent) param.args[0]);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        // 6. Clean "Ask Meta AI or Search" -> "Search" in search bar and search inputs
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setText",
                    CharSequence.class, TextView.BufferType.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            View v = (View) param.thisObject;
                            if (sIdSearchText > 0 && v.getId() == sIdSearchText) {
                                CharSequence cs = (CharSequence) param.args[0];
                                if (cs != null && cs.toString().toLowerCase().contains("meta ai")) {
                                    param.args[0] = "Search";
                                }
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(TextView.class, "setHint",
                    CharSequence.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            CharSequence cs = (CharSequence) param.args[0];
                            if (cs != null && cs.toString().toLowerCase().contains("meta ai")) {
                                param.args[0] = "Search";
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        // 7. Options menu injection (Updates & Communities at top of 3-dots menu)
        Class<?> menuTargetCls = homeCls != null ? homeCls : Activity.class;
        hookMenuMethods(menuTargetCls);
        if (menuTargetCls != Activity.class) {
            hookMenuMethods(Activity.class);
        }
    }

    private void hookMenuMethods(Class<?> cls) {
        XC_MethodHook menuInjectHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (!(param.thisObject instanceof Activity)) return;
                    Activity activity = (Activity) param.thisObject;
                    if (!isHomeActivity(activity)) return;
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof Menu) {
                        ensureOverflowItems(activity, (Menu) param.args[0]);
                    }
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
            }
        };

        try { XposedBridge.hookAllMethods(cls, "onCreateOptionsMenu", menuInjectHook); } catch (Throwable ignored) {}
        try { XposedBridge.hookAllMethods(cls, "onPrepareOptionsMenu", menuInjectHook); } catch (Throwable ignored) {}

        try {
            XposedBridge.hookAllMethods(cls, "onOptionsItemSelected", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.thisObject instanceof Activity)) return;
                        Activity activity = (Activity) param.thisObject;
                        if (!isHomeActivity(activity)) return;
                        if (param.args != null && param.args.length > 0 && param.args[0] instanceof MenuItem) {
                            int id = ((MenuItem) param.args[0]).getItemId();
                            if (id == MENU_ID_UPDATES) {
                                switchToTab(activity, TAB_ID_UPDATES, FloatingDockController.PAGE_UPDATES, "Updates");
                                param.setResult(Boolean.TRUE);
                            } else if (id == MENU_ID_COMMUNITIES) {
                                switchToTab(activity, TAB_ID_COMMUNITIES, FloatingDockController.PAGE_COMMUNITIES, "Communities");
                                param.setResult(Boolean.TRUE);
                            }
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    private static Activity unwrapActivity(Context ctx) {
        Context cur = ctx;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur instanceof Activity) return (Activity) cur;
            if (cur instanceof ContextWrapper) {
                cur = ((ContextWrapper) cur).getBaseContext();
            } else {
                break;
            }
        }
        return null;
    }

    private boolean isHomeActivity(Activity activity) {
        return activity != null && activity.getClass().getName().endsWith(".HomeActivity");
    }

    private void initIds(Resources res) {
        if (sIdBottomNav != -1) return;
        sIdBottomNav = res.getIdentifier("bottom_nav", "id", TARGET_PKG);
        sIdBottomNavContainer = res.getIdentifier("bottom_nav_container", "id", TARGET_PKG);
        sIdPager = res.getIdentifier("pager", "id", TARGET_PKG);
        sIdToolbar = res.getIdentifier("toolbar", "id", TARGET_PKG);
        sIdExtendedMiniFab = res.getIdentifier("extended_mini_fab", "id", TARGET_PKG);
        sIdFab = res.getIdentifier("fab", "id", TARGET_PKG);
        sIdSearchFragmentHolder = res.getIdentifier("search_fragment_holder", "id", TARGET_PKG);
        sIdSearchHolder = res.getIdentifier("search_holder", "id", TARGET_PKG);
        sIdActionModeBar = res.getIdentifier("action_mode_bar", "id", TARGET_PKG);
        sIdSearchText = res.getIdentifier("search_text", "id", TARGET_PKG);
        sIdSearchBarInner = res.getIdentifier("search_bar_inner_layout", "id", TARGET_PKG);
    }

    private void cleanSearchBarMetaAi(Activity activity) {
        if (sIdSearchText > 0) {
            View v = activity.findViewById(sIdSearchText);
            if (v instanceof TextView) {
                CharSequence t = ((TextView) v).getText();
                if (t != null && t.toString().toLowerCase().contains("meta ai")) {
                    ((TextView) v).setText("Search");
                }
            }
        }
        if (sIdSearchBarInner > 0) {
            View v = activity.findViewById(sIdSearchBarInner);
            if (v != null && v.getContentDescription() != null
                    && v.getContentDescription().toString().toLowerCase().contains("meta ai")) {
                v.setContentDescription("Search");
            }
        }
    }

    private boolean isMetaAiFab(View v) {
        if (v == null) return false;
        CharSequence cd = v.getContentDescription();
        if (cd != null) {
            String lower = cd.toString().toLowerCase();
            if (lower.contains("status") || lower.contains("pencil") || lower.contains("edit")) {
                return false;
            }
        }
        return true;
    }

    private void hideMetaAiFab(Activity activity) {
        if (sIdExtendedMiniFab <= 0) return;
        View metaFab = activity.findViewById(sIdExtendedMiniFab);
        if (metaFab != null && isMetaAiFab(metaFab) && metaFab.getVisibility() != View.GONE) {
            metaFab.setVisibility(View.GONE);
            metaFab.setEnabled(false);
            metaFab.setClickable(false);
        }
    }

    private void injectIntoToolbarMenu(Activity activity) {
        if (sIdToolbar <= 0) return;
        View toolbar = activity.findViewById(sIdToolbar);
        if (toolbar == null) return;
        try {
            Method getMenu = toolbar.getClass().getMethod("getMenu");
            Object res = getMenu.invoke(toolbar);
            if (res instanceof Menu) {
                Menu menu = (Menu) res;
                if (menu.size() > 0) {
                    ensureOverflowItems(activity, menu);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void ensureOverflowItems(final Activity activity, Menu menu) {
        if (menu == null) return;

        boolean added = false;
        if (menu.findItem(MENU_ID_UPDATES) == null) {
            MenuItem updatesItem = menu.add(Menu.NONE, MENU_ID_UPDATES, 0, "Updates");
            updatesItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
            updatesItem.setOnMenuItemClickListener(new MenuItem.OnMenuItemClickListener() {
                @Override
                public boolean onMenuItemClick(MenuItem item) {
                    switchToTab(activity, TAB_ID_UPDATES, FloatingDockController.PAGE_UPDATES, "Updates");
                    return true;
                }
            });
            added = true;
        }

        if (menu.findItem(MENU_ID_COMMUNITIES) == null) {
            MenuItem communitiesItem = menu.add(Menu.NONE, MENU_ID_COMMUNITIES, 0, "Communities");
            communitiesItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
            communitiesItem.setOnMenuItemClickListener(new MenuItem.OnMenuItemClickListener() {
                @Override
                public boolean onMenuItemClick(MenuItem item) {
                    switchToTab(activity, TAB_ID_COMMUNITIES, FloatingDockController.PAGE_COMMUNITIES, "Communities");
                    return true;
                }
            });
            added = true;
        }

        if (added && !sLoggedMenu) {
            sLoggedMenu = true;
            XposedBridge.log(TAG + "Injected Updates and Communities into 3-dots overflow menu");
        }
    }

    private void switchToTab(Activity activity, int tabId, int pageIndex, String label) {
        try {
            initIds(activity.getResources());
            if (sIdBottomNav <= 0) return;
            View bottomNav = activity.findViewById(sIdBottomNav);
            if (bottomNav == null) return;
            View tabView = bottomNav.findViewById(tabId);
            if (tabView != null) {
                tabView.performClick();
                FloatingDockController dock = DOCK_CONTROLLERS.get(activity);
                if (dock != null) {
                    dock.onPageChanged(pageIndex, true);
                }
                XposedBridge.log(TAG + "Switched to " + label + " (tabId=" + tabId + ")");
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }
}
