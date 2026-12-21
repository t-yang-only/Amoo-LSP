package com.lead.amoo;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.concurrent.ConcurrentHashMap;

/**
 * StepOS MCP 工具服务：把虚拟屏能力（vs_open / vs_see / vs_tap / vs_swipe / vs_type / vs_close）
 * 注册给系统的 MCP 客户端（Amoo 的聊天助手）。
 *
 * 契约（同 ability 的 TaskRobotMCPService）：
 *   action  com.stepos.mcp.sdk.TOOLS_SERVICE
 *   binder  com.stepos.mcp.sdk.IMCPBinderService（register / request / unregister，transact 1/2/3）
 *   回调    com.stepos.mcp.sdk.IMCPBinderCallback（onSuccess / onFailure，transact 1/2）
 */
public class VsMcpService extends Service {
    private static final String TAG = "AmooVsMcp";
    private static final String IFACE = "com.stepos.mcp.sdk.IMCPBinderService";
    private static final String CB_IFACE = "com.stepos.mcp.sdk.IMCPBinderCallback";
    private static final ConcurrentHashMap<String, IBinder> CBS = new ConcurrentHashMap<String, IBinder>();

    private final Binder binder = new McpBinder();

    @Override public IBinder onBind(Intent intent) {
        Log.i(TAG, "onBind " + (intent == null ? null : intent.getAction()));
        try { VsServer.install(getApplicationContext()); } catch (Throwable t) { Log.w(TAG, "vs install: " + t); }
        return binder;
    }

    private final class McpBinder extends Binder {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            try {
                if (code == 1) {                      // register(String sessionId, IMCPBinderCallback cb)
                    data.enforceInterface(IFACE);
                    String sid = data.readString();
                    IBinder cb = data.readStrongBinder();
                    if (sid != null && cb != null) CBS.put(sid, cb);
                    if (reply != null) reply.writeNoException();
                    Log.i(TAG, "register " + sid);
                    return true;
                }
                if (code == 2) {                      // request(String sessionId, String payload)
                    data.enforceInterface(IFACE);
                    String sid = data.readString();
                    String payload = data.readString();
                    if (reply != null) reply.writeNoException();
                    dispatch(sid, payload);
                    return true;
                }
                if (code == 3) {                      // unregister(String sessionId)
                    data.enforceInterface(IFACE);
                    String sid = data.readString();
                    if (sid != null) CBS.remove(sid);
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            } catch (Throwable t) {
                Log.w(TAG, "transact " + code + " failed: " + t);
                return false;
            }
        }
    }

    private void dispatch(final String sid, final String payload) {
        new Thread(new Runnable() { @Override public void run() {
            try {
                JSONObject req = new JSONObject(payload);
                String method = req.optString("method", "");
                Object id = req.opt("id");
                if (method.startsWith("notifications/")) return;   // 通知无回包
                JSONObject out = new JSONObject();
                out.put("jsonrpc", "2.0");
                if (id != null) out.put("id", id);
                if ("initialize".equals(method)) {
                    JSONObject params = req.optJSONObject("params");
                    String pv = params == null ? "2024-11-05" : params.optString("protocolVersion", "2024-11-05");
                    JSONObject res = new JSONObject();
                    res.put("protocolVersion", pv);
                    res.put("capabilities", new JSONObject().put("tools", new JSONObject()));
                    res.put("serverInfo", new JSONObject().put("name", "amoo-vs").put("version", "0.1"));
                    out.put("result", res);
                } else if ("tools/list".equals(method)) {
                    JSONObject res = new JSONObject();
                    res.put("tools", new JSONArray(readTools()));
                    out.put("result", res);
                } else if ("tools/call".equals(method)) {
                    JSONObject params = req.optJSONObject("params");
                    String name = params == null ? "" : params.optString("name", "");
                    JSONObject args = params == null ? null : params.optJSONObject("arguments");
                    out.put("result", callTool(name, args));
                } else if ("ping".equals(method)) {
                    out.put("result", new JSONObject());
                } else {
                    out.put("error", new JSONObject().put("code", -32601).put("message", "method not found: " + method));
                }
                send(sid, out.toString());
            } catch (Throwable t) {
                Log.w(TAG, "dispatch failed: " + t);
            }
        } }).start();
    }

