package com.lead.amoo;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * ability（com.stepos.ability）进程内的综合桥接：
 * 1. 保留原 TaskRobotManagerImpl#rejectIfDisabled 闸门旁路（persist.stepx.guiagent=1）；
 * 2. Hook AbilityListExecutor#appendGuiAgentIfMissing：把 Amoo LSP 的全部自定义工具
 *    （fs_* / sys_cmd / kb_* / vs_*）动态注入官方 AgentBus ability.list 返回清单，
 *    使官方 auto 模型无需等待云端白名单即可直接发现并调用全部自定义工具与命令；
 * 3. Hook AbilityCallExecutor#execute：拦截官方 auto 下发的自定义工具调用（fs_* / sys_cmd / kb_* / vs_*），
 *    直接通过本地 127.0.0.1:9100/vs/tool 执行并按 AgentBus 契约返回结果，零延迟且不受第三方签名限制。
 */
public final class AbilityGate {

    private static final String TAG = "AmooAbilityGate";
    private static final String CLS = "com.stepos.taskrobot.service.TaskRobotManagerImpl";
    private static final String CLS_CB = "com.stepos.taskrobot.common.ITaskProgressCallback";
    private static final String PROP = "persist.stepx.guiagent";

    private static final String CLS_LIST_EXEC = "com.stepos.ability.agentbusclient.AbilityListExecutor";
    private static final String CLS_CALL_EXEC = "com.stepos.ability.agentbusclient.AbilityCallExecutor";

    private static volatile Field fListExecContext;
    private static volatile Field fCallExecContext;

