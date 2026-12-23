package com.lead.amoo;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 动态对话路由 + 官方思考程度注入：
 * 1. auto（model == ""）走原生 AgentBusClient（官方 Amoo），选定具体模型且开启 chat_route 时
 *    动态委托给 ThirdPartClient -> 本地 ChatRelay（支持运行期即时切换，无需重启 Amoo）。
 * 2. 官方 agentbus chat.send（ClawChannelAgentBusBinding#O）按 think_level 注入 thinking 参数，
 *    彻底解决官方 auto 模式下思考程度未生效的问题。
 * 3. 会话身份闸门：允许新建会话空 key 通过 G.f(Object)，避免 10091。
 */
final class RouteThinkGate {
    private static final String C_AGENTBUS_CLIENT = "com.stepos.agentframework.chatcore.agents.AgentBusClient";
    private static final String C_ABBFF_CLIENT = "com.stepos.agentframework.chatcore.agents.ABBffClient";
    private static final String C_THIRDPART_CLIENT = "com.stepos.agentframework.chatcore.agents.ThirdPartClient";
    private static final String C_REQ_PARAM = "com.stepos.agentframework.chatcore.agents.z";
    private static final String C_DISPATCH_CB = "com.stepos.agentframework.chatcore.agents.AgentDispatcher$b";
    private static final String C_CLAW_BINDING = "com.stepos.agentframework.adapter.agentbus.ClawChannelAgentBusBinding";
    private static final String C_AGENTBUS_MSG = "com.stepos.agentbus.generated.Message";
    private static final String C_CONTINUATION = "Uc.c";
    private static final String C_IDENTITY_G = "com.stepos.agentframework.adapter.agentbus.G";

    private static volatile boolean installed;
    /** Session ids that had a handoff injected for the current chat.send; committed only on success. */
    private static final java.util.Set<String> sPendingHandoffCommit =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static volatile Object sThirdPartClient;
    private static volatile Method sThirdPartA0;

    private RouteThinkGate() { }

    static void install(ClassLoader cl) {
        if (installed) return;
        installed = true;
        hookDynamicRoute(cl, C_AGENTBUS_CLIENT);
        hookDynamicRoute(cl, C_ABBFF_CLIENT);
        hookOfficialThinking(cl);
        hookIdentityGate(cl);
        hookCozeCancelCrashGuard(cl);
        hookCozeBaseAuth(cl);
    }

