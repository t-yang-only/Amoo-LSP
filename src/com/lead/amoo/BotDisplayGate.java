package com.lead.amoo;

import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Display-side gate that keeps wire-only prompt injections invisible in Amoo's chat UI.
 *
 * Root cause: RouteThinkGate augments the outbound official-auto user text (capability guide,
 * &lt;amoo_kb_bootstrap&gt;, &lt;amoo_context_handoff&gt;, turn hints) via Message.copy$default so the
 * local optimistic bubble is never modified. The cloud echoes that augmented text back in
 * chat.history and live session.message events; Amoo parses the echoed content into Qa.Q
 * (history) / Message (live) / c8.a + c8.m$i text parts (UI model) and renders the raw
 * &lt;amoo_*&gt; blocks in the user bubble.
 *
 * Fix: strip injected blocks at every model boundary where the echoed text can enter the UI:
 *   - com.stepos.agentframework.adapter.agentbus.L#o(Map)  (1.0.5) / M#o(Map) (1.0.6): Qa.Q content
 *   - AgentBusChannelOpsKt#u0(Map): Qa.Q returned from a raw message map
 *   - W7.b#c(W7.a, String, String): history row builder (input W7.a content + output c8.m$i parts)
 *   - ClawChannelAgentBusBinding#F(JSONObject): live event Message
 *   - agentbus.w (1.0.5) / agentbus.x (1.0.6) Message -> Qa.t mappers (any method taking Message)
 *   - AgentBusCoreAgentClient#O2 / #P1(String, Message) live ingress
 *   - AgentMessageJson decode/encode (persisted history c8.a)
 *   - c8.m$i#n/#m, c8.m#h/#j, c8.a#d getters: final display safety net (legacy persisted rows)
 * The injected text itself stays on the wire so the cloud model still discovers the local tools.
 */
final class BotDisplayGate {
    private static final String C_MSG = "com.stepos.agentbus.generated.Message";

    private static volatile boolean installed;
    private static final java.util.concurrent.atomic.AtomicInteger LOGN = new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile Method sMsgGetContent;
    private static volatile Method sMsgCopyDefault;

    private BotDisplayGate() { }

    static void install(ClassLoader cl) {
        if (installed) return;
        installed = true;
        hookHistoryParsers(cl);
        hookChannelOps(cl);
        hookHistoryRowBuilder(cl);
        hookLiveEventParser(cl);
        hookLiveMessageMappers(cl);
        hookLiveClientIngress(cl);
        hookAgentMessageJson(cl);
        hookDisplayGetters(cl);
    }

    /** Dedicated counter (independent of Hook.event's 40-line cap) so gate hits are always visible in LSPosed logs. */
    private static void ev(String m) {
        try {
            if (LOGN.getAndIncrement() < 40) XposedBridge.log("AmooLsp: " + m);
        } catch (Throwable ignore) { }
    }

