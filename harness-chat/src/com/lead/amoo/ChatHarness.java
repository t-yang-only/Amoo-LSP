package com.lead.amoo;

import android.content.Context;

import com.stepos.agentframework.adapter.coze.CozeClient;
import com.stepos.agentframework.adapter.netcore.ApiType;
import com.stepos.agentframework.chatcore.Configuration;
import com.stepos.agentframework.chatcore.session.a;
import de.robv.android.xposed.XposedBridge;

import java.util.ArrayList;
import java.util.List;

/**
 * ChatGate 离线判据：
 *   E. 安装期 App 未就绪（chat_route=false），运行期开启后立即可生效。
 *   A. chat_route=false：三处都不动（agentType / apiTypes / coze base 保持原样）。
 *   B. chat_route=true：
 *      - agent_type 为 third_part/agentbus 时保留原生 remote（由 RouteThinkGate 按请求动态切换 auto/自定义）；
 *      - agent_type 为显式自定义值（如 custom_mode）时在构建期改写；
 *      - apiTypes 追加 COZE（去重）；
 *      - coze base 换成配置值并补 "/"。
 *   C. coze_base 为空：不覆盖。
 *   D. agent_type 为空：不覆盖。
 */
public final class ChatHarness {

    static int pass = 0;
    static int fail = 0;

