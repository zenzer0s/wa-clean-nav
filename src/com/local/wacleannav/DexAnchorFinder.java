package com.local.wacleannav;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import de.robv.android.xposed.XposedBridge;

/**
 * Pure-Java zero-dependency DEX bytecode anchor scanner.
 * Scans classes*.dex inside the target APK for stable log-string references to resolve
 * obfuscated WhatsApp classes/methods dynamically across updates, and caches results
 * per WhatsApp versionCode in SharedPreferences so subsequent startups cost ~0 ms.
 */
final class DexAnchorFinder {

    private static final String TAG = "[WACleanNav][DexFinder] ";
    private static final String PREFS_NAME = "wacleannav_dex_cache";
    private static final int CACHE_SCHEMA = 2;

    static final class ResolvedTargets {
        String revokeMsgClass;
        String revokeMsgMethod;
        String revokeMsgParamDesc; // comma-separated JVM class names or primitive names
        String noneAckClass;
        String revokeStatusClass;
        String viewOnceSetterName;
        String viewOnceImplClasses; // comma-separated JVM class names
    }

    static ResolvedTargets resolve(Context context, String apkPath, ClassLoader cl) {
        long verCode = getVersionCode(context);
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (prefs.getInt("schema", 0) == CACHE_SCHEMA
                && prefs.getLong("version_code", -1L) == verCode
                && prefs.getString("revoke_msg_class", null) != null) {
            ResolvedTargets cached = new ResolvedTargets();
            cached.revokeMsgClass = prefs.getString("revoke_msg_class", null);
            cached.revokeMsgMethod = prefs.getString("revoke_msg_method", null);
            cached.revokeMsgParamDesc = prefs.getString("revoke_msg_params", "");
            cached.noneAckClass = prefs.getString("none_ack_class", null);
            cached.revokeStatusClass = prefs.getString("revoke_status_class", null);
            cached.viewOnceSetterName = prefs.getString("view_once_setter", null);
            cached.viewOnceImplClasses = prefs.getString("view_once_impls", null);
            XposedBridge.log(TAG + "Loaded cached targets for v" + verCode
                    + ": msg=" + cached.revokeMsgClass + "." + cached.revokeMsgMethod
                    + " noneAck=" + cached.noneAckClass
                    + " status=" + cached.revokeStatusClass
                    + " viewOnce=" + cached.viewOnceSetterName + "[" + cached.viewOnceImplClasses + "]");
            return cached;
        }

        long t0 = System.currentTimeMillis();
        ResolvedTargets res = scanApk(apkPath, cl);
        long dt = System.currentTimeMillis() - t0;
        XposedBridge.log(TAG + "Scanned APK in " + dt + "ms: msg="
                + res.revokeMsgClass + "." + res.revokeMsgMethod
                + " (" + res.revokeMsgParamDesc + ")"
                + " noneAck=" + res.noneAckClass
                + " status=" + res.revokeStatusClass
                + " viewOnce=" + res.viewOnceSetterName + "[" + res.viewOnceImplClasses + "]");

        if (res.revokeMsgClass != null) {
            prefs.edit()
                    .putInt("schema", CACHE_SCHEMA)
                    .putLong("version_code", verCode)
                    .putString("revoke_msg_class", res.revokeMsgClass)
                    .putString("revoke_msg_method", res.revokeMsgMethod)
                    .putString("revoke_msg_params", res.revokeMsgParamDesc != null ? res.revokeMsgParamDesc : "")
                    .putString("none_ack_class", res.noneAckClass)
                    .putString("revoke_status_class", res.revokeStatusClass)
                    .putString("view_once_setter", res.viewOnceSetterName)
                    .putString("view_once_impls", res.viewOnceImplClasses)
                    .apply();
        }
        return res;
    }

    static Method loadMethod(ClassLoader cl, String className, String methodName, String paramDesc) {
        if (className == null || methodName == null) return null;
        try {
            Class<?> cls = cl.loadClass(className);
            String[] parts = (paramDesc == null || paramDesc.isEmpty()) ? new String[0] : paramDesc.split(",");
            Class<?>[] params = new Class<?>[parts.length];
            for (int i = 0; i < parts.length; i++) {
                params[i] = resolveType(cl, parts[i]);
            }
            Method m = cls.getDeclaredMethod(methodName, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "loadMethod failed for " + className + "." + methodName + ": " + t);
            return null;
        }
    }

