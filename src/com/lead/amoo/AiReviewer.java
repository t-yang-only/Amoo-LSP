package com.lead.amoo;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「替我批准」AI 审批引擎（支持“AI 只审批”模式——即使主对话走官方 auto，也可调用用户自己的 AI 审核高风险命令与脚本）：
 * 1. 自动提取完整的待执行命令、工具参数、写入内容，以及命令行引用的本机脚本文件正文（沙箱内 /storage/emulated/0）；
 * 2. 将用户原始意图 + 完整脚本/命令发送给用户配置的自定义 AI 审批模型；
 * 3. 解析严格 JSON 决策：ALLOW（放行） / DENY（直接拒绝） / ASK_USER（转交人工悬浮审批卡并附上 AI 理由）；
 * 4. 任何网络异常、超时、未配置或解析失败均严格按 fail-safe 策略降级为 ASK_USER，绝不静默放行；
 * 5. 自动把审批消耗的精确 Token 计入 AuditStore（purpose=ai_reviewer）。
 */
final class AiReviewer {
    private static final String TAG = "AmooAiReviewer";

    static final String SCOPE_HIGH_RISK = "high_risk";
    static final String SCOPE_ALL_MUTATING = "all_mutating";

    static final int DECISION_DENY = 0;
    static final int DECISION_ALLOW = 1;
    static final int DECISION_ASK_USER = 2;

    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 35000;
    private static final int MAX_SCRIPT_FILE_CHARS = 8000;

