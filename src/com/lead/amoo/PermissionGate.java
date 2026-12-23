package com.lead.amoo;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 四档权限控制系统 + 实时审批门禁（同时守护官方 auto 与自定义模型）：
 *   1. ask          - 请求批准：在执行尚未获准的编辑或命令前询问
 *   2. accept_edits - 接受编辑：批准文件编辑，其余操作会询问
 *   3. auto_review  - 替我批准：代你审核批准请求（默认，低风险/只读自动放行，删文件与变更命令人工确认）
 *   4. full_access  - 完全访问：编辑或运行命令前从不询问（仍保留防提权与系统分区硬拦截）
 */
final class PermissionGate {
    private static final String TAG = "AmooPermGate";

    static final String MODE_ASK = "ask";
    static final String MODE_ACCEPT_EDITS = "accept_edits";
    static final String MODE_AUTO_REVIEW = "auto_review";
    static final String MODE_FULL_ACCESS = "full_access";

    static final String RISK_READ = "read";
    static final String RISK_EDIT = "edit";
    static final String RISK_UI   = "ui";
    static final String RISK_EXEC = "exec";

    static final int ACT_ALLOW = 0;
    static final int ACT_PROMPT = 1;
    static final int ACT_DENY = 2;

    private static final long SESSION_GRANT_TTL_MS = 30L * 60L * 1000L; // 30 分钟同类免问

    private static final Map<String, Long> SESSION_GRANTS = new ConcurrentHashMap<String, Long>();
    private static final Object PROMPT_SERIAL_LOCK = new Object();
    private static volatile String sLastMode = "";

    private PermissionGate() { }

    static final class PolicyResult {
        final int action;
        final String risk;
        final String reason;
        PolicyResult(int action, String risk, String reason) {
            this.action = action;
            this.risk = risk;
            this.reason = reason;
        }
    }

    static String normalizeMode(String raw) {
        if (raw == null) return MODE_AUTO_REVIEW;
        String m = raw.trim().toLowerCase(Locale.US);
        if (MODE_ASK.equals(m) || MODE_ACCEPT_EDITS.equals(m)
                || MODE_AUTO_REVIEW.equals(m) || MODE_FULL_ACCESS.equals(m)) {
            return m;
        }
        return MODE_AUTO_REVIEW;
    }

    static String modeLabel(String mode) {
        String m = normalizeMode(mode);
        if (MODE_ASK.equals(m)) return "请求批准";
        if (MODE_ACCEPT_EDITS.equals(m)) return "接受编辑";
        if (MODE_FULL_ACCESS.equals(m)) return "完全访问";
        return "替我批准";
    }

    static String modeDesc(String mode) {
        String m = normalizeMode(mode);
        if (MODE_ASK.equals(m)) return "在执行尚未获准的编辑或命令前询问";
        if (MODE_ACCEPT_EDITS.equals(m)) return "批准文件编辑，其余操作会询问";
        if (MODE_FULL_ACCESS.equals(m)) return "编辑或运行命令前从不询问";
        return "代你审核批准请求";
    }

    static String classifyTool(String name) {
        if (name == null) return RISK_EXEC;
        if ("fs_list".equals(name) || "fs_read".equals(name) || "fs_search".equals(name)
                || "kb_list".equals(name) || "kb_read".equals(name) || "kb_search".equals(name)
                || "vs_list".equals(name) || "vs_apps".equals(name) || "vs_nodes".equals(name) || "vs_see".equals(name)
                || "vs_search".equals(name) || "vs_draw".equals(name)
                || "vs_close".equals(name) || "vs_switch".equals(name)
                || "vs_wait_user".equals(name) || "ask_user".equals(name)) {
            return RISK_READ;
        }
        if ("fs_move".equals(name) || "fs_copy".equals(name) || "fs_mkdir".equals(name) || "fs_write".equals(name)
                || "kb_write".equals(name) || "kb_append".equals(name) || "kb_edit".equals(name) || "kb_delete".equals(name)) {
            return RISK_EDIT;
        }
        if ("vs_open".equals(name) || "vs_attach_real".equals(name) || "vs_tap".equals(name) || "vs_type".equals(name)
                || "vs_key".equals(name) || "vs_swipe".equals(name) || "vs_pull_to_real".equals(name)
                || "shop_search".equals(name) || "shop_compare".equals(name)) {
            return RISK_UI;
        }
        return RISK_EXEC; // fs_delete, sys_cmd, vs_cmd, unknown
    }