    private static Class<?> resolveType(ClassLoader cl, String name) throws ClassNotFoundException {
        switch (name) {
            case "boolean": return boolean.class;
            case "byte": return byte.class;
            case "short": return short.class;
            case "char": return char.class;
            case "int": return int.class;
            case "long": return long.class;
            case "float": return float.class;
            case "double": return double.class;
            case "void": return void.class;
            default: return cl.loadClass(name);
        }
    }

    private static long getVersionCode(Context context) {
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                return pi.getLongVersionCode();
            }
            return pi.versionCode;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static ResolvedTargets scanApk(String apkPath, ClassLoader cl) {
        ResolvedTargets res = new ResolvedTargets();
        List<String> dexNames = new ArrayList<>();
        try (ZipFile zip = new ZipFile(apkPath)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String n = e.getName();
                if (n.startsWith("classes") && n.endsWith(".dex") && !n.contains("/")) {
                    dexNames.add(n);
                }
            }
            // Pass 1: find message revoke method + status revoke class + ViewOnce interface
            String viewOnceIfaceDesc = null;
            for (String dexName : dexNames) {
                if (res.revokeMsgClass != null && res.revokeStatusClass != null && viewOnceIfaceDesc != null) break;
                byte[] dex = readEntry(zip, dexName);
                if (dex == null) continue;
                boolean hasMsg = (res.revokeMsgClass == null)
                        && (containsAscii(dex, "msgstore/revoking/") || containsAscii(dex, "msgstore/edit/revoke"));
                boolean hasStatus = (res.revokeStatusClass == null)
                        && containsAscii(dex, "RevokeStatusManager/failed");
                boolean hasViewOnce = (viewOnceIfaceDesc == null)
                        && containsAscii(dex, "INSERT_VIEW_ONCE_SQL");
                if (!hasMsg && !hasStatus && !hasViewOnce) continue;

                DexReader dr = new DexReader(dex);
                if (hasMsg) {
                    MethodHit hit = dr.findFirstMethodUsingSubstring(new String[]{
                            "msgstore/edit/revoke", "msgstore/revoking/"
                    });
                    if (hit != null) {
                        res.revokeMsgClass = hit.className;
                        res.revokeMsgMethod = hit.methodName;
                        res.revokeMsgParamDesc = hit.paramDesc;
                    }
                }
                if (hasStatus) {
                    MethodHit hit = dr.findFirstMethodUsingSubstring(new String[]{
                            "RevokeStatusManager/failed"
                    });
                    if (hit != null) {
                        res.revokeStatusClass = hit.className;
                    }
                }
                if (hasViewOnce) {
                    String[] voInfo = dr.findViewOnceInterface("INSERT_VIEW_ONCE_SQL", cl);
                    if (voInfo != null) {
                        viewOnceIfaceDesc = voInfo[0];
                        res.viewOnceSetterName = voInfo[1];
                    }
                }
            }

            // Pass 2: locate NoneIncomingAck impl AND ViewOnce interface implementations
            String ackIfaceDesc = null;
            if (res.revokeMsgClass != null) {
                Method m = loadMethod(cl, res.revokeMsgClass, res.revokeMsgMethod, res.revokeMsgParamDesc);
                if (m != null) {
                    Class<?> ret = m.getReturnType();
                    if (ret != boolean.class && ret != Boolean.class && ret != void.class
                            && ret.getConstructors().length > 0) {
                        Class<?>[] ctorParams = ret.getConstructors()[0].getParameterTypes();
                        for (Class<?> pt : ctorParams) {
                            if (!pt.isPrimitive() && pt != String.class) {
                                ackIfaceDesc = "L" + pt.getName().replace('.', '/') + ";";
                                break;
                            }
                        }
                    }
                }
            }

            if (ackIfaceDesc != null || viewOnceIfaceDesc != null) {
                List<String> voImpls = new ArrayList<>();
                for (String dexName : dexNames) {
                    byte[] dex = readEntry(zip, dexName);
                    if (dex == null) continue;
                    boolean checkAck = (ackIfaceDesc != null && res.noneAckClass == null)
                            && containsAscii(dex, ackIfaceDesc) && containsAscii(dex, "None");
                    boolean checkVo = (viewOnceIfaceDesc != null)
                            && containsAscii(dex, viewOnceIfaceDesc);
                    if (!checkAck && !checkVo) continue;

                    DexReader dr = new DexReader(dex);
                    if (checkAck) {
                        String found = dr.findSingletonImplWithToString(ackIfaceDesc, "None", cl);
                        if (found != null) {
                            res.noneAckClass = found;
                        }
                    }
                    if (checkVo) {
                        dr.collectInterfaceImplementations(viewOnceIfaceDesc, voImpls);
                    }
                }
                if (!voImpls.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < voImpls.size(); i++) {
                        if (i > 0) sb.append(',');
                        sb.append(voImpls.get(i));
                    }
                    res.viewOnceImplClasses = sb.toString();
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "scanApk error: " + t);
        }
        return res;
    }

    private static byte[] readEntry(ZipFile zip, String name) {
        try (InputStream is = zip.getInputStream(zip.getEntry(name))) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 20);
            byte[] buf = new byte[65536];
            int r;
            while ((r = is.read(buf)) != -1) {
                bos.write(buf, 0, r);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean containsAscii(byte[] haystack, String needleStr) {
        byte[] needle = needleStr.getBytes(StandardCharsets.UTF_8);
        int nLen = needle.length;
        int limit = haystack.length - nLen;
        if (nLen == 0 || limit < 0) return false;
        byte first = needle[0];
        for (int i = 0; i <= limit; i++) {
            if (haystack[i] != first) continue;
            int j = 1;
            while (j < nLen && haystack[i + j] == needle[j]) j++;
            if (j == nLen) return true;
        }
        return false;
    }

    private static final class MethodHit {
        final String className;
        final String methodName;
        final String paramDesc;
        MethodHit(String c, String m, String p) {
            this.className = c;
            this.methodName = m;
            this.paramDesc = p;
        }
    }

    private static final class DexReader {
        private final byte[] dex;
        private final ByteBuffer buf;
        private final int strCnt, strOff;
        private final int typCnt, typOff;
        private final int proOff;
        private final int mthOff;
        private final int clsCnt, clsOff;

        DexReader(byte[] dex) {
            this.dex = dex;
            this.buf = ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN);
            this.strCnt = buf.getInt(56);
            this.strOff = buf.getInt(60);
            this.typCnt = buf.getInt(64);
            this.typOff = buf.getInt(68);
            this.proOff = buf.getInt(76);
            this.mthOff = buf.getInt(92);
            this.clsCnt = buf.getInt(96);
            this.clsOff = buf.getInt(100);
        }

        private int readUleb128(int[] posRef) {
            int pos = posRef[0];
            int result = 0;
            int shift = 0;
            while (true) {
                int b = dex[pos++] & 0xFF;
                result |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) break;
                shift += 7;
            }
            posRef[0] = pos;
            return result;
        }

        private String getString(int idx) {
            if (idx < 0 || idx >= strCnt) return "";
            int off = buf.getInt(strOff + idx * 4);
            int[] p = new int[]{off};
            readUleb128(p); // utf16_size
            int start = p[0];
            int end = start;
            while (end < dex.length && dex[end] != 0) end++;
            return new String(dex, start, end - start, StandardCharsets.UTF_8);
        }

        private String getType(int idx) {
            if (idx < 0 || idx >= typCnt) return "";
            int strIdx = buf.getInt(typOff + idx * 4);
            return getString(strIdx);
        }

        private String descriptorToJavaName(String desc) {
            if (desc == null || desc.isEmpty()) return "";
            char c0 = desc.charAt(0);
            if (c0 == 'L' && desc.endsWith(";")) {
                return desc.substring(1, desc.length() - 1).replace('/', '.');
            }
            if (c0 == '[') {
                return desc.replace('/', '.');
            }
            switch (c0) {
                case 'Z': return "boolean";
                case 'B': return "byte";
                case 'S': return "short";
                case 'C': return "char";
                case 'I': return "int";
                case 'J': return "long";
                case 'F': return "float";
                case 'D': return "double";
                case 'V': return "void";
                default: return desc;
            }
        }

        private String getProtoParams(int protoIdx) {
            int paramsOff = buf.getInt(proOff + protoIdx * 12 + 8);
            if (paramsOff == 0) return "";
            int size = buf.getInt(paramsOff);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < size; i++) {
                if (i > 0) sb.append(',');
                int tid = buf.getShort(paramsOff + 4 + i * 2) & 0xFFFF;
                sb.append(descriptorToJavaName(getType(tid)));
            }
            return sb.toString();
        }

        MethodHit findFirstMethodUsingSubstring(String[] needles) {
            Set<Integer> targetStrIds = new HashSet<>();
            for (int i = 0; i < strCnt; i++) {
                String s = getString(i);
                for (String needle : needles) {
                    if (s.contains(needle)) {
                        targetStrIds.add(i);
                        break;
                    }
                }
            }
            if (targetStrIds.isEmpty()) return null;

            int[] p = new int[1];
            for (int c = 0; c < clsCnt; c++) {
                int cdataOff = buf.getInt(clsOff + c * 32 + 24);
                if (cdataOff == 0) continue;
                p[0] = cdataOff;
                int sf = readUleb128(p);
                int instF = readUleb128(p);
                int dm = readUleb128(p);
                int vm = readUleb128(p);
                for (int i = 0; i < sf + instF; i++) {
                    readUleb128(p);
                    readUleb128(p);
                }
                for (int kind = 0; kind < 2; kind++) {
                    int cnt = (kind == 0) ? dm : vm;
                    int mid = 0;
                    for (int m = 0; m < cnt; m++) {
                        mid += readUleb128(p);
                        readUleb128(p); // access_flags
                        int codeOff = readUleb128(p);
                        if (codeOff == 0) continue;
                        if (codeUsesAnyString(codeOff, targetStrIds)) {
                            int mBase = mthOff + mid * 8;
                            int clsIdx = buf.getShort(mBase) & 0xFFFF;
                            int protoIdx = buf.getShort(mBase + 2) & 0xFFFF;
                            int nameIdx = buf.getInt(mBase + 4);
                            return new MethodHit(
                                    descriptorToJavaName(getType(clsIdx)),
                                    getString(nameIdx),
                                    getProtoParams(protoIdx)
                            );
                        }
                    }
                }
            }
            return null;
        }

        String findSingletonImplWithToString(String ifaceDesc, String toStringLiteral, ClassLoader cl) {
            int ifaceTypeId = -1;
            for (int i = 0; i < typCnt; i++) {
                if (ifaceDesc.equals(getType(i))) {
                    ifaceTypeId = i;
                    break;
                }
            }
            if (ifaceTypeId < 0) return null;

            Set<Integer> literalStrIds = new HashSet<>();
            for (int i = 0; i < strCnt; i++) {
                if (toStringLiteral.equals(getString(i))) {
                    literalStrIds.add(i);
                }
            }
            if (literalStrIds.isEmpty()) return null;

            int[] p = new int[1];
            for (int c = 0; c < clsCnt; c++) {
                int base = clsOff + c * 32;
                int ifacesOff = buf.getInt(base + 12);
                if (ifacesOff == 0) continue;
                int ifSz = buf.getInt(ifacesOff);
                boolean matchesIface = false;
                for (int i = 0; i < ifSz; i++) {
                    if ((buf.getShort(ifacesOff + 4 + i * 2) & 0xFFFF) == ifaceTypeId) {
                        matchesIface = true;
                        break;
                    }
                }
                if (!matchesIface) continue;

                int cdataOff = buf.getInt(base + 24);
                if (cdataOff == 0) continue;
                p[0] = cdataOff;
                int sf = readUleb128(p);
                int instF = readUleb128(p);
                int dm = readUleb128(p);
                int vm = readUleb128(p);
                for (int i = 0; i < sf + instF; i++) {
                    readUleb128(p);
                    readUleb128(p);
                }
                for (int kind = 0; kind < 2; kind++) {
                    int cnt = (kind == 0) ? dm : vm;
                    int mid = 0;
                    for (int m = 0; m < cnt; m++) {
                        mid += readUleb128(p);
                        readUleb128(p);
                        int codeOff = readUleb128(p);
                        if (codeOff == 0) continue;
                        int mBase = mthOff + mid * 8;
                        int nameIdx = buf.getInt(mBase + 4);
                        if ("toString".equals(getString(nameIdx)) && codeUsesAnyString(codeOff, literalStrIds)) {
                            int clsIdx = buf.getInt(base);
                            String javaName = descriptorToJavaName(getType(clsIdx));
                            try {
                                Class<?> cand = cl.loadClass(javaName);
                                for (java.lang.reflect.Field f : cand.getDeclaredFields()) {
                                    if (f.getType() == cand && Modifier.isStatic(f.getModifiers())) {
                                        return javaName;
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    }
                }
            }
            return null;
        }

        /**
         * Finds the ViewOnce interface invoked inside the method referencing INSERT_VIEW_ONCE_SQL:
         * an interface with 2 methods (int getter + void(int) setter). Returns [ifaceDesc, setterName].
         */
        String[] findViewOnceInterface(String sqlAnchor, ClassLoader cl) {
            Set<Integer> targetStrIds = new HashSet<>();
            for (int i = 0; i < strCnt; i++) {
                if (getString(i).contains(sqlAnchor)) {
                    targetStrIds.add(i);
                }
            }
            if (targetStrIds.isEmpty()) return null;

            int[] p = new int[1];
            for (int c = 0; c < clsCnt; c++) {
                int cdataOff = buf.getInt(clsOff + c * 32 + 24);
                if (cdataOff == 0) continue;
                p[0] = cdataOff;
                int sf = readUleb128(p);
                int instF = readUleb128(p);
                int dm = readUleb128(p);
                int vm = readUleb128(p);
                for (int i = 0; i < sf + instF; i++) {
                    readUleb128(p);
                    readUleb128(p);
                }
                for (int kind = 0; kind < 2; kind++) {
                    int cnt = (kind == 0) ? dm : vm;
                    int mid = 0;
                    for (int m = 0; m < cnt; m++) {
                        mid += readUleb128(p);
                        readUleb128(p);
                        int codeOff = readUleb128(p);
                        if (codeOff == 0 || !codeUsesAnyString(codeOff, targetStrIds)) continue;

                        // Inspect invoke-* instructions in this method to find the 2-method ViewOnce interface
                        int insnsSize = buf.getInt(codeOff + 12);
                        int insnsStart = codeOff + 16;
                        int i = 0;
                        while (i < insnsSize) {
                            int op = dex[insnsStart + i * 2] & 0xFF;
                            if (((op >= 0x6e && op <= 0x72) || (op >= 0x74 && op <= 0x78)) && i + 2 < insnsSize) {
                                int invokedMid = buf.getShort(insnsStart + (i + 1) * 2) & 0xFFFF;
                                int mBase = mthOff + invokedMid * 8;
                                int clsIdx = buf.getShort(mBase) & 0xFFFF;
                                String desc = getType(clsIdx);
                                if (desc.startsWith("LX/")) {
                                    try {
                                        Class<?> cand = cl.loadClass(descriptorToJavaName(desc));
                                        if (cand.isInterface()) {
                                            Method[] methods = cand.getDeclaredMethods();
                                            if (methods.length == 2) {
                                                String setter = null;
                                                boolean hasIntGetter = false;
                                                for (Method im : methods) {
                                                    if (im.getParameterTypes().length == 0 && im.getReturnType() == int.class) {
                                                        hasIntGetter = true;
                                                    } else if (im.getParameterTypes().length == 1
                                                            && im.getParameterTypes()[0] == int.class
                                                            && im.getReturnType() == void.class) {
                                                        setter = im.getName();
                                                    }
                                                }
                                                if (hasIntGetter && setter != null) {
                                                    return new String[]{desc, setter};
                                                }
                                            }
                                        }
                                    } catch (Throwable ignored) {}
                                }
                                i += 3;
                                continue;
                            }
                            i++;
                        }
                    }
                }
            }
            return null;
        }

        void collectInterfaceImplementations(String ifaceDesc, List<String> outJavaNames) {
            int ifaceTypeId = -1;
            for (int i = 0; i < typCnt; i++) {
                if (ifaceDesc.equals(getType(i))) {
                    ifaceTypeId = i;
                    break;
                }
            }
            if (ifaceTypeId < 0) return;

            for (int c = 0; c < clsCnt; c++) {
                int base = clsOff + c * 32;
                int ifacesOff = buf.getInt(base + 12);
                if (ifacesOff == 0) continue;
                int ifSz = buf.getInt(ifacesOff);
                for (int i = 0; i < ifSz; i++) {
                    if ((buf.getShort(ifacesOff + 4 + i * 2) & 0xFFFF) == ifaceTypeId) {
                        int clsIdx = buf.getInt(base);
                        String javaName = descriptorToJavaName(getType(clsIdx));
                        if (!outJavaNames.contains(javaName)) {
                            outJavaNames.add(javaName);
                        }
                        break;
                    }
                }
            }
        }

        private boolean codeUsesAnyString(int codeOff, Set<Integer> targetStrIds) {
            int insnsSize = buf.getInt(codeOff + 12);
            int insnsStart = codeOff + 16;
            int i = 0;
            while (i < insnsSize) {
                int op = dex[insnsStart + i * 2] & 0xFF;
                if (op == 0x1a && i + 1 < insnsSize) { // const-string
                    int sid = buf.getShort(insnsStart + (i + 1) * 2) & 0xFFFF;
                    if (targetStrIds.contains(sid)) return true;
                    i += 2;
                    continue;
                } else if (op == 0x1b && i + 2 < insnsSize) { // const-string/jumbo
                    int sid = buf.getInt(insnsStart + (i + 1) * 2);
                    if (targetStrIds.contains(sid)) return true;
                    i += 3;
                    continue;
                }
                i++;
            }
            return false;
        }
    }
}
