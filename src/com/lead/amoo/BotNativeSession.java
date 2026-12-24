package com.lead.amoo;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Plan A: native virtual Bot session embedded in Amoo's own session/message layer.
 *
 * Owner decision: Bot is ONLY a convenient remote message channel — never a local command/tool/agent
 * participant, never a standalone Activity jump, and never a global model switch.
 *
 * How it works (evidence: decompiled 1.0.5 / 1.0.6 Amoo chat stack):
 *   1. Entry (sidebar row / input panel) calls {@link #open(Context, String)}, which reuses the live
 *      ChatActivity and invokes ChatActivity.he(SENTINEL_ID, "", "Bot 会话") — the same native
 *      agent-switch entry real agents use. Notification tap / Settings button run in the module
 *      process: they start Amoo's exported TestSpaceDeepLinkActivity trampoline with a one-shot
 *      token (BotLauncher/BotLaunch), and {@link #tryHandleBotLaunch(Activity)} consumes the token via
 *      ConfigProvider and opening ChatActivity with sentinel extras (cold and warm).
 *      It does NOT touch Store.K_MODEL or the third-party ChatGate/RouteThinkGate chain.
 *   2. Session creation for the sentinel is suppressed at SessionHandler.C1 / AgentSession.K0, so no
 *      cloud session or agent conversation is ever created for the virtual Bot session.
 *   3. ChatFragment.Z0 -> AgentChatLayout.n6/o6 resets the native layout and calls handler.C1; we hook
 *      after it to mark the layout as virtual and render bridge messages from ConfigProvider "bot_view".
 *   4. All display callbacks of the chatcore.g interface are gated for virtual layouts unless we are
 *      inside our own render, so the previous real conversation can never leak into the Bot view.
 *   5. Sends: SessionHandler.P5/s1 are intercepted only when the handler's current chatView (B2) is the
 *      virtual layout; the text is routed through ConfigProvider "bot_send" -> bridge /bot/send. No
 *      local model, tool, command or Agent pipeline runs.
 *   6. Receives: module BotConnector notifies content://com.lead.amoo.config on store changes; a
 *      ContentObserver refreshes the virtual layout from ConfigProvider "bot_view".
 *
 * All 1.0.5/1.0.6 differences are resolved by declared signatures (n6 vs o6, md/xd vs nd/yd) with
 * safe degradation to no-op if a method is missing.
 */
final class BotNativeSession {
    private static final String TAG = "AmooBotNative";
    private static final String AMOO_PKG = "com.stepos.ailauncher";
    private static final String CLS_CHAT_ACTIVITY = "com.stepos.ailauncher.chat.activity.ChatActivity";
    private static final String CLS_TRAMPOLINE = "com.stepos.ailauncher.chat.activity.TestSpaceDeepLinkActivity";
    private static final String CLS_SESSION_HANDLER = "com.stepos.agentframework.chatcore.SessionHandler";
    private static final String CLS_AGENT_SESSION = "com.stepos.agentframework.chatcore.session.AgentSession";
    private static final String CLS_SEND_G = "com.stepos.agentframework.chatcore.send.g";
    private static final String CLS_AGENT_CHAT_LAYOUT = "com.stepos.agentframework.chatui.AgentChatLayout";
    private static final String CLS_LAUNCHER_LAYOUT = "com.stepos.ailauncher.chat.view.LauncherChatLayout";
    private static final String CLS_CHAT_FRAGMENT = "com.stepos.ailauncher.chat.fragment.ChatFragment";
    private static final String CLS_UNIFIED_HOST = "com.stepos.ailauncher.chat.view.UnifiedChatHostView";
    private static final String CLS_CHAT_VIEW = "com.stepos.ailauncher.chat.view.ChatView";
    private static final String CLS_G = "com.stepos.agentframework.chatcore.g";
    private static final String CLS_E8_E = "e8.e";
    private static final String CLS_E8_G = "e8.g";
    private static final String CLS_C8_A = "c8.a";
    private static final String CLS_C8_M = "c8.m";
    private static final String CLS_C8_M_I = "c8.m$i";
    private static final String CLS_AGENT_ROLE = "com.stepos.agentframework.chatcore.session.AgentRole";
    private static final String CLS_REPLY_STATUS = "com.stepos.agentframework.chatcore.session.EReplyStatus";
    private static final String CLS_HINT_TYPE = "com.stepos.agentframework.chatcore.session.ChatHintType";
    private static final String CLS_MSG_TYPE = "com.stepos.agentframework.chatcore.session.AgentMessageType";

    private static final String EXTRA_ENTRY = "com.stepos.ailauncher.chat.sheet.ENTRY";
    private static final String EXTRA_SCENE = "com.stepos.ailauncher.chat.sheet.SCENE";
    private static final String EXTRA_NEW_CONVERSATION = "com.stepos.ailauncher.chat.sheet.NEW_CONVERSATION";
    private static final String EXTRA_AGENT_ID = "com.stepos.ailauncher.chat.sheet.AGENT_ID";
    private static final String EXTRA_DEVICE_ID = "com.stepos.ailauncher.chat.sheet.DEVICE_ID";
    private static final String EXTRA_AGENT_DISPLAY_NAME = "com.stepos.ailauncher.chat.sheet.AGENT_DISPLAY_NAME";

    private static volatile boolean installed;
    private static final Object LOCK = new Object();
    private static final WeakHashMap<Object, Boolean> VIRTUAL_LAYOUTS = new WeakHashMap<Object, Boolean>();
    private static final WeakHashMap<Object, String> RENDERED_SIG = new WeakHashMap<Object, String>();
    private static final ThreadLocal<Boolean> RENDERING = new ThreadLocal<Boolean>();
    private static volatile WeakReference<Activity> sLastChatActivity;
    private static volatile String sActiveChat = "";
    private static volatile String sActiveBot = "";
    private static volatile String sActiveTitle = "";
    private static volatile String sLastMarkedRead = "";
    private static volatile Context sAppCtx;
    private static volatile Handler sMainHandler;
    private static volatile boolean sObserverRegistered;
    private static final AtomicBoolean sRefreshInFlight = new AtomicBoolean(false);
    private static final Set<String> SENT_RECENT = new LinkedHashSet<String>();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "amoo-bot-native");
            t.setDaemon(true);
            return t;
        }
    });

    // Cached reflection handles for the Kotlin model classes (resolved lazily from Amoo's classloader).
    private static volatile ClassLoader sModelCl;
    private static volatile Constructor<?> sE8ECtor;
    private static volatile Method sE8EW;
    private static volatile Constructor<?> sE8GCtor;
    private static volatile Constructor<?> sC8ACtor;
    private static volatile Constructor<?> sC8MICtor;
    private static volatile Object sRoleUser;
    private static volatile Object sRoleAssistant;
    private static volatile Object sStatusCompleted;
    private static volatile Object sHintNone;
    private static volatile Object sMsgTypeText;

    private BotNativeSession() { }

    // ---------------------------------------------------------------- hook install

    static void install(ClassLoader cl) {
        if (installed || cl == null) return;
        installed = true;
        try { hookSessionHandler(cl); } catch (Throwable t) { Hook.log(TAG + ".hookSessionHandler", t); }
        try { hookAgentSession(cl); } catch (Throwable t) { Hook.log(TAG + ".hookAgentSession", t); }
        try { hookAgentChatLayout(cl); } catch (Throwable t) { Hook.log(TAG + ".hookAgentChatLayout", t); }
        try { hookChatFragment(cl); } catch (Throwable t) { Hook.log(TAG + ".hookChatFragment", t); }
        try { hookChatView(cl); } catch (Throwable t) { Hook.log(TAG + ".hookChatView", t); }
        try { hookDisplayCallbacks(cl); } catch (Throwable t) { Hook.log(TAG + ".hookDisplayCallbacks", t); }
        try { hookTrampoline(cl); } catch (Throwable t) { Hook.log(TAG + ".hookTrampoline", t); }
        try { ensureObserver(Hook.app()); } catch (Throwable t) { Hook.log(TAG + ".observer", t); }
        try { XposedBridge.log("AmooLsp: bot native session hooks installed"); } catch (Throwable ignore) { }
    }

    private static void hookSessionHandler(ClassLoader cl) throws Throwable {
        final Class<?> sh = Class.forName(CLS_SESSION_HANDLER, false, cl);
        Method c1 = declared(sh, "C1", String.class, String.class);
        if (c1 != null) {
            XposedBridge.hookMethod(c1, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args != null && p.args.length > 0 && p.args[0] instanceof String
                                && BotSidebar.isSentinelId((String) p.args[0])) {
                            p.setResult(null);
                            Hook.event("bot native suppress SessionHandler.C1(" + p.args[0] + ")");
                        }
                    } catch (Throwable t) { Hook.log(TAG + ".C1", t); }
                }
            });
        }
        final Class<?> sendG = Class.forName(CLS_SEND_G, false, cl);
        for (final String name : new String[]{"P5", "s1"}) {
            Method m = declared(sh, name, sendG);
            if (m == null) continue;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 1 || p.args[0] == null) return;
                        if (!isVirtualHandler(p.thisObject)) return;
                        p.setResult(null);
                        onVirtualSend(p.thisObject, p.args[0]);
                    } catch (Throwable t) { Hook.log(TAG + "." + name, t); }
                }
            });
        }
        Method o5 = declared(sh, "O5", sendG);
        if (o5 != null) {
            XposedBridge.hookMethod(o5, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (isVirtualHandler(p.thisObject)) p.setResult(null);
                    } catch (Throwable t) { Hook.log(TAG + ".O5", t); }
                }
            });
        }
        try { XposedBridge.log("AmooLsp: bot native SessionHandler hooks installed"); } catch (Throwable ignore) { }
    }

    private static void hookAgentSession(ClassLoader cl) throws Throwable {
        Class<?> as = Class.forName(CLS_AGENT_SESSION, false, cl);
        Method k0 = declared(as, "K0", String.class, String.class);
        if (k0 == null) return;
        XposedBridge.hookMethod(k0, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    if (p.args != null && p.args.length > 0 && p.args[0] instanceof String
                            && BotSidebar.isSentinelId((String) p.args[0])) {
                        p.setResult(null);
                        Hook.event("bot native suppress AgentSession.K0(" + p.args[0] + ")");
                    }
                } catch (Throwable t) { Hook.log(TAG + ".K0", t); }
            }
        });
    }

    private static void hookAgentChatLayout(ClassLoader cl) throws Throwable {
        Class<?> acl = Class.forName(CLS_AGENT_CHAT_LAYOUT, false, cl);
        // 1.0.5: n6(boolean,String,String); 1.0.6: o6(boolean,String,String) (1.0.6 also has an
        // unrelated no-arg n6(), so only exact parameter types match).
        Method reset = declared(acl, "n6", boolean.class, String.class, String.class);
        if (reset == null) reset = declared(acl, "o6", boolean.class, String.class, String.class);
        if (reset == null) {
            Hook.event("bot native layout reset method not found (n6/o6)");
            return;
        }
        XposedBridge.hookMethod(reset, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try {
                    if (p.getThrowable() != null || p.args == null || p.args.length < 2) return;
                    String agentId = p.args[1] instanceof String ? (String) p.args[1] : null;
                    if (BotSidebar.isSentinelId(agentId)) {
                        markVirtual(p.thisObject);
                        // Amoo clears the chat layout on reset; drop the cached render signature so the
                        // next refresh repopulates it instead of treating the emptied layout as current.
                        if (!isRendering()) {
                            invalidateRendered(p.thisObject);
                            postRefresh(120L);
                        }
                    } else {
                        unmarkVirtual(p.thisObject);
                    }
                } catch (Throwable t) { Hook.log(TAG + ".reset", t); }
            }
        });
    }

    private static void hookChatFragment(ClassLoader cl) throws Throwable {
        final Class<?> cf = Class.forName(CLS_CHAT_FRAGMENT, false, cl);
        final Class<?> uh = Class.forName(CLS_UNIFIED_HOST, false, cl);
        Method z0 = declared(cf, "Z0", cf, uh, String.class, String.class, int.class, String.class);
        if (z0 != null) {
            XposedBridge.hookMethod(z0, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.getThrowable() != null || p.args == null || p.args.length < 4) return;
                        Object host = p.args[1];
                        Object layout = getChatLayout(host);
                        String agentId = p.args[2] instanceof String ? (String) p.args[2] : null;
                        if (!BotSidebar.isSentinelId(agentId)) {
                            unmarkVirtual(layout);
                            return;
                        }
                        if (layout == null) return;
                        markVirtual(layout);
                        // Re-entering the sentinel session (e.g. input-panel entry while already inside
                        // the Bot chat) reuses the layout after Amoo resets it; force a fresh render.
                        invalidateRendered(layout);
                        sLastMarkedRead = "";
                        refreshAsync();
                        Hook.event("bot native Z0 ready agent=" + agentId);
                    } catch (Throwable t) { Hook.log(TAG + ".Z0", t); }
                }
            });
        }
        Method d1 = declared(cf, "d1", String.class, String.class);
        if (d1 != null) {
            XposedBridge.hookMethod(d1, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        String sid = (p.args != null && p.args.length > 0 && p.args[0] instanceof String)
                                ? (String) p.args[0] : "";
                        if (BotNativeModel.isVirtualSessionId(sid)) return;
                        // Only clear the fragment's own layout. A stale real-session d1 from the previous
                        // conversation must not unmark the active virtual layout (that let real messages
                        // bleed into the Bot session).
                        if (BotSidebar.isSentinelId(fragmentAgentId(p.thisObject))) return;
                        unmarkVirtual(fragmentLayout(p.thisObject));
                    } catch (Throwable t) { Hook.log(TAG + ".d1", t); }
                }
            });
        }
    }

    private static void hookChatView(ClassLoader cl) throws Throwable {
        Class<?> cv = Class.forName(CLS_CHAT_VIEW, false, cl);
        Method r1 = declared(cv, "R1", String.class, String.class, boolean.class);
        if (r1 == null) return;
        XposedBridge.hookMethod(r1, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    // R1 calls n6(...) synchronously right after; n6's after-hook re-marks the layout
                    // when the target agent is the sentinel. Only clear this ChatView's own layout here,
                    // never all virtual layouts (another ChatView/page may be the active Bot session).
                    unmarkVirtual(getChatLayout(p.thisObject));
                } catch (Throwable t) { Hook.log(TAG + ".R1", t); }
            }
        });
    }

    /**
     * Gates every chatcore.g display callback on virtual layouts unless we are inside our own render
     * (ThreadLocal RENDERING). This prevents the previously bound real conversation from pushing
     * messages/progress/status into the virtual Bot view.
     */
    private static void hookDisplayCallbacks(ClassLoader cl) throws Throwable {
        Class<?> gIface = Class.forName(CLS_G, false, cl);
        List<Class<?>> impls = new ArrayList<Class<?>>();
        try { impls.add(Class.forName(CLS_AGENT_CHAT_LAYOUT, false, cl)); } catch (Throwable ignore) { }
        try { impls.add(Class.forName(CLS_LAUNCHER_LAYOUT, false, cl)); } catch (Throwable ignore) { }
        Set<Method> hooked = new HashSet<Method>();
        int count = 0;
        for (Method im : gIface.getDeclaredMethods()) {
            if (im.isSynthetic() || Modifier.isStatic(im.getModifiers())) continue;
            if (im.getDeclaringClass() != gIface) continue;
            for (Class<?> impl : impls) {
                Method m = declared(impl, im.getName(), im.getParameterTypes());
                if (m == null || !hooked.add(m)) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (isRendering()) return;
                            if (!isVirtualLayout(p.thisObject)) return;
                            p.setResult(null);
                        } catch (Throwable t) { Hook.log(TAG + ".gate", t); }
                    }
                });
                count++;
            }
        }
        try { XposedBridge.log("AmooLsp: bot native display callbacks gated n=" + count); } catch (Throwable ignore) { }
    }

    // ---------------------------------------------------------------- entry

    /** Opens the native virtual Bot session inside Amoo (reuses a live ChatActivity or starts one with the sentinel). */
    static void open(Context ctx, String chatId) {
        try {
            Context app = ctx != null ? ctx.getApplicationContext() : null;
            if (app == null) app = Hook.app();
            if (app == null) return;
            sAppCtx = app;
            ensureObserver(app);
            String pref = chatId == null ? "" : chatId.trim();
            if (!pref.isEmpty()) sActiveChat = pref;
            BotSidebar.invalidateSummary();
            Activity act = findChatActivity(ctx);
            if (act != null && invokeHe(act)) {
                Hook.event("bot native open via ChatActivity.he chat=" + pref);
                return;
            }
            // Prefer an Activity context (e.g. the trampoline Activity) so the start is a foreground
            // activity launch; fall back to the application context with NEW_TASK.
            Context starter = (ctx instanceof Activity) ? ctx : app;
            if (startChatActivity(starter)) {
                Hook.event("bot native open via ChatActivity intent chat=" + pref);
                return;
            }
            Hook.event("bot native open failed: no native ChatActivity entry");
        } catch (Throwable t) {
            Hook.log(TAG + ".open", t);
        }
    }

    /** Called from Hook's Activity.onResume after-hook. */
    static void onActivityResumed(Activity a) {
        try {
            if (a == null || !isChatActivity(a)) return;
            sLastChatActivity = new WeakReference<Activity>(a);
            Context app = a.getApplicationContext();
            if (app != null) {
                sAppCtx = app;
                ensureObserver(app);
            }
            if (hasVirtualLayout()) refreshAsync();
        } catch (Throwable t) {
            Hook.log(TAG + ".onActivityResumed", t);
        }
    }

    /** Called from Hook's Activity.onPause before-hook so a paused ChatActivity is never treated as visible. */
    static void onActivityPaused(Activity a) {
        try {
            if (a == null) return;
            WeakReference<Activity> ref = sLastChatActivity;
            if (ref != null && ref.get() == a) sLastChatActivity = null;
        } catch (Throwable ignore) { }
    }

    /**
     * Hooks Amoo's exported TestSpaceDeepLinkActivity, used as a no-UI trampoline by the module
     * process (notification tap / Settings button). The original onCreate only acts when a data URI
     * is present; our Intent has no data URI, so even if this hook is absent the activity finishes
     * harmlessly with no side effect.
     */
    private static void hookTrampoline(ClassLoader cl) throws Throwable {
        Class<?> t = Class.forName(CLS_TRAMPOLINE, false, cl);
        Method onCreate = declared(t, "onCreate", Bundle.class);
        if (onCreate == null) {
            Hook.event("bot native trampoline onCreate not found");
            return;
        }
        XposedBridge.hookMethod(onCreate, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    Object thiz = p.thisObject;
                    if (thiz instanceof Activity) tryHandleBotLaunch((Activity) thiz);
                } catch (Throwable t) {
                    Hook.log(TAG + ".trampoline", t);
                }
            }
        });
        try { XposedBridge.log("AmooLsp: bot native trampoline hook installed"); } catch (Throwable ignore) { }
    }

    /**
     * Consumes the one-shot launch token carried by the trampoline Intent (via ConfigProvider, in
     * the module process) and opens the native virtual Bot session. Remote bot text is never part
     * of this Intent; only the token and the sanitized chat_id stored module-side are used.
     */
    static boolean tryHandleBotLaunch(Activity act) {
        if (act == null) return false;
        Intent it = null;
        try { it = act.getIntent(); } catch (Throwable ignore) { }
        if (it == null) return false;
        String action = null;
        try { action = it.getAction(); } catch (Throwable ignore) { }
        if (!BotLaunch.ACTION.equals(action)) return false;
        String token = "";
        try { token = it.getStringExtra(BotLaunch.EXTRA_TOKEN); } catch (Throwable ignore) { }
        if (!BotLaunch.isValidToken(token)) {
            Hook.event("bot native launch ignored: invalid token");
            return false;
        }
        Context app = null;
        try { app = act.getApplicationContext(); } catch (Throwable ignore) { }
        if (app != null) {
            sAppCtx = app;
            ensureObserver(app);
        }
        Bundle res = callProvider(BotLaunch.PROVIDER_METHOD, token, null);
        String js = res == null ? "" : res.getString("json", "");
        JSONObject o = null;
        try { o = new JSONObject(js); } catch (Throwable ignore) { }
        if (o == null || !o.optBoolean("ok", false)) {
            Hook.event("bot native launch rejected token");
            return false;
        }
        String chatId = o.optString("chat_id", "");
        Hook.event("bot native launch consumed chat=" + chatId);
        openFromTrampoline(act, chatId);
        return true;
    }

    /**
     * Notification tap / Settings path: the trampoline Activity is on top and about to finish, so
     * always start ChatActivity with the sentinel launch extras (cold and warm) instead of calling
     * he() on a possibly paused ChatActivity.
     */
    private static void openFromTrampoline(Activity act, String chatId) {
        if (act == null) return;
        try {
            Context app = act.getApplicationContext();
            if (app == null) app = Hook.app();
            if (app != null) {
                sAppCtx = app;
                ensureObserver(app);
            }
            String pref = chatId == null ? "" : chatId.trim();
            if (!pref.isEmpty()) sActiveChat = pref;
            BotSidebar.invalidateSummary();
            if (startChatActivity(act)) {
                Hook.event("bot native trampoline open via ChatActivity intent chat=" + pref);
            } else {
                Hook.event("bot native trampoline open failed");
            }
        } catch (Throwable t) {
            Hook.log(TAG + ".openFromTrampoline", t);
        }
    }

    private static Activity findChatActivity(Context ctx) {
        try {
            Context c = ctx;
            for (int i = 0; i < 8 && c != null; i++) {
                if (c instanceof Activity) {
                    Activity a = (Activity) c;
                    if (isChatActivity(a) && !isDead(a)) return a;
                    break;
                }
                if (c instanceof ContextWrapper) c = ((ContextWrapper) c).getBaseContext();
                else break;
            }
        } catch (Throwable ignore) { }
        try {
            WeakReference<Activity> ref = sLastChatActivity;
            Activity a = ref == null ? null : ref.get();
            if (a != null && isChatActivity(a) && !isDead(a)) return a;
        } catch (Throwable ignore) { }
        return null;
    }

    private static boolean isDead(Activity a) {
        try {
            if (a.isFinishing()) return true;
            if (android.os.Build.VERSION.SDK_INT >= 17 && a.isDestroyed()) return true;
        } catch (Throwable ignore) { }
        return false;
    }

    private static boolean isChatActivity(Activity a) {
        if (a == null) return false;
        Class<?> c = a.getClass();
        while (c != null) {
            if (CLS_CHAT_ACTIVITY.equals(c.getName())) return true;
            c = c.getSuperclass();
        }
        return false;
    }

    private static boolean invokeHe(Activity act) {
        try {
            Method j8 = findMethodUp(act.getClass(), "J8");
            if (j8 != null) {
                Object ok = j8.invoke(act);
                if (Boolean.FALSE.equals(ok)) return false;
            }
            Method m = findMethodUp(act.getClass(), "he", String.class, String.class, String.class);
            if (m == null) return false;
            m.invoke(act, BotSidebar.SENTINEL_ID, "", BotSidebar.SENTINEL_NAME);
            return true;
        } catch (Throwable t) {
            Hook.log(TAG + ".invokeHe", t);
            return false;
        }
    }

    private static boolean startChatActivity(Context starter) {
        if (tryStartChatActivity(starter)) return true;
        Context app = sAppCtx != null ? sAppCtx : Hook.app();
        if (app != null && app != starter) return tryStartChatActivity(app);
        return false;
    }

    private static boolean tryStartChatActivity(Context starter) {
        if (starter == null) return false;
        try {
            Intent it = new Intent();
            it.setClassName(AMOO_PKG, CLS_CHAT_ACTIVITY);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            it.putExtra(EXTRA_ENTRY, "chat");
            it.putExtra(EXTRA_SCENE, "board");
            it.putExtra(EXTRA_NEW_CONVERSATION, false);
            it.putExtra(EXTRA_AGENT_ID, BotSidebar.SENTINEL_ID);
            it.putExtra(EXTRA_DEVICE_ID, "");
            it.putExtra(EXTRA_AGENT_DISPLAY_NAME, BotSidebar.SENTINEL_NAME);
            starter.startActivity(it);
            return true;
        } catch (Throwable t) {
            Hook.log(TAG + ".startChatActivity", t);
            return false;
        }
    }

    // ---------------------------------------------------------------- refresh / render

    private static void ensureObserver(Context ctx) {
        if (sObserverRegistered || ctx == null) return;
        synchronized (LOCK) {
            if (sObserverRegistered) return;
            try {
                ctx.getContentResolver().registerContentObserver(Uri.parse(Store.URI), true,
                        new ContentObserver(mainHandler()) {
                            @Override public void onChange(boolean selfChange) {
                                try {
                                    BotSidebar.invalidateSummary();
                                    if (hasVirtualLayout()) refreshAsync();
                                } catch (Throwable ignore) { }
                            }
                        });
                sObserverRegistered = true;
            } catch (Throwable t) {
                Hook.log(TAG + ".ensureObserver", t);
            }
        }
    }

    private static Handler mainHandler() {
        Handler h = sMainHandler;
        if (h == null) {
            synchronized (LOCK) {
                if (sMainHandler == null) sMainHandler = new Handler(Looper.getMainLooper());
                h = sMainHandler;
            }
        }
        return h;
    }

    private static void postRefresh(long delayMs) {
        try {
            mainHandler().postDelayed(new Runnable() {
                @Override public void run() { refreshAsync(); }
            }, delayMs);
        } catch (Throwable ignore) { }
    }

    private static void refreshAsync() {
        if (!hasVirtualLayout()) return;
        if (!sRefreshInFlight.compareAndSet(false, true)) return;
        EXEC.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject view = fetchView(sActiveChat);
                    if (view != null) {
                        mainHandler().post(new Runnable() {
                            @Override public void run() { applyViewToAll(view); }
                        });
                    }
                } catch (Throwable t) {
                    Hook.log(TAG + ".refresh", t);
                } finally {
                    sRefreshInFlight.set(false);
                }
            }
        });
    }

    private static JSONObject fetchView(String preferred) {
        try {
            Bundle b = callProvider("bot_view", preferred == null ? "" : preferred, null);
            if (b == null) return null;
            String js = b.getString("json", "");
            if (js == null || js.trim().isEmpty()) return null;
            return new JSONObject(js);
        } catch (Throwable t) {
            Hook.log(TAG + ".fetchView", t);
            return null;
        }
    }

    private static Bundle callProvider(String method, String arg, Bundle extras) {
        Context app = sAppCtx != null ? sAppCtx : Hook.app();
        if (app == null) return null;
        try {
            return app.getContentResolver().call(Uri.parse(Store.URI), method, arg, extras);
        } catch (Throwable t) {
            Hook.log(TAG + ".provider." + method, t);
            return null;
        }
    }

    private static void applyViewToAll(JSONObject view) {
        List<Object> layouts = new ArrayList<Object>();
        synchronized (LOCK) {
            for (Object k : VIRTUAL_LAYOUTS.keySet()) if (k != null) layouts.add(k);
        }
        for (int i = 0; i < layouts.size(); i++) {
            try {
                applyView(layouts.get(i), view);
            } catch (Throwable t) {
                Hook.log(TAG + ".applyView", t);
            }
        }
    }

    private static void applyView(Object layout, JSONObject view) {
        if (layout == null || view == null || !isVirtualLayout(layout)) return;
        String chatId = view.optString("activeChat", "");
        String bot = view.optString("activeBot", "");
        String title = view.optString("activeTitle", "");
        sActiveChat = chatId;
        sActiveBot = bot;
        sActiveTitle = title;
        String sig = BotNativeModel.signature(view);
        String old;
        synchronized (LOCK) { old = RENDERED_SIG.get(layout); }
        boolean attached = isAttached(layout);
        if (sig.equals(old) && attached) {
            maybeMarkRead(chatId, view.optInt("unread", 0), sig);
            return;
        }
        if (!attached) {
            postRefresh(200L);
            return;
        }
        JSONArray rows = BotNativeModel.rowsFromView(view);
        try {
            ensureModelClasses(layout.getClass().getClassLoader());
            Object sessionTitle = buildSessionTitle(chatId, bot, title);
            List<Object> msgs = buildMessages(chatId, bot, rows);
            RENDERING.set(Boolean.TRUE);
            try {
                resetLayoutForVirtual(layout);
                if (sessionTitle != null) invokeU(layout, sessionTitle, msgs);
                else invokeSetMessages(layout, msgs);
                blockHistoryPaging(layout);
            } finally {
                RENDERING.remove();
            }
            synchronized (LOCK) { RENDERED_SIG.put(layout, sig); }
            Hook.event("bot native render chat=" + chatId + " msgs=" + msgs.size());
            maybeMarkRead(chatId, view.optInt("unread", 0), sig);
        } catch (Throwable t) {
            Hook.log(TAG + ".applyView.render", t);
        }
    }

    private static boolean isAttached(Object layout) {
        try {
            if (layout instanceof View) return ((View) layout).isAttachedToWindow();
        } catch (Throwable ignore) { }
        return true;
    }

    private static void resetLayoutForVirtual(Object layout) {
        Class<?> c = layout.getClass();
        // 1.0.5: md() = switch-guard reset, xd() = history reset (yd() is scroll-listener setup).
        // 1.0.6: nd() = switch-guard reset, yd() = history reset (zd() is scroll-listener setup).
        if (findMethodUp(c, "xd") != null) {
            invokeNoArg(layout, "md");
            invokeNoArg(layout, "xd");
        } else if (findMethodUp(c, "zd") != null) {
            invokeNoArg(layout, "nd");
            invokeNoArg(layout, "yd");
        } else {
            invokeNoArg(layout, "md");
            invokeNoArg(layout, "xd");
            invokeNoArg(layout, "nd");
            invokeNoArg(layout, "yd");
        }
        try {
            Method ign = findMethodUp(c, "setIgnoreEmptySetMessages", boolean.class);
            if (ign != null) ign.invoke(layout, Boolean.FALSE);
        } catch (Throwable ignore) { }
    }

    private static void invokeNoArg(Object o, String name) {
        try {
            Method m = findMethodUp(o.getClass(), name);
            if (m != null) m.invoke(o);
        } catch (Throwable t) {
            Hook.log(TAG + ".invokeNoArg." + name, t);
        }
    }

    private static void invokeU(Object layout, Object sessionTitle, List<Object> msgs) throws Exception {
        Method m = findMethodUp(layout.getClass(), "U", sessionTitle.getClass(), List.class);
        if (m == null) {
            invokeSetMessages(layout, msgs);
            return;
        }
        m.invoke(layout, sessionTitle, msgs);
    }

    private static void invokeSetMessages(Object layout, List<Object> msgs) throws Exception {
        Method m = findMethodUp(layout.getClass(), "setMessages", List.class);
        if (m == null) throw new NoSuchMethodException("setMessages");
        m.invoke(layout, msgs);
    }

    private static void invalidateRendered() {
        synchronized (LOCK) { RENDERED_SIG.clear(); }
    }

    private static void invalidateRendered(Object layout) {
        if (layout == null) return;
        synchronized (LOCK) { RENDERED_SIG.remove(layout); }
    }

    private static void maybeMarkRead(final String chatId, int unread, String sig) {
        if (chatId == null || chatId.isEmpty() || unread <= 0) return;
        String key = chatId + "|" + sig + "|" + unread;
        if (key.equals(sLastMarkedRead)) return;
        sLastMarkedRead = key;
        EXEC.execute(new Runnable() {
            @Override public void run() {
                try {
                    callProvider("bot_mark_read", chatId, null);
                    BotSidebar.invalidateSummary();
                } catch (Throwable t) { Hook.log(TAG + ".markRead", t); }
            }
        });
    }

    // ---------------------------------------------------------------- send interception

    private static boolean isVirtualHandler(Object handler) {
        if (handler == null) return false;
        try {
            Method b2 = findMethodUp(handler.getClass(), "B2");
            if (b2 != null) {
                Object layout = b2.invoke(handler);
                if (layout != null) return isVirtualLayout(layout);
            }
        } catch (Throwable t) { Hook.log(TAG + ".isVirtualHandler", t); }
        return false;
    }

    private static boolean claimSend(String msgId, String text) {
        if (msgId == null || msgId.trim().isEmpty()) return true;
        String key = msgId.trim() + "|" + (text == null ? "" : text.trim());
        synchronized (LOCK) {
            if (!SENT_RECENT.add(key)) return false;
            while (SENT_RECENT.size() > 100) {
                Iterator<String> it = SENT_RECENT.iterator();
                if (it.hasNext()) { it.next(); it.remove(); }
            }
            return true;
        }
    }

    private static void onVirtualSend(Object handler, Object sendCtx) {
        try {
            String text = invokeString(sendCtx, "j");
            Object ids = invokeObj(sendCtx, "e");
            String msgId = ids == null ? "" : invokeString(ids, "c");
            if (!BotNativeModel.shouldRouteSend(true, text)) {
                Hook.event("bot native send ignored: empty text");
                return;
            }
            if (!claimSend(msgId, text)) {
                Hook.event("bot native send deduped msg=" + msgId);
                return;
            }
            final String fText = text;
            EXEC.execute(new Runnable() {
                @Override public void run() {
                    try {
                        JSONObject view = fetchView(sActiveChat);
                        String chatId = BotNativeModel.sendChatId(view, sActiveChat);
                        String bot = BotNativeModel.sendBotFor(view, chatId);
                        if (chatId == null || chatId.isEmpty()) {
                            Hook.event("bot native send dropped: no active chat");
                            return;
                        }
                        Bundle extras = new Bundle();
                        extras.putString("bot", bot == null ? "" : bot);
                        extras.putString("text", fText);
                        extras.putString("reply_to", "");
                        Bundle res = callProvider("bot_send", chatId, extras);
                        String js = res == null ? "" : res.getString("json", "");
                        boolean ok = false;
                        try { ok = new JSONObject(js).optBoolean("ok", false); } catch (Throwable ignore) { }
                        Hook.event("bot native send " + (ok ? "ok" : "fail") + " chat=" + chatId + " len=" + fText.length());
                        if (!ok) invalidateRendered();
                        refreshAsync();
                    } catch (Throwable t) {
                        Hook.log(TAG + ".send", t);
                    }
                }
            });
        } catch (Throwable t) {
            Hook.log(TAG + ".onVirtualSend", t);
        }
    }

    private static Object invokeObj(Object o, String name) {
        if (o == null) return null;
        try {
            Method m = findMethodUp(o.getClass(), name);
            if (m == null) return null;
            return m.invoke(o);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static String invokeString(Object o, String name) {
        Object v = invokeObj(o, name);
        return v instanceof String ? (String) v : "";
    }

    // ---------------------------------------------------------------- model construction (e8.e / e8.g / c8.a / c8.m$i)

    private static void ensureModelClasses(ClassLoader cl) throws Throwable {
        if (sE8ECtor != null && sModelCl == cl) return;
        synchronized (LOCK) {
            if (sE8ECtor != null && sModelCl == cl) return;
            Class<?> agentRole = Class.forName(CLS_AGENT_ROLE, false, cl);
            Class<?> replyStatus = Class.forName(CLS_REPLY_STATUS, false, cl);
            Class<?> hintType = Class.forName(CLS_HINT_TYPE, false, cl);
            Class<?> msgType = Class.forName(CLS_MSG_TYPE, false, cl);
            Class<?> e8e = Class.forName(CLS_E8_E, false, cl);
            Constructor<?> ec = e8e.getDeclaredConstructor(
                    String.class, String.class, String.class, long.class, agentRole, String.class,
                    int.class, int.class, String.class, String.class, String.class, replyStatus,
                    int.class, String.class, List.class, hintType, boolean.class, String.class,
                    List.class, String.class, int.class, List.class, String.class, String.class);
            ec.setAccessible(true);
            Method w = e8e.getDeclaredMethod("W", List.class);
            w.setAccessible(true);
            Class<?> e8g = Class.forName(CLS_E8_G, false, cl);
            Constructor<?> gc = e8g.getDeclaredConstructor(
                    int.class, String.class, String.class, String.class, String.class,
                    long.class, long.class, long.class, boolean.class, int.class, boolean.class,
                    int.class, int.class, String.class, String.class, String.class, int.class, String.class);
            gc.setAccessible(true);
            Class<?> c8m = Class.forName(CLS_C8_M, false, cl);
            Class<?> c8a = Class.forName(CLS_C8_A, false, cl);
            Constructor<?> ac = c8a.getDeclaredConstructor(msgType, String.class, c8m, List.class, boolean.class, boolean.class);
            ac.setAccessible(true);
            Class<?> c8mi = Class.forName(CLS_C8_M_I, false, cl);
            Constructor<?> mc = c8mi.getDeclaredConstructor(String.class, String.class);
            mc.setAccessible(true);
            sRoleUser = enumConst(agentRole, "USER");
            sRoleAssistant = enumConst(agentRole, "ASSISTANT");
            sStatusCompleted = enumConst(replyStatus, "COMPLETED");
            sHintNone = enumConst(hintType, "NONE");
            sMsgTypeText = enumConst(msgType, "TEXT");
            sE8GCtor = gc;
            sC8ACtor = ac;
            sC8MICtor = mc;
            sE8EW = w;
            sE8ECtor = ec;
            sModelCl = cl;
        }
    }

    private static Object enumConst(Class<?> c, String name) throws Throwable {
        Object[] vals = c.getEnumConstants();
        if (vals != null) {
            for (Object o : vals) {
                if (o instanceof Enum && name.equals(((Enum<?>) o).name())) return o;
            }
        }
        throw new NoSuchFieldException(c.getName() + "." + name);
    }

    private static Object buildSessionTitle(String chatId, String bot, String title) throws Throwable {
        long now = System.currentTimeMillis();
        String sid = BotNativeModel.sessionId(bot, chatId);
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) t = BotSidebar.SENTINEL_NAME;
        return sE8GCtor.newInstance(
                Integer.valueOf(0), sid, t, BotSidebar.SENTINEL_ID, "",
                Long.valueOf(now), Long.valueOf(now), Long.valueOf(now),
                Boolean.FALSE, Integer.valueOf(0), Boolean.FALSE,
                Integer.valueOf(0), Integer.valueOf(0),
                "", "", "", Integer.valueOf(0), "");
    }

    private static List<Object> buildMessages(String chatId, String bot, JSONArray rows) throws Throwable {
        String sid = BotNativeModel.sessionId(bot, chatId);
        long now = System.currentTimeMillis();
        List<Object> out = new ArrayList<Object>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null) continue;
            String id = BotNativeModel.messageId(r, i);
            String roleName = r.optString("role", BotNativeModel.ROLE_USER);
            Object role = BotNativeModel.ROLE_ASSISTANT.equals(roleName) ? sRoleAssistant : sRoleUser;
            String text = r.optString("text", "");
            long tsMs = BotNativeModel.timeMs(r.optLong("ts", 0L), now);
            Object content = sC8MICtor.newInstance(text == null ? "" : text, null);
            Object c8a = sC8ACtor.newInstance(sMsgTypeText, "", content, null, Boolean.FALSE, Boolean.FALSE);
            List<Object> parts = new ArrayList<Object>();
            parts.add(c8a);
            Object e = sE8ECtor.newInstance(
                    id, sid, BotSidebar.SENTINEL_ID, Long.valueOf(tsMs), role, "",
                    Integer.valueOf(0), Integer.valueOf(0), "", "", "", sStatusCompleted,
                    Integer.valueOf(0), "", null, sHintNone, Boolean.FALSE, null, null,
                    "", Integer.valueOf(0), null, "", "");
            sE8EW.invoke(e, parts);
            out.add(e);
        }
        return out;
    }

    // ---------------------------------------------------------------- virtual layout registry

    private static void markVirtual(Object layout) {
        if (layout == null) return;
        synchronized (LOCK) { VIRTUAL_LAYOUTS.put(layout, Boolean.TRUE); }
    }

    private static void unmarkVirtual(Object layout) {
        if (layout == null) return;
        synchronized (LOCK) {
            VIRTUAL_LAYOUTS.remove(layout);
            RENDERED_SIG.remove(layout);
        }
    }

    private static boolean isVirtualLayout(Object layout) {
        if (layout == null) return false;
        synchronized (LOCK) { return VIRTUAL_LAYOUTS.containsKey(layout); }
    }

    private static boolean hasVirtualLayout() {
        synchronized (LOCK) {
            for (Object k : VIRTUAL_LAYOUTS.keySet()) if (k != null) return true;
        }
        return false;
    }

    private static boolean isRendering() {
        Boolean b = RENDERING.get();
        return b != null && b.booleanValue();
    }

    // ---------------------------------------------------------------- reflection helpers

    private static Method declared(Class<?> c, String name, Class<?>... params) {
        try {
            Method m = c.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static Method findMethodUp(Class<?> c, String name, Class<?>... params) {
        Class<?> cur = c;
        while (cur != null) {
            Method m = declared(cur, name, params);
            if (m != null) return m;
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Object getChatLayout(Object host) {
        if (host == null) return null;
        try {
            Method m = findMethodUp(host.getClass(), "getChatLayout");
            return m == null ? null : m.invoke(host);
        } catch (Throwable ignore) {
            return null;
        }
    }

    /** ChatFragment.host (UnifiedChatHostView) — resolved reflectively; null when absent. */
    private static Object fragmentHost(Object fragment) {
        return readField(fragment, "host");
    }

    private static Object fragmentLayout(Object fragment) {
        return getChatLayout(fragmentHost(fragment));
    }

    private static String fragmentAgentId(Object fragment) {
        Object v = readField(fragment, "currentAgentId");
        return v instanceof String ? (String) v : null;
    }

    /**
     * setMessages() calls H6() which posts a history paging load against the layout's real
     * SessionHandler; the callback (e8) later appends the previous real conversation's messages
     * via adapter.E, bleeding into the virtual Bot view. Mark the virtual layout as the last page
     * and bump the paging generation so pending/future history loads are skipped.
     */
    private static void blockHistoryPaging(Object layout) {
        if (layout == null) return;
        try { writeField(layout, "isLastPage", Boolean.TRUE); } catch (Throwable ignore) { }
        try { writeField(layout, "isLoadingMore", Boolean.FALSE); } catch (Throwable ignore) { }
        try {
            Object gen = readField(layout, "historyPagingGeneration");
            if (gen instanceof Long) writeField(layout, "historyPagingGeneration", Long.valueOf(((Long) gen).longValue() + 1L));
            else if (gen instanceof Integer) writeField(layout, "historyPagingGeneration", Integer.valueOf(((Integer) gen).intValue() + 1));
        } catch (Throwable ignore) { }
    }

    private static boolean writeField(Object target, String name, Object value) {
        if (target == null) return false;
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return true;
            } catch (NoSuchFieldException ignore) {
                c = c.getSuperclass();
            } catch (Throwable ignore) {
                return false;
            }
        }
        return false;
    }

    private static Object readField(Object target, String name) {
        if (target == null) return null;
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignore) {
                c = c.getSuperclass();
            } catch (Throwable ignore) {
                return null;
            }
        }
        return null;
    }
}
