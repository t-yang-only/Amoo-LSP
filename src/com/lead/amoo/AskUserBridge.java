package com.lead.amoo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 运行在 com.stepos.ailauncher 宿主进程内的原生选项卡片桥接器：
 * - 跟踪已挂载的 BaseInputView；
 * - 接收 com.lead.amoo 发来的 ACTION_ASK_USER 广播（带本地 X-Amoo-Vs Token 校验）；
 * - 反射构造官方原生 com.stepos.ailauncher.chat.view.P 列表与 fd.p 回调代理，
 *   调用 BaseInputView#bf（必要时回退 FloatingCardController#u1）弹出 Amoo 官方原生选项卡片；
 * - 用户点击选项后，将答案回传 http://127.0.0.1:<port>/vs/ask/reply，绝不结束当前对话。
 */
final class AskUserBridge {
    private static final String CLS_P = "com.stepos.ailauncher.chat.view.P";
    private static final Object LOCK = new Object();
    private static final List<WeakReference<ViewGroup>> LIVE_INPUTS = new ArrayList<WeakReference<ViewGroup>>();
    private static volatile boolean sReceiverRegistered = false;

    private AskUserBridge() { }

    static void onInputAttached(ViewGroup baseInput) {
        if (baseInput == null) return;
        synchronized (LOCK) {
            pruneLocked();
            boolean exists = false;
            for (int i = 0; i < LIVE_INPUTS.size(); i++) {
                if (LIVE_INPUTS.get(i).get() == baseInput) {
                    exists = true;
                    break;
                }
            }
            if (!exists) LIVE_INPUTS.add(new WeakReference<ViewGroup>(baseInput));
        }
        ensureReceiver(baseInput.getContext());
    }

    private static void pruneLocked() {
        Iterator<WeakReference<ViewGroup>> it = LIVE_INPUTS.iterator();
        while (it.hasNext()) {
            ViewGroup v = it.next().get();
            if (v == null) it.remove();
        }
    }

    private static ViewGroup pickActiveInput() {
        synchronized (LOCK) {
            pruneLocked();
            ViewGroup fallback = null;
            for (int i = LIVE_INPUTS.size() - 1; i >= 0; i--) {
                ViewGroup v = LIVE_INPUTS.get(i).get();
                if (v == null || !v.isAttachedToWindow()) continue;
                if (v.isShown()) return v;
                if (fallback == null) fallback = v;
            }
            return fallback;
        }
    }

