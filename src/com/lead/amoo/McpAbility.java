package com.lead.amoo;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.UUID;

/**
 * MCP 通道（模块侧）：绑定 ability 的 TaskRobotMCPService，开一个会话，用 McpClient 跑 JSON-RPC。
 *
 * 事实来源（docs/AMOO-方案-虚拟屏_安装_API.md §30–§33）：
 *  · action  com.stepos.mcp.sdk.TOOLS_SERVICE（清单 meta-data: mcp.tools / tools.ext）
 *  · service com.stepos.taskrobot.ability.TaskRobotMCPService（exported，permission ACCESS_MCP_SERVICES）
 *  · binder  com.stepos.mcp.sdk.IMCPBinderService（register(sessionId, cb)/request(sessionId, payload)/unregister）
 *  · 回调    com.stepos.mcp.sdk.IMCPBinderCallback（onSuccess(String)/onFailure(String)，transact code 1/2）
 *
 * 默认不启用（只有实验面板会调），绑定失败只打日志。
 */
final class McpAbility {

    static final String PKG = "com.stepos.ability";
    static final String ACTION = "com.stepos.mcp.sdk.TOOLS_SERVICE";
    static final String SERVICE = "com.stepos.taskrobot.ability.TaskRobotMCPService";
    static final String STUB = "com.stepos.mcp.sdk.IMCPBinderService$Stub";
    static final String CALLBACK = "com.stepos.mcp.sdk.IMCPBinderCallback";

    private static volatile Object sService;
    private static volatile Session sSession;

    private McpAbility() { }

    /** 反射 + 回调代理组成的一层：可离线用替身测，不需要真实 Binder。 */
    static final class Session {
        private final Object service;
        private final Object callback;
        private final String sessionId;

        private final CallbackBinder bridge;

        Session(Object service, Object callback, CallbackBinder bridge, String sessionId) {
            this.service = service;
            this.callback = callback;
            this.bridge = bridge;
            this.sessionId = sessionId;
        }

        /** 把 AIDL 回调接到 MCP 客户端的解析入口。 */
        void attach(final McpClient client) {
            bridge.setListener(new CallbackBinder.Listener() {
                @Override public void onSuccess(String payload) { client.onIncoming(payload); }
                @Override public void onFailure(String message) { client.onError(message); }
            });
        }

        String id() {
            return sessionId;
        }

        void request(String payload) throws Throwable {
            Method m = service.getClass().getMethod("request", String.class, String.class);
            m.invoke(service, sessionId, payload);
        }

        void close() {
            try {
                Method m = service.getClass().getMethod("unregister", String.class);
                m.invoke(service, sessionId);
            } catch (Throwable t) {
                HookBridge.log("mcp unregister", t);
            }
        }
    }

    /** 建立会话：注册回调 + register。传进来的 service 必须是 IMCPBinderService 实现。 */
    static Session newSession(Object service, ClassLoader cl, final String tag) throws Throwable {
        Class<?> cbIf = Class.forName(CALLBACK, false, cl);
        final CallbackBinder bridge = new CallbackBinder(tag);
        Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{cbIf}, new InvocationHandler() {
            @Override public Object invoke(Object p, Method m, Object[] a) {
                String name = m.getName();
                if ("asBinder".equals(name)) return bridge;
                if ("onSuccess".equals(name)) { bridge.onSuccess((String) (a != null && a.length > 0 ? a[0] : null)); return null; }
                if ("onFailure".equals(name)) { bridge.onFailure((String) (a != null && a.length > 0 ? a[0] : null)); return null; }
                if ("toString".equals(name)) return "McpCallback(" + tag + ")";
                if ("hashCode".equals(name)) return Integer.valueOf(System.identityHashCode(p));
                if ("equals".equals(name)) return Boolean.valueOf(p == a[0]);
                return null;
            }
        });

        String sid = UUID.randomUUID().toString();
        Method reg = service.getClass().getMethod("register", String.class, cbIf);
        reg.invoke(service, sid, proxy);
        Session s = new Session(service, proxy, bridge, sid);
        HookBridge.event("mcp session registered " + sid.substring(0, Math.min(8, sid.length())) + " tag=" + tag);
        return s;
    }

    /** 绑定服务（异步）；连上后建会话。 */
    static synchronized void bind(final Context ctx) {
        if (McpAbility.sSession != null || ctx == null) return;
        try {
            Intent i = new Intent(ACTION).setComponent(new ComponentName(PKG, SERVICE));
            boolean ok = ctx.bindService(i, new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                    try {
                        Class<?> stub = Class.forName(STUB, false, ctx.getClassLoader());
                        Object svc = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
                        sService = svc;
                        sSession = newSession(svc, ctx.getClassLoader(), "amoo-lsp");
                        HookBridge.event("mcp service connected session=" + sSession.id());
                    } catch (Throwable t) {
                        HookBridge.log("mcp asInterface/register", t);
                    }
                }

                @Override public void onServiceDisconnected(ComponentName name) {
                    sSession = null;
                    sService = null;
                }
            }, Context.BIND_AUTO_CREATE);
            HookBridge.event("mcp bind attempt=" + ok);
        } catch (Throwable t) {
            HookBridge.log("mcp bindService", t);
        }
    }

    /** 仅供离线装置注入会话（生产路径不用）。 */
    static void installForTest(Object service, ClassLoader cl) throws Throwable {
        sSession = newSession(service, cl, "harness");
        sService = service;
    }

    /** 仅供离线装置：清掉会话，验证「未就绪」分支。 */
    static void clearForTest() {
        sSession = null;
        sService = null;
    }

    static boolean isReady() {
        return sSession != null;
    }

    /** 发一条 JSON-RPC；监听器由调用方给。 */
    static McpClient client(McpClient.Listener listener) {
        final Session s = sSession;
        if (s == null) return null;
        McpClient c = new McpClient(new McpClient.Sink() {
            @Override public void send(String payload) {
                try {
                    s.request(payload);
                } catch (Throwable t) {
                    HookBridge.log("mcp request", t);
                    listener.onError("request failed: " + t);
                }
            }
        }, listener);
        s.attach(c);
        return c;
    }

    /** 把 AIDL 回调（onTransact）转成 Java 回调。 */
    static final class CallbackBinder extends Binder {
        private final String tag;
        private volatile Listener listener;

        interface Listener {
            void onSuccess(String payload);

            void onFailure(String message);
        }

        CallbackBinder(String tag) { this.tag = tag; }

        void setListener(Listener l) { this.listener = l; }

        void onSuccess(String payload) {
            Listener l = listener;
            if (l != null) l.onSuccess(payload);
        }

        void onFailure(String message) {
            Listener l = listener;
            if (l != null) l.onFailure(message);
        }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            try {
                if (code == 1 || code == 2) {
                    data.enforceInterface(CALLBACK);
                    String s = data.readString();
                    if (code == 1) onSuccess(s); else onFailure(s);
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            } catch (Throwable t) {
                HookBridge.log("mcp callback transact", t);
                return false;
            }
        }
    }
}