    private static String prop(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method g = sp.getMethod("get", String.class, String.class);
            Object v = g.invoke(null, key, def);
            return v == null ? def : String.valueOf(v);
        } catch (Throwable t) {
            return def;
        }
    }

    static boolean isCustomToolName(String name) {
        if (name == null || name.isEmpty()) return false;
        return name.startsWith("fs_")
                || name.startsWith("kb_")
                || name.startsWith("vs_")
                || "sys_cmd".equals(name)
                || "ask_user".equals(name);
    }

    static void install(ClassLoader cl) {
        installTaskRobotGate(cl);
        installAgentBusCustomTools(cl);
    }

    private static void installTaskRobotGate(ClassLoader cl) {
        try {
            Class<?> c = Class.forName(CLS, false, cl);
            Class<?> cb = Class.forName(CLS_CB, false, cl);
            Method m = c.getDeclaredMethod("rejectIfDisabled", String.class, cb);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if ("1".equals(prop(PROP, "0"))) {
                            Object id = p.args != null && p.args.length > 0 ? p.args[0] : null;
                            p.setResult(Boolean.FALSE);
                            Hook.event("ability gate OFF prop=1 taskId=" + id);
                        }
                    } catch (Throwable t) {
                        Hook.log("ability gate before", t);
                    }
                }
            });
            XposedBridge.log("AmooLsp: hooked " + CLS + "#rejectIfDisabled (prop=" + PROP + ")");
        } catch (Throwable t) {
            Hook.log("ability gate install", t);
        }
    }

    private static void installAgentBusCustomTools(ClassLoader cl) {
        // 1) Hook AbilityListExecutor#appendGuiAgentIfMissing(List) to inject custom tools into ability.list
        try {
            Class<?> listCls = Class.forName(CLS_LIST_EXEC, false, cl);
            fListExecContext = listCls.getDeclaredField("context");
            fListExecContext.setAccessible(true);
            Method appendMethod = listCls.getDeclaredMethod("appendGuiAgentIfMissing", List.class);
            appendMethod.setAccessible(true);
            XposedBridge.hookMethod(appendMethod, new XC_MethodHook() {
                @Override
                @SuppressWarnings("unchecked")
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length == 0 || !(p.args[0] instanceof List)) return;
                        Context ctx = (Context) fListExecContext.get(p.thisObject);
                        if (ctx == null) return;
                        List<Map<String, Object>> abilities = (List<Map<String, Object>>) p.args[0];
                        int added = injectCustomAbilities(ctx, abilities);
                        XposedBridge.log("AmooLsp: ability.list injected " + added + " custom tools (total=" + abilities.size() + ")");
                    } catch (Throwable t) {
                        Hook.log("ability.list inject", t);
                    }
                }
            });
            XposedBridge.log("AmooLsp: hooked " + CLS_LIST_EXEC + "#appendGuiAgentIfMissing");
        } catch (Throwable t) {
            Hook.log("ability.list hook", t);
        }

        // 2) Hook AbilityCallExecutor#execute(Map, Continuation) to dispatch custom tools directly
        try {
            Class<?> callCls = Class.forName(CLS_CALL_EXEC, false, cl);
            fCallExecContext = callCls.getDeclaredField("context");
            fCallExecContext.setAccessible(true);
            Method execMethod = null;
            for (Method m : callCls.getDeclaredMethods()) {
                if ("execute".equals(m.getName()) && m.getParameterTypes().length == 2
                        && Map.class.isAssignableFrom(m.getParameterTypes()[0])) {
                    execMethod = m;
                    break;
                }
            }
            if (execMethod != null) {
                execMethod.setAccessible(true);
                XposedBridge.hookMethod(execMethod, new XC_MethodHook() {
                    @Override
                    @SuppressWarnings("unchecked")
                    protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args == null || p.args.length < 1 || !(p.args[0] instanceof Map)) return;
                            Map<String, Object> args = (Map<String, Object>) p.args[0];
                            String[] parsed = extractMethodAndParams(args);
                            String method = parsed[0];
                            String paramsJson = parsed[1];
                            if (!isCustomToolName(method)) return;
                            Context ctx = (Context) fCallExecContext.get(p.thisObject);
                            if (ctx == null) return;
                            XposedBridge.log("AmooLsp: ability.call intercepted custom tool=" + method);
                            Map<String, Object> res = invokeLocalTool(ctx, method, paramsJson);
                            p.setResult(res);
                        } catch (Throwable t) {
                            Hook.log("ability.call custom", t);
                        }
                    }
                });
                XposedBridge.log("AmooLsp: hooked " + CLS_CALL_EXEC + "#execute");
            }
        } catch (Throwable t) {
            Hook.log("ability.call hook", t);
        }
    }

    /** 解析 AbilityCallExecutor.execute 的 args（兼容直接字段与 invokeParamsJson 封装）。 */
    static String[] extractMethodAndParams(Map<String, Object> args) {
        String method = "";
        String paramsJson = "{}";
        if (args == null) return new String[]{"", "{}"};
        Object invRaw = args.get("invokeParamsJson");
        if (invRaw instanceof String && !((String) invRaw).trim().isEmpty()) {
            try {
                JSONObject jo = new JSONObject((String) invRaw);
                method = jo.optString("method", "").trim();
                Object po = jo.opt("params");
                if (po instanceof JSONObject) paramsJson = po.toString();
                else if (po instanceof String && !((String) po).trim().isEmpty()) paramsJson = (String) po;
            } catch (Throwable ignore) { }
        }
        if (method.isEmpty()) {
            Object mObj = args.get("method");
            if (mObj instanceof String) method = ((String) mObj).trim();
        }
        if ("{}".equals(paramsJson)) {
            Object pObj = args.get("params");
            if (pObj instanceof Map) {
                try { paramsJson = new JSONObject((Map<?, ?>) pObj).toString(); } catch (Throwable ignore) { }
            } else if (pObj instanceof String && !((String) pObj).trim().isEmpty()) {
                paramsJson = (String) pObj;
            }
        }
        return new String[]{method, paramsJson};
    }

    private static final class LocalEp {
        final int port;
        final String token;
        LocalEp(int port, String token) { this.port = port; this.token = token; }
    }

    private static LocalEp resolveEndpoint(Context ctx) {
        try {
            Bundle b = ctx.getContentResolver().call(Uri.parse(Store.URI), "vs", null, null);
            if (b != null) {
                int p = b.getInt("port", 0);
                String t = b.getString("token", "");
                if (p > 0 && t != null && !t.isEmpty()) return new LocalEp(p, t);
            }
        } catch (Throwable t) {
            Log.w(TAG, "resolveEndpoint err: " + t);
        }
        return null;
    }

    private static int injectCustomAbilities(Context ctx, List<Map<String, Object>> abilities) {
        LocalEp ep = resolveEndpoint(ctx);
        if (ep == null) return 0;
        Set<String> existing = new HashSet<String>();
        for (Map<String, Object> m : abilities) {
            if (m == null) continue;
            Object n1 = m.get("toolName");
            Object n2 = m.get("method");
            if (n1 instanceof String) existing.add((String) n1);
            if (n2 instanceof String) existing.add((String) n2);
        }
        String raw = httpRequest("GET", "http://127.0.0.1:" + ep.port + "/vs/tools", ep.token, null, 4000);
        if (raw == null || raw.isEmpty()) return 0;
        int added = 0;
        try {
            JSONObject jo = new JSONObject(raw);
            JSONArray tools = jo.optJSONArray("tools");
            if (tools == null) return 0;
            for (int i = 0; i < tools.length(); i++) {
                JSONObject t = tools.optJSONObject(i);
                if (t == null) continue;
                String name = t.optString("name", "").trim();
                if (name.isEmpty() || existing.contains(name)) continue;
                String desc = t.optString("description", "");
                Object schemaObj = jsonToJava(t.opt("inputSchema"));
                if (!(schemaObj instanceof Map)) {
                    Map<String, Object> empty = new HashMap<String, Object>();
                    empty.put("type", "object");
                    empty.put("properties", new HashMap<String, Object>());
                    schemaObj = empty;
                }
                Map<String, Object> entry = new LinkedHashMap<String, Object>();
                entry.put("name", name);
                entry.put("toolName", name);
                entry.put("description", desc);
                entry.put("method", name);
                entry.put("functionName", name);
                entry.put("packageName", "com.lead.amoo");
                entry.put("params", schemaObj);
                entry.put("inputSchema", schemaObj);
                entry.put("timeout", Integer.valueOf(name.equals("vs_draw") ? 180 : 60));
                entry.put("callingMethod", "LOCAL");
                entry.put("callType", "MCP");
                abilities.add(entry);
                existing.add(name);
                added++;
            }
        } catch (Throwable t) {
            Log.w(TAG, "injectCustomAbilities parse err: " + t);
        }
        return added;
    }

    private static Map<String, Object> invokeLocalTool(Context ctx, String name, String paramsJson) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        LocalEp ep = resolveEndpoint(ctx);
        if (ep == null) {
            out.put("ok", Boolean.FALSE);
            out.put("errorCode", "AMOO_VS_OFFLINE");
            out.put("errorMessage", "Amoo LSP 本地控制面未运行，请确认 VsService 已启动");
            return out;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("name", name);
            body.put("arguments", paramsJson == null || paramsJson.isEmpty() ? "{}" : paramsJson);
            int readMs = "vs_draw".equals(name) ? 180000 : 45000;
            String resp = httpRequest("POST", "http://127.0.0.1:" + ep.port + "/vs/tool", ep.token, body.toString(), readMs);
            if (resp == null || resp.isEmpty()) {
                out.put("ok", Boolean.FALSE);
                out.put("errorCode", "AMOO_TOOL_EMPTY");
                out.put("errorMessage", "本地工具未返回内容");
                return out;
            }
            boolean toolOk = true;
            String errMsg = null;
            try {
                JSONObject rj = new JSONObject(resp);
                if (rj.has("ok") && !rj.optBoolean("ok", true)) {
                    toolOk = false;
                    errMsg = rj.optString("error", "tool returned ok=false");
                }
            } catch (Throwable ignore) { }
            out.put("ok", Boolean.valueOf(toolOk));
            out.put("content", resp);
            if (!toolOk) {
                out.put("errorCode", "AMOO_TOOL_ERROR");
                out.put("errorMessage", errMsg != null ? errMsg : "tool failed");
            }
            return out;
        } catch (Throwable t) {
            out.put("ok", Boolean.FALSE);
            out.put("errorCode", "AMOO_TOOL_EXCEPTION");
            out.put("errorMessage", String.valueOf(t));
            return out;
        }
    }

    private static Object jsonToJava(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        if (v instanceof JSONObject) {
            JSONObject jo = (JSONObject) v;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            Iterator<String> it = jo.keys();
            while (it.hasNext()) {
                String k = it.next();
                m.put(k, jsonToJava(jo.opt(k)));
            }
            return m;
        }
        if (v instanceof JSONArray) {
            JSONArray ja = (JSONArray) v;
            List<Object> list = new ArrayList<Object>(ja.length());
            for (int i = 0; i < ja.length(); i++) list.add(jsonToJava(ja.opt(i)));
            return list;
        }
        return v;
    }

    private static String httpRequest(String method, String urlStr, String token, String body, int readTimeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(2500);
            c.setReadTimeout(readTimeoutMs);
            c.setUseCaches(false);
            c.setRequestProperty("X-Amoo-Vs", token);
            c.setRequestProperty("Connection", "close");
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                OutputStream os = c.getOutputStream();
                os.write(body.getBytes("UTF-8"));
                os.flush();
                os.close();
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "";
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            Log.w(TAG, "httpRequest " + urlStr + " err: " + t);
            return null;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignore) { }
        }
    }
}