    private static void ensureReceiver(Context ctx) {
        if (sReceiverRegistered || ctx == null) return;
        synchronized (LOCK) {
            if (sReceiverRegistered) return;
            try {
                Context appCtx = ctx.getApplicationContext();
                if (appCtx == null) appCtx = ctx;
                BroadcastReceiver br = new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent intent) {
                        if (intent == null || !AskUserGate.ACTION_ASK_USER.equals(intent.getAction())) return;
                        handleBroadcast(c, intent);
                    }
                };
                IntentFilter filter = new IntentFilter(AskUserGate.ACTION_ASK_USER);
                if (Build.VERSION.SDK_INT >= 33) {
                    appCtx.registerReceiver(br, filter, Context.RECEIVER_EXPORTED);
                } else {
                    appCtx.registerReceiver(br, filter);
                }
                sReceiverRegistered = true;
                Hook.event("AskUserBridge receiver registered");
            } catch (Throwable t) {
                Hook.log("AskUserBridge.ensureReceiver", t);
            }
        }
    }

    private static boolean verifyToken(Context ctx, String token) {
        if (token == null || token.isEmpty()) return false;
        try {
            Bundle b = ctx.getContentResolver().call(Uri.parse(Store.URI), "vs", null, null);
            String expected = b == null ? "" : b.getString("token", "");
            return !expected.isEmpty() && expected.equals(token);
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static void handleBroadcast(final Context ctx, final Intent intent) {
        final String reqId = intent.getStringExtra("requestId");
        final String sessionId = intent.getStringExtra("sessionId");
        final String inquiriesJson = intent.getStringExtra("inquiriesJson");
        final int port = intent.getIntExtra("port", 9100);
        final String token = intent.getStringExtra("token");
        if (reqId == null || reqId.isEmpty() || inquiriesJson == null || inquiriesJson.isEmpty()) return;
        if (!verifyToken(ctx, token)) {
            Hook.event("AskUserBridge rejected invalid token for " + reqId);
            return;
        }

        final ViewGroup input = pickActiveInput();
        if (input == null) {
            postAsync(port, token, "/vs/ask/ack", ackJson(reqId, false, "no_attached_BaseInputView"));
            return;
        }

        input.post(new Runnable() {
            @Override public void run() {
                try {
                    ClassLoader cl = input.getClass().getClassLoader();
                    Class<?> pCls = Class.forName(CLS_P, false, cl);
                    Constructor<?> pCtor = pCls.getDeclaredConstructor(
                            String.class, List.class, String.class, boolean.class);
                    pCtor.setAccessible(true);

                    JSONArray arr = new JSONArray(inquiriesJson);
                    List<Object> pList = new ArrayList<Object>();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String q = o.optString("question", "").trim();
                        String sub = o.optString("subtitle", "").trim();
                        boolean multi = o.optBoolean("multiSelect", false);
                        JSONArray oa = o.optJSONArray("options");
                        List<String> choices = new ArrayList<String>();
                        if (oa != null) {
                            for (int j = 0; j < oa.length(); j++) {
                                String s = oa.optString(j, "").trim();
                                if (!s.isEmpty()) choices.add(s);
                            }
                        }
                        if (!q.isEmpty() && !choices.isEmpty()) {
                            pList.add(pCtor.newInstance(q, choices, sub, Boolean.valueOf(multi)));
                        }
                    }
                    if (pList.isEmpty()) {
                        postAsync(port, token, "/vs/ask/ack", ackJson(reqId, false, "empty_inquiries"));
                        return;
                    }

                    Method bfMethod = findShowMethod(input.getClass(), "bf");
                    if (bfMethod == null) {
                        postAsync(port, token, "/vs/ask/ack", ackJson(reqId, false, "bf_not_found"));
                        return;
                    }
                    Class<?> onSubmitIface = bfMethod.getParameterTypes()[4];
                    Object onSubmitProxy = Proxy.newProxyInstance(
                            cl,
                            new Class<?>[]{onSubmitIface},
                            new InvocationHandler() {
                                @Override public Object invoke(Object proxy, Method method, Object[] args) {
                                    String mName = method.getName();
                                    if ("toString".equals(mName)) return "AmooAskUserCallback(" + reqId + ")";
                                    if ("hashCode".equals(mName)) return Integer.valueOf(System.identityHashCode(proxy));
                                    if ("equals".equals(mName)) return Boolean.valueOf(args != null && args.length > 0 && args[0] == proxy);
                                    JSONArray ansArr = extractAnswers(args != null && args.length > 0 ? args[0] : null);
                                    JSONObject rep = new JSONObject();
                                    try {
                                        rep.put("requestId", reqId);
                                        rep.put("answers", ansArr);
                                        rep.put("via", "native_card");
                                    } catch (Throwable ignore) { }
                                    postAsync(port, token, "/vs/ask/reply", rep.toString());
                                    return Boolean.TRUE;
                                }
                            });

                    String effSid = (sessionId == null || sessionId.isEmpty()) ? ("amoo-" + reqId) : sessionId;
                    boolean shown = false;
                    Object res = bfMethod.invoke(input, effSid, reqId, pList, "chatview", onSubmitProxy);
                    if (res instanceof Boolean) shown = ((Boolean) res).booleanValue();

                    // Fallback to FloatingCardController#u1 directly if BaseInputView#bf rejected sessionId mismatch
                    // while the chat input is genuinely visible on screen.
                    if (!shown && input.isShown()) {
                        try {
                            Method j8 = input.getClass().getDeclaredMethod("j8");
                            j8.setAccessible(true);
                            Object ctrl = j8.invoke(input);
                            if (ctrl != null) {
                                Method u1 = findShowMethod(ctrl.getClass(), "u1");
                                if (u1 != null) {
                                    Object r2 = u1.invoke(ctrl, effSid, reqId, pList, "chatview", onSubmitProxy);
                                    if (r2 instanceof Boolean) shown = ((Boolean) r2).booleanValue();
                                }
                            }
                        } catch (Throwable t2) {
                            Hook.log("AskUserBridge.u1_fallback", t2);
                        }
                    }

                    Hook.event("AskUserBridge native show req=" + reqId + " shown=" + shown);
                    postAsync(port, token, "/vs/ask/ack",
                            ackJson(reqId, shown, shown ? "" : "host_not_foreground_or_rejected"));
                } catch (Throwable t) {
                    Hook.log("AskUserBridge.show", t);
                    postAsync(port, token, "/vs/ask/ack", ackJson(reqId, false, String.valueOf(t)));
                }
            }
        });
    }

    private static Method findShowMethod(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            for (Method m : c.getDeclaredMethods()) {
                if (!name.equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 5
                        && pt[0] == String.class
                        && pt[1] == String.class
                        && List.class.isAssignableFrom(pt[2])
                        && pt[3] == String.class) {
                    m.setAccessible(true);
                    return m;
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static JSONArray extractAnswers(Object raw) {
        JSONArray arr = new JSONArray();
        if (raw == null) return arr;
        if (raw instanceof Iterable) {
            for (Object item : (Iterable<?>) raw) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) arr.put(s);
                }
            }
        } else if (raw instanceof Map) {
            for (Object val : ((Map<?, ?>) raw).values()) {
                if (val != null) {
                    String s = String.valueOf(val).trim();
                    if (!s.isEmpty()) arr.put(s);
                }
            }
        } else if (raw instanceof Object[]) {
            for (Object item : (Object[]) raw) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) arr.put(s);
                }
            }
        } else {
            String s = String.valueOf(raw).trim();
            if (!s.isEmpty()) arr.put(s);
        }
        return arr;
    }

    private static String ackJson(String reqId, boolean shown, String err) {
        try {
            JSONObject o = new JSONObject();
            o.put("requestId", reqId);
            o.put("shown", shown);
            if (err != null && !err.isEmpty()) o.put("error", err);
            return o.toString();
        } catch (Throwable ignore) {
            return "{\"requestId\":\"" + reqId + "\",\"shown\":" + shown + "}";
        }
    }

    private static void postAsync(final int port, final String token, final String path, final String jsonBody) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection conn = null;
                try {
                    URL u = new URL("http://127.0.0.1:" + port + path);
                    conn = (HttpURLConnection) u.openConnection();
                    conn.setConnectTimeout(2000);
                    conn.setReadTimeout(4000);
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setRequestProperty("X-Amoo-Vs", token);
                    byte[] data = jsonBody.getBytes("UTF-8");
                    OutputStream os = conn.getOutputStream();
                    os.write(data);
                    os.flush();
                    os.close();
                    conn.getResponseCode();
                } catch (Throwable e) {
                    Hook.log("AskUserBridge.post " + path, e);
                } finally {
                    if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) { }
                }
            }
        }, "amoo-ask-post");
        t.setDaemon(true);
        t.start();
    }
}
