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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * StepOS MCP 工具服务：把全部 Amoo LSP 自定义工具（fs_* / sys_cmd / kb_* / vs_*）
 * 注册给系统的 MCP 客户端（com.stepos.ability / 官方 auto Amoo）。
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
    private static final ExecutorService POOL = Executors.newFixedThreadPool(8);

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
        POOL.execute(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject req = new JSONObject(payload);
                    String method = req.optString("method", "");
                    Object id = req.opt("id");
                    if (method.startsWith("notifications/")) return;
                    JSONObject out = new JSONObject();
                    out.put("jsonrpc", "2.0");
                    if (id != null) out.put("id", id);
                    if ("initialize".equals(method)) {
                        JSONObject params = req.optJSONObject("params");
                        String pv = params == null ? "2024-11-05" : params.optString("protocolVersion", "2024-11-05");
                        JSONObject res = new JSONObject();
                        res.put("protocolVersion", pv);
                        res.put("capabilities", new JSONObject().put("tools", new JSONObject()));
                        res.put("serverInfo", new JSONObject().put("name", "amoo-vs").put("version", "0.4"));
                        out.put("result", res);
                    } else if ("tools/list".equals(method)) {
                        JSONObject res = new JSONObject();
                        res.put("tools", loadToolsArray());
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
            }
        });
    }

    private JSONArray loadToolsArray() {
        try {
            JSONObject cat = new JSONObject(ChatRelay.exportToolsCatalogJson(getApplicationContext()));
            JSONArray arr = cat.optJSONArray("tools");
            if (arr != null && arr.length() > 0) return arr;
        } catch (Throwable ignore) { }
        try {
            int rid = getResources().getIdentifier("vs_tools", "raw", getPackageName());
            InputStream is = getResources().openRawResource(rid);
            StringBuilder sb = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            r.close();
            return new JSONArray(sb.toString());
        } catch (Throwable t) {
            Log.w(TAG, "read vs_tools: " + t);
            return new JSONArray();
        }
    }

    private JSONObject callTool(String name, JSONObject args) {
        String text;
        boolean isErr = false;
        try {
            String argsStr = args == null ? "{}" : args.toString();
            text = ChatRelay.execTool(getApplicationContext(), name == null ? "" : name.trim(), argsStr);
            try {
                JSONObject rj = new JSONObject(text);
                if (rj.has("ok") && !rj.optBoolean("ok", true)) isErr = true;
            } catch (Throwable ignore) { }
        } catch (Throwable t) {
            text = "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
            isErr = true;
        }
        try {
            JSONArray content = new JSONArray();
            content.put(new JSONObject().put("type", "text").put("text", text));
            JSONObject res = new JSONObject();
            res.put("content", content);
            res.put("isError", isErr);
            return res;
        } catch (Throwable t) {
            return new JSONObject();
        }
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