    private static Method declared(Class<?> c, String name, Class<?>... params) {
        try {
            Method m = c.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static boolean isQaQ(Object o) {
        return o != null && "Qa.Q".equals(o.getClass().getName());
    }

    // ---------------------------------------------------------------- Qa.Q sanitize

    private static String qaQContent(Object q) {
        try {
            Method d = declared(q.getClass(), "d");
            Object v = d == null ? null : d.invoke(q);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static Object sanitizeQaQ(Object q) {
        if (!isQaQ(q)) return q;
        String content = qaQContent(q);
        if (!BotText.hasInjected(content)) return q;
        String clean = BotText.stripInjected(content);
        try {
            Class<?> qc = q.getClass();
            Method b = null;
            for (Method m : qc.getDeclaredMethods()) {
                if (!"b".equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                // Qa.Q.b(q, id, role, content, time(long), runId, serverMessageId, toolCalls, stopReason, a2uiCards, mask, marker)
                if (pt.length == 12 && pt[0] == qc && pt[3] == String.class) {
                    m.setAccessible(true);
                    b = m;
                    break;
                }
            }
            if (b == null) return q;
            // mask 507 (0x1FB): keep every field except content (bit 4 = 0).
            Object copy = b.invoke(null, q, null, null, clean, Long.valueOf(0L), null, null, null, null, null,
                    Integer.valueOf(507), null);
            if (copy != null) {
                ev("display gate: stripped injected blocks from history Qa.Q");
                return copy;
            }
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.sanitizeQaQ", t);
        }
        return q;
    }

    // ---------------------------------------------------------------- history parser (L/M#o)

    private static void hookHistoryParsers(ClassLoader cl) {
        for (final String cn : new String[]{"com.stepos.agentframework.adapter.agentbus.L",
                "com.stepos.agentframework.adapter.agentbus.M"}) {
            try {
                Class<?> c = Class.forName(cn, false, cl);
                Method m = declared(c, "o", Map.class);
                if (m == null || !"Qa.Q".equals(m.getReturnType().getName())) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (p.getThrowable() != null) return;
                            Object r = p.getResult();
                            Object clean = sanitizeQaQ(r);
                            if (clean != r) p.setResult(clean);
                        } catch (Throwable t) {
                            Hook.log("BotDisplayGate.history." + cn, t);
                        }
                    }
                });
                XposedBridge.log("AmooLsp: displaygate hooked " + cn + "#o");
            } catch (Throwable t) {
                Hook.log("BotDisplayGate.hookHistoryParsers " + cn, t);
            }
        }
    }

    private static void hookChannelOps(ClassLoader cl) {
        try {
            Class<?> c = Class.forName("com.stepos.agentframework.adapter.agentbus.AgentBusChannelOpsKt", false, cl);
            Method m = declared(c, "u0", Map.class);
            if (m == null || !"Qa.Q".equals(m.getReturnType().getName())) return;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.getThrowable() != null) return;
                        Object r = p.getResult();
                        Object clean = sanitizeQaQ(r);
                        if (clean != r) p.setResult(clean);
                    } catch (Throwable t) {
                        Hook.log("BotDisplayGate.u0", t);
                    }
                }
            });
            XposedBridge.log("AmooLsp: displaygate hooked AgentBusChannelOpsKt#u0");
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.hookChannelOps", t);
        }
    }

    // ---------------------------------------------------------------- history row builder (W7.b#c)

    private static void hookHistoryRowBuilder(ClassLoader cl) {
        try {
            final Class<?> w7a = Class.forName("W7.a", false, cl);
            Class<?> w7b = Class.forName("W7.b", false, cl);
            Method c = declared(w7b, "c", w7a, String.class, String.class);
            if (c == null) return;
            final Method gb = declared(w7a, "b");
            final Method gc = declared(w7a, "c");
            final Method gd = declared(w7a, "d");
            final Method ge = declared(w7a, "e");
            final Method gf = declared(w7a, "f");
            final Method gg = declared(w7a, "g");
            final Method gh = declared(w7a, "h");
            final Method ga = declared(w7a, "a");
            final Method gi = declared(w7a, "i");
            final Constructor<?> ctor = w7a.getDeclaredConstructor(String.class, String.class, String.class,
                    Long.class, String.class, String.class, List.class, String.class, List.class);
            ctor.setAccessible(true);
            XposedBridge.hookMethod(c, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 1 || p.args[0] == null || gb == null) return;
                        Object contentObj = gb.invoke(p.args[0]);
                        if (!(contentObj instanceof String) || !BotText.hasInjected((String) contentObj)) return;
                        String clean = BotText.stripInjected((String) contentObj);
                        // W7.a(id, role, content, time, runId, serverMessageId, toolCalls, stopReason, a2uiCards)
                        Object rebuilt = ctor.newInstance(
                                gc.invoke(p.args[0]), gd.invoke(p.args[0]), clean, gh.invoke(p.args[0]),
                                ge.invoke(p.args[0]), gf.invoke(p.args[0]), gi.invoke(p.args[0]),
                                gg.invoke(p.args[0]), ga.invoke(p.args[0]));
                        p.args[0] = rebuilt;
                        ev("display gate: stripped injected blocks from history W7.a");
                    } catch (Throwable t) {
                        Hook.log("BotDisplayGate.W7.b.c", t);
                    }
                }

                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.getThrowable() != null) return;
                        Object res = p.getResult();
                        if (res instanceof List) sanitizeE8List((List<?>) res);
                    } catch (Throwable t) {
                        Hook.log("BotDisplayGate.W7.b.c.after", t);
                    }
                }
            });
            XposedBridge.log("AmooLsp: displaygate hooked W7.b#c");
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.hookHistoryRowBuilder", t);
        }
    }

    /** Sanitizes c8.a text parts (c8.m$i text / streamChunk) and deepThinkText in place. */
    private static void sanitizeE8List(List<?> rows) {
        if (rows == null) return;
        for (int i = 0; i < rows.size(); i++) {
            Object e8e = rows.get(i);
            if (e8e == null) continue;
            try {
                Method n = declared(e8e.getClass(), "n");
                Object parts = n == null ? null : n.invoke(e8e);
                if (parts instanceof List) {
                    for (Object part : (List<?>) parts) sanitizeC8a(part);
                }
            } catch (Throwable ignore) { }
        }
    }

    private static void sanitizeC8a(Object part) {
        if (part == null) return;
        try {
            Method cm = declared(part.getClass(), "c");
            Object content = cm == null ? null : cm.invoke(part);
            if (content != null && "c8.m$i".equals(content.getClass().getName())) {
                sanitizeMi(content);
            }
        } catch (Throwable ignore) { }
        try {
            Method dd = declared(part.getClass(), "d");
            Object dt = dd == null ? null : dd.invoke(part);
            if (dt instanceof String && BotText.hasInjected((String) dt)) {
                Method j = declared(part.getClass(), "j", String.class);
                if (j != null) j.invoke(part, BotText.stripInjected((String) dt));
            }
        } catch (Throwable ignore) { }
    }

    private static void sanitizeMi(Object mi) {
        try {
            Method n = declared(mi.getClass(), "n");
            Object text = n == null ? null : n.invoke(mi);
            if (text instanceof String && BotText.hasInjected((String) text)) {
                Method p = declared(mi.getClass(), "p", String.class);
                if (p != null) {
                    p.invoke(mi, BotText.stripInjected((String) text));
                    ev("display gate: stripped injected blocks from c8.m$i text");
                }
            }
        } catch (Throwable ignore) { }
        try {
            Method m = declared(mi.getClass(), "m");
            Object chunk = m == null ? null : m.invoke(mi);
            if (chunk instanceof String && BotText.hasInjected((String) chunk)) {
                Method o = declared(mi.getClass(), "o", String.class);
                if (o != null) o.invoke(mi, BotText.stripInjected((String) chunk));
            }
        } catch (Throwable ignore) { }
    }

    // ---------------------------------------------------------------- live Message paths

    private static Object sanitizeMessage(Object msg) {
        if (msg == null) return null;
        try {
            Method gc = sMsgGetContent;
            if (gc == null) {
                gc = declared(msg.getClass(), "getContent");
                sMsgGetContent = gc;
            }
            Object c = gc == null ? null : gc.invoke(msg);
            if (!(c instanceof String) || !BotText.hasInjected((String) c)) return msg;
            String clean = BotText.stripInjected((String) c);
            Method cd = sMsgCopyDefault;
            if (cd == null) {
                for (Method m : msg.getClass().getDeclaredMethods()) {
                    if ("copy$default".equals(m.getName()) && m.getParameterTypes().length == 11) {
                        m.setAccessible(true);
                        cd = m;
                        break;
                    }
                }
                sMsgCopyDefault = cd;
            }
            if (cd == null) return msg;
            // Message.copy$default(msg, role, content, attachments, toolCalls, replyTo, metadata, delta, a2ui, mask, obj)
            // mask 253 (0xFD): keep every field except content (bit 2 = 0).
            Object copy = cd.invoke(null, msg, null, clean, null, null, null, null, null, null,
                    Integer.valueOf(253), null);
            if (copy != null) {
                ev("display gate: stripped injected blocks from live Message");
                return copy;
            }
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.sanitizeMessage", t);
        }
        return msg;
    }

    private static void hookLiveEventParser(ClassLoader cl) {
        try {
            Class<?> msgCls = Class.forName(C_MSG, false, cl);
            Class<?> binding = Class.forName("com.stepos.agentframework.adapter.agentbus.ClawChannelAgentBusBinding", false, cl);
            Method f = declared(binding, "F", JSONObject.class);
            if (f == null || f.getReturnType() != msgCls) return;
            XposedBridge.hookMethod(f, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.getThrowable() != null) return;
                        Object r = p.getResult();
                        if (r == null) return;
                        Object clean = sanitizeMessage(r);
                        if (clean != r) p.setResult(clean);
                    } catch (Throwable t) {
                        Hook.log("BotDisplayGate.F", t);
                    }
                }
            });
            XposedBridge.log("AmooLsp: displaygate hooked ClawChannelAgentBusBinding#F");
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.hookLiveEventParser", t);
        }
    }

    private static void hookLiveMessageMappers(ClassLoader cl) {
        try {
            final Class<?> msgCls = Class.forName(C_MSG, false, cl);
            int total = 0;
            for (final String cn : new String[]{"com.stepos.agentframework.adapter.agentbus.w",
                    "com.stepos.agentframework.adapter.agentbus.x"}) {
                try {
                    Class<?> mapper = Class.forName(cn, false, cl);
                    int n = 0;
                    for (final Method m : mapper.getDeclaredMethods()) {
                        Class<?>[] pt = m.getParameterTypes();
                        int idx = -1;
                        for (int i = 0; i < pt.length; i++) {
                            if (pt[i] == msgCls) { idx = i; break; }
                        }
                        if (idx < 0) continue;
                        final int msgIdx = idx;
                        m.setAccessible(true);
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam p) {
                                try {
                                    if (p.args == null || p.args.length <= msgIdx || p.args[msgIdx] == null) return;
                                    Object clean = sanitizeMessage(p.args[msgIdx]);
                                    if (clean != p.args[msgIdx]) p.args[msgIdx] = clean;
                                } catch (Throwable t) {
                                    Hook.log("BotDisplayGate.mapper", t);
                                }
                            }
                        });
                        n++;
                    }
                    if (n > 0) {
                        total += n;
                        XposedBridge.log("AmooLsp: displaygate hooked " + cn + " mapper methods=" + n);
                    }
                } catch (Throwable ignore) { }
            }
            XposedBridge.log("AmooLsp: displaygate mapper total=" + total);
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.hookLiveMessageMappers", t);
        }
    }

    private static void hookLiveClientIngress(ClassLoader cl) {
        try {
            final Class<?> msgCls = Class.forName(C_MSG, false, cl);
            Class<?> client = Class.forName("com.stepos.agentframework.adapter.agentbus.AgentBusCoreAgentClient", false, cl);
            int n = 0;
            for (final Method m : client.getDeclaredMethods()) {
                String name = m.getName();
                if (!"O2".equals(name) && !"P1".equals(name)) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 2 || pt[0] != String.class || pt[1] != msgCls) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args == null || p.args.length < 2 || p.args[1] == null) return;
                            Object clean = sanitizeMessage(p.args[1]);
                            if (clean != p.args[1]) p.args[1] = clean;
                        } catch (Throwable t) {
                            Hook.log("BotDisplayGate.ingress", t);
                        }
                    }
                });
                n++;
            }
            XposedBridge.log("AmooLsp: displaygate client ingress methods=" + n);
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.hookLiveClientIngress", t);
        }
    }

    // ---------------------------------------------------------------- persisted c8.a (AgentMessageJson)

    private static void hookAgentMessageJson(ClassLoader cl) {
        try {
            Class<?> cls = Class.forName("com.stepos.agentframework.chatcore.session.db.converter.AgentMessageJson", false, cl);
            int n = 0;
            for (final Method m : cls.getDeclaredMethods()) {
                String name = m.getName();
                Class<?>[] pt = m.getParameterTypes();
                Class<?> rt = m.getReturnType();
                if (pt.length != 1) continue;
                boolean decodeOne = "a".equals(name) && pt[0] == String.class && "c8.a".equals(rt.getName());
                boolean decodeList = "b".equals(name) && pt[0] == String.class && List.class.isAssignableFrom(rt);
                boolean encodeOne = ("c".equals(name) || "e".equals(name)) && "c8.a".equals(pt[0].getName())
                        && rt == String.class;
                boolean encodeList = "d".equals(name) && List.class.isAssignableFrom(pt[0]) && rt == String.class;
                if (!decodeOne && !decodeList && !encodeOne && !encodeList) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (!(p.args != null && p.args.length == 1) || p.args[0] == null) return;
                            Object a = p.args[0];
                            if (a instanceof List) {
                                for (Object item : (List<?>) a) sanitizeC8a(item);
                            } else if (!(a instanceof String)) {
                                sanitizeC8a(a);
                            }
                        } catch (Throwable t) {
                            Hook.log("BotDisplayGate.AgentMessageJson.before", t);
                        }
                    }

                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (p.getThrowable() != null) return;
                            Object r = p.getResult();
                            if (r instanceof List) {
                                for (Object item : (List<?>) r) sanitizeC8a(item);
                            } else if (r != null && !(r instanceof String)) {
                                sanitizeC8a(r);
                            }
                        } catch (Throwable t) {
                            Hook.log("BotDisplayGate.AgentMessageJson.after", t);
                        }
                    }
                });
                n++;
            }
            XposedBridge.log("AmooLsp: displaygate hooked AgentMessageJson methods=" + n);
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.hookAgentMessageJson", t);
        }
    }

    // ---------------------------------------------------------------- display getters safety net

    private static void hookStringGetter(final Class<?> cls, final String name) {
        try {
            Method g = declared(cls, name);
            if (g == null || g.getReturnType() != String.class) return;
            XposedBridge.hookMethod(g, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object r = p.getResult();
                        if (r instanceof String && BotText.hasInjected((String) r)) {
                            p.setResult(BotText.stripInjected((String) r));
                            ev("display gate: stripped injected blocks from getter " + cls.getSimpleName() + "#" + name);
                        }
                    } catch (Throwable t) {
                        Hook.log("BotDisplayGate.getter." + name, t);
                    }
                }
            });
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.hookStringGetter." + name, t);
        }
    }

    private static void hookDisplayGetters(ClassLoader cl) {
        try {
            Class<?> mi = Class.forName("c8.m$i", false, cl);
            hookStringGetter(mi, "n");
            hookStringGetter(mi, "m");
            XposedBridge.log("AmooLsp: displaygate hooked c8.m$i getters");
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.hookDisplayGetters.mi", t);
        }
        try {
            Class<?> mBase = Class.forName("c8.m", false, cl);
            hookStringGetter(mBase, "h");
            hookStringGetter(mBase, "j");
            XposedBridge.log("AmooLsp: displaygate hooked c8.m getters");
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.hookDisplayGetters.m", t);
        }
        try {
            Class<?> aCls = Class.forName("c8.a", false, cl);
            hookStringGetter(aCls, "d");
            XposedBridge.log("AmooLsp: displaygate hooked c8.a getters");
        } catch (Throwable t) {
            Hook.log("BotDisplayGate.hookDisplayGetters.a", t);
        }
    }
}
