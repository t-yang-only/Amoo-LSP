package com.lead.amoo;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

public final class Store {
    public static final String PREFS = "amoo_cfg";
    public static final String AUTHORITY = "com.lead.amoo.config";
    public static final String URI = "content://" + AUTHORITY;

    public static final String K_AUDIT_OFF = "audit_off";
    public static final String K_TERMS_OFF = "terms_off";
    public static final String K_MODEL = "model";
    public static final String K_IMAGE_MODEL = "image_model";
    public static final String K_IMAGE_BASE = "image_base";
    public static final String K_IMAGE_KEY = "image_key";
    public static final String K_SEARCH_KEY = "search_key"; // "" = 默认(auto)
    public static final String K_USE_CUSTOM_IMAGE = "use_custom_image";   // 是否替换官方生图模型（非破坏性开关）
    public static final String K_USE_CUSTOM_SEARCH = "use_custom_search"; // 是否启用自定义 Tavily 联网搜索
    public static final String K_THINK = "think_level"; // follow / off / low / medium / high / max
    public static final String K_INJECT_LEVEL = "inject_level";
    public static final String K_PROVIDER = "provider";
    public static final String K_BASE_URL = "base_url";
    public static final String K_THIRD_MODEL = "third_model";
    public static final String K_API_KEY = "api_key";
    public static final String K_NET_PROBE = "net_probe"; // 网络取证探针（默认关）
    public static final String K_VD_LAB = "vd_lab";       // Ability 实验（默认关）
    public static final String K_VD_GUI_TYPE = "vd_gui_type";   // GuiAgentConfig.taskType（默认 1，见 docs §28）
    public static final String K_VD_START_MODE = "vd_start_mode"; // GuiAgentConfig.startMode（默认 0 = Amoo 自己的默认）
    public static final String K_CHAT_ROUTE = "chat_route"; // 第三方聊天路由旁路（默认关）
    public static final String K_AGENT_TYPE = "agent_type"; // chat_route 生效时的 agentType（默认 third_part）
    public static final String K_COZE_BASE = "coze_base";   // chat_route 生效时的 Coze 端点（空=不覆盖）
    public static final String K_VS_SERVER = "vs_server";   // 虚拟屏控制面（默认关，需重启 Amoo 生效）
    public static final String K_CTX_TOKENS = "ctx_tokens"; // 目标上下文窗口 token 数（默认 65536 = 64K，自动按模型上限适配）
    public static final String K_CTX_COMPRESS = "ctx_compress"; // 超预算时自动结构化压缩较早上下文（默认开）
    public static final String K_PERM_MODE = "perm_mode"; // ask / accept_edits / auto_review / full_access
    public static final String K_AI_REVIEW_ON = "ai_review_on"; // 替我批准模式下是否由用户的自定义 AI 执行审批（含脚本审核）
    public static final String K_AI_REVIEW_SCOPE = "ai_review_scope"; // high_risk（高风险命令与脚本） / all_mutating（全部非只读操作）
    public static final String K_AI_REVIEW_MODEL = "ai_review_model"; // 审批专用模型（留空=自动复用第三方默认模型）
    public static final String K_AI_REVIEW_BASE = "ai_review_base"; // 独立审批 API Base URL（留空=复用第三方 API）
    public static final String K_AI_REVIEW_KEY = "ai_review_key"; // 独立审批 API Key（留空=复用第三方 API）
    public static final String K_CLOSE_KILL_APP = "close_kill_app"; // 关闭虚拟屏时是否同步杀掉应用进程（默认关：保留进程，仅关虚屏与悬浮标）
    public static final String K_KB_ROOT = "kb_root"; // 自定义知识库根目录（默认 /storage/emulated/0/LLM）
    public static final String K_KB_AUTO_INJECT = "kb_auto_inject"; // 对话开始自动注入知识库规范/人格/情绪/技能索引
    public static final String K_ROOT_CMD = "root_cmd"; // 高权限命令行（默认关闭：需在设置中手动开启才走 Root + Termux 工具链）
    public static final String K_BOT_ENABLED = "bot_enabled";          // 第三方 Bot 接入总开关（默认关）
    public static final String K_BOT_BASE_URL = "bot_base_url";        // Orca 桥接服务地址，如 http://<PC-LAN-IP>:19200
    public static final String K_BOT_TOKEN = "bot_token";              // 桥接服务 Bearer Token
    public static final String K_BOT_NAMES = "bot_names";              // 监听 bot 名称（逗号分隔；留空=全部）
    public static final String K_BOT_NOTIFY = "bot_notify_enabled";    // 是否发系统通知（默认开）
    public static final String K_BOT_NOTIFY_PREVIEW = "bot_notify_preview"; // 通知是否显示消息正文预览（默认关）
    public static final String K_BOT_POLL_SEC = "bot_poll_sec";        // 前台长轮询等待秒数（默认 15）