    static void check(String name, boolean ok) {
        check(name, ok, "");
    }

    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("ASSERT " + name + " PASS"); }
        else {
            fail++;
            System.out.println("ASSERT " + name + " FAIL");
            if (detail != null && detail.length() > 0) System.out.println("  detail: " + detail);
        }
    }

    static String buildAgentType(String seed) {
        Configuration.a b = new Configuration.a();
        b.a(seed);
        return b.lastAgentType;
    }

    static List<ApiType> seedList() {
        List<ApiType> l = new ArrayList<ApiType>();
        l.add(ApiType.AGENTBUS);
        l.add(ApiType.AGENTBUS_BFF);
        return l;
    }

    static void callK7(List<ApiType> list) {
        new K7.a().a(new Context(), new a("app"), list);
    }

    public static void main(String[] args) throws Throwable {
        ClassLoader cl = ChatHarness.class.getClassLoader();

        // ---- E: 安装期 App 未就绪（只读得到默认 chat_route=false），之后才就绪并打开 ----
        Hook.appReady = false;
        Hook.CFG.put(Store.K_CHAT_ROUTE, "false");
        Hook.CFG.put(Store.K_AGENT_TYPE, "custom_mode");
        ChatGate.install(cl);
        Hook.appReady = true;
        Hook.CFG.put(Store.K_CHAT_ROUTE, "true");
        check("E_install_early_then_enable", "custom_mode".equals(buildAgentType("remote")));
        Hook.CFG.put(Store.K_CHAT_ROUTE, "false");

        // ---- A: off ----
        Hook.CFG.put(Store.K_CHAT_ROUTE, "false");
        Hook.CFG.put(Store.K_AGENT_TYPE, "custom_mode");
        Hook.CFG.put(Store.K_COZE_BASE, "http://127.0.0.1:8081");
        ChatGate.install(cl);

        check("A_agentType_untouched", "remote".equals(buildAgentType("remote")));
        List<ApiType> a1 = seedList();
        callK7(a1);
        check("A_apiTypes_size", K7.a.lastSize == 2);
        check("A_apiTypes_no_coze", !K7.a.lastHasCoze);
        check("A_coze_base_default", CozeClient.DEFAULT_URL.equals(CozeClient.Companion.b()));

        // ---- B: on ----
        Hook.CFG.put(Store.K_CHAT_ROUTE, "true");
        ChatGate.install(cl);

        // Dynamic routing preserves native remote for third_part / agentbus
        Hook.CFG.put(Store.K_AGENT_TYPE, "third_part");
        check("B_agentType_dynamic_third_part", "remote".equals(buildAgentType("remote")));
        Hook.CFG.put(Store.K_AGENT_TYPE, "agentbus");
        check("B_agentType_dynamic_agentbus", "remote".equals(buildAgentType("remote")));

        // Explicit non-default override still applies at build time
        Hook.CFG.put(Store.K_AGENT_TYPE, "custom_mode");
        check("B_agentType_forced", "custom_mode".equals(buildAgentType("remote")));

        List<ApiType> b1 = seedList();
        callK7(b1);
        check("B_apiTypes_size3", K7.a.lastSize == 3);
        check("B_apiTypes_has_coze", K7.a.lastHasCoze);
        List<ApiType> b2 = seedList();
        callK7(b2);
        check("B_apiTypes_no_dup", K7.a.lastSize == 3);
        check("B_coze_base_override", "http://127.0.0.1:8081/".equals(CozeClient.Companion.b()));

        // ---- C: coze_base 空 ----
        Hook.CFG.put(Store.K_COZE_BASE, "");
        check("C_coze_base_empty_keeps_default", CozeClient.DEFAULT_URL.equals(CozeClient.Companion.b()));

        // ---- D: agent_type 空 ----
        Hook.CFG.put(Store.K_AGENT_TYPE, "");
        check("D_agentType_empty_keeps_original", "remote".equals(buildAgentType("remote")));

        // ---- F: loopback relay tokenization (regression: second after-hook on CozeClient$a#b
        //         used to be overwritten by ChatGate's hook -> missing /r/<token>/ -> VsServer 403) ----
        Hook.CFG.put(Store.K_CHAT_ROUTE, "true");
        Hook.CFG.put(Store.K_COZE_BASE, "http://127.0.0.1:9100/");
        VsBridge.token = "tok123";
        Hook.APP = new Context();
        check("F_coze_base_tokenized", "http://127.0.0.1:9100/r/tok123/".equals(CozeClient.Companion.b()),
                String.valueOf(CozeClient.Companion.b()));
        Hook.CFG.put(Store.K_COZE_BASE, "http://127.0.0.1:9100");
        check("F_coze_base_tokenized_no_slash", "http://127.0.0.1:9100/r/tok123/".equals(CozeClient.Companion.b()),
                String.valueOf(CozeClient.Companion.b()));
        Hook.CFG.put(Store.K_COZE_BASE, "http://localhost:9100/");
        check("F_coze_base_localhost_tokenized", "http://localhost:9100/r/tok123/".equals(CozeClient.Companion.b()),
                String.valueOf(CozeClient.Companion.b()));
        Hook.CFG.put(Store.K_COZE_BASE, "http://127.0.0.1:9100/r/existing/");
        check("F_coze_base_token_idempotent", "http://127.0.0.1:9100/r/existing/".equals(CozeClient.Companion.b()),
                String.valueOf(CozeClient.Companion.b()));
        Hook.CFG.put(Store.K_COZE_BASE, "https://api.coze.cn/");
        check("F_coze_base_non_loopback_untouched", "https://api.coze.cn/".equals(CozeClient.Companion.b()),
                String.valueOf(CozeClient.Companion.b()));
        Hook.CFG.put(Store.K_COZE_BASE, "http://127.0.0.1:9100/");
        VsBridge.token = "";
        check("F_coze_base_empty_token_untokenized", "http://127.0.0.1:9100/".equals(CozeClient.Companion.b()),
                String.valueOf(CozeClient.Companion.b()));
        VsBridge.token = "tok123";
        Hook.APP = null;
        callK7(seedList()); // caches Context from K7.a#a(Context, config, list)
        check("F_coze_base_ctx_fallback_k7", "http://127.0.0.1:9100/r/tok123/".equals(CozeClient.Companion.b()),
                String.valueOf(CozeClient.Companion.b()));
        Hook.APP = new Context();
        check("F_single_hook_on_coze_base", XposedBridge.hookCount(CozeClient.a.class.getDeclaredMethod("b")) == 1,
                "hooks=" + XposedBridge.hookCount(CozeClient.a.class.getDeclaredMethod("b")));
        check("F_redact_base_masks_token", "http://127.0.0.1:9100/r/***/".equals(ChatGate.redactBase("http://127.0.0.1:9100/r/tok123/")),
                ChatGate.redactBase("http://127.0.0.1:9100/r/tok123/"));

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