    /**
     * Appends the local /r/&lt;token&gt;/ auth prefix when Coze base points to the loopback relay
     * (127.0.0.1 / localhost) so /v1/* and /v3/* require credentials without extra user config.
     */
    private static void hookCozeBaseAuth(ClassLoader cl) {
        try {
            Class<?> comp = Class.forName("com.stepos.agentframework.adapter.coze.CozeClient$a", false, cl);
            Method m = comp.getDeclaredMethod("b");
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (!Store.bool(Hook.cfg(), Store.K_CHAT_ROUTE, false)) return;
                        Object res = p.getResult();
                        String base = res instanceof String ? (String) res : "";
                        if (base.isEmpty()) base = Store.str(Hook.cfg(), Store.K_COZE_BASE, "");
                        if (base.isEmpty()) return;
                        String out = tokenizeLoopbackBase(base, Hook.app());
                        if (!out.equals(base)) p.setResult(out);
                    } catch (Throwable t) {
                        Hook.log("cozeBaseAuth", t);
                    }
                }
            });
        } catch (Throwable t) {
            Hook.log("hookCozeBaseAuth", t);
        }
    }

    private static String tokenizeLoopbackBase(String base, android.content.Context ctx) {
        if (base == null || base.isEmpty() || base.contains("/r/")) return base == null ? "" : base;
        String low = base.toLowerCase(java.util.Locale.US);
        if (!low.startsWith("http://127.0.0.1") && !low.startsWith("http://localhost")) return base;
        if (ctx == null) return base;
        String tok = resolveVsToken(ctx);
        if (tok == null || tok.isEmpty()) return base;
        String norm = base.endsWith("/") ? base : (base + "/");
        return norm + "r/" + tok + "/";
    }

    private static String resolveVsToken(android.content.Context ctx) {
        try {
            Class<?> vb = Class.forName("com.lead.amoo.VsBridge");
            Method m = vb.getDeclaredMethod("endpoint", android.content.Context.class);
            m.setAccessible(true);
            Object ep = m.invoke(null, ctx);
            if (ep == null) return "";
            Field f = ep.getClass().getDeclaredField("token");
            f.setAccessible(true);
            Object v = f.get(ep);
            return v instanceof String ? (String) v : "";
        } catch (Throwable ignore) {
            return "";
        }
    }

    /** 把模块 think_level 映射为官方 agentbus chat.send 的 params.thinking 值。 */
    static String mapOfficialThinking(String level) {
        if (level == null) return null;
        String k = level.trim().toLowerCase();
        if (k.isEmpty() || "follow".equals(k)) return null;
        if ("off".equals(k)) return "off";
        if ("low".equals(k)) return "low";
        if ("medium".equals(k)) return "medium";
        if ("high".equals(k)) return "high";
        if ("max".equals(k)) return "xhigh";
        return k;
    }

    private static Object getThirdPartClient(ClassLoader cl) throws Throwable {
        Object client = sThirdPartClient;
        if (client != null && sThirdPartA0 != null) return client;
        synchronized (RouteThinkGate.class) {
            if (sThirdPartClient != null && sThirdPartA0 != null) return sThirdPartClient;
            Class<?> tpCls = Class.forName(C_THIRDPART_CLIENT, true, cl);
            Class<?> reqCls = Class.forName(C_REQ_PARAM, false, cl);
            Class<?> cbCls = Class.forName(C_DISPATCH_CB, false, cl);
            Method m = tpCls.getDeclaredMethod("a0", reqCls, cbCls);
            m.setAccessible(true);
            Object inst = tpCls.getDeclaredConstructor().newInstance();
            sThirdPartA0 = m;
            sThirdPartClient = inst;
            return inst;
        }
    }

    private static volatile Method sReqGetContent;

    /** 从 RequestParameter(com.stepos.agentframework.chatcore.agents.z) 中提取用户纯文本，用于命令直通判定。 */
    static String extractRequestText(Object reqParam) {
        if (reqParam == null) return "";
        try {
            Method m = sReqGetContent;
            if (m == null) {
                m = reqParam.getClass().getDeclaredMethod("d");
                m.setAccessible(true);
                sReqGetContent = m;
            }
            Object raw = m.invoke(reqParam);
            if (!(raw instanceof List)) return "";
            List<?> list = (List<?>) raw;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                Object item = list.get(i);
                if (item == null) continue;
                String part = null;
                if (item instanceof String) {
                    part = (String) item;
                } else {
                    Class<?> ic = item.getClass();
                    for (String fn : new String[]{"text", "content", "value"}) {
                        try {
                            Field f = ic.getDeclaredField(fn);
                            f.setAccessible(true);
                            Object v = f.get(item);
                            if (v instanceof String && !((String) v).isEmpty()) {
                                part = (String) v;
                                break;
                            }
                        } catch (Throwable ignore) { }
                    }
                    if (part == null) {
                        for (String mn : new String[]{"getText", "getContent", "a", "b"}) {
                            try {
                                Method gm = ic.getDeclaredMethod(mn);
                                if (gm.getReturnType() == String.class) {
                                    gm.setAccessible(true);
                                    Object v = gm.invoke(item);
                                    if (v instanceof String && !((String) v).isEmpty()) {
                                        part = (String) v;
                                        break;
                                    }
                                }
                            } catch (Throwable ignore) { }
                        }
                    }
                }
                if (part != null && !part.trim().isEmpty()) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(part.trim());
                }
            }
            return sb.toString().trim();
        } catch (Throwable ignore) {
            return "";
        }
    }

    private static void hookDynamicRoute(final ClassLoader cl, final String clientClsName) {
        try {
            Class<?> c = Class.forName(clientClsName, false, cl);
            Class<?> reqCls = Class.forName(C_REQ_PARAM, false, cl);
            Class<?> cbCls = Class.forName(C_DISPATCH_CB, false, cl);
            Method m = c.getDeclaredMethod("a0", reqCls, cbCls);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        JSONObject cfg = Hook.cfg();
                        boolean route = Store.bool(cfg, Store.K_CHAT_ROUTE, false);
                        String model = Store.str(cfg, Store.K_MODEL, "").trim();
                        String userText = (p.args != null && p.args.length > 0) ? extractRequestText(p.args[0]) : "";
                        boolean directCmd = route && ChatRelay.isDirectCommand(userText);
                        if (!route || (model.isEmpty() && !directCmd)) {
                            XposedBridge.log("AmooLsp: route official auto (" + c.getSimpleName()
                                    + ") think=" + Store.str(cfg, Store.K_THINK, "follow"));
                            return;
                        }
                        // Ensure local 127.0.0.1:9100 relay is awake (auto-starts after reboot/sleep without PC)
                        VsBridge.ensureReady(Hook.app());
                        Object tp = getThirdPartClient(cl);
                        Object ret = sThirdPartA0.invoke(tp, p.args[0], p.args[1]);
                        p.setResult(ret);
                        XposedBridge.log("AmooLsp: route " + (directCmd ? "direct-cmd" : ("custom model=" + model))
                                + " think=" + Store.str(cfg, Store.K_THINK, "follow")
                                + " via ThirdPartClient");
                    } catch (Throwable t) {
                        Hook.log("dynamicRoute " + clientClsName, t);
                    }
                }
            });
            XposedBridge.log("AmooLsp: routethink hooked " + clientClsName + "#a0");
        } catch (Throwable t) {
            Hook.log("hookDynamicRoute " + clientClsName, t);
        }
    }

    private static void hookOfficialThinking(ClassLoader cl) {
        try {
            Class<?> bindingCls = Class.forName(C_CLAW_BINDING, false, cl);
            final Class<?> msgCls = Class.forName(C_AGENTBUS_MSG, false, cl);
            Class<?> contCls = Class.forName(C_CONTINUATION, false, cl);
            Method m = bindingCls.getDeclaredMethod("O", String.class, msgCls, String.class, Long.class, contCls);
            m.setAccessible(true);
            Method mGetContent = null;
            Method mCopyDefault = null;
            try {
                mGetContent = msgCls.getDeclaredMethod("getContent");
                mGetContent.setAccessible(true);
            } catch (Throwable ignore) { }
            for (Method cm : msgCls.getDeclaredMethods()) {
                if ("copy$default".equals(cm.getName()) && cm.getParameterTypes().length == 11) {
                    cm.setAccessible(true);
                    mCopyDefault = cm;
                    break;
                }
            }
            final Method fGetContent = mGetContent;
            final Method fCopyDefault = mCopyDefault;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 3) return;
                        JSONObject cfg = Hook.cfg();
                        String level = Store.str(cfg, Store.K_THINK, "follow");
                        String mapped = mapOfficialThinking(level);
                        if (mapped != null) {
                            Object old = p.args[2];
                            p.args[2] = mapped;
                            XposedBridge.log("AmooLsp: official chat.send thinking " + old + " -> " + mapped + " (cfg=" + level + ")");
                        }
                        // Wire-only capability guide injection once per official auto session (never mutates UI bubble)
                        boolean vsOn = Store.bool(cfg, Store.K_VS_SERVER, false);
                        if (vsOn && p.args[1] != null && fGetContent != null) {
                            // Auto-wake local 127.0.0.1:9100 control plane before cloud invokes stepclaw.exec
                            VsBridge.ensureReady(Hook.app());
                            String sid = p.args[0] instanceof String ? (String) p.args[0] : "";
                            Object rawObj = fGetContent.invoke(p.args[1]);
                            if (rawObj instanceof String) {
                                String rawText = (String) rawObj;
                                // Report official auto turn to AuditStore + unified cross-route history
                                try {
                                    JSONObject ev = new JSONObject();
                                    ev.put("kind", "official_turn");
                                    ev.put("session_id", sid);
                                    ev.put("user_prompt", rawText);
                                    ev.put("thinking", mapped != null ? mapped : level);
                                    ev.put("prompt_tokens", ChatRelay.estimateTokens(rawText));
                                    VsBridge.postAsync(Hook.app(), "/vs/audit/event", ev.toString());
                                } catch (Throwable ignore) { }
                                try {
                                    if (!sid.isEmpty() && !rawText.trim().isEmpty()) {
                                        JSONObject rec = new JSONObject();
                                        rec.put("cid", sid);
                                        rec.put("role", "user");
                                        rec.put("route", "official_auto");
                                        rec.put("text", rawText);
                                        VsBridge.postAsync(Hook.app(), "/vs/history/record", rec.toString());
                                    }
                                } catch (Throwable ignore) { }

                                if (fCopyDefault != null) {
                                    boolean alreadyInj = OfficialAutoBridge.hasInjectedSession(sid);
                                    boolean tavilyReady = Store.isCustomSearchReady(cfg);
                                    boolean customImgReady = Store.isCustomImageReady(cfg);
                                    String imgModel = Store.effectiveImageModel(cfg);
                                    String kbRoot = Store.effectiveKbRoot(cfg);
                                    String kbBoot = "";
                                    if (!alreadyInj && Store.bool(cfg, Store.K_KB_AUTO_INJECT, true)) {
                                        try {
                                            String br = VsBridge.get(Hook.app(), "/vs/kb/bootstrap?max=2200");
                                            if (br != null && br.trim().startsWith("{")) {
                                                JSONObject bj = new JSONObject(br);
                                                if (bj.optBoolean("ok", false)) kbBoot = bj.optString("text", "");
                                            }
                                        } catch (Throwable ignore) { }
                                    }
                                    String handoff = "";
                                    if (!sid.isEmpty()) {
                                        try {
                                            // Peek only: do NOT mark pending custom turns as seen until the send succeeds.
                                            String hr = VsBridge.get(Hook.app(), "/vs/history/handoff?cid="
                                                    + java.net.URLEncoder.encode(sid, "UTF-8") + "&commit=false");
                                            if (hr != null && hr.trim().startsWith("{")) {
                                                JSONObject hj = new JSONObject(hr);
                                                if (hj.optBoolean("ok", false)) handoff = hj.optString("text", "");
                                            }
                                        } catch (Throwable ignore) { }
                                    }
                                    if (!handoff.isEmpty() && !sid.isEmpty()) sPendingHandoffCommit.add(sid);
                                    String baseText = rawText;
                                    if (handoff != null && !handoff.trim().isEmpty() && !baseText.contains(OfficialAutoBridge.HANDOFF_MARKER)) {
                                        baseText = baseText + "\n\n" + handoff.trim();
                                    }
                                    String aug = OfficialAutoBridge.augmentOfficialMessageContent(
                                            baseText, true, alreadyInj, tavilyReady, customImgReady,
                                            imgModel, kbRoot, kbBoot);
                                    if (aug != null && !aug.equals(rawText)) {
                                        // Kotlin Message.copy$default bitmask 253 (0xFD): keep all fields except content (bit 1 = 0)
                                        Object copied = fCopyDefault.invoke(null,
                                                p.args[1], null, aug, null, null, null, null, null, null,
                                                Integer.valueOf(253), null);
                                        if (copied != null) {
                                            p.args[1] = copied;
                                            if (!alreadyInj) OfficialAutoBridge.markSessionInjected(sid);
                                            XposedBridge.log("AmooLsp: official chat.send wire-injected "
                                                    + (alreadyInj ? "turn-hint" : "guide+kb")
                                                    + " sid=" + sid + " tavily=" + tavilyReady
                                                    + " draw=" + customImgReady + " imgModel=" + imgModel
                                                    + " handoff=" + (!handoff.isEmpty()));
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Hook.log("officialThinking", t);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        String sid = (p.args != null && p.args.length > 0 && p.args[0] instanceof String) ? (String) p.args[0] : "";
                        if (p.getThrowable() != null) {
                            if (!sid.isEmpty()) sPendingHandoffCommit.remove(sid); // send failed: keep un-synced turns pending
                            return;
                        }
                        if (sid.isEmpty() || !sPendingHandoffCommit.contains(sid)) return;
                        final Object res = p.getResult();
                        final boolean completedSync = (res instanceof String);
                        if (completedSync) {
                            sPendingHandoffCommit.remove(sid);
                            VsBridge.postAsync(Hook.app(), "/vs/history/handoff?cid="
                                    + java.net.URLEncoder.encode(sid, "UTF-8") + "&commit=true", "{}");
                        } else {
                            // Kotlin suspend function returned COROUTINE_SUSPENDED: the frame write has NOT completed yet.
                            // Defer the commit briefly; never mark seen while the send is still in flight.
                            final android.content.Context appCtx = Hook.app();
                            Thread t = new Thread(new Runnable() {
                                @Override public void run() {
                                    try {
                                        Thread.sleep(8000L);
                                        if (sPendingHandoffCommit.remove(sid)) {
                                            VsBridge.postAsync(appCtx, "/vs/history/handoff?cid="
                                                    + java.net.URLEncoder.encode(sid, "UTF-8") + "&commit=true", "{}");
                                        }
                                    } catch (Throwable ignore) { }
                                }
                            }, "amoo-handoff-commit");
                            t.setDaemon(true);
                            t.start();
                        }
                    } catch (Throwable ignore) { }
                }
            });
            XposedBridge.log("AmooLsp: routethink hooked ClawChannelAgentBusBinding#O");
        } catch (Throwable t) {
            Hook.log("hookOfficialThinking", t);
        }
    }

    private static void hookIdentityGate(ClassLoader cl) {
        try {
            Class<?> gCls = Class.forName(C_IDENTITY_G, false, cl);
            Method m = gCls.getDeclaredMethod("f", Object.class);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object r = p.getResult();
                        Object arg = (p.args != null && p.args.length > 0) ? p.args[0] : null;
                        if (r instanceof Boolean && !((Boolean) r).booleanValue()
                                && arg instanceof String && ((String) arg).isEmpty()) {
                            p.setResult(Boolean.TRUE);
                            Hook.event("identity gate: empty key allowed");
                        }
                    } catch (Throwable ignore) { }
                }
            });
            XposedBridge.log("AmooLsp: routethink hooked G#f");
        } catch (Throwable t) {
            Hook.log("hookIdentityGate", t);
        }
    }

    /**
     * 修复 Amoo 内置 CozeClient$b#c(EventSource, Throwable, Response) 的崩溃缺陷：
     * OkHttp EventSourceListener.onFailure 传入的 Response（无论 200 还是其它状态码）其 body 往往已被剥离为
     * UnreadableResponseBody（混淆类 lf.h），原代码直接调用 response.b().n() (body().string()) 会抛
     * IllegalStateException 导致 Amoo 闪退。
     * 检测到不可读 body 或 200 响应时提前把 response 置 null，并在 afterHook 中兜底吞掉同类 IllegalStateException。
     */
    private static void hookCozeCancelCrashGuard(ClassLoader cl) {
        try {
            Class<?> cbCls = Class.forName("com.stepos.agentframework.adapter.coze.CozeClient$b", false, cl);
            for (Method m : cbCls.getDeclaredMethods()) {
                if (!"c".equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 3 || pt[1] != Throwable.class) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Object resp = p.args[2];
                            if (resp == null) return;
                            boolean strip = false;
                            String s = String.valueOf(resp);
                            if (s.contains("code=200")) {
                                strip = true;
                            } else {
                                // OkHttp EventSourceListener strips ResponseBody to UnreadableResponseBody (lf.h)
                                try {
                                    Method bm = resp.getClass().getDeclaredMethod("b");
                                    bm.setAccessible(true);
                                    Object body = bm.invoke(resp);
                                    if (body != null) {
                                        String bcn = body.getClass().getName();
                                        if ("lf.h".equals(bcn) || bcn.toLowerCase().contains("unreadable")) {
                                            strip = true;
                                        }
                                    }
                                } catch (Throwable ignore) {
                                    // If we can't inspect body safely on EventSource failure, strip to prevent crash
                                    strip = true;
                                }
                            }
                            if (strip) {
                                p.args[2] = null;
                                Hook.event("coze onFailure: stripped unreadable response to prevent crash (" + s + ")");
                            }
                        } catch (Throwable ignore) {
                            p.args[2] = null;
                        }
                    }

                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        Throwable th = p.getThrowable();
                        if (th instanceof IllegalStateException) {
                            String msg = th.getMessage();
                            if (msg != null && msg.contains("Unreadable ResponseBody")) {
                                p.setThrowable(null);
                                Hook.event("coze onFailure: suppressed Unreadable ResponseBody crash");
                            }
                        }
                    }
                });
                XposedBridge.log("AmooLsp: routethink hooked CozeClient$b#c crash guard");
                break;
            }
        } catch (Throwable t) {
            Hook.log("hookCozeCancelCrashGuard", t);
        }
    }
}
