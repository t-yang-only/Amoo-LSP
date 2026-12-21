package com.lead.amoo;

import android.os.Parcel;

import com.stepos.mcp.sdk.IMCPBinderCallback;
import com.stepos.mcp.sdk.IMCPBinderService;

/**
 * McpAbility 会话层测试：注入 fake IMCPBinderService（不绑真实服务、不涉真实 Binder），
 * 验证 register/request/unregister 的接线与回调 onTransact(code 1/2) 的分发。
 */
public final class McpAbilityHarness {

    static int pass = 0;
    static int fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("ASSERT " + name + " PASS"); }
        else { fail++; System.out.println("ASSERT " + name + " FAIL  " + detail); }
    }

    public static void main(String[] args) throws Throwable {
        IMCPBinderService fake = new IMCPBinderService();
        ClassLoader cl = McpAbilityHarness.class.getClassLoader();

        McpAbility.Session s = McpAbility.newSession(fake, cl, "harness");
        check("register_once", fake.registered.size() == 1, "registered=" + fake.registered.size());
        check("session_id_matches", fake.registered.get(0).equals(s.id()), "sid mismatch");
        check("callback_is_proxy", fake.lastCallback != null
                && IMCPBinderCallback.class.isInstance(fake.lastCallback), "callback=" + fake.lastCallback);

        // asBinder 必须是能跨进程的 Binder
        Object binder = ((IMCPBinderCallback) fake.lastCallback).asBinder();
        check("callback_binder_type", binder instanceof McpAbility.CallbackBinder, "binder=" + binder);

        // request 原样转发（sessionId + payload）
        s.request("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
        check("request_forwarded", fake.requests.size() == 1
                && fake.requests.get(0).equals(s.id() + "|{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"),
                "requests=" + fake.requests);

        // 回调 transact：code 1 = onSuccess、code 2 = onFailure
        final String[] got = new String[2];
        ((McpAbility.CallbackBinder) binder).setListener(new McpAbility.CallbackBinder.Listener() {
            public void onSuccess(String payload) { got[0] = payload; }
            public void onFailure(String message) { got[1] = message; }
        });

        Parcel p1 = Parcel.obtain();
        p1.setString("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}");
        boolean ok1 = ((McpAbility.CallbackBinder) binder).transact(1, p1, null);
        check("transact_success_code", ok1 && got[0] != null && got[0].contains("\"result\""), "got=" + got[0]);

        Parcel p2 = Parcel.obtain();
        p2.setString("boom");
        boolean ok2 = ((McpAbility.CallbackBinder) binder).transact(2, p2, null);
        check("transact_failure_code", ok2 && "boom".equals(got[1]), "got=" + got[1]);

        // 未知 transact code 交给父类（stub 返回 false）
        Parcel p3 = Parcel.obtain();
        boolean ok3 = ((McpAbility.CallbackBinder) binder).transact(9, p3, null);
        check("transact_unknown_false", !ok3, "unknown code returned true");

        // close 要 unregister
        s.close();
        check("unregister_on_close", fake.unregistered.size() == 1 && fake.unregistered.get(0).equals(s.id()),
                "unregistered=" + fake.unregistered);

        // 客户端接上 Sink 后能把帧发到 request
        McpAbility.Session s2 = McpAbility.newSession(fake, cl, "harness2");
        McpClient client = new McpClient(new McpClient.Sink() {
            public void send(String payload) {
                try { s2.request(payload); } catch (Throwable t) { }
            }
        }, new McpClient.Listener() {
            public void onTools(int c, String r) { }
            public void onToolResult(String t, boolean e, String r) { }
            public void onError(String m) { }
        });
        int before = fake.requests.size();
        client.initialize("amoo-lsp", "0.3");
        check("client_frame_to_service", fake.requests.size() == before + 1
                && fake.requests.get(fake.requests.size() - 1).contains("\"method\":\"initialize\""),
                "requests=" + fake.requests.size());
        s2.close();

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
