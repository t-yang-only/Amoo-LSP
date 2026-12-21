package com.lead.amoo;

import android.os.Binder;
import android.util.ArraySet;
import android.view.Display;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Runs inside system_server (scope "system").
 * 1) Keeps com.lead.amoo and com.lead.vsui unfrozen in StepOSFreezeHelper.
 * 2) Grants com.lead.amoo virtual-display trust/own-display-group/always-unlocked flags so
 *    amoo-vs* virtual displays have real touch + UiAutomation view trees and stay awake/unlocked
 *    even while physical screen 0 is OFF (StepOS Quantum DECOUPLED + independent PowerGroup).
 */
final class FreezeHook {
    private static final String TAG = "AmooLsp:Freeze";
    private static final String SELF = "com.lead.amoo";
    private static volatile int sUid = -1;
    private static volatile int sUidUi = -1;
    private static volatile int sCalls = 0;

    /** Non-default DisplayGroup / PowerGroup IDs owned by active amoo-vs* virtual displays. */
    private static final Set<Integer> sDecoupledGroups = Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    /** Active amoo-vs* displayIds -> groupId. */
    private static final ConcurrentHashMap<Integer, Integer> sDisplayToGroup = new ConcurrentHashMap<Integer, Integer>();

    private FreezeHook() { }