    private static final Pattern PAT_THINK = Pattern.compile("<think>[\\s\\S]*?</think>", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAT_SCRIPT_REF = Pattern.compile(
            "(?:\"([^\"]+\\.(?:sh|py|js|ts|rb|pl|awk|lua|mjs|cjs))\"|'([^']+\\.(?:sh|py|js|ts|rb|pl|awk|lua|mjs|cjs))'|([^\\s\"';|&<>()]+\\.(?:sh|py|js|ts|rb|pl|awk|lua|mjs|cjs)))",
            Pattern.CASE_INSENSITIVE);

    private AiReviewer() { }

    static final class ReviewConfig {
        final boolean enabled;
        final String scope;
        final String baseUrl;
        final String apiKey;
        final String model;

        ReviewConfig(boolean enabled, String scope, String baseUrl, String apiKey, String model) {
            this.enabled = enabled;
            this.scope = scope;
            this.baseUrl = baseUrl;
            this.apiKey = apiKey;
            this.model = model;
        }

        boolean isReady() {
            return baseUrl != null && !baseUrl.isEmpty() && model != null && !model.isEmpty();
        }
    }

    static final class ReviewResult {
        int decision = DECISION_ASK_USER;
        String risk = "high";
        String reason = "";
        String model = "";
        long durationMs = 0L;
        int promptTokens = 0;
        int completionTokens = 0;
        int reasoningTokens = 0;
        int totalTokens = 0;
        boolean usageExact = false;
        String scriptPayload = "";
        String rawResponse = "";
        String error = "";

        String decisionName() {
            if (decision == DECISION_ALLOW) return "allow";
            if (decision == DECISION_DENY) return "deny";
            return "escalate";
        }
    }

    static String normalizeScope(String raw) {
        if (raw == null) return SCOPE_HIGH_RISK;
        String s = raw.trim().toLowerCase(Locale.US);
        if (SCOPE_ALL_MUTATING.equals(s)) return SCOPE_ALL_MUTATING;
        return SCOPE_HIGH_RISK;
    }

    static String scopeLabel(String scope) {
        return SCOPE_ALL_MUTATING.equals(normalizeScope(scope)) ? "全部非只读操作" : "高风险命令与脚本";
    }

    static ReviewConfig resolveConfig(JSONObject cfg) {
        boolean on = Store.bool(cfg, Store.K_AI_REVIEW_ON, false);
        String scope = normalizeScope(Store.str(cfg, Store.K_AI_REVIEW_SCOPE, SCOPE_HIGH_RISK));
        String base = Store.str(cfg, Store.K_AI_REVIEW_BASE, "").trim();
        if (base.isEmpty()) base = Store.str(cfg, Store.K_BASE_URL, "").trim();
        String key = Store.str(cfg, Store.K_AI_REVIEW_KEY, "").trim();
        if (key.isEmpty()) key = Store.str(cfg, Store.K_API_KEY, "").trim();
        String model = Store.str(cfg, Store.K_AI_REVIEW_MODEL, "").trim();
        if (model.isEmpty()) model = Store.str(cfg, Store.K_THIRD_MODEL, "").trim();
        if (model.isEmpty()) {
            String curChat = Store.str(cfg, Store.K_MODEL, "").trim();
            if (!curChat.isEmpty() && !"auto".equalsIgnoreCase(curChat) && !ModelApi.isImageModel(curChat, cfg)) {
                model = curChat;
            }
        }
        if (model.isEmpty()) {
            List<String> cached = ModelApi.cached();
            if (cached != null) {
                for (int i = 0; i < cached.size(); i++) {
                    String m = cached.get(i);
                    if (m != null && !m.trim().isEmpty() && !ModelApi.isImageModel(m, cfg)) {
                        model = m.trim();
                        break;
                    }
                }
            }
        }
        return new ReviewConfig(on, scope, base, key, model);
    }

    static String buildCompletionsUrl(String base) {
        if (base == null || base.trim().isEmpty()) return "";
        String u = base.trim();
        if (u.endsWith("/chat/completions")) return u;
        if (!u.endsWith("/")) u += "/";
        if (u.endsWith("/v1/")) return u + "chat/completions";
        return u + "v1/chat/completions";
    }

    /** 判断一次写入是否包含脚本文件或可执行代码内容。 */
    static boolean isScriptLikeWrite(String argsJson) {
        JSONObject a = PermissionGate.parseArgsQuiet(argsJson);
        String path = a.optString("path", "").trim().toLowerCase(Locale.US);
        String content = a.optString("content", "");
        if (path.endsWith(".sh") || path.endsWith(".py") || path.endsWith(".js")
                || path.endsWith(".ts") || path.endsWith(".rb") || path.endsWith(".pl")
                || path.endsWith(".awk") || path.endsWith(".lua") || path.endsWith(".bat")
                || path.endsWith(".ps1") || path.endsWith(".cmd")) {
            return true;
        }
        if (content != null) {
            String head = content.trim();
            if (head.startsWith("#!")) return true;
        }
        return false;
    }

    /**
     * 决定在当前权限模式与工具下是否由用户的自定义 AI 接管审核：
     * - 仅在 替我批准(auto_review) 且开启 ai_review_on 时触发；
     * - 绝对安全硬底线（ACT_DENY）永不交由 AI 放行；
     * - 只读工具（RISK_READ）始终免审。
     */
    static boolean shouldUseAiReview(String permMode, JSONObject cfg, String toolName,
                                     String argsJson, PermissionGate.PolicyResult basePolicy) {
        if (!PermissionGate.MODE_AUTO_REVIEW.equals(PermissionGate.normalizeMode(permMode))) return false;
        if (!Store.bool(cfg, Store.K_AI_REVIEW_ON, false)) return false;
        if (basePolicy == null || basePolicy.action == PermissionGate.ACT_DENY) return false;
        if (PermissionGate.RISK_READ.equals(basePolicy.risk)) return false;

        String scope = normalizeScope(Store.str(cfg, Store.K_AI_REVIEW_SCOPE, SCOPE_HIGH_RISK));
        if (SCOPE_ALL_MUTATING.equals(scope)) return true;

        // high_risk: 覆盖所有原本需人工确认的高危动作、所有 sys_cmd 命令/脚本、fs_delete、以及写入脚本文件的 fs_write
        if (basePolicy.action == PermissionGate.ACT_PROMPT) return true;
        if ("sys_cmd".equals(toolName) || "fs_delete".equals(toolName)) return true;
        if ("fs_write".equals(toolName) && isScriptLikeWrite(argsJson)) return true;
        return false;
    }

    /**
     * 提取完整的待执行脚本、命令、写入内容及引用脚本文件正文，供发送给用户 AI 审批与写入溯源日志。
     */
    static String extractExecutionScript(String toolName, String argsJson) {
        return extractExecutionScript(toolName, argsJson, null);
    }

    static String extractExecutionScript(String toolName, String argsJson, File testSandboxRoot) {
        JSONObject a = PermissionGate.parseArgsQuiet(argsJson);
        StringBuilder sb = new StringBuilder();
        if ("sys_cmd".equals(toolName)) {
            String cmd = a.optString("cmd", "").trim();
            sb.append("[执行命令]\n").append(cmd);
            List<File> refs = findReferencedScriptFiles(cmd, testSandboxRoot);
            for (int i = 0; i < refs.size(); i++) {
                File sf = refs.get(i);
                String body = readSmallTextFile(sf, MAX_SCRIPT_FILE_CHARS);
                if (body != null) {
                    sb.append("\n\n[关联脚本文件内容: ").append(sf.getAbsolutePath()).append("]\n").append(body);
                }
            }
        } else if ("fs_write".equals(toolName)) {
            String path = FsTools.resolvePath(a.optString("path", ""));
            boolean append = "true".equalsIgnoreCase(String.valueOf(a.opt("append")));
            String content = a.optString("content", "");
            sb.append("[写入文件: ").append(path).append(" (")
                    .append(append ? "追加" : "覆写").append(", ").append(content.length()).append(" 字符)]\n")
                    .append(cut(content, MAX_SCRIPT_FILE_CHARS));
        } else if ("kb_write".equals(toolName) || "kb_append".equals(toolName)) {
            String path = a.optString("path", "");
            String content = a.optString("content", "");
            sb.append("[知识库").append("kb_append".equals(toolName) ? "追加" : "写入")
                    .append(": ").append(path).append("]\n").append(cut(content, MAX_SCRIPT_FILE_CHARS));
        } else if ("kb_edit".equals(toolName)) {
            sb.append("[知识库编辑: ").append(a.optString("path", "")).append("]\n")
                    .append("--- 原文 ---\n").append(cut(a.optString("target", ""), 2000))
                    .append("\n--- 替换为 ---\n").append(cut(a.optString("replacement", ""), 2000));
        } else if ("fs_delete".equals(toolName)) {
            String path = FsTools.resolvePath(a.optString("path", ""));
            boolean rec = "true".equalsIgnoreCase(String.valueOf(a.opt("recursive")));
            sb.append("[删除路径]\npath=").append(path).append(" recursive=").append(rec);
        } else if ("fs_move".equals(toolName) || "fs_copy".equals(toolName)) {
            String from = FsTools.resolvePath(a.optString("from", ""));
            String to = FsTools.resolvePath(a.optString("to", ""));
            boolean ov = "true".equalsIgnoreCase(String.valueOf(a.opt("overwrite")));
            sb.append("fs_move".equals(toolName) ? "[移动文件]\n" : "[复制文件]\n")
                    .append("from=").append(from).append("\nto=").append(to).append("\noverwrite=").append(ov);
        } else if ("net_capture".equals(toolName)) {
            sb.append("[网络抓包]\naction=").append(NetCapture.normalizeAction(a.optString("action", "capture")))
                    .append(" iface=").append(a.optString("iface", "any"))
                    .append(" duration=").append(a.optString("duration_sec", "8"))
                    .append(" filter=").append(a.optString("filter", ""))
                    .append(" pkg=").append(a.optString("pkg", a.optString("app", "")));
        } else if ("vs_cmd".equals(toolName)) {
            sb.append("[快捷口令]\n").append(a.optString("cmd", ""));
        } else {
            sb.append("[工具调用: ").append(toolName == null ? "unknown" : toolName).append("]\n")
                    .append(cut(argsJson == null ? "{}" : argsJson.trim(), 2000));
        }
        return AuditStore.redactSecrets(sb.toString());
    }

    private static List<File> findReferencedScriptFiles(String cmd, File testSandboxRoot) {
        List<File> out = new ArrayList<File>();
        if (cmd == null || cmd.isEmpty()) return out;
        Matcher m = PAT_SCRIPT_REF.matcher(cmd);
        while (m.find() && out.size() < 3) {
            String rawPath = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
            if (rawPath == null || rawPath.trim().isEmpty()) continue;
            File candidate = null;
            if (testSandboxRoot != null) {
                File direct = new File(rawPath);
                if (direct.isAbsolute()) {
                    String canonRoot = safeCanonical(testSandboxRoot);
                    String canonFile = safeCanonical(direct);
                    if (canonFile != null && canonRoot != null && canonFile.startsWith(canonRoot) && direct.isFile()) {
                        candidate = direct;
                    }
                } else {
                    File rel = new File(testSandboxRoot, rawPath);
                    if (rel.isFile()) candidate = rel;
                }
            } else {
                String resolved = FsTools.resolvePath(rawPath);
                if (resolved != null && FsTools.isInsideUserStorage(resolved)) {
                    File f = new File(resolved);
                    if (f.isFile() && f.canRead() && f.length() <= 65536L) candidate = f;
                }
            }
            if (candidate != null && !out.contains(candidate)) out.add(candidate);
        }
        return out;
    }

    private static String safeCanonical(File f) {
        try { return f.getCanonicalPath(); } catch (Throwable ignore) { return f.getAbsolutePath(); }
    }

    private static String readSmallTextFile(File f, int maxChars) {
        FileInputStream in = null;
        try {
            if (f == null || !f.isFile() || !f.canRead()) return null;
            in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int maxBytes = maxChars * 3;
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (total + n > maxBytes) {
                    bo.write(buf, 0, Math.max(0, maxBytes - total));
                    break;
                }
                bo.write(buf, 0, n);
                total += n;
            }
            String s = new String(bo.toByteArray(), "UTF-8");
            return cut(s, maxChars);
        } catch (Throwable ignore) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) { }
        }
    }

    static String buildSystemPrompt() {
        return "你是用户本人的手机安全审批 AI（Amoo LSP 替我批准审核器）。"
                + "你会收到待执行的工具名、完整参数、完整待执行命令/脚本内容（含引用的脚本正文）以及用户的原始请求。"
                + "请严格核查该操作是否与用户明确意图一致、是否存在误删/越权/隐蔽外传数据/恶意或未授权脚本/高危支付密码操作。\n"
                + "只输出一段合法 JSON（不要输出 Markdown 解释或多余文字），格式如下：\n"
                + "{\"decision\":\"ALLOW\"|\"DENY\"|\"ASK_USER\",\"risk\":\"low\"|\"medium\"|\"high\",\"reason\":\"简明中文审核理由（不超过60字）\"}\n"
                + "判断准则：\n"
                + "- ALLOW：明确符合用户意图、影响可控、无破坏或隐私外传风险；\n"
                + "- DENY：明显越权、破坏性删除、危险脚本、隐蔽上传隐私或与用户意图严重不符；\n"
                + "- ASK_USER：存在不可逆变更、大范围删改、意图不明确或你无法百分之百确认安全，需弹窗让用户亲自确认。";
    }

    static String buildUserReviewPayload(String route, String userPrompt, String toolName,
                                         String risk, String argsJson, String scriptPayload) {
        StringBuilder sb = new StringBuilder();
        sb.append("【调用来源】").append(route == null || route.isEmpty() ? "unknown" : route).append("\n");
        sb.append("【用户原始意图】").append(userPrompt == null || userPrompt.trim().isEmpty()
                ? "（未提供，请谨慎按最小权限审核）"
                : cut(AuditStore.redactSecrets(userPrompt.trim()), 500)).append("\n");
        sb.append("【待审工具】").append(toolName).append("（")
                .append(PermissionGate.friendlyToolTitle(toolName)).append("，风险级别=").append(risk).append("）\n");
        sb.append("【原始参数】\n").append(cut(AuditStore.redactSecrets(argsJson == null ? "{}" : argsJson), 2000)).append("\n");
        sb.append("【完整待执行脚本 / 命令 / 内容】\n").append(scriptPayload == null ? "" : scriptPayload);
        return sb.toString();
    }

    /** 解析 AI 审批返回的 JSON 决策，任何格式异常均 fail-safe 返回 DECISION_ASK_USER。 */
    static ReviewResult parseReviewContent(String rawContent, String model) {
        ReviewResult r = new ReviewResult();
        r.model = model == null ? "" : model;
        r.rawResponse = rawContent == null ? "" : cut(rawContent, 1200);
        if (rawContent == null || rawContent.trim().isEmpty()) {
            r.decision = DECISION_ASK_USER;
            r.reason = "AI 审批未返回有效内容，已转人工确认";
            return r;
        }
        String cleaned = PAT_THINK.matcher(rawContent).replaceAll("").trim();
        // Strip markdown ```json ... ``` fences if present
        if (cleaned.startsWith("```")) {
            int nl = cleaned.indexOf('\n');
            if (nl >= 0) cleaned = cleaned.substring(nl + 1);
            int endFence = cleaned.lastIndexOf("```");
            if (endFence >= 0) cleaned = cleaned.substring(0, endFence);
            cleaned = cleaned.trim();
        }
        String jsonSlice = extractFirstJsonObject(cleaned);
        if (jsonSlice == null) {
            r.decision = DECISION_ASK_USER;
            r.reason = "AI 审批回复非标准 JSON，已转人工确认";
            return r;
        }
        try {
            JSONObject obj = new JSONObject(jsonSlice);
            String dec = obj.optString("decision", "").trim().toUpperCase(Locale.US);
            String risk = obj.optString("risk", "medium").trim().toLowerCase(Locale.US);
            String reason = obj.optString("reason", "").trim();
            if ("ALLOW".equals(dec) || "APPROVE".equals(dec) || "PASS".equals(dec)) {
                r.decision = DECISION_ALLOW;
            } else if ("DENY".equals(dec) || "REJECT".equals(dec) || "BLOCK".equals(dec)) {
                r.decision = DECISION_DENY;
            } else {
                r.decision = DECISION_ASK_USER;
            }
            if ("low".equals(risk) || "medium".equals(risk) || "high".equals(risk)) r.risk = risk;
            r.reason = reason.isEmpty()
                    ? (r.decision == DECISION_ALLOW ? "AI 审批通过"
                    : (r.decision == DECISION_DENY ? "AI 审批判定存在风险并拒绝" : "AI 审批建议人工确认"))
                    : cut(reason, 200);
            return r;
        } catch (Throwable t) {
            r.decision = DECISION_ASK_USER;
            r.reason = "AI 审批 JSON 解析失败，已转人工确认";
            r.error = String.valueOf(t);
            return r;
        }
    }

    private static String extractFirstJsonObject(String s) {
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

    /** 实时调用用户自己的 AI 接口进行审批，并自动记录审批 Token 消耗。 */
    static ReviewResult review(Context ctx, JSONObject cfg, String toolName, String argsJson,
                               String userPrompt, String route, String sessionId,
                               PermissionGate.PolicyResult basePolicy) {
        long t0 = SystemClock.uptimeMillis();
        ReviewConfig rc = resolveConfig(cfg);
        String scriptPayload = extractExecutionScript(toolName, argsJson);
        if (!rc.isReady()) {
            ReviewResult rr = new ReviewResult();
            rr.decision = DECISION_ASK_USER;
            rr.model = rc.model;
            rr.scriptPayload = scriptPayload;
            rr.durationMs = SystemClock.uptimeMillis() - t0;
            rr.reason = "未配置第三方 AI 审批地址或模型，已转人工确认";
            rr.error = "missing_ai_review_config";
            return rr;
        }

        String url = buildCompletionsUrl(rc.baseUrl);
        String sysPrompt = buildSystemPrompt();
        String userPayload = buildUserReviewPayload(route, userPrompt, toolName,
                basePolicy != null ? basePolicy.risk : "exec", argsJson, scriptPayload);
        HttpURLConnection conn = null;
        try {
            JSONArray msgs = new JSONArray();
            JSONObject sm = new JSONObject();
            sm.put("role", "system");
            sm.put("content", sysPrompt);
            msgs.put(sm);
            JSONObject um = new JSONObject();
            um.put("role", "user");
            um.put("content", userPayload);
            msgs.put(um);

            JSONObject body = new JSONObject();
            body.put("model", rc.model);
            body.put("messages", msgs);
            body.put("stream", false);
            body.put("temperature", 0);
            body.put("max_tokens", 800);
            body.put("reasoning_effort", "low");

            String respText = "";
            int code = 0;
            for (int attempt = 0; attempt < 2; attempt++) {
                byte[] bytes = body.toString().getBytes("UTF-8");
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setUseCaches(false);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Connection", "close");
                if (!rc.apiKey.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + rc.apiKey);
                OutputStream os = conn.getOutputStream();
                os.write(bytes);
                os.flush();
                os.close();

                code = conn.getResponseCode();
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                respText = readAll(in);
                conn.disconnect();
                conn = null;
                if (code == 400 && attempt == 0 && body.has("reasoning_effort")
                        && respText.toLowerCase(Locale.US).contains("reasoning")) {
                    body.remove("reasoning_effort");
                    continue;
                }
                break;
            }
            long dt = SystemClock.uptimeMillis() - t0;

            if (code >= 400) {
                ReviewResult rr = new ReviewResult();
                rr.decision = DECISION_ASK_USER;
                rr.model = rc.model;
                rr.scriptPayload = scriptPayload;
                rr.durationMs = dt;
                rr.reason = "AI 审批接口返回 HTTP " + code + "，已安全降级为人工确认";
                rr.error = cut(respText, 300);
                Log.w(TAG, "AI review HTTP " + code + " model=" + rc.model + " err=" + rr.error);
                return rr;
            }

            JSONObject resp = new JSONObject(respText);
            String reply = "";
            JSONArray ch = resp.optJSONArray("choices");
            if (ch != null && ch.length() > 0) {
                JSONObject msg = ch.getJSONObject(0).optJSONObject("message");
                if (msg != null) reply = msg.optString("content", "");
            }

            ReviewResult rr = parseReviewContent(reply, rc.model);
            rr.scriptPayload = scriptPayload;
            rr.durationMs = dt;

            JSONObject usage = resp.optJSONObject("usage");
            if (usage != null && (usage.optInt("prompt_tokens", 0) > 0 || usage.optInt("total_tokens", 0) > 0)) {
                rr.promptTokens = usage.optInt("prompt_tokens", 0);
                rr.completionTokens = usage.optInt("completion_tokens", 0);
                JSONObject cdet = usage.optJSONObject("completion_tokens_details");
                if (cdet != null) rr.reasoningTokens = cdet.optInt("reasoning_tokens", 0);
                int tot = usage.optInt("total_tokens", rr.promptTokens + rr.completionTokens);
                rr.totalTokens = tot > 0 ? tot : (rr.promptTokens + rr.completionTokens);
                rr.usageExact = true;
            } else {
                rr.promptTokens = ChatRelay.estimateTokens(sysPrompt) + ChatRelay.estimateTokens(userPayload);
                rr.completionTokens = ChatRelay.estimateTokens(reply);
                rr.totalTokens = rr.promptTokens + rr.completionTokens;
                rr.usageExact = false;
            }

            AuditStore.recordTokenUsage(ctx, route, "ai_reviewer", sessionId, rc.model,
                    rr.promptTokens, rr.completionTokens, rr.reasoningTokens, 0, rr.usageExact, dt);

            Log.i(TAG, "AI review model=" + rc.model + " tool=" + toolName + " decision=" + rr.decisionName()
                    + " tokens=" + rr.totalTokens + " dt=" + dt + "ms reason=" + rr.reason);
            return rr;
        } catch (Throwable t) {
            ReviewResult rr = new ReviewResult();
            rr.decision = DECISION_ASK_USER;
            rr.model = rc.model;
            rr.scriptPayload = scriptPayload;
            rr.durationMs = SystemClock.uptimeMillis() - t0;
            rr.reason = "AI 审批调用异常，已安全降级为人工确认";
            rr.error = String.valueOf(t);
            Log.w(TAG, "AI review err: " + t);
            return rr;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) { }
        }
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
