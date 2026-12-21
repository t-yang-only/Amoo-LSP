package com.lead.amoo;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 对话中交互式选项提问门禁（不结束当前对话，用户选择后在同轮任务中无缝续跑）：
 * 1. 优先通过 ACTION_ASK_USER 广播调起 Amoo 官方原生 AskUser 卡片（BaseInputView#bf + P）；
 * 2. 若 Amoo 不在前台导致原生卡片未展示（700ms 内未 ACK），自动在悬浮图标亮起「有待选问题」提醒标志，
 *    并委托 AskUserOverlay 弹出 Obsidian Glass 悬浮选项卡片（支持单选 / 多选 / 自定义输入）；
 * 3. 用户选中后立即唤醒等待线程，把选择结果以工具返回值交回模型，继续执行后续步骤。
 */
final class AskUserGate {
    private static final String TAG = "AmooAskUserGate";
    static final String ACTION_ASK_USER = "com.lead.amoo.ACTION_ASK_USER";
    static final String HOST_PKG = "com.stepos.ailauncher";

    private static final long NATIVE_ACK_TIMEOUT_MS = 700L;
    private static final long ANSWER_TIMEOUT_SEC = 180L;

    private static final AtomicInteger SEQ = new AtomicInteger(1);
    private static final ConcurrentHashMap<String, PendingAsk> PENDING = new ConcurrentHashMap<String, PendingAsk>();

    private AskUserGate() { }

    static final class QuestionSpec {
        final String question;
        final String subtitle;
        final boolean multiSelect;
        final List<String> options;

        QuestionSpec(String question, String subtitle, boolean multiSelect, List<String> options) {
            this.question = question;
            this.subtitle = subtitle;
            this.multiSelect = multiSelect;
            this.options = options;
        }
    }

    static final class PendingAsk {
        final String requestId;
        final String sessionId;
        final List<QuestionSpec> specs;
        final long createdAt = System.currentTimeMillis();
        final CountDownLatch ackLatch = new CountDownLatch(1);
        final CountDownLatch answerLatch = new CountDownLatch(1);
        volatile boolean nativeShown = false;
        volatile String nativeError = "";
        volatile boolean answered = false;
        volatile boolean cancelled = false;
        volatile String via = "";
        volatile List<String> answers = new ArrayList<String>();

        PendingAsk(String requestId, String sessionId, List<QuestionSpec> specs) {
            this.requestId = requestId;
            this.sessionId = sessionId;
            this.specs = specs;
        }
    }

    /** 纯静态解析 ask_user 参数（支持单题 question+options 与多题 questions 数组，供单测与真机共用）。 */
    static List<QuestionSpec> parseQuestions(String argsJson) {
        List<QuestionSpec> out = new ArrayList<QuestionSpec>();
        try {
            if (argsJson == null || argsJson.trim().isEmpty()) return out;
            JSONObject a = new JSONObject(argsJson);
            JSONArray qs = a.optJSONArray("questions");
            if (qs != null && qs.length() > 0) {
                for (int i = 0; i < qs.length(); i++) {
                    JSONObject item = qs.optJSONObject(i);
                    QuestionSpec sp = parseOne(item);
                    if (sp != null) out.add(sp);
                }
            }
            if (out.isEmpty()) {
                QuestionSpec single = parseOne(a);
                if (single != null) out.add(single);
            }
        } catch (Throwable ignore) { }
        return out;
    }

    private static QuestionSpec parseOne(JSONObject o) {
        if (o == null) return null;
        String q = o.optString("question", o.optString("title", o.optString("prompt", ""))).trim();
        String sub = o.optString("subtitle", o.optString("header", o.optString("description", ""))).trim();
        boolean multi = "true".equalsIgnoreCase(String.valueOf(o.opt("multi_select")))
                || "true".equalsIgnoreCase(String.valueOf(o.opt("multiSelect")));
        List<String> opts = parseOptionsField(o.has("options") ? o.opt("options") : o.opt("choices"));
        if (q.isEmpty() || opts.isEmpty()) return null;
        return new QuestionSpec(q, sub, multi, opts);
    }