    private Store() { }

    public static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static JSONObject defaultsJson() {
        JSONObject o = new JSONObject();
        try {
            o.put(K_AUDIT_OFF, "false");
            o.put(K_TERMS_OFF, "false");
            o.put(K_MODEL, "");
            o.put(K_IMAGE_MODEL, "");
            o.put(K_IMAGE_BASE, "");
            o.put(K_IMAGE_KEY, "");
            o.put(K_SEARCH_KEY, "");
            o.put(K_USE_CUSTOM_IMAGE, "true");
            o.put(K_USE_CUSTOM_SEARCH, "true");
            o.put(K_THINK, "follow");
            o.put(K_INJECT_LEVEL, "false");
            o.put(K_PROVIDER, "");
            o.put(K_BASE_URL, "");
            o.put(K_THIRD_MODEL, "");
            o.put(K_API_KEY, "");
            o.put(K_NET_PROBE, "false");
        o.put(K_VS_SERVER, "false");
            o.put(K_VD_LAB, "false");
            o.put(K_VD_GUI_TYPE, "1");
            o.put(K_VD_START_MODE, "0");
            o.put(K_CHAT_ROUTE, "false");
            o.put(K_AGENT_TYPE, "third_part");
            o.put(K_COZE_BASE, "");
            o.put(K_CTX_TOKENS, "65536");
            o.put(K_CTX_COMPRESS, "true");
            o.put(K_PERM_MODE, "auto_review");
            o.put(K_AI_REVIEW_ON, "false");
            o.put(K_AI_REVIEW_SCOPE, "high_risk");
            o.put(K_AI_REVIEW_MODEL, "");
            o.put(K_AI_REVIEW_BASE, "");
            o.put(K_AI_REVIEW_KEY, "");
            o.put(K_CLOSE_KILL_APP, "false");
            o.put(K_KB_ROOT, "/storage/emulated/0/LLM");
            o.put(K_KB_AUTO_INJECT, "true");
            o.put(K_ROOT_CMD, "false");
            o.put(K_BOT_ENABLED, "false");
            o.put(K_BOT_BASE_URL, "");
            o.put(K_BOT_TOKEN, "");
            o.put(K_BOT_NAMES, "");
            o.put(K_BOT_NOTIFY, "true");
            o.put(K_BOT_NOTIFY_PREVIEW, "false");
            o.put(K_BOT_POLL_SEC, "15");
        } catch (Throwable ignore) { }
        return o;
    }