    static String riskLabel(String risk) {
        if (RISK_EDIT.equals(risk)) return "文件与知识库编辑";
        if (RISK_UI.equals(risk)) return "虚拟屏界面操作";
        if (RISK_EXEC.equals(risk)) return "高风险命令/删除";
        return "只读查询";
    }

    /**
     * 纯静态策略引擎（零 Android UI 依赖，供离线 JVM 单测与真机实时门禁共用）。
     */
    static PolicyResult evaluatePolicy(String rawMode, String toolName, String argsJson, boolean hasSessionGrant) {
        return evaluatePolicy(rawMode, toolName, argsJson, hasSessionGrant, true);
    }

    static PolicyResult evaluatePolicy(String rawMode, String toolName, String argsJson, boolean hasSessionGrant, boolean rootMode) {
        String mode = normalizeMode(rawMode);
        String risk = classifyTool(toolName);
        JSONObject a = parseArgsQuiet(argsJson);

        // 0. 绝对安全硬底线（任何模式包括完全访问均不可突破）
        if ("sys_cmd".equals(toolName)) {
            String audit = FsTools.auditSysCmdRisk(a.optString("cmd", ""), rootMode);
            if (audit.startsWith("BLOCKED:")) {
                return new PolicyResult(ACT_DENY, risk, audit.substring(8));
            }
        }
        if ("net_capture".equals(toolName)) {
            String act = NetCapture.normalizeAction(a.optString("action", "capture"));
            boolean inspectFull = optBool(a, "full_payload", false);
            if ("status".equals(act)) {
                return new PolicyResult(ACT_ALLOW, RISK_READ, "抓包状态查询免审");
            }
            // inspect/connections read shared capture files / all sockets: must go through permission policy (not free allow)
            if ("connections".equals(act) || "inspect".equals(act)) {
                if (MODE_ASK.equals(mode) || MODE_ACCEPT_EDITS.equals(mode)) {
                    return new PolicyResult(ACT_PROMPT, RISK_EXEC, "网络连接/抓包内容读取需要确认");
                }
                if (MODE_AUTO_REVIEW.equals(mode) && !hasSessionGrant) {
                    return new PolicyResult(ACT_PROMPT, RISK_EXEC, "替我批准审核拦截：网络连接/抓包内容读取涉及隐私，请确认");
                }
                return new PolicyResult(ACT_ALLOW, RISK_EXEC, "已获授权读取网络连接/抓包内容");
            }
            if (NetCapture.validateIface(a.optString("iface", "any")) == null) {
                return new PolicyResult(ACT_DENY, risk, "非法网卡名 iface");
            }
            if (NetCapture.sanitizeBpfFilter(a.optString("filter", "")) == null) {
                return new PolicyResult(ACT_DENY, risk, "非法 BPF 过滤表达式");
            }
            if (inspectFull && MODE_AUTO_REVIEW.equals(mode) && !hasSessionGrant) {
                return new PolicyResult(ACT_PROMPT, risk, "替我批准审核拦截：full_payload=true 会提取明文请求头，需人工确认");
            }
        }
        if ("fs_delete".equals(toolName)) {
            String abs = FsTools.resolvePath(a.optString("path", ""));
            if (abs == null || !FsTools.isDeletableSafe(abs)) {
                return new PolicyResult(ACT_DENY, risk, "目标路径受系统沙箱保护，禁止删除");
            }
        }
        if ("fs_move".equals(toolName) || "fs_copy".equals(toolName)) {
            String toAbs = FsTools.resolvePath(a.optString("to", ""));
            if (toAbs == null || !FsTools.isWritableSafe(toAbs)) {
                return new PolicyResult(ACT_DENY, risk, "目标路径超出用户内部存储沙箱");
            }
        }
        if ("fs_write".equals(toolName) || "fs_mkdir".equals(toolName)) {
            String abs = FsTools.resolvePath(a.optString("path", ""));
            if (abs == null || !FsTools.isWritableSafe(abs)) {
                return new PolicyResult(ACT_DENY, risk, "写入路径超出用户内部存储沙箱");
            }
        }

        // 1. 只读操作始终免审
        if (RISK_READ.equals(risk)) {
            return new PolicyResult(ACT_ALLOW, risk, "只读操作免审");
        }

        // 2. 完全访问：免问直通（已通过硬底线校验）
        if (MODE_FULL_ACCESS.equals(mode)) {
            return new PolicyResult(ACT_ALLOW, risk, "完全访问模式自动放行");
        }

        // 3. 替我批准（智能安全审核器）
        if (MODE_AUTO_REVIEW.equals(mode)) {
            if (RISK_EDIT.equals(risk) || RISK_UI.equals(risk)) {
                return new PolicyResult(ACT_ALLOW, risk, "替我批准：常规编辑/界面操作审核通过");
            }
            if ("sys_cmd".equals(toolName)) {
                String audit = FsTools.auditSysCmdRisk(a.optString("cmd", ""), rootMode);
                if ("SAFE_READONLY".equals(audit)) {
                    return new PolicyResult(ACT_ALLOW, risk, "替我批准：只读诊断命令审核通过");
                }
                if (hasSessionGrant) return new PolicyResult(ACT_ALLOW, risk, "本类已获临时授权");
                String why = audit.startsWith("NEEDS_APPROVAL:") ? audit.substring(15) : "涉及变更类命令";
                return new PolicyResult(ACT_PROMPT, risk, "替我批准审核拦截：" + why);
            }
            if ("net_capture".equals(toolName)) {
                if (optBool(a, "full_payload", false)) {
                    return new PolicyResult(ACT_PROMPT, risk, "替我批准审核拦截：full_payload=true 明文抓包需确认");
                }
                return new PolicyResult(ACT_ALLOW, risk, "替我批准：可控本地被动抓包审核通过（输出落盘至 /LLM/captures）");
            }
            if ("vs_cmd".equals(toolName)) {
                String cmd = a.optString("cmd", "").trim();
                if (isReadonlyVsCmd(cmd)) {
                    return new PolicyResult(ACT_ALLOW, risk, "替我批准：只读快捷口令审核通过");
                }
                if (hasSessionGrant) return new PolicyResult(ACT_ALLOW, risk, "本类已获临时授权");
                return new PolicyResult(ACT_PROMPT, risk, "替我批准审核拦截：涉及主动口令执行");
            }
            if (hasSessionGrant) return new PolicyResult(ACT_ALLOW, risk, "本类已获临时授权");
            return new PolicyResult(ACT_PROMPT, risk, "替我批准审核拦截：删除文件需人工确认");
        }

        // 4. 接受编辑：文件与知识库编辑免问，其余操作询问
        if (MODE_ACCEPT_EDITS.equals(mode)) {
            if (RISK_EDIT.equals(risk)) {
                return new PolicyResult(ACT_ALLOW, risk, "接受编辑模式：文件编辑自动放行");
            }
            if (hasSessionGrant) return new PolicyResult(ACT_ALLOW, risk, "本类已获临时授权");
            return new PolicyResult(ACT_PROMPT, risk, "接受编辑模式：非文件编辑操作需询问确认");
        }

        // 5. 请求批准：所有尚未获准的编辑或命令均询问
        if (hasSessionGrant) return new PolicyResult(ACT_ALLOW, risk, "本类已获临时授权");
        return new PolicyResult(ACT_PROMPT, risk, "请求批准模式：执行前需用户确认");
    }

