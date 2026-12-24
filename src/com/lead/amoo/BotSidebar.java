package com.lead.amoo;

import android.content.Context;
import android.view.View;

import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Amoo sidebar「智能体」agent list integration for the Bot chat entry.
 *
 * Amoo 1.0.5/1.0.6 builds the sidebar agent rows via
 *   com.stepos.ailauncher.chat.view.fb#o(List&lt;SidebarSession&gt;, List&lt;SidebarAgent&gt;) -&gt; List&lt;Qa&gt;
 * where the first row is always the primary "Amoo" agent (agentId "agent_bus"). We inject a
 * synthetic Qa row right after it and intercept every interaction on that sentinel:
 *   - SessionCenterView#g0(Qa) / ChatHistoryView#X(ChatHistoryView, Qa) / AgentSpaceController#k2 /
 *     SessionCenterListController#S0: open the native virtual Bot session via BotNativeSession.open
 *     (embedded in Amoo's own ChatActivity/ChatFragment/AgentChatLayout; no standalone Activity jump
 *     and no global model switch). BotChatActivity remains only as an unexposed last-resort fallback.
 *   - view.c#b(Qa) (long-press agent menu), controller.g#a(Qa) (installed-agent binding),
 *     SidebarAgentActionsController#u(...) and ChatHistoryView#i1/M0/P0: no-op for the sentinel
 * so the bot row behaves like a first-class agent entry without touching any real agent.
 *
 * Pure helpers (isSentinelId / shouldShowEntry / entryLabel / insertAfterPrimary) are covered
 * by the offline JVM harness.
 */
final class BotSidebar {
    static final String SENTINEL_ID = "amoo_bot";
    static final String SENTINEL_NAME = "Bot 会话";
    static final String MODULE_PKG = "com.lead.amoo";
    static final String CHAT_ACTIVITY = "com.lead.amoo.BotChatActivity";

    private static volatile boolean installed;
    private static volatile long sSummaryAt;
    private static volatile boolean sSummaryEnabled;
    private static volatile int sSummaryUnread;
    private static volatile String sSummaryChat = "";

    private BotSidebar() { }

    // ---------------------------------------------------------------- pure helpers

    static boolean isSentinelId(String agentId) {
        return agentId != null && SENTINEL_ID.equals(agentId.trim());
    }

    static boolean shouldShowEntry(boolean enabled, int unread) {
        return enabled || unread > 0;
    }

    static String entryLabel(int unread) {
        if (unread <= 0) return SENTINEL_NAME;
        return SENTINEL_NAME + " · " + (unread > 99 ? "99+" : String.valueOf(unread)) + " 条未读";
    }

    /** Inserts the sentinel right after the primary "Amoo" row (index 1), or at 0 when empty. */
    static <T> List<T> insertAfterPrimary(List<T> src, T sentinel) {
        List<T> out = new ArrayList<T>();
        if (src != null && !src.isEmpty()) {
            out.add(src.get(0));
            out.add(sentinel);
            for (int i = 1; i < src.size(); i++) out.add(src.get(i));
        } else {
            out.add(sentinel);
        }
        return out;
    }

    // ---------------------------------------------------------------- hook install

    static void install(ClassLoader cl) {
        if (installed) return;
        installed = true;
        hookFbO(cl);
        hookG0(cl);
        hookHistoryClick(cl);
        hookAgentSpaceClick(cl);
        hookAgentGuards(cl);
    }

