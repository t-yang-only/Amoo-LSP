package com.lead.amoo;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * 行为统计 + Token 统计 + 命令统计 + 详细溯源审计日志（JSONL 持久化 + 敏感凭据自动脱敏）：
 * 1. 行为统计：对话轮次（官方 auto / 第三方 / 直通命令 / 熄屏任务）、工具调用总数/成功率/耗时/按分类与按工具分布、审批决策分布；
 * 2. Token 统计：精确解析上游 usage（含 prompt / completion / reasoning / cached）与无 usage 时的自动估算，按今日/累计、按模型、按用途（chat/ai_reviewer/compaction/official_auto）统计；
 * 3. 命令统计：所有执行命令与脚本总数、成功/失败/拦截次数、高频命令词（by_bin）与 AI/人工审批去向；
 * 4. 详细溯源日志：按日写入 events-YYYY-MM-DD.jsonl，完整记录时间、路由、会话、用户意图、工具、待执行脚本/命令、审批者与理由、耗时与结果摘要，支持检索与一键导出到 /storage/emulated/0/LLM/audit/。
 */
final class AuditStore {
    private static final String TAG = "AmooAudit";
    private static final Object LOCK = new Object();
    private static final int MAX_LOG_DAYS = 30;
    private static final long MAX_DAY_LOG_BYTES = 8L * 1024L * 1024L;
    private static final int MAX_SCRIPT_CHARS = 8000;
    private static final int MAX_PREVIEW_CHARS = 1200;