    private static boolean isReadonlyVsCmd(String cmd) {
        if (cmd == null) return false;
        String c = cmd.trim();
        return c.startsWith("列出") || c.startsWith("状态") || c.startsWith("界面")
                || c.startsWith("截图") || c.startsWith("知识") || c.startsWith("帮助");
    }

    static void clearSessionGrants() {
        SESSION_GRANTS.clear();
    }

    private static boolean hasValidGrant(String mode, String risk) {
        if (!mode.equals(sLastMode)) {
            sLastMode = mode;
            SESSION_GRANTS.clear();
            return false;
        }
        Long until = SESSION_GRANTS.get(risk);
        if (until == null) return false;
        if (SystemClock.uptimeMillis() > until.longValue()) {
            SESSION_GRANTS.remove(risk);
            return false;
        }
        return true;
    }

    /**
     * 真机工具执行门禁：返回 null 表示放行；返回非 null JSON 字符串表示拒绝/拦截结果。
     */
    static String checkOrPrompt(Context ctx, String toolName, String argsJson) {
        return checkOrPrompt(ctx, toolName, argsJson, "", "", "custom_relay");
    }

    static String checkOrPrompt(Context ctx, String toolName, String argsJson,
                                String userPrompt, String sessionId, String route) {
        if (ctx == null) return null;
        JSONObject cfg = CfgClient.get(ctx);
        String mode = normalizeMode(Store.str(cfg, Store.K_PERM_MODE, MODE_AUTO_REVIEW));
        boolean rootMode = Store.isRootCmd(cfg);
        String risk = classifyTool(toolName);
        boolean granted = hasValidGrant(mode, risk);
        PolicyResult pr = evaluatePolicy(mode, toolName, argsJson, granted, rootMode);
        String effRoute = (route == null || route.trim().isEmpty()) ? "custom_relay" : route.trim();

        // 0. 绝对安全硬底线拦截（永不可绕过）
        if (pr.action == ACT_DENY) {
            String scriptPayload = AiReviewer.extractExecutionScript(toolName, argsJson);
            AuditStore.recordApproval(ctx, effRoute, sessionId, mode, "hard_block", "",
                    toolName, pr.risk, scriptPayload, argsJson, userPrompt,
                    "deny", pr.reason, 0L, 0, 0, 0);
            Log.w(TAG, "DENY tool=" + toolName + " mode=" + mode + " reason=" + pr.reason);
            return "{\"ok\":false,\"denied\":true,\"perm_mode\":\"" + mode
                    + "\",\"reviewer\":\"hard_block\",\"error\":\"权限策略拦截：" + VsScreen.esc(pr.reason) + "\"}";
        }

        // 1. 「替我批准」模式下启用「我的 AI 审批」：将完整命令/脚本/参数发给用户的 AI 审核
        if (!granted && AiReviewer.shouldUseAiReview(mode, cfg, toolName, argsJson, pr)) {
            AiReviewer.ReviewResult rr = AiReviewer.review(ctx, cfg, toolName, argsJson,
                    userPrompt, effRoute, sessionId, pr);
            AuditStore.recordApproval(ctx, effRoute, sessionId, mode, "ai_reviewer", rr.model,
                    toolName, rr.risk, rr.scriptPayload, argsJson, userPrompt,
                    rr.decisionName(), rr.reason, rr.durationMs,
                    rr.promptTokens, rr.completionTokens, rr.totalTokens);
            if (rr.decision == AiReviewer.DECISION_ALLOW) {
                Log.i(TAG, "AI_ALLOW tool=" + toolName + " model=" + rr.model + " reason=" + rr.reason);
                return null;
            }
            if (rr.decision == AiReviewer.DECISION_DENY) {
                Log.w(TAG, "AI_DENY tool=" + toolName + " model=" + rr.model + " reason=" + rr.reason);
                return "{\"ok\":false,\"denied\":true,\"perm_mode\":\"" + mode
                        + "\",\"reviewer\":\"ai_reviewer\",\"reviewer_model\":\"" + VsScreen.esc(rr.model)
                        + "\",\"error\":\"我的 AI 审批已拒绝（" + VsScreen.esc(rr.model) + "）：" + VsScreen.esc(rr.reason) + "\"}";
            }
            // DECISION_ASK_USER 或异常降级：附带 AI 审核说明，弹出人工悬浮审批卡
            String aiNote = (rr.model != null && !rr.model.isEmpty()
                    ? ("我的 AI 审批（" + rr.model + "）建议人工确认：") : "AI 审批已转人工确认：") + rr.reason;
            PolicyResult escalated = new PolicyResult(ACT_PROMPT, pr.risk, aiNote);
            return promptHumanAndAudit(ctx, mode, risk, toolName, argsJson, rr.scriptPayload, userPrompt, sessionId, effRoute, escalated);
        }

        // 2. 本地策略直接放行（非只读操作也记录规则审批审计）
        if (pr.action == ACT_ALLOW) {
            if (!RISK_READ.equals(pr.risk)) {
                String scriptPayload = (AuditStore.isCommandTool(toolName) || "fs_write".equals(toolName))
                        ? AiReviewer.extractExecutionScript(toolName, argsJson) : "";
                AuditStore.recordApproval(ctx, effRoute, sessionId, mode, "local_rule", "",
                        toolName, pr.risk, scriptPayload, argsJson, userPrompt,
                        "allow", pr.reason, 0L, 0, 0, 0);
            }
            return null;
        }

        // 3. 需要人工确认
        String scriptPayload = AiReviewer.extractExecutionScript(toolName, argsJson);
        return promptHumanAndAudit(ctx, mode, risk, toolName, argsJson, scriptPayload, userPrompt, sessionId, effRoute, pr);
    }

