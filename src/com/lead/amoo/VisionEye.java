package com.lead.amoo;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 视觉 + 控件同步双方案引擎（VisionEye）：
 * 1. 当官方 auto（stepclaw.exec 文本通道）或控件树稀疏/空白页面（如微信、WebView、Flutter、自绘界面）需要看屏时，
 *    并行拉取「无障碍控件树（VsUi.dump）」与「0.1~0.9 坐标标尺截图 + 视觉模型识别」，同步融合返回；
 * 2. 融合算法（fuseDualChannels）把视觉识别元素与无障碍节点按坐标临近度与文字匹配合并：
 *    - 双通道命中标记 src="both"（采用控件中心精确坐标）；
 *    - 仅视觉命中标记 src="vision"（补齐微信/WebView/图标等控件树缺失元素）；
 *    - 仅控件命中标记 src="a11y"；
 * 3. 自动将视觉识别消耗的精确/估算 Token 记入 AuditStore（purpose=vision_eye）。
 */
final class VisionEye {
    private static final String TAG = "AmooVisionEye";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 42000;
    private static final Pattern PAT_THINK = Pattern.compile("<think>[\\s\\S]*?</think>", Pattern.CASE_INSENSITIVE);
    private static final ExecutorService DUAL_POOL = Executors.newFixedThreadPool(4);

    private VisionEye() { }

    static final class DualCapture {
        JSONObject screen;        // compact a11y nodes
        JSONObject vision;        // structured vision analysis (may be null if not triggered)
        JSONArray dualElements;   // fused dual-channel elements
        String shotPath = "";
        boolean visionRan = false;
    }

    /** 并行执行「控件树采集」与「截图+视觉模型识别」，同步返回融合后的双方案视图。 */
    static DualCapture captureDual(final Context ctx, final int slot, final int displayId,
                                   final int screenW, final int screenH, final String question,
                                   final String existingShotPath, final boolean alwaysVision,
                                   final String route, final String sessionId) {
        final DualCapture dc = new DualCapture();
        final int sw = screenW > 0 ? screenW : 1200;
        final int sh = screenH > 0 ? screenH : 2670;

        // 通道 A：无障碍控件树（异步启动，与通道 B 真正同步并行）
        Future<JSONObject> a11yFuture = DUAL_POOL.submit(new Callable<JSONObject>() {
            @Override public JSONObject call() {
                try {
                    if (displayId < 0) {
                        JSONObject empty = new JSONObject();
                        empty.put("ok", false);
                        empty.put("nodes", new JSONArray());
                        return empty;
                    }
                    String dump = VsUi.dump(displayId);
                    JSONObject compact = OfficialAutoBridge.compactNodesSummary(dump, sw, sh, 85);
                    compact.put("displayId", displayId);
                    return compact;
                } catch (Throwable t) {
                    JSONObject err = new JSONObject();
                    try { err.put("ok", false); err.put("nodes", new JSONArray()); err.put("error", String.valueOf(t)); } catch (Throwable ignore) { }
                    return err;
                }
            }
        });

        // 若调用方要求始终双方案（如 vs_see），立刻并行启动通道 B（截图 + 视觉识别）
        Future<JSONObject> visionFuture = null;
        if (alwaysVision && ctx != null) {
            visionFuture = DUAL_POOL.submit(new Callable<JSONObject>() {
                @Override public JSONObject call() {
                    String path = existingShotPath;
                    if (path == null || path.isEmpty()) {
                        try {
                            String sr = VsScreen.see(ctx, slot);
                            JSONObject so = new JSONObject(sr);
                            if (so.optBoolean("ok", false)) path = so.optString("path", "");
                        } catch (Throwable ignore) { }
                    }
                    dc.shotPath = path == null ? "" : path;
                    return analyzeScreenshot(ctx, dc.shotPath, question, route, sessionId);
                }
            });
        }

        try {
            dc.screen = a11yFuture.get(10L, TimeUnit.SECONDS);
        } catch (Throwable t) {
            dc.screen = new JSONObject();
            try { dc.screen.put("ok", false); dc.screen.put("nodes", new JSONArray()); } catch (Throwable ignore) { }
        }

        int a11yCount = dc.screen != null && dc.screen.optJSONArray("nodes") != null
                ? dc.screen.optJSONArray("nodes").length() : 0;

        if (visionFuture != null) {
            dc.visionRan = true;
            try {
                dc.vision = visionFuture.get(48L, TimeUnit.SECONDS);
            } catch (Throwable t) {
                dc.vision = errorVision("视觉识别超时: " + t);
            }
        } else if (a11yCount <= 4 && ctx != null && displayId >= 0) {
            // 控件树为空或极稀疏（如微信/WebView/Flutter）：自动无缝切入视觉通道补齐，杜绝误判“画面空白”
            dc.visionRan = true;
            String path = existingShotPath;
            if (path == null || path.isEmpty()) {
                try {
                    String sr = VsScreen.see(ctx, slot);
                    JSONObject so = new JSONObject(sr);
                    if (so.optBoolean("ok", false)) path = so.optString("path", "");
                } catch (Throwable ignore) { }
            }
            dc.shotPath = path == null ? "" : path;
            dc.vision = analyzeScreenshot(ctx, dc.shotPath,
                    (question != null && !question.isEmpty()) ? question : "控件树未读取到完整页面，请视觉识别当前屏幕全部可读文字、数值与可点击入口坐标",
                    route, sessionId);
        }

        JSONArray a11yNodes = dc.screen != null ? dc.screen.optJSONArray("nodes") : null;
        JSONArray visElems = dc.vision != null ? dc.vision.optJSONArray("elements") : null;
        dc.dualElements = fuseDualChannels(a11yNodes, visElems, 90);
        return dc;
    }