    static int uidOf() {
        if (sUid < 0) {
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                Object thread = at.getMethod("currentActivityThread").invoke(null);
                android.content.Context ctx = (android.content.Context) at.getMethod("getSystemContext").invoke(thread);
                android.content.pm.ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(SELF, 0);
                if (ai != null && ai.uid > 0) sUid = ai.uid;
            } catch (Throwable t) {
                if (sCalls < 3) XposedBridge.log(TAG + ": uid lookup err " + t);
            }
        }
        return sUid;
    }

    static int uidOfUi() {
        if (sUidUi < 0) {
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                Object thread = at.getMethod("currentActivityThread").invoke(null);
                android.content.Context ctx = (android.content.Context) at.getMethod("getSystemContext").invoke(thread);
                android.content.pm.ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo("com.lead.vsui", 0);
                if (ai != null && ai.uid > 0) sUidUi = ai.uid;
            } catch (Throwable ignore) { }
        }
        return sUidUi;
    }

    static boolean ours(int uid) {
        int m = uidOf();
        if (m > 0 && uid == m) return true;
        int u = uidOfUi();
        return u > 0 && uid == u;
    }

    private static boolean isAmooVsName(Object name) {
        return name instanceof String && ((String) name).startsWith("amoo-vs");
    }

    private static Object getField(Object obj, String fieldName) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void setField(Object obj, String fieldName, Object val) {
        if (obj == null) return;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                f.set(obj, val);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }

    static void install(ClassLoader cl) {
        installFreezeHooks(cl);
        installVirtualDisplayHooks(cl);
    }

    private static void installFreezeHooks(ClassLoader cl) {
        try {
            Class<?> c = Class.forName("com.android.server.am.StepOSFreezeHelper", false, cl);

            Method f = c.getDeclaredMethod("checkFilter", int.class, ArraySet.class, boolean.class);
            f.setAccessible(true);
            XposedBridge.hookMethod(f, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        int uid = ((Integer) param.args[0]).intValue();
                        int mine = uidOf();
                        if (sCalls < 12) {
                            sCalls++;
                            XposedBridge.log(TAG + ": checkFilter uid=" + uid + " mine=" + mine
                                    + " -> " + param.getResult());
                        }
                        if (ours(uid)) {
                            param.setResult(Boolean.TRUE);
                            if (sCalls < 12) XposedBridge.log(TAG + ": forced skip checkFilter uid=" + uid);
                        }
                    } catch (Throwable t) { XposedBridge.log(TAG + ": after err " + t); }
                }
            });

            Method s = c.getDeclaredMethod("skipFreeze", int.class, ArraySet.class);
            s.setAccessible(true);
            XposedBridge.hookMethod(s, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        int uid = ((Integer) param.args[0]).intValue();
                        if (ours(uid)) param.setResult(Boolean.TRUE);
                    } catch (Throwable ignore) { }
                }
            });

            // Thunder ("fast") freeze path used on activity start: true = skip.
            Method tf = c.getDeclaredMethod("checkThunderFreezeFilter", int.class, int[].class);
            tf.setAccessible(true);
            XposedBridge.hookMethod(tf, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        int uid = ((Integer) param.args[0]).intValue();
                        int mine = uidOf();
                        if (sCalls < 20) {
                            sCalls++;
                            XposedBridge.log(TAG + ": checkThunderFreezeFilter uid=" + uid + " mine=" + mine
                                    + " -> " + param.getResult());
                        }
                        if (ours(uid)) {
                            param.setResult(Boolean.TRUE);
                            XposedBridge.log(TAG + ": forced skip thunder uid=" + uid);
                        }
                    } catch (Throwable t) { XposedBridge.log(TAG + ": thunder err " + t); }
                }
            });

            XposedBridge.log(TAG + ": hooked checkFilter+skipFreeze+thunder");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": freeze hook failed " + t);
        }
    }

    private static void installVirtualDisplayHooks(ClassLoader cl) {
        // 1) Allow com.lead.amoo to create trusted / own-display-group / always-unlocked virtual displays
        try {
            Class<?> dms = Class.forName("com.android.server.display.DisplayManagerService", false, cl);
            Method perm = dms.getDeclaredMethod("checkCallingPermission", String.class, String.class);
            perm.setAccessible(true);
            XposedBridge.hookMethod(perm, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        int uid = Binder.getCallingUid();
                        if (!ours(uid)) return;
                        String p = (String) param.args[0];
                        if ("android.permission.ADD_TRUSTED_DISPLAY".equals(p)
                                || "android.permission.ADD_ALWAYS_UNLOCKED_DISPLAY".equals(p)
                                || "android.permission.INTERNAL_SYSTEM_WINDOW".equals(p)) {
                            param.setResult(Boolean.TRUE);
                        }
                    } catch (Throwable ignore) { }
                }
            });
            XposedBridge.log(TAG + ": hooked DMS.checkCallingPermission");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": DMS.checkCallingPermission hook failed " + t);
        }

        // 2) Keep amoo-vs* VirtualDisplayDevice state ON (never blank/pause when screen 0 sleeps)
        try {
            Class<?> vdd = Class.forName("com.android.server.display.VirtualDisplayAdapter$VirtualDisplayDevice", false, cl);
            for (Method m : vdd.getDeclaredMethods()) {
                if (!"requestDisplayStateLocked".equals(m.getName())) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object name = getField(param.thisObject, "mName");
                            if (!isAmooVsName(name)) return;
                            Object st = param.args[0];
                            if (st instanceof Integer && ((Integer) st).intValue() != Display.STATE_ON) {
                                param.args[0] = Integer.valueOf(Display.STATE_ON);
                            }
                        } catch (Throwable ignore) { }
                    }
                });
            }
            XposedBridge.log(TAG + ": hooked VirtualDisplayDevice.requestDisplayStateLocked");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": VirtualDisplayDevice hook failed " + t);
        }

        // 3) Upgrade StepOSVirtualDisplaySession to DECOUPLED_FROM_DEFAULT_DISPLAY (1)
        //    + KEEP_COMPUTE_WHEN_SCREEN_OFF (1) for amoo-vs* displays
        try {
            Class<?> sess = Class.forName("com.android.server.display.StepOSVirtualDisplaySession", false, cl);
            for (Constructor<?> ctor : sess.getDeclaredConstructors()) {
                Class<?>[] pt = ctor.getParameterTypes();
                if (pt.length == 13 && pt[2] == String.class && pt[11] == int.class && pt[12] == int.class) {
                    ctor.setAccessible(true);
                    XposedBridge.hookMethod(ctor, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object dname = param.args[2];
                                Object pkg = param.args[4];
                                if (isAmooVsName(dname) || SELF.equals(pkg)) {
                                    param.args[11] = Integer.valueOf(1); // DECOUPLED_FROM_DEFAULT_DISPLAY
                                    param.args[12] = Integer.valueOf(1); // KEEP_COMPUTE_WHEN_SCREEN_OFF
                                }
                            } catch (Throwable ignore) { }
                        }
                    });
                    XposedBridge.log(TAG + ": hooked StepOSVirtualDisplaySession ctor");
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": StepOSVirtualDisplaySession hook failed " + t);
        }

        // 4) Track non-default display groups for amoo-vs* displays & allow hosting tasks
        try {
            Class<?> ld = Class.forName("com.android.server.display.LogicalDisplay", false, cl);
            for (Method m : ld.getDeclaredMethods()) {
                if ("updateDisplayGroupIdLocked".equals(m.getName()) || "setDisplayGroupIdLocked".equals(m.getName())) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            trackLogicalDisplay(param.thisObject);
                        }
                    });
                }
            }
            Class<?> dms = Class.forName("com.android.server.display.DisplayManagerService", false, cl);
            for (Method m : dms.getDeclaredMethods()) {
                if ("handleLogicalDisplayAddedLocked".equals(m.getName())
                        || "handleLogicalDisplayChangedLocked".equals(m.getName())) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args != null && param.args.length > 0) {
                                trackLogicalDisplay(param.args[0]);
                            }
                        }
                    });
                } else if ("handleLogicalDisplayRemovedLocked".equals(m.getName())) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args == null || param.args.length == 0 || param.args[0] == null) return;
                                Object idObj = getField(param.args[0], "mDisplayId");
                                if (idObj instanceof Integer) {
                                    Integer gid = sDisplayToGroup.remove(idObj);
                                    if (gid != null && !sDisplayToGroup.containsValue(gid)) {
                                        sDecoupledGroups.remove(gid);
                                    }
                                }
                            } catch (Throwable ignore) { }
                        }
                    });
                }
            }
            XposedBridge.log(TAG + ": hooked LogicalDisplay group tracking");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": LogicalDisplay tracking hook failed " + t);
        }

        // 5) Keep amoo-vs* PowerGroups awake when PowerManager sleeps physical screen 0
        try {
            Class<?> pg = Class.forName("com.android.server.power.PowerGroup", false, cl);
            for (Method m : pg.getDeclaredMethods()) {
                String mn = m.getName();
                if (!"sleepLocked".equals(mn) && !"dozeLocked".equals(mn)) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object gidObj = getField(param.thisObject, "mGroupId");
                            if (gidObj instanceof Integer) {
                                int gid = ((Integer) gidObj).intValue();
                                if (gid > 0 && sDecoupledGroups.contains(gidObj)) {
                                    param.setResult(Boolean.FALSE);
                                }
                            }
                        } catch (Throwable ignore) { }
                    }
                });
            }
            XposedBridge.log(TAG + ": hooked PowerGroup sleep/doze shield");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": PowerGroup hook failed " + t);
        }
    }

    private static void trackLogicalDisplay(Object ld) {
        try {
            if (ld == null) return;
            Object dev = getField(ld, "mPrimaryDisplayDevice");
            if (dev == null) return;
            Object name = getField(dev, "mName");
            if (!isAmooVsName(name)) return;
            setField(ld, "mCanHostTasks", Boolean.TRUE);
            Object idObj = getField(ld, "mDisplayId");
            Object gidObj = getField(ld, "mDisplayGroupId");
            if (idObj instanceof Integer && gidObj instanceof Integer) {
                int gid = ((Integer) gidObj).intValue();
                if (gid > 0) {
                    Integer oldGid = sDisplayToGroup.put((Integer) idObj, (Integer) gidObj);
                    sDecoupledGroups.add((Integer) gidObj);
                    if (oldGid != null && !oldGid.equals(gidObj) && !sDisplayToGroup.containsValue(oldGid)) {
                        sDecoupledGroups.remove(oldGid);
                    }
                    XposedBridge.log(TAG + ": decoupled display=" + idObj + " name=" + name + " group=" + gid);
                }
            }
        } catch (Throwable ignore) { }
    }
}