    private String readTools() {
        try {
            int rid = getResources().getIdentifier("vs_tools", "raw", getPackageName());
            InputStream is = getResources().openRawResource(rid);
            StringBuilder sb = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            r.close();
            return sb.toString();
        } catch (Throwable t) {
            Log.w(TAG, "read vs_tools: " + t);
            return "[]";
        }
    }

    private JSONObject callTool(String name, JSONObject args) {
        String text;
        try {
            if ("vs_open".equals(name)) {
                String pkg = args == null ? "" : args.optString("pkg", "");
                String a = get("/vs/create");
                String b = get("/vs/launch?pkg=" + URLEncoder.encode(pkg, "UTF-8"));
                text = a + " | " + b;
            } else if ("vs_see".equals(name)) {
                text = get("/vs/see");
            } else if ("vs_tap".equals(name)) {
                if (args != null && args.has("fx") && args.has("fy")) {
                    text = get("/vs/tap?fx=" + args.optDouble("fx", 0.5) + "&fy=" + args.optDouble("fy", 0.5));
                } else if (args != null && args.has("text")) {
                    text = get("/vs/tap?text=" + URLEncoder.encode(args.optString("text", ""), "UTF-8"));
                } else if (args != null && args.has("desc")) {
                    text = get("/vs/tap?desc=" + URLEncoder.encode(args.optString("desc", ""), "UTF-8"));
                } else {
                    text = get("/vs/tap?x=" + (args == null ? 0 : args.optInt("x", 0))
                            + "&y=" + (args == null ? 0 : args.optInt("y", 0)));
                }
            } else if ("vs_nodes".equals(name)) {
                text = get("/vs/nodes");
            } else if ("vs_swipe".equals(name)) {
                text = get("/vs/swipe?fx1=" + args.optDouble("fx1", 0.5) + "&fy1=" + args.optDouble("fy1", 0.5)
                        + "&fx2=" + args.optDouble("fx2", 0.5) + "&fy2=" + args.optDouble("fy2", 0.2)
                        + "&dur=" + args.optInt("dur", 300));
            } else if ("vs_type".equals(name)) {
                String s = args == null ? "" : args.optString("text", "");
                text = get("/vs/type?text=" + URLEncoder.encode(s, "UTF-8"));
            } else if ("vs_close".equals(name)) {
                text = get("/vs/close");
            } else {
                text = "{\"ok\":false,\"error\":\"unknown tool " + name + "\"}";
            }
        } catch (Throwable t) {
            text = "{\"ok\":false,\"error\":\"" + t + "\"}";
        }
        try {
            JSONArray content = new JSONArray();
            content.put(new JSONObject().put("type", "text").put("text", text));
            JSONObject res = new JSONObject();
            res.put("content", content);
            res.put("isError", false);
            return res;
        } catch (Throwable t) {
            return new JSONObject();
        }
    }

    private String get(String path) {
        int port = VsServer.portNo();
        if (port <= 0) {
            try { VsServer.install(getApplicationContext()); Thread.sleep(500); } catch (Throwable ignore) { }
            port = VsServer.portNo();
        }
        if (port <= 0) return "{\"ok\":false,\"error\":\"vs server not running\"}";
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(9000);
            c.setRequestProperty("X-Amoo-Vs", VsServer.tokenValue());
            InputStream in = c.getInputStream();
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
            in.close();
            return sb.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + t + "\"}";
        } finally { if (c != null) c.disconnect(); }
    }

    private void send(String sid, String json) {
        IBinder cb = CBS.get(sid);
        if (cb == null) { Log.w(TAG, "no callback for " + sid); return; }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CB_IFACE);
            data.writeString(json);
            cb.transact(1, data, reply, 0);
        } catch (Throwable t) {
            Log.w(TAG, "send failed: " + t);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