    /** 调用户配置的自定义视觉模型分析带 0.1~0.9 坐标标尺的截图。 */
    static JSONObject analyzeScreenshot(Context ctx, String imagePath, String question, String route, String sessionId) {
        long t0 = SystemClock.uptimeMillis();
        if (imagePath == null || imagePath.trim().isEmpty()) {
            return errorVision("截图路径为空，无法执行视觉识别");
        }
        JSONObject cfg = CfgClient.get(ctx);
        AiReviewer.ReviewConfig rc = AiReviewer.resolveConfig(cfg);
        // 优先使用第三方对话模型（若未专门指定审批模型或需要视觉能力）
        String base = Store.str(cfg, Store.K_BASE_URL, "").trim();
        String key = Store.str(cfg, Store.K_API_KEY, "").trim();
        String model = pickVisionModel(cfg, rc);
        if (base.isEmpty() || model.isEmpty()) {
            return errorVision("未配置第三方视觉模型 API（base_url / model）");
        }

        String dataUrl = ChatRelay.encodeScreenshotAsJpegDataUrl(imagePath, 960, 78, true);
        if (dataUrl == null || dataUrl.isEmpty()) {
            return errorVision("无法读取或编码截图文件: " + imagePath);
        }

        String url = AiReviewer.buildCompletionsUrl(base);
        String sysPrompt = buildVisionSystemPrompt();
        String userText = buildVisionUserPrompt(question);
        HttpURLConnection conn = null;
        try {
            JSONArray parts = new JSONArray();
            JSONObject tp = new JSONObject();
            tp.put("type", "text");
            tp.put("text", userText);
            parts.put(tp);

            JSONObject iu = new JSONObject();
            iu.put("url", dataUrl);
            iu.put("detail", "auto");
            JSONObject ip = new JSONObject();
            ip.put("type", "image_url");
            ip.put("image_url", iu);
            parts.put(ip);

            JSONArray msgs = new JSONArray();
            JSONObject sm = new JSONObject();
            sm.put("role", "system");
            sm.put("content", sysPrompt);
            msgs.put(sm);
            JSONObject um = new JSONObject();
            um.put("role", "user");
            um.put("content", parts);
            msgs.put(um);

            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("messages", msgs);
            body.put("stream", false);
            body.put("temperature", 0);
            body.put("max_tokens", 3200);
            body.put("reasoning_effort", "none");

            String respText = "";
            int code = 0;
            for (int attempt = 0; attempt < 3; attempt++) {
                byte[] bytes = body.toString().getBytes("UTF-8");
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setUseCaches(false);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Connection", "close");
                if (!key.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + key);
                OutputStream os = conn.getOutputStream();
                os.write(bytes);
                os.flush();
                os.close();

                code = conn.getResponseCode();
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                respText = readAll(in);
                conn.disconnect();
                conn = null;
                if (code == 400 && body.has("reasoning_effort")
                        && respText.toLowerCase(Locale.US).contains("reasoning")) {
                    if (attempt == 0 && "none".equals(body.optString("reasoning_effort"))) {
                        body.put("reasoning_effort", "low");
                    } else {
                        body.remove("reasoning_effort");
                    }
                    continue;
                }
                break;
            }
            long dt = SystemClock.uptimeMillis() - t0;

            if (code >= 400) {
                Log.w(TAG, "vision HTTP " + code + " model=" + model + " err=" + cut(respText, 240));
                return errorVision("视觉模型 HTTP " + code + ": " + cut(respText, 180));
            }

            JSONObject resp = new JSONObject(respText);
            String reply = "";
            String reasonFallback = "";
            JSONArray ch = resp.optJSONArray("choices");
            if (ch != null && ch.length() > 0) {
                JSONObject m = ch.getJSONObject(0).optJSONObject("message");
                if (m != null) {
                    reply = m.optString("content", "");
                    reasonFallback = m.optString("reasoning_content", "");
                }
            }
            if ((reply == null || reply.trim().isEmpty()) && reasonFallback != null && !reasonFallback.trim().isEmpty()) {
                // Only salvage a valid JSON block from reasoning_content; never leak raw thinking prose into summary!
                int s = reasonFallback.lastIndexOf('{');
                int e = reasonFallback.lastIndexOf('}');
                if (s >= 0 && e > s) {
                    reply = reasonFallback.substring(s, e + 1);
                } else {
                    reply = "{\"page\":\"视觉识别\",\"blank\":false,\"summary\":\"视觉模型思考超时未返回结构化结果，请重试或缩小问题范围\",\"texts\":[],\"elements\":[]}";
                }
            }

            int pTok = 0, cTok = 0, rTok = 0;
            boolean exact = false;
            JSONObject usage = resp.optJSONObject("usage");
            if (usage != null && (usage.optInt("prompt_tokens", 0) > 0 || usage.optInt("total_tokens", 0) > 0)) {
                pTok = usage.optInt("prompt_tokens", 0);
                cTok = usage.optInt("completion_tokens", 0);
                JSONObject cdet = usage.optJSONObject("completion_tokens_details");
                if (cdet != null) rTok = cdet.optInt("reasoning_tokens", 0);
                exact = true;
            } else {
                pTok = 1200 + ChatRelay.estimateTokens(sysPrompt) + ChatRelay.estimateTokens(userText);
                cTok = ChatRelay.estimateTokens(reply);
            }
            AuditStore.recordTokenUsage(ctx, route == null ? "official_auto" : route, "vision_eye",
                    sessionId, model, pTok, cTok, rTok, 0, exact, dt);

            JSONObject parsed = parseVisionResponse(reply, model, dt);
            Log.i(TAG, "vision ok model=" + model + " dt=" + dt + "ms page=" + parsed.optString("page", "")
                    + " elems=" + (parsed.optJSONArray("elements") != null ? parsed.optJSONArray("elements").length() : 0));
            return parsed;
        } catch (Throwable t) {
            Log.w(TAG, "vision err: " + t);
            return errorVision("视觉识别异常: " + t);
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) { }
        }
    }

    static String pickVisionModel(JSONObject cfg, AiReviewer.ReviewConfig rc) {
        String m = Store.str(cfg, Store.K_THIRD_MODEL, "").trim();
        if (m.isEmpty()) {
            String cur = Store.str(cfg, Store.K_MODEL, "").trim();
            if (!cur.isEmpty() && !"auto".equalsIgnoreCase(cur) && !ModelApi.isImageModel(cur, cfg)) m = cur;
        }
        if (m.isEmpty() && rc != null && rc.model != null && !rc.model.isEmpty()) m = rc.model;
        if (m.isEmpty()) {
            List<String> cached = ModelApi.cached();
            if (cached != null) {
                for (int i = 0; i < cached.size(); i++) {
                    String cand = cached.get(i);
                    if (cand != null && !cand.trim().isEmpty() && !ModelApi.isImageModel(cand, cfg)) {
                        m = cand.trim();
                        break;
                    }
                }
            }
        }
        return m;
    }

    static String buildVisionSystemPrompt() {
        return "你是手机屏幕视觉识别器。图片已叠加 0.1~0.9 青色坐标网格（顶部为 fx 横坐标 0..1，左右为 fy 纵坐标 0..1，橙色短线为 0.05 刻度）。\n"
                + "请准确读取屏幕上的真实页面、全部关键文字/金额/数字/状态，以及重要可点击按钮或入口的中心归一化坐标 (fx, fy，精确到小数点后 2 位)。\n"
                + "严禁编造画面中没有的数字或金额；如果画面确实是纯黑屏/锁屏/空白，请如实在 page 与 summary 中说明。\n"
                + "只输出一段合法 JSON，不要附带任何额外解释：\n"
                + "{\"page\":\"当前应用与页面名称\",\"blank\":false,\"summary\":\"用简洁中文总结画面核心内容与数字/金额/状态\",\"texts\":[\"关键可见文字1\",\"关键文字2\"],\"elements\":[{\"t\":\"按钮或入口文字\",\"d\":\"简短类型如tab/button/input/item\",\"fx\":0.88,\"fy\":0.96}]}";
    }

    static String buildVisionUserPrompt(String question) {
        if (question == null || question.trim().isEmpty()) {
            return "请识别这张手机截图中的页面内容、全部重要文字/数值，以及所有主要可点击按钮/标签页/菜单项的精确 (fx, fy) 坐标。";
        }
        return "任务关注点：" + cut(question.trim(), 300)
                + "\n请重点读取与关注点相关的文字、金额/数值与入口，同时列出屏幕主要可点击控件的精确 (fx, fy) 坐标。";
    }

    /** 解析视觉模型返回的 JSON（容错 <think> 与 markdown 代码块）。 */
    static JSONObject parseVisionResponse(String raw, String model, long durationMs) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("model", model == null ? "" : model);
            out.put("duration_ms", Math.max(0L, durationMs));
            if (raw == null || raw.trim().isEmpty()) {
                out.put("ok", false);
                out.put("error", "视觉模型返回空内容");
                out.put("elements", new JSONArray());
                return out;
            }
            String cleaned = PAT_THINK.matcher(raw).replaceAll("").trim();
            if (cleaned.startsWith("```")) {
                int nl = cleaned.indexOf('\n');
                if (nl >= 0) cleaned = cleaned.substring(nl + 1);
                int ef = cleaned.lastIndexOf("```");
                if (ef >= 0) cleaned = cleaned.substring(0, ef);
                cleaned = cleaned.trim();
            }
            String slice = extractFirstJson(cleaned);
            if (slice == null) {
                // Non-JSON plain text fallback: still return the useful visual description!
                out.put("page", "视觉识别");
                out.put("blank", false);
                out.put("summary", cut(cleaned, 1200));
                out.put("texts", new JSONArray());
                out.put("elements", new JSONArray());
                return out;
            }
            JSONObject parsed = new JSONObject(slice);
            out.put("page", cut(parsed.optString("page", ""), 80));
            out.put("blank", parsed.optBoolean("blank", false));
            out.put("summary", cut(parsed.optString("summary", ""), 1200));
            JSONArray texts = parsed.optJSONArray("texts");
            out.put("texts", texts != null ? texts : new JSONArray());

            JSONArray rawElems = parsed.optJSONArray("elements");
            JSONArray normElems = new JSONArray();
            if (rawElems != null) {
                int cap = Math.min(rawElems.length(), 45);
                for (int i = 0; i < cap; i++) {
                    JSONObject e = rawElems.optJSONObject(i);
                    if (e == null) continue;
                    String t = e.optString("t", e.optString("text", "")).trim();
                    String d = e.optString("d", e.optString("desc", e.optString("type", ""))).trim();
                    double fx = clamp01(e.optDouble("fx", -1.0));
                    double fy = clamp01(e.optDouble("fy", -1.0));
                    if (fx < 0 || fy < 0) continue;
                    if (t.isEmpty() && d.isEmpty()) continue;
                    JSONObject ne = new JSONObject();
                    if (!t.isEmpty()) ne.put("t", cut(t, 48));
                    if (!d.isEmpty() && !d.equals(t)) ne.put("d", cut(d, 36));
                    ne.put("c", 1);
                    ne.put("fx", Math.round(fx * 1000.0) / 1000.0);
                    ne.put("fy", Math.round(fy * 1000.0) / 1000.0);
                    normElems.put(ne);
                }
            }
            out.put("elements", normElems);
            return out;
        } catch (Throwable t) {
            return errorVision("视觉结果解析失败: " + t);
        }
    }

    /**
     * 融合无障碍控件树与视觉识别结果（同步双方案）：
     * - 坐标临近（曼哈顿距离 <= 0.08）且文本重合的条目合并为 src="both"（保留无障碍精确坐标 + 视觉语义）；
     * - 视觉独有条目保留为 src="vision"（解决微信/WebView/图标控件树缺失）；
     * - 控件独有条目保留为 src="a11y"。
     */
    static JSONArray fuseDualChannels(JSONArray a11yNodes, JSONArray visionElems, int maxItems) {
        JSONArray out = new JSONArray();
        int cap = maxItems > 0 ? maxItems : 90;
        List<JSONObject> merged = new ArrayList<JSONObject>();
        try {
            if (a11yNodes != null) {
                for (int i = 0; i < a11yNodes.length(); i++) {
                    JSONObject n = a11yNodes.optJSONObject(i);
                    if (n == null) continue;
                    JSONObject copy = new JSONObject(n.toString());
                    copy.put("src", "a11y");
                    merged.add(copy);
                }
            }
            if (visionElems != null) {
                for (int i = 0; i < visionElems.length(); i++) {
                    JSONObject ve = visionElems.optJSONObject(i);
                    if (ve == null) continue;
                    double vfx = ve.optDouble("fx", -1.0);
                    double vfy = ve.optDouble("fy", -1.0);
                    String vt = ve.optString("t", "").trim();
                    String vd = ve.optString("d", "").trim();
                    if (vfx < 0 || vfy < 0) continue;

                    JSONObject matched = null;
                    for (int j = 0; j < merged.size(); j++) {
                        JSONObject an = merged.get(j);
                        double afx = an.optDouble("fx", -1.0);
                        double afy = an.optDouble("fy", -1.0);
                        double dist = Math.abs(afx - vfx) + Math.abs(afy - vfy);
                        String at = an.optString("t", "").trim();
                        String ad = an.optString("d", "").trim();
                        boolean labelMatch = !vt.isEmpty() && (vt.equalsIgnoreCase(at) || vt.equalsIgnoreCase(ad)
                                || (!at.isEmpty() && (at.contains(vt) || vt.contains(at))));
                        if ((dist <= 0.06 && (labelMatch || (at.isEmpty() && ad.isEmpty()))) || (labelMatch && dist <= 0.14)) {
                            matched = an;
                            break;
                        }
                    }
                    if (matched != null) {
                        matched.put("src", "both");
                        if (matched.optString("t", "").isEmpty() && !vt.isEmpty()) matched.put("t", vt);
                        if (matched.optString("d", "").isEmpty() && !vd.isEmpty()) matched.put("d", vd);
                        matched.put("c", 1);
                    } else {
                        JSONObject vcopy = new JSONObject(ve.toString());
                        vcopy.put("src", "vision");
                        merged.add(vcopy);
                    }
                }
            }
            int limit = Math.min(merged.size(), cap);
            for (int i = 0; i < limit; i++) out.put(merged.get(i));
        } catch (Throwable ignore) { }
        return out;
    }

    private static JSONObject errorVision(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg == null ? "vision error" : msg);
            o.put("elements", new JSONArray());
        } catch (Throwable ignore) { }
        return o;
    }

    private static double clamp01(double v) {
        if (v < 0.0) return -1.0;
        if (v > 1.0 && v <= 100.0) v = v / 100.0;
        if (v > 1.0) return -1.0;
        return v;
    }

    private static String extractFirstJson(String s) {
        if (s == null) return null;
        int start = s.indexOf('{');
        if (start < 0) return null;
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return s.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