    private static String promptHumanAndAudit(Context ctx, String mode, String risk, String toolName,
                                              String argsJson, String scriptPayload, String userPrompt,
                                              String sessionId, String route, PolicyResult pr) {
        synchronized (PROMPT_SERIAL_LOCK) {
            if (hasValidGrant(mode, risk)) return null;
            long t0 = SystemClock.uptimeMillis();
            int decision = PermissionDialog.promptUserOverlay(ctx, mode, toolName, argsJson, pr);
            long dt = SystemClock.uptimeMillis() - t0;
            if (decision == 1) {
                AuditStore.recordApproval(ctx, route, sessionId, mode, "user_dialog", "",
                        toolName, pr.risk, scriptPayload, argsJson, userPrompt,
                        "allow", "用户点击「允许本次」", dt, 0, 0, 0);
                Log.i(TAG, "ALLOW_ONCE tool=" + toolName);
                return null;
            }
            if (decision == 2) {
                SESSION_GRANTS.put(risk, Long.valueOf(SystemClock.uptimeMillis() + SESSION_GRANT_TTL_MS));
                AuditStore.recordApproval(ctx, route, sessionId, mode, "user_dialog", "",
                        toolName, pr.risk, scriptPayload, argsJson, userPrompt,
                        "allow_cat", "用户点击「本类免问」（30分钟有效）", dt, 0, 0, 0);
                Log.i(TAG, "ALLOW_SESSION risk=" + risk + " tool=" + toolName);
                return null;
            }
            String err = decision == -2
                    ? "锁屏或无悬浮窗权限，无法弹出审批窗口，已按安全策略自动拦截（可在模型切换面板调整权限控制）"
                    : (decision == -1
                    ? "等待用户审批超时（60s），已自动拒绝执行"
                    : "用户已拒绝执行 " + toolName + "（当前权限模式：" + modeLabel(mode) + "）");
            AuditStore.recordApproval(ctx, route, sessionId, mode, "user_dialog", "",
                    toolName, pr.risk, scriptPayload, argsJson, userPrompt,
                    "deny", err, dt, 0, 0, 0);
            Log.i(TAG, "USER_DENIED tool=" + toolName + " code=" + decision);
            return "{\"ok\":false,\"denied\":true,\"perm_mode\":\"" + mode + "\",\"reviewer\":\"user_dialog\",\"error\":\"" + VsScreen.esc(err) + "\"}";
        }
    }

