package com.lead.amoo;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 第三方聊天后端的「路由旁路」（默认关，受模块配置 chat_route 控制）。
 *
 * 依据（见 docs/AMOO-方案-虚拟屏_安装_API.md §16/§17）：
 *   ① agentType 的写入口是 chatcore.Configuration$a#a(String)，默认 "remote"；
 *   ② 启动时 apiTypes 只有 [AGENTBUS, AGENTBUS_BFF]（GlobalApplication.o0 → K7.a.a），
 *      不加 COZE 的话 ThirdPartClient 拿不到客户端；
 *   ③ Coze 的 base 由 CozeCoreAgentClient 初始化时传 CozeClient$Companion#b()（硬编码
 *      https://api.coze.cn/），要指到自建 Coze 兼容端点只能改这处返回值。
 *
 * 三处都只在 chat_route=true 时生效；任一失败只打日志，不影响原有链路。
 */
public final class ChatGate {

    private static final String C_CFG_BUILDER = "com.stepos.agentframework.chatcore.Configuration$a";
    private static final String C_SESSION_CFG = "com.stepos.agentframework.chatcore.session.a";
    private static final String C_K7 = "K7.a";
    private static final String C_APITYPE = "com.stepos.agentframework.adapter.netcore.ApiType";
    private static final String C_COZE_COMPANION = "com.stepos.agentframework.adapter.coze.CozeClient$a";

    private ChatGate() { }

    private static void hook(ClassLoader cl, String cls, String name, Class<?>[] params, XC_MethodHook cb) {
        try {
            Class<?> c = Class.forName(cls, false, cl);
            Method m = c.getDeclaredMethod(name, params);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, cb);
            XposedBridge.log("AmooLsp: chatgate hooked " + cls + "#" + name);
        } catch (Throwable t) {
            Hook.log("chatgate hook " + cls + "#" + name, t);
        }
    }

    private static volatile boolean installed;

    /** 运行期开关：在 handleLoadPackage 阶段 App 还没创建，Hook.cfg() 读不到真实配置，
     *  所以「装不装 hook」不能依赖它——三处 hook 恒定安装，每次回调时再判 chat_route。 */
    private static boolean on() {
        try {
            return Store.bool(Hook.cfg(), Store.K_CHAT_ROUTE, false);
        } catch (Throwable t) {
            Hook.log("chatgate cfg", t);
            return false;
        }
    }

    static void install(ClassLoader cl) {
        if (installed) return;
        installed = true;
        hookAgentType(cl);
        hookApiTypes(cl);
        hookCozeBase(cl);
        try { RouteThinkGate.install(cl); } catch (Throwable t) { Hook.log("routethinkgate", t); }
        try { ToolUiGate.install(cl); } catch (Throwable ignore) { }
        try { ThinkUiGate.install(cl); } catch (Throwable ignore) { }
    }

    /** ① 保留原生 agentbus：auto 走官方，具体模型由 RouteThinkGate 按请求动态切 ThirdPartClient。
     *  仅当用户显式把 agent_type 配成非 agentbus/third_part 的特殊值时才在构建期改写。 */
    private static void hookAgentType(ClassLoader cl) {
        hook(cl, C_CFG_BUILDER, "a", new Class<?>[]{String.class}, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    if (!on()) return;
                    String want = Store.str(Hook.cfg(), Store.K_AGENT_TYPE, "third_part").trim();
                    if (want.length() == 0 || "third_part".equals(want) || "agentbus".equals(want)) return;
                    Object old = p.args != null && p.args.length > 0 ? p.args[0] : null;
                    p.args[0] = want;
                    Hook.event("agentType " + old + " -> " + want);
                } catch (Throwable t) {
                    Hook.log("agentType", t);
                }
            }
        });
    }

    /** ② 把 COZE 加进初始化列表（只加一次，去重）。 */
    private static void hookApiTypes(ClassLoader cl) {
        Class<?> apiType;
        try {
            apiType = Class.forName(C_APITYPE, false, cl);
        } catch (Throwable t) {
            Hook.log("apiType class", t);
            return;
        }
        @SuppressWarnings({"unchecked", "rawtypes"})
        final Object coze = Enum.valueOf((Class) apiType, "COZE");

        Class<?> cfgCls;
        try {
            cfgCls = Class.forName(C_SESSION_CFG, false, cl);
        } catch (Throwable t) {
            Hook.log("session config class", t);
            return;
        }
        hook(cl, C_K7, "a", new Class<?>[]{android.content.Context.class, cfgCls, List.class},
                new XC_MethodHook() {
                    @Override
                    @SuppressWarnings("unchecked")
                    protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (!on()) return;
                            if (p.args == null || p.args.length < 3) return;
                            Object raw = p.args[2];
                            if (!(raw instanceof List)) return;
                            List<Object> list = new ArrayList<Object>((List<Object>) raw);
                            if (!list.contains(coze)) {
                                list.add(coze);
                                p.args[2] = list;
                                Hook.event("apiTypes += COZE (" + list.size() + ")");
                            }
                        } catch (Throwable t) {
                            Hook.log("apiTypes", t);
                        }
                    }
                });
    }

    /** ③ 把 Coze base 指到自建端点（空值不覆盖）。 */
    private static void hookCozeBase(ClassLoader cl) {
        hook(cl, C_COZE_COMPANION, "b", new Class<?>[0], new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                try {
                    if (!on()) return;
                    String base = Store.str(Hook.cfg(), Store.K_COZE_BASE, "");
                    if (base.length() == 0) return;
                    if (!base.endsWith("/")) base = base + "/";
                    Object old = p.getResult();
                    p.setResult(base);
                    Hook.event("coze base " + old + " -> " + base);
                } catch (Throwable t) {
                    Hook.log("coze base", t);
                }
            }
        });
    }
}