    public static JSONObject toJson(SharedPreferences sp) {
        JSONObject o = defaultsJson();
        try {
            o.put(K_AUDIT_OFF, sp.getString(K_AUDIT_OFF, "false"));
            o.put(K_TERMS_OFF, sp.getString(K_TERMS_OFF, "false"));
            o.put(K_MODEL, sp.getString(K_MODEL, ""));
            o.put(K_IMAGE_MODEL, sp.getString(K_IMAGE_MODEL, ""));
            o.put(K_IMAGE_BASE, sp.getString(K_IMAGE_BASE, ""));
            o.put(K_IMAGE_KEY, sp.getString(K_IMAGE_KEY, ""));
            o.put(K_SEARCH_KEY, sp.getString(K_SEARCH_KEY, ""));
            o.put(K_USE_CUSTOM_IMAGE, sp.getString(K_USE_CUSTOM_IMAGE, "true"));
            o.put(K_USE_CUSTOM_SEARCH, sp.getString(K_USE_CUSTOM_SEARCH, "true"));
            o.put(K_THINK, sp.getString(K_THINK, "follow"));
            o.put(K_INJECT_LEVEL, sp.getString(K_INJECT_LEVEL, "false"));
            o.put(K_PROVIDER, sp.getString(K_PROVIDER, ""));
            o.put(K_BASE_URL, sp.getString(K_BASE_URL, ""));
            o.put(K_THIRD_MODEL, sp.getString(K_THIRD_MODEL, ""));
            o.put(K_API_KEY, sp.getString(K_API_KEY, ""));
            o.put(K_NET_PROBE, sp.getString(K_NET_PROBE, "false"));
        o.put(K_VS_SERVER, sp.getString(K_VS_SERVER, "false"));
        // 透传未知键（例如调试开关 vs_autotest），否则通过 content call 写入的自定义键读不回来
        for (java.util.Map.Entry<String, ?> e : sp.getAll().entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if (!o.has(k) && v instanceof String) o.put(k, (String) v);
        }
            o.put(K_VD_LAB, sp.getString(K_VD_LAB, "false"));
            o.put(K_VD_GUI_TYPE, sp.getString(K_VD_GUI_TYPE, "1"));
            o.put(K_VD_START_MODE, sp.getString(K_VD_START_MODE, "0"));
            o.put(K_CHAT_ROUTE, sp.getString(K_CHAT_ROUTE, "false"));
            o.put(K_AGENT_TYPE, sp.getString(K_AGENT_TYPE, "third_part"));
            o.put(K_COZE_BASE, sp.getString(K_COZE_BASE, ""));
            o.put(K_CTX_TOKENS, sp.getString(K_CTX_TOKENS, "65536"));
            o.put(K_CTX_COMPRESS, sp.getString(K_CTX_COMPRESS, "true"));
            o.put(K_PERM_MODE, sp.getString(K_PERM_MODE, "auto_review"));
            o.put(K_AI_REVIEW_ON, sp.getString(K_AI_REVIEW_ON, "false"));
            o.put(K_AI_REVIEW_SCOPE, sp.getString(K_AI_REVIEW_SCOPE, "high_risk"));
            o.put(K_AI_REVIEW_MODEL, sp.getString(K_AI_REVIEW_MODEL, ""));
            o.put(K_AI_REVIEW_BASE, sp.getString(K_AI_REVIEW_BASE, ""));
            o.put(K_AI_REVIEW_KEY, sp.getString(K_AI_REVIEW_KEY, ""));
            o.put(K_CLOSE_KILL_APP, sp.getString(K_CLOSE_KILL_APP, "false"));
            o.put(K_KB_ROOT, sp.getString(K_KB_ROOT, "/storage/emulated/0/LLM"));
            o.put(K_KB_AUTO_INJECT, sp.getString(K_KB_AUTO_INJECT, "true"));
            o.put(K_ROOT_CMD, sp.getString(K_ROOT_CMD, "false"));
            o.put(K_BOT_ENABLED, sp.getString(K_BOT_ENABLED, "false"));
            o.put(K_BOT_BASE_URL, sp.getString(K_BOT_BASE_URL, ""));
            o.put(K_BOT_TOKEN, sp.getString(K_BOT_TOKEN, ""));
            o.put(K_BOT_NAMES, sp.getString(K_BOT_NAMES, ""));
            o.put(K_BOT_NOTIFY, sp.getString(K_BOT_NOTIFY, "true"));
            o.put(K_BOT_NOTIFY_PREVIEW, sp.getString(K_BOT_NOTIFY_PREVIEW, "false"));
            o.put(K_BOT_POLL_SEC, sp.getString(K_BOT_POLL_SEC, "15"));
        } catch (Throwable ignore) { }
        return o;
    }

    public static boolean bool(JSONObject o, String k, boolean def) {
        if (o == null) return def;
        String v = o.optString(k, def ? "true" : "false");
        return "true".equalsIgnoreCase(v) || "1".equals(v);
    }

    /** 统一判定自定义生图 API 是否就绪（image_key 为空时自动回退主 api_key，与 ChatRelay.draw() 严格一致）。 */
    /** 高权限命令行开关（默认关闭；未配置时按 false 处理）。 */
    public static boolean isRootCmd(JSONObject cfg) {
        return bool(cfg, K_ROOT_CMD, false);
    }

    public static boolean isCustomImageReady(JSONObject cfg) {
        if (!bool(cfg, K_USE_CUSTOM_IMAGE, true)) return false;
        String k = str(cfg, K_IMAGE_KEY, "").trim();
        if (k.isEmpty()) k = str(cfg, K_API_KEY, "").trim();
        return !k.isEmpty();
    }

    /** 统一返回生效的生图模型名（留空默认 gpt-image-2-1k）。 */
    public static String effectiveImageModel(JSONObject cfg) {
        String m = str(cfg, K_IMAGE_MODEL, "").trim();
        return m.isEmpty() ? "gpt-image-2-1k" : m;
    }

    /** 统一判定自定义 Tavily 联网搜索是否就绪。 */
    public static boolean isCustomSearchReady(JSONObject cfg) {
        return bool(cfg, K_USE_CUSTOM_SEARCH, true) && !str(cfg, K_SEARCH_KEY, "").trim().isEmpty();
    }

    /** 统一返回规范化的知识库根目录。 */
    public static String effectiveKbRoot(JSONObject cfg) {
        String r = str(cfg, K_KB_ROOT, "/storage/emulated/0/LLM").trim().replace('\\', '/');
        if (r.isEmpty()) return "/storage/emulated/0/LLM";
        while (r.endsWith("/") && r.length() > 1) r = r.substring(0, r.length() - 1);
        if (r.startsWith("/sdcard/")) r = "/storage/emulated/0/" + r.substring("/sdcard/".length());
        if (r.equals("/sdcard")) r = "/storage/emulated/0";
        if (!r.startsWith("/storage/emulated/0") || r.contains("..")) return "/storage/emulated/0/LLM";
        return r;
    }

    public static String str(JSONObject o, String k, String def) {
        if (o == null) return def;
        String v = o.optString(k, def);
        return v == null ? def : v;
    }
}
