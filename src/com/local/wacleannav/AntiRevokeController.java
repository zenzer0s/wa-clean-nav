package com.local.wacleannav;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.HeaderViewListAdapter;
import android.widget.ListAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.text.DateFormat;
import java.util.Date;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Anti-Revoke controller for WhatsApp messages and statuses.
 *
 * - Locates WhatsApp's obfuscated revoke handlers dynamically via DexAnchorFinder (cached per version).
 * - Blocks incoming "Delete for everyone" revokes in RAM (never modifies msgstore.db).
 * - Preserves your own deletes normally.
 * - Stores revoked IDs in private wacleannav_revoked.db and marks kept messages with "Deleted • "
 *   next to the bubble timestamp (tap timestamp to see exact deletion time).
 */
final class AntiRevokeController {

    private static final String TAG = "[WACleanNav][AntiRevoke] ";
    private static final int TAG_ORIG_DATE = 0x7f0b7711;
    private static final int TAG_DECORATED_DATE = 0x7f0b7712;
    private static final int TAG_BOUND_MSG_ID = 0x7f0b7713;
    private static final String DELETED_PREFIX = "Deleted • ";

    private static final AtomicBoolean sInitialized = new AtomicBoolean(false);
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static final Set<Class<?>> sHookedAdapters =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<Class<?>, Boolean>());
    private static final ConcurrentHashMap<Class<?>, Method> sGetFMessageCache = new ConcurrentHashMap<>();
    private static final Method NO_METHOD;

    static {
        Method sentinel = null;
        try {
            sentinel = Object.class.getDeclaredMethod("hashCode");
        } catch (Throwable ignored) {}
        NO_METHOD = sentinel;
    }

    private static volatile Application sApp;
    private static volatile RevokedMessageStore sStore;
    private static volatile WeakReference<BaseAdapter> sActiveChatAdapter;
    private static volatile int sIdDate = -1;

    // Dynamically discovered reflection handles
    private static volatile Class<?> sFMessageBaseClass;
    private static volatile Field sFMessageKeyField;
    private static volatile Field sFMessageDeviceJidField;
    private static volatile Field sKeyJidField;
    private static volatile Field sKeyIdField;
    private static volatile Field sKeyFromMeField;
    private static volatile Object sNoneAckSingleton;

    static void initOnApplicationCreate(final Application app, final ClassLoader cl, final String apkPath) {
        if (app == null || !sInitialized.compareAndSet(false, true)) return;
        sApp = app;
        sStore = RevokedMessageStore.getInstance(app);

        // Hook chat ListView adapter lazily so deleted bubbles get decorated immediately
        hookChatListAdapter();

        // Run cached lookup or one-time DEX scan off main thread (fast: ~0ms cached, ~200ms first boot)
        Thread t = new Thread(() -> {
            try {
                DexAnchorFinder.ResolvedTargets targets = DexAnchorFinder.resolve(app, apkPath, cl);
                installMessageRevokeHook(cl, targets);
                installStatusRevokeHook(cl, targets);
                installViewOnceHook(cl, targets);
            } catch (Throwable err) {
                XposedBridge.log(TAG + "Init failed: " + err);
                XposedBridge.log(err);
            }
        }, "wacleannav-antirevoke-init");
        t.setDaemon(true);
        t.start();
    }

    private static void installViewOnceHook(ClassLoader cl, DexAnchorFinder.ResolvedTargets targets) {
        if (targets.viewOnceSetterName == null || targets.viewOnceImplClasses == null
                || targets.viewOnceImplClasses.isEmpty()) {
            XposedBridge.log(TAG + "View-Once targets not found (skipping Anti-View-Once)");
            return;
        }
        String[] impls = targets.viewOnceImplClasses.split(",");
        int hookedCount = 0;
        for (String clsName : impls) {
            if (clsName == null || clsName.isEmpty()) continue;
            try {
                Class<?> cls = cl.loadClass(clsName);
                Method setter = cls.getDeclaredMethod(targets.viewOnceSetterName, int.class);
                setter.setAccessible(true);
                XposedBridge.hookMethod(setter, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args == null || param.args.length == 0) return;
                            int state = (Integer) param.args[0];
                            if (state != 1) return;
                            Object fMsg = param.thisObject;
                            if (fMsg == null) return;
                            if (sFMessageKeyField == null) {
                                initFMessageReflection(fMsg.getClass());
                            }
                            KeyInfo key = extractKeyInfo(fMsg);
                            if (key != null && !key.isFromMe) {
                                param.args[0] = 0;
                                XposedBridge.log(TAG + "Kept View-Once unopened: msgId=" + key.messageId);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "View-Once hook error: " + t);
                        }
                    }
                });
                hookedCount++;
            } catch (Throwable t) {
                XposedBridge.log(TAG + "View-Once hook failed on " + clsName + ": " + t);
            }
        }
        XposedBridge.log(TAG + "Hooked Anti-View-Once (" + targets.viewOnceSetterName
                + "(int)) on " + hookedCount + "/" + impls.length + " classes");
    }

    private static void installMessageRevokeHook(ClassLoader cl, DexAnchorFinder.ResolvedTargets targets) {
        Method revokeMethod = DexAnchorFinder.loadMethod(
                cl, targets.revokeMsgClass, targets.revokeMsgMethod, targets.revokeMsgParamDesc);
        if (revokeMethod == null) {
            XposedBridge.log(TAG + "Message revoke method not found");
            return;
        }

        // Identify the FMessage base class parameter (the parameter that holds a Key field)
        Class<?> fMsgCls = findFMessageParamType(revokeMethod);
        if (fMsgCls == null) {
            XposedBridge.log(TAG + "Could not identify FMessage parameter on " + revokeMethod);
            return;
        }
        sFMessageBaseClass = fMsgCls;
        initFMessageReflection(fMsgCls);

        // Resolve NoneIncomingAck singleton if return type is a wrapper class
        if (targets.noneAckClass != null) {
            try {
                Class<?> noneCls = cl.loadClass(targets.noneAckClass);
                for (Field f : noneCls.getDeclaredFields()) {
                    if (f.getType() == noneCls && Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        sNoneAckSingleton = f.get(null);
                        break;
                    }
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + "NoneAck resolve error: " + t);
            }
        }

        final Class<?> returnType = revokeMethod.getReturnType();
        final Class<?> finalFMsgCls = fMsgCls;

        XposedBridge.hookMethod(revokeMethod, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    Object fMsg = findArgOfType(param.args, finalFMsgCls);
                    if (fMsg == null) return;

                    KeyInfo key = extractKeyInfo(fMsg);
                    if (key == null) return;

                    // Target message ID lives on the revoke FMessage subclass (e.g. X.1Zk.A01)
                    String targetMsgId = extractRevokedTargetId(fMsg, finalFMsgCls);
                    if (targetMsgId == null || targetMsgId.isEmpty()) return;

                    boolean isGroup = key.remoteJid != null && key.remoteJid.endsWith("@g.us");
                    Object deviceJid = getDeviceJid(fMsg);

                    // Let your own deletes pass through; block others (and group admin revokes)
                    boolean shouldBlock = isGroup
                            ? (!key.isFromMe || deviceJid != null)
                            : !key.isFromMe;

                    if (!shouldBlock) return;

                    long now = System.currentTimeMillis();
                    RevokedMessageStore store = sStore;
                    boolean added = store != null && store.recordRevoked(targetMsgId, key.remoteJid, now);

                    Object blocked = buildBlockedMessageResult(returnType);
                    if (blocked != null || returnType == void.class) {
                        param.setResult(blocked);
                        XposedBridge.log(TAG + "Blocked message revoke: targetId=" + targetMsgId
                                + " chat=" + key.remoteJid + " added=" + added);
                        if (added) {
                            refreshActiveChatAdapter();
                        }
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "Message revoke hook error: " + t);
                }
            }
        });

        XposedBridge.log(TAG + "Hooked message revoke: " + revokeMethod.getDeclaringClass().getName()
                + "." + revokeMethod.getName() + " -> " + returnType.getName()
                + " (FMessage=" + fMsgCls.getName()
                + ", noneAck=" + (sNoneAckSingleton != null ? sNoneAckSingleton.getClass().getName() : "null") + ")");
    }

    private static void installStatusRevokeHook(ClassLoader cl, DexAnchorFinder.ResolvedTargets targets) {
        if (targets.revokeStatusClass == null) {
            XposedBridge.log(TAG + "Status revoke class not found (skipping status anti-revoke)");
            return;
        }
        try {
            Class<?> statusMgrCls = cl.loadClass(targets.revokeStatusClass);
            Method targetMethod = null;
            Class<?> keyCls = null;
            for (Method m : statusMgrCls.getDeclaredMethods()) {
                Class<?> rt = m.getReturnType();
                boolean validReturn = Enum.class.isAssignableFrom(rt)
                        || rt == Integer.class || rt == int.class;
                if (!validReturn) continue;
                Class<?>[] pts = m.getParameterTypes();
                // Look for >= 2 params of the same obfuscated key class (having String + boolean fields)
                for (int i = 0; i < pts.length; i++) {
                    Class<?> cand = pts[i];
                    if (cand.isPrimitive() || cand == String.class || cand == statusMgrCls) continue;
                    int dupCount = 0;
                    for (Class<?> p : pts) {
                        if (p == cand) dupCount++;
                    }
                    if (dupCount >= 2 && looksLikeStatusKey(cand)) {
                        targetMethod = m;
                        keyCls = cand;
                        break;
                    }
                }
                if (targetMethod != null) break;
            }
            if (targetMethod == null || keyCls == null) {
                XposedBridge.log(TAG + "Status revoke method not matched on " + targets.revokeStatusClass);
                return;
            }

            final Class<?> finalKeyCls = keyCls;
            final Class<?> returnType = targetMethod.getReturnType();
            final Field statusIdField = findFirstFieldOfType(keyCls, String.class);
            final Field statusFromMeField = findFirstFieldOfType(keyCls, boolean.class);

            XposedBridge.hookMethod(targetMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null) return;
                        // Last FStatusKey arg is the target status key being revoked
                        Object targetKey = null;
                        for (int i = param.args.length - 1; i >= 0; i--) {
                            if (param.args[i] != null && finalKeyCls.isInstance(param.args[i])) {
                                targetKey = param.args[i];
                                break;
                            }
                        }
                        if (targetKey == null) return;
                        boolean isFromMe = statusFromMeField != null && statusFromMeField.getBoolean(targetKey);
                        if (isFromMe) return;

                        String statusId = statusIdField != null ? (String) statusIdField.get(targetKey) : null;
                        if (statusId != null && !statusId.isEmpty() && sStore != null) {
                            sStore.recordRevoked(statusId, "status@broadcast", System.currentTimeMillis());
                        }

                        Object blocked = buildBlockedStatusResult(returnType);
                        if (blocked != null) {
                            param.setResult(blocked);
                            XposedBridge.log(TAG + "Blocked status revoke: statusId=" + statusId);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "Status revoke hook error: " + t);
                    }
                }
            });

            XposedBridge.log(TAG + "Hooked status revoke: " + statusMgrCls.getName()
                    + "." + targetMethod.getName() + " -> " + returnType.getName()
                    + " (key=" + keyCls.getName() + ")");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Status revoke setup failed: " + t);
        }
    }

    private static void hookChatListAdapter() {
        try {
            XposedHelpers.findAndHookMethod(ListView.class, "setAdapter", ListAdapter.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        ListView lv = (ListView) param.thisObject;
                        if (lv.getId() != android.R.id.list) return;
                        Activity act = unwrapActivity(lv.getContext());
                        if (act == null || !act.getClass().getSimpleName().contains("Conversation")) return;

                        ListAdapter raw = (ListAdapter) param.args[0];
                        BaseAdapter base = unwrapBaseAdapter(raw);
                        if (base == null) return;

                        sActiveChatAdapter = new WeakReference<>(base);
                        hookAdapterGetViewLazily(base.getClass());
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "ListView.setAdapter hook error: " + t);
        }
    }

    private static void hookAdapterGetViewLazily(Class<?> adapterCls) {
        if (!sHookedAdapters.add(adapterCls)) return;
        try {
            XposedHelpers.findAndHookMethod(adapterCls, "getView",
                    int.class, View.class, ViewGroup.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object res = param.getResult();
                                if (!(res instanceof ViewGroup)) return;
                                decorateConversationRow((ViewGroup) res);
                            } catch (Throwable ignored) {}
                        }
                    });
            XposedBridge.log(TAG + "Hooked chat adapter getView on " + adapterCls.getName());
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Adapter getView hook failed on " + adapterCls.getName() + ": " + t);
        }
    }

    private static void decorateConversationRow(ViewGroup row) {
        RevokedMessageStore store = sStore;
        if (store == null) return;

        Object fMsg = callGetFMessage(row);
        if (fMsg == null) return;

        // Lazily initialize FMessage key reflection even if message revoke hook hasn't fired yet
        if (sFMessageKeyField == null) {
            initFMessageReflection(fMsg.getClass());
        }
        KeyInfo key = extractKeyInfo(fMsg);
        if (key == null || key.messageId == null || key.messageId.isEmpty()) return;

        if (sIdDate <= 0) {
            Resources res = row.getResources();
            if (res != null) {
                sIdDate = res.getIdentifier("date", "id", "com.whatsapp");
            }
        }
        if (sIdDate <= 0) return;
        View dateView = row.findViewById(sIdDate);
        if (!(dateView instanceof TextView)) return;
        TextView dateTv = (TextView) dateView;

        // Always reset recycled row state first
        resetDateDecoration(dateTv);
        dateTv.setTag(TAG_BOUND_MSG_ID, key.messageId);

        long revokedAt = store.getRevokedTimestamp(key.messageId);
        if (revokedAt <= 0L) return;

        CharSequence current = dateTv.getText();
        String curStr = current != null ? current.toString() : "";
        if (curStr.startsWith(DELETED_PREFIX)) return;

        SpannableStringBuilder ssb = new SpannableStringBuilder();
        ssb.append(DELETED_PREFIX);
        ssb.setSpan(new StyleSpan(Typeface.ITALIC), 0, DELETED_PREFIX.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ssb.append(curStr);

        dateTv.setTag(TAG_ORIG_DATE, curStr);
        dateTv.setTag(TAG_DECORATED_DATE, ssb.toString());
        dateTv.setText(ssb);

        final long finalRevokedAt = revokedAt;
        final String boundId = key.messageId;
        dateTv.setClickable(true);
        dateTv.setOnClickListener(v -> {
            if (!boundId.equals(v.getTag(TAG_BOUND_MSG_ID))) return;
            String formatted = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                    .format(new Date(finalRevokedAt));
            Toast.makeText(v.getContext(), "Deleted on " + formatted, Toast.LENGTH_SHORT).show();
        });
    }

    private static void resetDateDecoration(TextView dateTv) {
        Object orig = dateTv.getTag(TAG_ORIG_DATE);
        Object decorated = dateTv.getTag(TAG_DECORATED_DATE);
        if (orig instanceof String && decorated instanceof String) {
            CharSequence cur = dateTv.getText();
            if (cur != null && decorated.equals(cur.toString())) {
                dateTv.setText((String) orig);
            }
            dateTv.setOnClickListener(null);
            dateTv.setClickable(false);
        }
        dateTv.setTag(TAG_ORIG_DATE, null);
        dateTv.setTag(TAG_DECORATED_DATE, null);
    }

    private static void refreshActiveChatAdapter() {
        sMainHandler.post(() -> {
            try {
                WeakReference<BaseAdapter> ref = sActiveChatAdapter;
                BaseAdapter adapter = ref != null ? ref.get() : null;
                if (adapter != null) {
                    adapter.notifyDataSetChanged();
                }
            } catch (Throwable ignored) {}
        });
    }

    private static Object callGetFMessage(ViewGroup row) {
        Class<?> cls = row.getClass();
        Method m = sGetFMessageCache.get(cls);
        if (m == null) {
            try {
                m = cls.getMethod("getFMessage");
                m.setAccessible(true);
            } catch (Throwable ignored) {
                m = NO_METHOD;
            }
            sGetFMessageCache.put(cls, m);
        }
        if (m == NO_METHOD) return null;
        try {
            return m.invoke(row);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---- Reflection helpers (zero hardcoded obfuscated field names) ----

    private static Class<?> findFMessageParamType(Method revokeMethod) {
        Class<?> declaring = revokeMethod.getDeclaringClass();
        for (Class<?> pt : revokeMethod.getParameterTypes()) {
            if (pt.isPrimitive() || pt == String.class || pt == declaring) continue;
            if (findKeyFieldOnClass(pt) != null) {
                return pt;
            }
        }
        return null;
    }

    private static void initFMessageReflection(Class<?> startCls) {
        Field kf = findKeyFieldOnClass(startCls);
        if (kf != null) {
            sFMessageKeyField = kf;
            Class<?> keyCls = kf.getType();
            for (Field f : keyCls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                if (f.getType() == String.class) {
                    sKeyIdField = f;
                } else if (f.getType() == boolean.class) {
                    sKeyFromMeField = f;
                } else if (!f.getType().isPrimitive()) {
                    sKeyJidField = f;
                }
            }
        }
        Class<?> cur = startCls;
        while (cur != null && cur != Object.class && sFMessageDeviceJidField == null) {
            for (Field f : cur.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (f.getType().getName().endsWith(".DeviceJid")) {
                    f.setAccessible(true);
                    sFMessageDeviceJidField = f;
                    break;
                }
            }
            cur = cur.getSuperclass();
        }
    }

    /**
     * Finds the final Key field on FMessage (e.g. X.19Y.A0j of type X.1YH).
     * Key class always has exactly 3 instance fields: (Jid/Object, String, boolean).
     */
    private static Field findKeyFieldOnClass(Class<?> startCls) {
        Class<?> cur = startCls;
        Field fallback = null;
        while (cur != null && cur != Object.class) {
            for (Field f : cur.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> ft = f.getType();
                if (ft.isPrimitive() || ft.isArray() || ft.getName().startsWith("java.")
                        || ft.getName().startsWith("android.")) continue;
                if (looksLikeMessageKey(ft)) {
                    f.setAccessible(true);
                    if (Modifier.isFinal(f.getModifiers())) {
                        return f;
                    }
                    fallback = f;
                }
            }
            cur = cur.getSuperclass();
        }
        return fallback;
    }

    private static boolean looksLikeMessageKey(Class<?> cls) {
        int objCount = 0, strCount = 0, boolCount = 0, total = 0;
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            total++;
            if (f.getType() == String.class) strCount++;
            else if (f.getType() == boolean.class) boolCount++;
            else if (!f.getType().isPrimitive()) objCount++;
        }
        return total == 3 && strCount == 1 && boolCount == 1 && objCount == 1;
    }

    private static boolean looksLikeStatusKey(Class<?> cls) {
        int strCount = 0, boolCount = 0, objCount = 0;
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (f.getType() == String.class) strCount++;
            else if (f.getType() == boolean.class) boolCount++;
            else if (!f.getType().isPrimitive()) objCount++;
        }
        return strCount == 1 && boolCount == 1 && objCount >= 1;
    }

    private static Field findFirstFieldOfType(Class<?> cls, Class<?> type) {
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getType() == type) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static final class KeyInfo {
        final String remoteJid;
        final String messageId;
        final boolean isFromMe;
        KeyInfo(String jid, String id, boolean fromMe) {
            this.remoteJid = jid;
            this.messageId = id;
            this.isFromMe = fromMe;
        }
    }

    private static KeyInfo extractKeyInfo(Object fMsg) {
        try {
            Field kf = sFMessageKeyField;
            if (kf == null) return null;
            Object keyObj = kf.get(fMsg);
            if (keyObj == null) return null;
            String msgId = sKeyIdField != null ? (String) sKeyIdField.get(keyObj) : null;
            boolean fromMe = sKeyFromMeField != null && sKeyFromMeField.getBoolean(keyObj);
            String remoteJid = null;
            if (sKeyJidField != null) {
                Object jidObj = sKeyJidField.get(keyObj);
                if (jidObj != null) {
                    try {
                        remoteJid = (String) XposedHelpers.callMethod(jidObj, "getRawString");
                    } catch (Throwable ignored) {
                        remoteJid = jidObj.toString();
                    }
                }
            }
            return new KeyInfo(remoteJid, msgId, fromMe);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object getDeviceJid(Object fMsg) {
        try {
            Field df = sFMessageDeviceJidField;
            return df != null ? df.get(fMsg) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Extracts the revoked target message ID from the revoke FMessage subclass (e.g. X.1Zk.A01).
     * Walks subclass hierarchy stopping before the base FMessage class so we never pick a base field.
     */
    private static String extractRevokedTargetId(Object fMsg, Class<?> baseFMsgCls) {
        Class<?> cur = fMsg.getClass();
        while (cur != null && cur != baseFMsgCls && cur != Object.class) {
            for (Field f : cur.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && f.getType() == String.class) {
                    try {
                        f.setAccessible(true);
                        String val = (String) f.get(fMsg);
                        if (val != null && !val.isEmpty()) return val;
                    } catch (Throwable ignored) {}
                }
            }
            cur = cur.getSuperclass();
        }
        // Fallback: WaEnhancer's direct field name
        try {
            Object v = XposedHelpers.getObjectField(fMsg, "A01");
            if (v instanceof String && !((String) v).isEmpty()) return (String) v;
        } catch (Throwable ignored) {}
        return null;
    }

    private static Object findArgOfType(Object[] args, Class<?> type) {
        if (args == null) return null;
        for (Object a : args) {
            if (a != null && type.isInstance(a)) return a;
        }
        return null;
    }

    private static Object buildBlockedMessageResult(Class<?> returnType) {
        if (returnType == boolean.class || returnType == Boolean.class) {
            return Boolean.TRUE;
        }
        if (returnType == void.class) {
            return null;
        }
        try {
            Constructor<?>[] ctors = returnType.getConstructors();
            if (ctors.length == 0) ctors = returnType.getDeclaredConstructors();
            if (ctors.length == 0) return null;
            Constructor<?> ctor = ctors[0];
            ctor.setAccessible(true);
            Class<?>[] pts = ctor.getParameterTypes();
            Object[] args = new Object[pts.length];
            for (int i = 0; i < pts.length; i++) {
                Class<?> pt = pts[i];
                if (pt == boolean.class) args[i] = Boolean.FALSE;
                else if (pt == int.class) args[i] = 0;
                else if (pt == long.class) args[i] = 0L;
                else if (pt == float.class) args[i] = 0f;
                else if (pt == double.class) args[i] = 0d;
                else if (pt == short.class) args[i] = (short) 0;
                else if (pt == byte.class) args[i] = (byte) 0;
                else if (pt == char.class) args[i] = (char) 0;
                else if (sNoneAckSingleton != null && pt.isInstance(sNoneAckSingleton)) {
                    args[i] = sNoneAckSingleton;
                } else {
                    args[i] = null;
                }
            }
            return ctor.newInstance(args);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "buildBlockedMessageResult failed: " + t);
            return null;
        }
    }

    private static Object buildBlockedStatusResult(Class<?> returnType) {
        if (Enum.class.isAssignableFrom(returnType)) {
            Object[] constants = returnType.getEnumConstants();
            if (constants != null && constants.length > 0) {
                for (Object c : constants) {
                    if ("DIDNT_STORE".equals(((Enum<?>) c).name())) return c;
                }
                return constants.length > 3 ? constants[3] : constants[constants.length - 1];
            }
        }
        if (returnType == Integer.class) return 3;
        if (returnType == int.class) return 0;
        if (returnType == boolean.class || returnType == Boolean.class) return Boolean.FALSE;
        return null;
    }

    private static BaseAdapter unwrapBaseAdapter(ListAdapter adapter) {
        Object cur = adapter;
        if (cur instanceof HeaderViewListAdapter) {
            cur = ((HeaderViewListAdapter) cur).getWrappedAdapter();
        }
        if (cur instanceof BaseAdapter) return (BaseAdapter) cur;
        if (cur != null) {
            for (Field f : cur.getClass().getDeclaredFields()) {
                if (BaseAdapter.class.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(cur);
                        if (v instanceof BaseAdapter) return (BaseAdapter) v;
                    } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    private static Activity unwrapActivity(Context ctx) {
        int guard = 0;
        while (ctx instanceof ContextWrapper && guard++ < 12) {
            if (ctx instanceof Activity) return (Activity) ctx;
            ctx = ((ContextWrapper) ctx).getBaseContext();
        }
        return ctx instanceof Activity ? (Activity) ctx : null;
    }
}