    private static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis() % 100000L);
    private static final Map<String, JSONObject> STATS_CACHE = new HashMap<String, JSONObject>();

    // 最近一次官方 auto 对话上下文（由 RouteThinkGate -> /vs/audit/event 上报，供 AI 审批与溯源日志补齐上下文）
    private static volatile String sLastOfficialPrompt = "";
    private static volatile String sLastOfficialSid = "";
    private static volatile long sLastOfficialAt = 0L;

    private static final Pattern PAT_SK = Pattern.compile("sk-[A-Za-z0-9_-]{8,}");
    private static final Pattern PAT_TVLY = Pattern.compile("tvly-[A-Za-z0-9_-]{8,}");
    private static final Pattern PAT_GH = Pattern.compile("gh[pousr]_[A-Za-z0-9]{12,}");
    private static final Pattern PAT_BEARER = Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._-]{12,}");
    private static final Pattern PAT_VS_TOK = Pattern.compile("(?i)(X-Amoo-Vs\\s*[:=]\\s*)[A-Za-z0-9._-]{8,}");

    private AuditStore() { }

    static String lastOfficialPrompt() {
        if (System.currentTimeMillis() - sLastOfficialAt > 30L * 60L * 1000L) return "";
        return sLastOfficialPrompt == null ? "" : sLastOfficialPrompt;
    }

    static String lastOfficialSessionId() {
        if (System.currentTimeMillis() - sLastOfficialAt > 30L * 60L * 1000L) return "";
        return sLastOfficialSid == null ? "" : sLastOfficialSid;
    }

    static void updateOfficialContext(String sessionId, String userPrompt) {
        if (sessionId != null && !sessionId.trim().isEmpty()) sLastOfficialSid = sessionId.trim();
        if (userPrompt != null && !userPrompt.trim().isEmpty()) sLastOfficialPrompt = cut(redactSecrets(userPrompt.trim()), 600);
        sLastOfficialAt = System.currentTimeMillis();
    }

    /** 敏感凭据自动脱敏，确保溯源日志与导出文件永不泄漏 API Key / Token。 */
    static String redactSecrets(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw;
        s = PAT_SK.matcher(s).replaceAll("sk-***");
        s = PAT_TVLY.matcher(s).replaceAll("tvly-***");
        s = PAT_GH.matcher(s).replaceAll("gh_***");
        s = PAT_BEARER.matcher(s).replaceAll("$1***");
        s = PAT_VS_TOK.matcher(s).replaceAll("$1***");
        return s;
    }

    static String toolCategory(String toolName) {
        if (toolName == null || toolName.isEmpty()) return "other";
        if (toolName.startsWith("fs_")) return "file";
        if ("net_capture".equals(toolName)) return "net";
        if ("shop_search".equals(toolName) || "shop_compare".equals(toolName)) return "shop";
        if ("sys_cmd".equals(toolName) || "vs_cmd".equals(toolName)
                || "exec".equals(toolName) || "stepclaw.exec".equals(toolName)) return "cmd";
        if (toolName.startsWith("kb_")) return "kb";
        if ("vs_search".equals(toolName)) return "search";
        if ("vs_draw".equals(toolName)) return "image";
        if ("ask_user".equals(toolName) || "vs_wait_user".equals(toolName)) return "interact";
        if (toolName.startsWith("vs_")) return "ui";
        return "other";
    }

    static boolean isCommandTool(String toolName) {
        return "sys_cmd".equals(toolName) || "vs_cmd".equals(toolName)
                || "net_capture".equals(toolName)
                || "exec".equals(toolName) || "stepclaw.exec".equals(toolName);
    }

    /** 提取命令主程序名（供命令统计 by_bin 排行）。 */
    static String extractCommandBin(String toolName, String scriptOrCmd) {
        if ("net_capture".equals(toolName)) {
            JSONObject a = PermissionGate.parseArgsQuiet(scriptOrCmd);
            String act = NetCapture.normalizeAction(a.optString("action", "capture"));
            return "net:" + act;
        }
        if ("vs_cmd".equals(toolName)) {
            String t = scriptOrCmd == null ? "" : scriptOrCmd.trim();
            if (t.isEmpty()) return "vs_cmd";
            String[] parts = t.split("\\s+");
            return "vs:" + cut(parts[0], 20);
        }
        if (scriptOrCmd == null || scriptOrCmd.trim().isEmpty()) {
            return toolName == null || toolName.isEmpty() ? "unknown" : toolName;
        }
        String firstLine = scriptOrCmd.trim();
        int nl = firstLine.indexOf('\n');
        if (nl >= 0) firstLine = firstLine.substring(0, nl).trim();
        // Strip leading banner line if extractExecutionScript formatted "[执行命令]\n..."
        if (firstLine.startsWith("[执行命令]") && nl >= 0) {
            String rest = scriptOrCmd.substring(nl + 1).trim();
            int nl2 = rest.indexOf('\n');
            firstLine = (nl2 >= 0 ? rest.substring(0, nl2) : rest).trim();
        }
        String[] segs = firstLine.split("[|;&]");
        String head = segs.length > 0 ? segs[0].trim() : firstLine;
        String[] toks = head.split("\\s+");
        for (int i = 0; i < toks.length; i++) {
            String tok = toks[i].trim();
            if (tok.isEmpty()) continue;
            if (tok.contains("=") && !tok.startsWith("-") && !tok.startsWith("/")) continue; // env assignment
            int sl = tok.lastIndexOf('/');
            String bin = sl >= 0 ? tok.substring(sl + 1) : tok;
            bin = bin.replaceAll("[^A-Za-z0-9._:-]", "");
            if (!bin.isEmpty()) return cut(bin.toLowerCase(Locale.US), 28);
        }
        return toolName == null || toolName.isEmpty() ? "cmd" : toolName;
    }

    static File auditDir(Context ctx) {
        if (ctx == null) return null;
        File d = new File(ctx.getFilesDir(), "audit");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String todayStr() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    private static String timeStr(long ts) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date(ts));
    }

    // ---------------------------------------------------------------- Recording APIs

    static void recordTurn(Context ctx, String route, String sessionId, String model,
                           String userPrompt, String thinkingLevel, boolean ok, long durationMs, String errMsg) {
        recordTurn(auditDir(ctx), route, sessionId, model, userPrompt, thinkingLevel, ok, durationMs, errMsg);
    }

    static void recordTurn(File dir, String route, String sessionId, String model,
                           String userPrompt, String thinkingLevel, boolean ok, long durationMs, String errMsg) {
        if (dir == null) return;
        synchronized (LOCK) {
            try {
                long now = System.currentTimeMillis();
                String r = safeStr(route, "custom_relay");
                JSONObject st = loadStatsLocked(dir);
                rollTodayLocked(st);
                incLong(st.getJSONObject("today"), "turns", 1L);
                JSONObject beh = st.getJSONObject("behavior");
                incLong(beh, "turns_total", 1L);
                incLong(beh.getJSONObject("turns_by_route"), r, 1L);
                st.put("updated_at", now);
                saveStatsLocked(dir, st);

                JSONObject ev = baseEvent(now, ok ? "turn" : "error", r, sessionId, model);
                ev.put("user_prompt", cut(redactSecrets(userPrompt), 500));
                if (thinkingLevel != null && !thinkingLevel.isEmpty()) ev.put("thinking", thinkingLevel);
                ev.put("ok", ok);
                ev.put("duration_ms", Math.max(0L, durationMs));
                if (errMsg != null && !errMsg.isEmpty()) ev.put("reason", cut(redactSecrets(errMsg), 400));
                appendEventLocked(dir, ev);
            } catch (Throwable t) {
                Log.w(TAG, "recordTurn err: " + t);
            }
        }
    }

    static void recordTokenUsage(Context ctx, String route, String purpose, String sessionId, String model,
                                 int promptTok, int compTok, int reasonTok, int cachedTok, boolean exact, long durationMs) {
        recordTokenUsage(auditDir(ctx), route, purpose, sessionId, model, promptTok, compTok, reasonTok, cachedTok, exact, durationMs);
    }

    static void recordTokenUsage(File dir, String route, String purpose, String sessionId, String model,
                                 int promptTok, int compTok, int reasonTok, int cachedTok, boolean exact, long durationMs) {
        if (dir == null) return;
        int pt = Math.max(0, promptTok);
        int ct = Math.max(0, compTok);
        int rt = Math.max(0, reasonTok);
        int ca = Math.max(0, cachedTok);
        int tot = pt + ct;
        if (tot <= 0 && rt > 0) tot = rt;
        if (tot <= 0) return;

        synchronized (LOCK) {
            try {
                long now = System.currentTimeMillis();
                String r = safeStr(route, "custom_relay");
                String p = safeStr(purpose, "chat");
                String m = safeStr(model, "unknown");
                JSONObject st = loadStatsLocked(dir);
                rollTodayLocked(st);

                JSONObject td = st.getJSONObject("today");
                incLong(td, "prompt_tokens", pt);
                incLong(td, "completion_tokens", ct);
                incLong(td, "reasoning_tokens", rt);
                incLong(td, "total_tokens", tot);

                JSONObject tok = st.getJSONObject("tokens");
                incLong(tok, "prompt_tokens", pt);
                incLong(tok, "completion_tokens", ct);
                incLong(tok, "reasoning_tokens", rt);
                incLong(tok, "cached_tokens", ca);
                incLong(tok, "total_tokens", tot);
                incLong(tok, "requests", 1L);
                incLong(tok, exact ? "exact_requests" : "estimated_requests", 1L);

                addTokenBucket(tok.getJSONObject("by_model"), m, pt, ct, rt, tot);
                addTokenBucket(tok.getJSONObject("by_purpose"), p, pt, ct, rt, tot);

                st.put("updated_at", now);
                saveStatsLocked(dir, st);

                JSONObject ev = baseEvent(now, "token", r, sessionId, m);
                ev.put("purpose", p);
                ev.put("prompt_tokens", pt);
                ev.put("completion_tokens", ct);
                ev.put("reasoning_tokens", rt);
                ev.put("cached_tokens", ca);
                ev.put("total_tokens", tot);
                ev.put("usage_exact", exact);
                ev.put("duration_ms", Math.max(0L, durationMs));
                ev.put("ok", true);
                appendEventLocked(dir, ev);
            } catch (Throwable t) {
                Log.w(TAG, "recordTokenUsage err: " + t);
            }
        }
    }

    static void recordAction(Context ctx, String route, String sessionId, String model,
                             String toolName, String argsJson, String scriptBody, String userPrompt,
                             boolean ok, int exitCode, long durationMs, String resultPreview) {
        recordAction(auditDir(ctx), route, sessionId, model, toolName, argsJson, scriptBody, userPrompt,
                ok, exitCode, durationMs, resultPreview);
    }

    static void recordAction(File dir, String route, String sessionId, String model,
                             String toolName, String argsJson, String scriptBody, String userPrompt,
                             boolean ok, int exitCode, long durationMs, String resultPreview) {
        if (dir == null) return;
        synchronized (LOCK) {
            try {
                long now = System.currentTimeMillis();
                String r = safeStr(route, "custom_relay");
                String tn = safeStr(toolName, "unknown");
                String cat = toolCategory(tn);
                boolean isCmd = isCommandTool(tn);

                JSONObject st = loadStatsLocked(dir);
                rollTodayLocked(st);
                JSONObject td = st.getJSONObject("today");
                incLong(td, "actions", 1L);

                JSONObject beh = st.getJSONObject("behavior");
                incLong(beh, "actions_total", 1L);
                incLong(beh, ok ? "actions_ok" : "actions_fail", 1L);
                incLong(beh, "actions_duration_ms", Math.max(0L, durationMs));
                incLong(beh.getJSONObject("by_category"), cat, 1L);
                incLong(beh.getJSONObject("by_tool"), tn, 1L);

                String cmdBin = "";
                if (isCmd) {
                    incLong(td, "commands", 1L);
                    JSONObject cmds = st.getJSONObject("commands");
                    incLong(cmds, "total", 1L);
                    incLong(cmds, ok ? "ok" : "failed", 1L);
                    cmdBin = extractCommandBin(tn, scriptBody != null && !scriptBody.isEmpty() ? scriptBody : argsJson);
                    incLong(cmds.getJSONObject("by_bin"), cmdBin, 1L);
                }

                st.put("updated_at", now);
                saveStatsLocked(dir, st);

                JSONObject ev = baseEvent(now, isCmd ? "command" : "action", r, sessionId, model);
                ev.put("tool", tn);
                ev.put("category", cat);
                if (!cmdBin.isEmpty()) ev.put("cmd_bin", cmdBin);
                ev.put("args", cut(redactSecrets(argsJson), 2000));
                if (scriptBody != null && !scriptBody.isEmpty()) {
                    ev.put("script", cut(redactSecrets(scriptBody), MAX_SCRIPT_CHARS));
                }
                if (userPrompt != null && !userPrompt.isEmpty()) {
                    ev.put("user_prompt", cut(redactSecrets(userPrompt), 400));
                }
                ev.put("ok", ok);
                if (isCmd) ev.put("exit_code", exitCode);
                ev.put("duration_ms", Math.max(0L, durationMs));
                ev.put("result_preview", cut(redactSecrets(resultPreview), MAX_PREVIEW_CHARS));
                appendEventLocked(dir, ev);
            } catch (Throwable t) {
                Log.w(TAG, "recordAction err: " + t);
            }
        }
    }

    /**
     * 记录审批事件（含 AI 审批决策、发给 AI 的完整脚本/命令、理由、耗时与 Token）。
     * reviewer: "ai_reviewer" | "local_rule" | "user_dialog" | "hard_block"
     * decision: "allow" | "allow_cat" | "deny" | "escalate"
     */
    static void recordApproval(Context ctx, String route, String sessionId, String permMode,
                               String reviewer, String reviewerModel, String toolName, String risk,
                               String scriptBody, String argsJson, String userPrompt,
                               String decision, String reason, long durationMs,
                               int promptTok, int compTok, int totalTok) {
        recordApproval(auditDir(ctx), route, sessionId, permMode, reviewer, reviewerModel, toolName, risk,
                scriptBody, argsJson, userPrompt, decision, reason, durationMs, promptTok, compTok, totalTok);
    }

    static void recordApproval(File dir, String route, String sessionId, String permMode,
                               String reviewer, String reviewerModel, String toolName, String risk,
                               String scriptBody, String argsJson, String userPrompt,
                               String decision, String reason, long durationMs,
                               int promptTok, int compTok, int totalTok) {
        if (dir == null) return;
        synchronized (LOCK) {
            try {
                long now = System.currentTimeMillis();
                String r = safeStr(route, "custom_relay");
                String tn = safeStr(toolName, "unknown");
                String rev = safeStr(reviewer, "local_rule");
                String dec = safeStr(decision, "deny");
                boolean isAi = "ai_reviewer".equals(rev);
                boolean isCmd = isCommandTool(tn) || "fs_delete".equals(tn);

                JSONObject st = loadStatsLocked(dir);
                rollTodayLocked(st);
                JSONObject td = st.getJSONObject("today");
                incLong(td, "approvals", 1L);
                if (isAi) incLong(td, "ai_reviews", 1L);

                JSONObject appr = st.getJSONObject("behavior").getJSONObject("approvals");
                incLong(appr, "total", 1L);
                if ("hard_block".equals(rev)) incLong(appr, "hard_block", 1L);
                else if ("local_rule".equals(rev)) incLong(appr, "rule_allow", 1L);
                else if (isAi) {
                    if ("allow".equals(dec)) incLong(appr, "ai_allow", 1L);
                    else if ("deny".equals(dec)) incLong(appr, "ai_deny", 1L);
                    else incLong(appr, "ai_escalate", 1L);
                } else if ("user_dialog".equals(rev)) {
                    if ("allow".equals(dec)) incLong(appr, "user_allow", 1L);
                    else if ("allow_cat".equals(dec)) incLong(appr, "user_allow_cat", 1L);
                    else incLong(appr, "user_deny", 1L);
                }

                if (isCmd) {
                    JSONObject cmds = st.getJSONObject("commands");
                    if ("deny".equals(dec)) {
                        incLong(cmds, "denied", 1L);
                        if ("hard_block".equals(rev)) incLong(cmds, "hard_blocked", 1L);
                        else if (isAi) incLong(cmds, "ai_denied", 1L);
                        else if ("user_dialog".equals(rev)) incLong(cmds, "user_denied", 1L);
                    } else if ("allow".equals(dec) || "allow_cat".equals(dec)) {
                        if (isAi) incLong(cmds, "ai_approved", 1L);
                        else if ("user_dialog".equals(rev)) incLong(cmds, "user_approved", 1L);
                    }
                }

                st.put("updated_at", now);
                saveStatsLocked(dir, st);

                JSONObject ev = baseEvent(now, isAi ? "ai_review" : "approval", r, sessionId,
                        reviewerModel != null && !reviewerModel.isEmpty() ? reviewerModel : "");
                ev.put("tool", tn);
                ev.put("category", toolCategory(tn));
                ev.put("risk", safeStr(risk, "exec"));
                ev.put("perm_mode", safeStr(permMode, PermissionGate.MODE_AUTO_REVIEW));
                ev.put("reviewer", rev);
                ev.put("decision", dec);
                ev.put("reason", cut(redactSecrets(reason), 600));
                ev.put("args", cut(redactSecrets(argsJson), 2000));
                if (scriptBody != null && !scriptBody.isEmpty()) {
                    ev.put("script", cut(redactSecrets(scriptBody), MAX_SCRIPT_CHARS));
                }
                if (userPrompt != null && !userPrompt.isEmpty()) {
                    ev.put("user_prompt", cut(redactSecrets(userPrompt), 400));
                }
                ev.put("duration_ms", Math.max(0L, durationMs));
                if (totalTok > 0) {
                    ev.put("prompt_tokens", Math.max(0, promptTok));
                    ev.put("completion_tokens", Math.max(0, compTok));
                    ev.put("total_tokens", Math.max(0, totalTok));
                }
                ev.put("ok", "allow".equals(dec) || "allow_cat".equals(dec));
                appendEventLocked(dir, ev);
            } catch (Throwable t) {
                Log.w(TAG, "recordApproval err: " + t);
            }
        }
    }

    /** 接收来自 Amoo 宿主进程（RouteThinkGate）的跨进程上报事件（如官方 auto 发消息）。 */
    static String recordExternalEvent(Context ctx, JSONObject ev) {
        if (ctx == null || ev == null) return "{\"ok\":false,\"error\":\"empty event\"}";
        try {
            String kind = ev.optString("kind", "").trim();
            if ("official_turn".equals(kind)) {
                String sid = ev.optString("session_id", "");
                String prompt = ev.optString("user_prompt", "");
                String thinking = ev.optString("thinking", "follow");
                int pTok = ev.optInt("prompt_tokens", 0);
                updateOfficialContext(sid, prompt);
                recordTurn(ctx, "official_auto", sid, "official:auto", prompt, thinking, true, 0L, "");
                if (pTok > 0) {
                    recordTokenUsage(ctx, "official_auto", "official_auto", sid, "official:auto",
                            pTok, 0, 0, 0, false, 0L);
                }
                return "{\"ok\":true,\"recorded\":\"official_turn\"}";
            }
            return "{\"ok\":true,\"recorded\":\"ignored\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    // ---------------------------------------------------------------- Query / Export / Clear

    static String summaryJson(Context ctx) {
        return summaryJson(auditDir(ctx));
    }

    static String summaryJson(File dir) {
        if (dir == null) return "{\"ok\":false,\"error\":\"audit dir unavailable\"}";
        synchronized (LOCK) {
            try {
                JSONObject st = loadStatsLocked(dir);
                rollTodayLocked(st);
                File[] logs = listDailyLogFiles(dir);
                long totalBytes = 0L;
                JSONArray dates = new JSONArray();
                for (int i = 0; i < logs.length; i++) {
                    totalBytes += logs[i].length();
                    String fn = logs[i].getName();
                    if (fn.startsWith("events-") && fn.endsWith(".jsonl")) {
                        dates.put(fn.substring(7, fn.length() - 6));
                    }
                }
                JSONObject out = new JSONObject(st.toString());
                out.put("ok", true);
                out.put("audit_dir", dir.getAbsolutePath());
                out.put("log_file_count", logs.length);
                out.put("log_bytes", totalBytes);
                out.put("log_dates", dates);
                return out.toString();
            } catch (Throwable t) {
                return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
            }
        }
    }

    static String queryLogsJson(Context ctx, String typeFilter, String keyword, String dateStr, int limit) {
        return queryLogsJson(auditDir(ctx), typeFilter, keyword, dateStr, limit);
    }

    static String queryLogsJson(File dir, String typeFilter, String keyword, String dateStr, int limit) {
        if (dir == null) return "{\"ok\":false,\"error\":\"audit dir unavailable\",\"events\":[]}";
        int cap = Math.max(1, Math.min(limit > 0 ? limit : 80, 500));
        String tf = typeFilter == null ? "" : typeFilter.trim().toLowerCase(Locale.US);
        if ("all".equals(tf)) tf = "";
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.US);
        String dt = dateStr == null ? "" : dateStr.trim();

        synchronized (LOCK) {
            try {
                File[] files;
                if (!dt.isEmpty() && dt.matches("\\d{4}-\\d{2}-\\d{2}")) {
                    File one = new File(dir, "events-" + dt + ".jsonl");
                    files = one.isFile() ? new File[]{one} : new File[0];
                } else {
                    files = listDailyLogFiles(dir); // sorted newest first
                }

                JSONArray events = new JSONArray();
                int scanned = 0;
                for (int fi = 0; fi < files.length && events.length() < cap; fi++) {
                    List<String> lines = readTailLines(files[fi], 1500);
                    for (int li = lines.size() - 1; li >= 0 && events.length() < cap; li--) {
                        String ln = lines.get(li);
                        if (ln == null || ln.trim().isEmpty()) continue;
                        scanned++;
                        try {
                            JSONObject ev = new JSONObject(ln);
                            String evType = ev.optString("type", "");
                            if (!tf.isEmpty()) {
                                if ("approval".equals(tf)) {
                                    if (!"approval".equals(evType) && !"ai_review".equals(evType)) continue;
                                } else if (!tf.equals(evType)) {
                                    continue;
                                }
                            }
                            if (!kw.isEmpty() && !ln.toLowerCase(Locale.US).contains(kw)) continue;
                            events.put(ev);
                        } catch (Throwable ignore) { }
                    }
                }
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("count", events.length());
                out.put("scanned", scanned);
                out.put("events", events);
                return out.toString();
            } catch (Throwable t) {
                return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\",\"events\":[]}";
            }
        }
    }

    /** 一键导出统计快照与最近 1000 条详细溯源日志到 /storage/emulated/0/LLM/audit/（纯非 Root 文件 I/O）。 */
    static String exportToStorage(Context ctx) {
        return exportToStorage(auditDir(ctx), new File(FsTools.STORAGE_ROOT + "/LLM/audit"));
    }

    static String exportToStorage(File dir, File exportDir) {
        if (dir == null || exportDir == null) return "{\"ok\":false,\"error\":\"invalid dir\"}";
        synchronized (LOCK) {
            try {
                if (!exportDir.exists() && !exportDir.mkdirs()) {
                    return "{\"ok\":false,\"error\":\"无法创建导出目录: " + VsScreen.esc(exportDir.getAbsolutePath()) + "\"}";
                }
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                File sumFile = new File(exportDir, "audit-summary-" + stamp + ".json");
                File logFile = new File(exportDir, "audit-trace-" + stamp + ".jsonl");

                String sumStr = summaryJson(dir);
                writeUtf8(sumFile, sumStr);

                File[] files = listDailyLogFiles(dir);
                StringBuilder sb = new StringBuilder();
                int exported = 0;
                for (int fi = 0; fi < files.length && exported < 1000; fi++) {
                    List<String> lines = readTailLines(files[fi], 1000);
                    for (int li = lines.size() - 1; li >= 0 && exported < 1000; li--) {
                        String ln = lines.get(li);
                        if (ln != null && !ln.trim().isEmpty()) {
                            sb.append(redactSecrets(ln.trim())).append('\n');
                            exported++;
                        }
                    }
                }
                writeUtf8(logFile, sb.toString());

                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("summary_path", sumFile.getAbsolutePath());
                out.put("log_path", logFile.getAbsolutePath());
                out.put("events_exported", exported);
                return out.toString();
            } catch (Throwable t) {
                return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
            }
        }
    }

    static String clearAll(Context ctx) {
        return clearAll(auditDir(ctx));
    }

    static String clearAll(File dir) {
        if (dir == null) return "{\"ok\":false,\"error\":\"audit dir unavailable\"}";
        synchronized (LOCK) {
            try {
                STATS_CACHE.remove(dir.getAbsolutePath());
                int deleted = 0;
                File[] files = dir.listFiles();
                if (files != null) {
                    for (int i = 0; i < files.length; i++) {
                        if (files[i].isFile() && files[i].delete()) deleted++;
                    }
                }
                return "{\"ok\":true,\"deleted_files\":" + deleted + "}";
            } catch (Throwable t) {
                return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
            }
        }
    }

    // ---------------------------------------------------------------- Internal persistence

    private static JSONObject baseEvent(long now, String type, String route, String sessionId, String model) throws Exception {
        JSONObject ev = new JSONObject();
        ev.put("id", "ev-" + now + "-" + SEQ.incrementAndGet());
        ev.put("ts", now);
        ev.put("time", timeStr(now));
        ev.put("date", todayStr());
        ev.put("type", type);
        ev.put("route", route);
        if (sessionId != null && !sessionId.isEmpty()) ev.put("session_id", cut(sessionId, 80));
        if (model != null && !model.isEmpty()) ev.put("model", cut(model, 80));
        return ev;
    }

    private static JSONObject freshStats() throws Exception {
        JSONObject root = new JSONObject();
        root.put("version", 1);
        root.put("updated_at", System.currentTimeMillis());

        JSONObject td = new JSONObject();
        td.put("date", todayStr());
        td.put("turns", 0L);
        td.put("actions", 0L);
        td.put("commands", 0L);
        td.put("approvals", 0L);
        td.put("ai_reviews", 0L);
        td.put("prompt_tokens", 0L);
        td.put("completion_tokens", 0L);
        td.put("reasoning_tokens", 0L);
        td.put("total_tokens", 0L);
        root.put("today", td);

        JSONObject beh = new JSONObject();
        beh.put("turns_total", 0L);
        beh.put("turns_by_route", new JSONObject());
        beh.put("actions_total", 0L);
        beh.put("actions_ok", 0L);
        beh.put("actions_fail", 0L);
        beh.put("actions_duration_ms", 0L);
        beh.put("by_category", new JSONObject());
        beh.put("by_tool", new JSONObject());
        JSONObject appr = new JSONObject();
        appr.put("total", 0L);
        appr.put("rule_allow", 0L);
        appr.put("ai_allow", 0L);
        appr.put("ai_deny", 0L);
        appr.put("ai_escalate", 0L);
        appr.put("user_allow", 0L);
        appr.put("user_allow_cat", 0L);
        appr.put("user_deny", 0L);
        appr.put("hard_block", 0L);
        beh.put("approvals", appr);
        root.put("behavior", beh);

        JSONObject tok = new JSONObject();
        tok.put("prompt_tokens", 0L);
        tok.put("completion_tokens", 0L);
        tok.put("reasoning_tokens", 0L);
        tok.put("cached_tokens", 0L);
        tok.put("total_tokens", 0L);
        tok.put("requests", 0L);
        tok.put("exact_requests", 0L);
        tok.put("estimated_requests", 0L);
        tok.put("by_model", new JSONObject());
        tok.put("by_purpose", new JSONObject());
        root.put("tokens", tok);

        JSONObject cmds = new JSONObject();
        cmds.put("total", 0L);
        cmds.put("ok", 0L);
        cmds.put("failed", 0L);
        cmds.put("denied", 0L);
        cmds.put("ai_approved", 0L);
        cmds.put("ai_denied", 0L);
        cmds.put("user_approved", 0L);
        cmds.put("user_denied", 0L);
        cmds.put("hard_blocked", 0L);
        cmds.put("by_bin", new JSONObject());
        root.put("commands", cmds);

        return root;
    }

    private static JSONObject loadStatsLocked(File dir) throws Exception {
        String key = dir.getAbsolutePath();
        JSONObject cached = STATS_CACHE.get(key);
        if (cached != null) return cached;
        File f = new File(dir, "stats.json");
        JSONObject st = null;
        if (f.isFile() && f.length() > 2) {
            try { st = new JSONObject(readUtf8(f)); } catch (Throwable ignore) { }
        }
        if (st == null) st = freshStats();
        ensureSchemaLocked(st);
        STATS_CACHE.put(key, st);
        return st;
    }

    private static void ensureSchemaLocked(JSONObject st) throws Exception {
        JSONObject def = freshStats();
        Iterator<String> it = def.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!st.has(k) || st.isNull(k)) st.put(k, def.opt(k));
        }
        JSONObject beh = st.getJSONObject("behavior");
        if (!beh.has("turns_by_route")) beh.put("turns_by_route", new JSONObject());
        if (!beh.has("by_category")) beh.put("by_category", new JSONObject());
        if (!beh.has("by_tool")) beh.put("by_tool", new JSONObject());
        if (!beh.has("approvals")) beh.put("approvals", def.getJSONObject("behavior").getJSONObject("approvals"));
        JSONObject tok = st.getJSONObject("tokens");
        if (!tok.has("by_model")) tok.put("by_model", new JSONObject());
        if (!tok.has("by_purpose")) tok.put("by_purpose", new JSONObject());
        JSONObject cmds = st.getJSONObject("commands");
        if (!cmds.has("by_bin")) cmds.put("by_bin", new JSONObject());
    }

    private static void rollTodayLocked(JSONObject st) throws Exception {
        String nowDay = todayStr();
        JSONObject td = st.optJSONObject("today");
        if (td == null || !nowDay.equals(td.optString("date", ""))) {
            JSONObject fresh = new JSONObject();
            fresh.put("date", nowDay);
            fresh.put("turns", 0L);
            fresh.put("actions", 0L);
            fresh.put("commands", 0L);
            fresh.put("approvals", 0L);
            fresh.put("ai_reviews", 0L);
            fresh.put("prompt_tokens", 0L);
            fresh.put("completion_tokens", 0L);
            fresh.put("reasoning_tokens", 0L);
            fresh.put("total_tokens", 0L);
            st.put("today", fresh);
        }
    }

    private static void saveStatsLocked(File dir, JSONObject st) {
        try {
            if (!dir.exists()) dir.mkdirs();
            File tmp = new File(dir, "stats.json.tmp");
            File dst = new File(dir, "stats.json");
            writeUtf8(tmp, st.toString());
            if (!tmp.renameTo(dst)) {
                writeUtf8(dst, st.toString());
                tmp.delete();
            }
        } catch (Throwable t) {
            Log.w(TAG, "saveStats err: " + t);
        }
    }

    private static void appendEventLocked(File dir, JSONObject ev) {
        try {
            if (!dir.exists()) dir.mkdirs();
            String day = ev.optString("date", todayStr());
            File f = new File(dir, "events-" + day + ".jsonl");
            if (f.exists() && f.length() > MAX_DAY_LOG_BYTES) {
                File bak = new File(dir, "events-" + day + ".prev.jsonl");
                if (bak.exists()) bak.delete();
                f.renameTo(bak);
            }
            FileOutputStream fos = new FileOutputStream(f, true);
            try {
                fos.write((ev.toString() + "\n").getBytes("UTF-8"));
                fos.flush();
            } finally {
                try { fos.close(); } catch (Throwable ignore) { }
            }
            pruneOldLogsLocked(dir);
        } catch (Throwable t) {
            Log.w(TAG, "appendEvent err: " + t);
        }
    }

    private static void pruneOldLogsLocked(File dir) {
        File[] files = listDailyLogFiles(dir);
        if (files.length <= MAX_LOG_DAYS) return;
        for (int i = MAX_LOG_DAYS; i < files.length; i++) {
            try { files[i].delete(); } catch (Throwable ignore) { }
        }
    }

    private static File[] listDailyLogFiles(File dir) {
        File[] raw = dir.listFiles();
        if (raw == null) return new File[0];
        List<File> list = new ArrayList<File>();
        for (int i = 0; i < raw.length; i++) {
            String n = raw[i].getName();
            if (raw[i].isFile() && n.startsWith("events-") && n.endsWith(".jsonl") && !n.endsWith(".prev.jsonl")) {
                list.add(raw[i]);
            }
        }
        Collections.sort(list, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                return b.getName().compareTo(a.getName()); // newest date first
            }
        });
        return list.toArray(new File[list.size()]);
    }

    private static List<String> readTailLines(File f, int maxLines) {
        List<String> buf = new ArrayList<String>();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                buf.add(line);
                if (buf.size() > maxLines * 2) {
                    buf = new ArrayList<String>(buf.subList(buf.size() - maxLines, buf.size()));
                }
            }
            if (buf.size() > maxLines) {
                buf = new ArrayList<String>(buf.subList(buf.size() - maxLines, buf.size()));
            }
        } catch (Throwable ignore) {
        } finally {
            if (br != null) try { br.close(); } catch (Throwable ignore) { }
        }
        return buf;
    }

    private static void addTokenBucket(JSONObject parent, String key, long pt, long ct, long rt, long tot) throws Exception {
        JSONObject b = parent.optJSONObject(key);
        if (b == null) {
            b = new JSONObject();
            b.put("prompt", 0L);
            b.put("completion", 0L);
            b.put("reasoning", 0L);
            b.put("total", 0L);
            b.put("requests", 0L);
            parent.put(key, b);
        }
        incLong(b, "prompt", pt);
        incLong(b, "completion", ct);
        incLong(b, "reasoning", rt);
        incLong(b, "total", tot);
        incLong(b, "requests", 1L);
    }

    private static void incLong(JSONObject o, String key, long delta) throws Exception {
        o.put(key, o.optLong(key, 0L) + delta);
    }

    private static String safeStr(String s, String def) {
        return (s == null || s.trim().isEmpty()) ? def : s.trim();
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String readUtf8(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        } finally {
            try { in.close(); } catch (Throwable ignore) { }
        }
        return new String(bo.toByteArray(), "UTF-8");
    }

    private static void writeUtf8(File f, String content) throws Exception {
        FileOutputStream fos = new FileOutputStream(f, false);
        try {
            fos.write((content == null ? "" : content).getBytes("UTF-8"));
            fos.flush();
        } finally {
            try { fos.close(); } catch (Throwable ignore) { }
        }
    }
}