    static List<String> parseOptionsField(Object raw) {
        Set<String> dedup = new LinkedHashSet<String>();
        if (raw instanceof JSONArray) {
            JSONArray arr = (JSONArray) raw;
            for (int i = 0; i < arr.length(); i++) {
                Object el = arr.opt(i);
                if (el instanceof JSONObject) {
                    JSONObject jo = (JSONObject) el;
                    String lab = jo.optString("label", jo.optString("text", jo.optString("title", ""))).trim();
                    String desc = jo.optString("description", jo.optString("desc", "")).trim();
                    if (!lab.isEmpty()) {
                        dedup.add(desc.isEmpty() ? lab : (lab + " — " + desc));
                    }
                } else if (el != null) {
                    String s = String.valueOf(el).trim();
                    if (!s.isEmpty()) dedup.add(s);
                }
            }
        } else if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.startsWith("[")) {
                try {
                    return parseOptionsField(new JSONArray(s));
                } catch (Throwable ignore) { }
            }
            if (!s.isEmpty()) {
                String[] parts = s.split("[\\r\\n|｜,，、;；]+");
                for (int i = 0; i < parts.length; i++) {
                    String p = parts[i].trim();
                    if (!p.isEmpty()) dedup.add(p);
                }
            }
        }
        return new ArrayList<String>(dedup);
    }

    static JSONArray toInquiriesJson(List<QuestionSpec> specs) throws Exception {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < specs.size(); i++) {
            QuestionSpec sp = specs.get(i);
            JSONObject jo = new JSONObject();
            jo.put("question", sp.question);
            jo.put("subtitle", sp.subtitle);
            jo.put("multiSelect", sp.multiSelect);
            JSONArray oa = new JSONArray();
            for (int j = 0; j < sp.options.size(); j++) oa.put(sp.options.get(j));
            jo.put("options", oa);
            arr.put(jo);
        }
        return arr;
    }

    /** 格式化最终返回给模型的工具 JSON（纯函数便于单测）。 */
    static String buildResultJson(String requestId, String via, List<String> answers, boolean cancelled, boolean timedOut) {
        try {
            JSONObject o = new JSONObject();
            o.put("requestId", requestId == null ? "" : requestId);
            if (via != null && !via.isEmpty()) o.put("via", via);
            if (cancelled) {
                o.put("ok", false);
                o.put("cancelled", true);
                o.put("error", "用户取消了选项提问，请不要擅自执行，礼貌询问用户下一步需求");
                return o.toString();
            }
            if (timedOut) {
                o.put("ok", false);
                o.put("timedOut", true);
                o.put("error", "等待用户选择超时，请在对话中简短说明当前待决问题");
                return o.toString();
            }
            JSONArray ansArr = new JSONArray();
            StringBuilder joined = new StringBuilder();
            if (answers != null) {
                for (int i = 0; i < answers.size(); i++) {
                    String a = answers.get(i);
                    ansArr.put(a);
                    if (i > 0) joined.append("；");
                    joined.append(a);
                }
            }
            o.put("ok", true);
            o.put("answers", ansArr);
            o.put("selected", joined.toString());
            o.put("note", "用户已完成选择（" + joined.toString() + "），请直接在同一轮对话中按照该选择继续完成任务，不要结束对话");
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 执行交互式选项提问：优先原生 Amoo 选项卡片，前台不可用时无缝回退 Obsidian Glass 悬浮选项窗。 */
    static String ask(Context ctx, String sessionId, String argsJson) {
        List<QuestionSpec> specs = parseQuestions(argsJson);
        if (specs.isEmpty()) {
            return "{\"ok\":false,\"error\":\"ask_user 参数无效：需要提供 question 和至少 1 个 options 选项\"}";
        }
        String reqId = "ask-" + SystemClock.uptimeMillis() + "-" + SEQ.getAndIncrement();
        String effSid = (sessionId == null || sessionId.trim().isEmpty()) ? ("amoo-ask-" + reqId) : sessionId.trim();
        final PendingAsk pa = new PendingAsk(reqId, effSid, specs);
        PENDING.put(reqId, pa);

        AskUserOverlay.Handle overlayHandle = null;
        boolean setFloatAttention = false;

        try {
            String inquiriesJson = toInquiriesJson(specs).toString();
            if (ctx != null && VsServer.portNo() > 0 && !VsServer.tokenValue().isEmpty()) {
                try {
                    Intent it = new Intent(ACTION_ASK_USER);
                    it.setPackage(HOST_PKG);
                    it.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
                    it.putExtra("requestId", reqId);
                    it.putExtra("sessionId", effSid);
                    it.putExtra("inquiriesJson", inquiriesJson);
                    it.putExtra("port", VsServer.portNo());
                    it.putExtra("token", VsServer.tokenValue());
                    ctx.sendBroadcast(it);
                } catch (Throwable t) {
                    Log.w(TAG, "broadcast ACTION_ASK_USER err: " + t);
                }
                try {
                    pa.ackLatch.await(NATIVE_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }

            if (!pa.nativeShown && !pa.answered && !pa.cancelled && ctx != null) {
                Log.i(TAG, "native AskUser not shown (" + pa.nativeError + "), falling back to overlay choice card");
                Runnable onCancel = new Runnable() {
                    @Override public void run() {
                        onReply(reqId, null, true, "float_cancel");
                    }
                };
                try {
                    FloatWin.setAttention(ctx, "choice", "有待选问题", specs.get(0).question, false, null, onCancel);
                    setFloatAttention = true;
                } catch (Throwable ignore) { }
                overlayHandle = AskUserOverlay.show(ctx, pa);
            }

            boolean done = pa.answerLatch.await(ANSWER_TIMEOUT_SEC, TimeUnit.SECONDS);
            if (!done) {
                return buildResultJson(reqId, pa.nativeShown ? "native_card" : "overlay_card", null, false, true);
            }
            return buildResultJson(reqId, pa.via, pa.answers, pa.cancelled, false);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return buildResultJson(reqId, pa.via, null, true, false);
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        } finally {
            PENDING.remove(reqId);
            if (overlayHandle != null) {
                try { overlayHandle.dismiss(); } catch (Throwable ignore) { }
            }
            if (setFloatAttention) {
                try { FloatWin.clearAttention(); } catch (Throwable ignore) { }
            }
        }
    }

    static String onNativeAck(String requestId, boolean shown, String error) {
        PendingAsk pa = requestId == null ? null : PENDING.get(requestId);
        if (pa == null) return "{\"ok\":false,\"error\":\"requestId not found\"}";
        pa.nativeShown = shown;
        pa.nativeError = error == null ? "" : error;
        pa.ackLatch.countDown();
        Log.i(TAG, "nativeAck id=" + requestId + " shown=" + shown + " err=" + pa.nativeError);
        return "{\"ok\":true,\"requestId\":\"" + VsScreen.esc(requestId) + "\",\"shown\":" + shown + "}";
    }

    static String onReply(String requestId, JSONArray answersArr, boolean cancelled, String via) {
        PendingAsk pa = requestId == null ? null : PENDING.get(requestId);
        if (pa == null && (requestId == null || requestId.isEmpty()) && PENDING.size() == 1) {
            pa = PENDING.values().iterator().next();
        }
        if (pa == null) return "{\"ok\":false,\"error\":\"requestId not found\"}";
        if (cancelled) {
            pa.cancelled = true;
            pa.via = (via == null || via.isEmpty()) ? "cancelled" : via;
            pa.answerLatch.countDown();
            return "{\"ok\":true,\"requestId\":\"" + VsScreen.esc(pa.requestId) + "\",\"cancelled\":true}";
        }
        List<String> list = new ArrayList<String>();
        if (answersArr != null) {
            for (int i = 0; i < answersArr.length(); i++) {
                String v = answersArr.optString(i, "").trim();
                if (!v.isEmpty()) list.add(v);
            }
        }
        pa.answers = list;
        pa.answered = true;
        pa.via = (via == null || via.isEmpty()) ? "native_card" : via;
        pa.answerLatch.countDown();
        Log.i(TAG, "reply id=" + pa.requestId + " via=" + pa.via + " answers=" + list);
        return "{\"ok\":true,\"requestId\":\"" + VsScreen.esc(pa.requestId) + "\",\"count\":" + list.size() + "}";
    }

    static String pendingJson() {
        try {
            JSONArray arr = new JSONArray();
            for (PendingAsk pa : PENDING.values()) {
                JSONObject o = new JSONObject();
                o.put("requestId", pa.requestId);
                o.put("sessionId", pa.sessionId);
                o.put("nativeShown", pa.nativeShown);
                o.put("nativeError", pa.nativeError);
                o.put("question", pa.specs.isEmpty() ? "" : pa.specs.get(0).question);
                o.put("elapsedMs", Math.max(0L, System.currentTimeMillis() - pa.createdAt));
                arr.put(o);
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("count", arr.length());
            out.put("pending", arr);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }
}