    private static Method findMethod(Class<?> c, String name, Class<?>... params) {
        try {
            Method m = c.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static void hookFbO(ClassLoader cl) {
        try {
            Class<?> fb = Class.forName("com.stepos.ailauncher.chat.view.fb", false, cl);
            Method m = findMethod(fb, "o", List.class, List.class);
            if (m == null) return;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.getThrowable() != null) return;
                        Object res = p.getResult();
                        if (!(res instanceof List)) return;
                        List<?> src = (List<?>) res;
                        if (!src.isEmpty() && isSentinelQa(src.get(0))) return; // already injected
                        int unread;
                        boolean enabled;
                        String lastChat;
                        long now = System.currentTimeMillis();
                        if (now - sSummaryAt > 1500L) {
                            JSONObject sum = BotConnector.readBotSummary(Hook.app());
                            sSummaryEnabled = sum.optBoolean("enabled", false)
                                    || Store.bool(Hook.cfg(), Store.K_BOT_ENABLED, false);
                            sSummaryUnread = sum.optInt("unread", 0);
                            sSummaryChat = sum.optString("lastChat", "");
                            sSummaryAt = now;
                        }
                        enabled = sSummaryEnabled;
                        unread = sSummaryUnread;
                        lastChat = sSummaryChat;
                        if (!shouldShowEntry(enabled, unread)) return;
                        Object sentinel = newSentinel(fb.getClassLoader(), entryLabel(unread));
                        if (sentinel == null) return;
                        // Remember which chat to open on tap: newest unread when present, else "" so the
                        // native view picks the newest chat from the store.
                        sTapChatId = (unread > 0 && lastChat != null) ? lastChat : "";
                        // Right after the primary "Amoo" row (index 0), before other agents.
                        List<Object> out = new ArrayList<Object>();
                        if (!src.isEmpty()) out.add(src.get(0));
                        out.add(sentinel);
                        for (int i = 1; i < src.size(); i++) out.add(src.get(i));
                        p.setResult(out);
                    } catch (Throwable t) {
                        Hook.log("BotSidebar.fb.o", t);
                    }
                }
            });
            XposedBridge.log("AmooLsp: botsidebar hooked fb#o");
        } catch (Throwable t) {
            Hook.log("BotSidebar.hookFbO", t);
        }
    }

    private static volatile String sTapChatId = "";

    private static Object newSentinel(ClassLoader cl, String label) {
        try {
            Class<?> qa = Class.forName("com.stepos.ailauncher.chat.view.Qa", false, cl);
            Constructor<?> ctor = qa.getDeclaredConstructor(
                    String.class, String.class, String.class, boolean.class, boolean.class, boolean.class,
                    long.class, boolean.class, Class.forName("com.stepos.ailauncher.contract.model.search.SidebarSession", false, cl),
                    String.class, String.class, String.class, String.class);
            ctor.setAccessible(true);
            long nowSec = System.currentTimeMillis() / 1000L;
            return ctor.newInstance(SENTINEL_ID, "", label == null ? SENTINEL_NAME : label,
                    Boolean.TRUE, Boolean.FALSE, Boolean.FALSE, Long.valueOf(nowSec), Boolean.TRUE,
                    null, SENTINEL_ID, "", "", "");
        } catch (Throwable t) {
            Hook.log("BotSidebar.newSentinel", t);
            return null;
        }
    }

    /** Returns the Qa.agentId() (method a()) or null. */
    private static String qaAgentId(Object qa) {
        if (qa == null) return null;
        try {
            Method a = qa.getClass().getDeclaredMethod("a");
            a.setAccessible(true);
            Object v = a.invoke(qa);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static boolean isSentinelQa(Object qa) {
        return isSentinelId(qaAgentId(qa));
    }

    /** Force the next sidebar refresh to re-read the module store summary. */
    static void invalidateSummary() {
        sSummaryAt = 0L;
    }

    private static void launchBot(Context ctx) {
        if (ctx == null) ctx = Hook.app();
        if (ctx == null) return;
        String cid = sTapChatId;
        BotNativeSession.open(ctx, cid == null ? "" : cid);
        Hook.event("sidebar bot entry -> native virtual session");
    }

    private static Context ctxOf(Object thisObj, Object viewArg) {
        try {
            if (viewArg instanceof View) {
                Context c = ((View) viewArg).getContext();
                if (c != null) return c;
            }
        } catch (Throwable ignore) { }
        try {
            if (thisObj instanceof View) {
                Context c = ((View) thisObj).getContext();
                if (c != null) return c;
            }
        } catch (Throwable ignore) { }
        return Hook.app();
    }

    private static void hookG0(ClassLoader cl) {
        try {
            Class<?> scv = Class.forName("com.stepos.ailauncher.chat.view.SessionCenterView", false, cl);
            Class<?> qa = Class.forName("com.stepos.ailauncher.chat.view.Qa", false, cl);
            Method g0 = findMethod(scv, "g0", qa);
            if (g0 == null) return;
            XposedBridge.hookMethod(g0, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args != null && p.args.length > 0 && isSentinelQa(p.args[0])) {
                            launchBot(ctxOf(p.thisObject, null));
                            p.setResult(null);
                        }
                    } catch (Throwable t) {
                        Hook.log("BotSidebar.g0", t);
                    }
                }
            });
            XposedBridge.log("AmooLsp: botsidebar hooked SessionCenterView#g0");
        } catch (Throwable t) {
            Hook.log("BotSidebar.hookG0", t);
        }
    }

    private static void hookHistoryClick(ClassLoader cl) {
        try {
            Class<?> chv = Class.forName("com.stepos.ailauncher.chat.view.ChatHistoryView", false, cl);
            Class<?> qa = Class.forName("com.stepos.ailauncher.chat.view.Qa", false, cl);
            Method x = findMethod(chv, "X", chv, qa);
            if (x != null) {
                XposedBridge.hookMethod(x, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args != null && p.args.length >= 2 && isSentinelQa(p.args[1])) {
                                launchBot(ctxOf(p.args[0], null));
                                p.setResult(null);
                            }
                        } catch (Throwable t) {
                            Hook.log("BotSidebar.ChatHistoryView.X", t);
                        }
                    }
                });
            }
            // Long-press bind on ChatHistoryView agent rows: sentinel has no action popup.
            Method b0 = findMethod(chv, "B0", View.class, qa);
            if (b0 != null) {
                XposedBridge.hookMethod(b0, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args != null && p.args.length >= 2 && isSentinelQa(p.args[1])) p.setResult(null);
                        } catch (Throwable ignore) { }
                    }
                });
            }
            // Long-press action callbacks on ChatHistoryView: ignore sentinel.
            for (final String name : new String[]{"i1", "M0", "P0"}) {
                Method mm = null;
                if ("i1".equals(name)) {
                    Class<?> aa = Class.forName("com.stepos.ailauncher.chat.view.AgentAction", false, cl);
                    mm = findMethod(chv, name, qa, aa);
                } else {
                    mm = findMethod(chv, name, qa);
                }
                if (mm == null) continue;
                XposedBridge.hookMethod(mm, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args != null && p.args.length > 0 && isSentinelQa(p.args[0])) p.setResult(null);
                        } catch (Throwable ignore) { }
                    }
                });
            }
            XposedBridge.log("AmooLsp: botsidebar hooked ChatHistoryView agent callbacks");
        } catch (Throwable t) {
            Hook.log("BotSidebar.hookHistoryClick", t);
        }
    }

    /**
     * AgentSpaceController (slide-panel sidebar) handles agent clicks via k2(controller, Qa) and
     * its synthetic lambda a(controller, Qa). Also intercept SessionCenterListController#S0(Qa)
     * (the list-row click entry before onAgentClick) so the sentinel always opens BotChatActivity.
     */
    private static void hookAgentSpaceClick(ClassLoader cl) {
        try {
            Class<?> asc = Class.forName("com.stepos.ailauncher.chat.controller.AgentSpaceController", false, cl);
            Class<?> qa = Class.forName("com.stepos.ailauncher.chat.view.Qa", false, cl);
            final Object tUnit = tUnit(cl);
            Method k2 = findMethod(asc, "k2", asc, qa);
            if (k2 != null) {
                XposedBridge.hookMethod(k2, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args != null && p.args.length >= 2 && isSentinelQa(p.args[1])) {
                                launchBot(ctxOf(p.args[0], null));
                                p.setResult(tUnit);
                            }
                        } catch (Throwable t) {
                            Hook.log("BotSidebar.k2", t);
                        }
                    }
                });
            }
            XposedBridge.log("AmooLsp: botsidebar hooked AgentSpaceController#k2");
        } catch (Throwable t) {
            Hook.log("BotSidebar.hookAgentSpaceClick", t);
        }
        try {
            Class<?> sclc = Class.forName("com.stepos.ailauncher.chat.controller.SessionCenterListController", false, cl);
            Class<?> qa = Class.forName("com.stepos.ailauncher.chat.view.Qa", false, cl);
            Method s0 = findMethod(sclc, "S0", qa);
            if (s0 != null) {
                XposedBridge.hookMethod(s0, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args != null && p.args.length >= 1 && isSentinelQa(p.args[0])) {
                                launchBot(Hook.app());
                                p.setResult(null);
                            }
                        } catch (Throwable t) {
                            Hook.log("BotSidebar.S0", t);
                        }
                    }
                });
            }
            XposedBridge.log("AmooLsp: botsidebar hooked SessionCenterListController#S0");
        } catch (Throwable t) {
            Hook.log("BotSidebar.hookAgentSpaceClick.S0", t);
        }
    }

    private static Object tUnit(ClassLoader cl) {
        try {
            Class<?> oc = Class.forName("Oc.t", false, cl);
            java.lang.reflect.Field f = oc.getDeclaredField("a");
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static void hookAgentGuards(ClassLoader cl) {
        try {
            Class<?> qa = Class.forName("com.stepos.ailauncher.chat.view.Qa", false, cl);
            // Long-press action list: sentinel has no uninstall/disconnect actions.
            try {
                Class<?> c = Class.forName("com.stepos.ailauncher.chat.view.c", false, cl);
                Method b = findMethod(c, "b", qa);
                if (b != null) {
                    XposedBridge.hookMethod(b, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                if (p.args != null && p.args.length > 0 && isSentinelQa(p.args[0])) {
                                    p.setResult(Collections.emptyList());
                                }
                            } catch (Throwable ignore) { }
                        }
                    });
                }
            } catch (Throwable ignore) { }
            // Installed-agent binding: never bind the sentinel to a real agent page.
            try {
                Class<?> g = Class.forName("com.stepos.ailauncher.chat.controller.g", false, cl);
                Method a = findMethod(g, "a", qa);
                if (a != null) {
                    XposedBridge.hookMethod(a, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                if (p.args != null && p.args.length > 0 && isSentinelQa(p.args[0])) p.setResult(null);
                            } catch (Throwable ignore) { }
                        }
                    });
                }
            } catch (Throwable ignore) { }
            // Sidebar long-press handler: no popup for sentinel.
            try {
                Class<?> ctl = Class.forName("com.stepos.ailauncher.chat.controller.SidebarAgentActionsController", false, cl);
                Method u = findMethod(ctl, "u", View.class, qa, float.class, float.class);
                if (u != null) {
                    XposedBridge.hookMethod(u, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                if (p.args != null && p.args.length >= 2 && isSentinelQa(p.args[1])) {
                                    p.setResult(Boolean.FALSE);
                                }
                            } catch (Throwable ignore) { }
                        }
                    });
                }
            } catch (Throwable ignore) { }
            XposedBridge.log("AmooLsp: botsidebar agent guards installed");
        } catch (Throwable t) {
            Hook.log("BotSidebar.hookAgentGuards", t);
        }
    }
}