    private static boolean optBool(JSONObject a, String key, boolean def) {
        if (a == null || !a.has(key) || a.isNull(key)) return def;
        Object v = a.opt(key);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        String s = String.valueOf(v).trim();
        return "true".equalsIgnoreCase(s) || "1".equals(s);
    }

    static JSONObject parseArgsQuiet(String argsJson) {
        try {
            if (argsJson == null || argsJson.trim().isEmpty()) return new JSONObject();
            return new JSONObject(argsJson);
        } catch (Throwable ignore) {
            return new JSONObject();
        }
    }

    static String friendlyToolTitle(String name) {
        if ("fs_move".equals(name)) return "移动/重命名文件";
        if ("fs_copy".equals(name)) return "复制文件";
        if ("fs_mkdir".equals(name)) return "新建文件夹";
        if ("fs_write".equals(name)) return "写入文件";
        if ("fs_delete".equals(name)) return "删除文件";
        if ("sys_cmd".equals(name)) return "执行系统命令";
        if ("net_capture".equals(name)) return "网络抓包与分析";
        if ("vs_cmd".equals(name)) return "执行快捷口令";
        if ("vs_open".equals(name)) return "打开应用";
        if ("vs_attach_real".equals(name)) return "接管真屏操作";
        if ("vs_wait_user".equals(name)) return "等待人工操作";
        if ("ask_user".equals(name)) return "向用户提问选择";
        if ("vs_tap".equals(name)) return "点击界面";
        if ("vs_type".equals(name)) return "输入文字";
        if ("vs_key".equals(name)) return "发送按键";
        if ("vs_swipe".equals(name)) return "滑动屏幕";
        if ("kb_write".equals(name)) return "写入知识库";
        if ("kb_append".equals(name)) return "追加知识库";
        if ("kb_edit".equals(name)) return "编辑知识库";
        if ("kb_delete".equals(name)) return "删除知识库文件";
        return name == null ? "工具调用" : name;
    }

    static String buildPreviewText(String toolName, String argsJson) {
        JSONObject a = parseArgsQuiet(argsJson);
        if ("sys_cmd".equals(toolName)) return AiReviewer.extractExecutionScript(toolName, argsJson);
        if ("fs_write".equals(toolName)) return AiReviewer.extractExecutionScript(toolName, argsJson);
        if ("fs_move".equals(toolName) || "fs_copy".equals(toolName)) {
            return "源：" + FsTools.resolvePath(a.optString("from", ""))
                    + "\n至：" + FsTools.resolvePath(a.optString("to", ""));
        }
        if ("fs_delete".equals(toolName) || "fs_mkdir".equals(toolName)) {
            return "路径：" + FsTools.resolvePath(a.optString("path", ""));
        }
        if ("vs_open".equals(toolName)) return "应用：" + a.optString("app", a.optString("pkg", ""));
        if ("vs_cmd".equals(toolName)) return "口令：" + a.optString("cmd", "");
        String raw = argsJson == null ? "{}" : argsJson.trim();
        return toolName + " " + (raw.length() > 360 ? raw.substring(0, 360) + "…" : raw);
    }
}
