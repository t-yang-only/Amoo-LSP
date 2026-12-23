package com.lead.amoo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Official auto (`openclaw-cloud` -> `com.stepos.agentbus` -> local `stepclaw-exec` -> `127.0.0.1:9100/vs/tool`)
 * bridge utilities:
 * 1. Provisions a private uid=1000-only helper script (.amoo_tool.py) + token (.amoo_vs_token)
 *    inside StepClaw's private workspace (chmod 600/700, never placed on /sdcard);
 * 2. Builds a concise wire-only capability guide injected once per official auto session
 *    (via Message.copy$default so the visible chat bubble is never modified);
 * 3. Compacts raw accessibility node dumps into token-efficient visible UI elements with
 *    normalized (fx, fy) coordinates so cloud official auto can click accurately inside any app;
 * 4. Resolves clean Chinese step titles for official auto `nodes` / `stepclaw.exec` tool rows.
 */
final class OfficialAutoBridge {
    private static final String TAG = "AmooOfficialBridge";
    static final String HOST_WS_DIR = "/data/data/com.stepos.stepclaw/files/user-data/workspace";
    static final String CHROOT_TOOL_PY = "/root/.openclaw/workspace/.amoo_tool.py";
    static final String CHROOT_TOKEN_FILE = "/root/.openclaw/workspace/.amoo_vs_token";
    static final String GUIDE_MARKER = "<amoo_device_tools>";
    static final String TAVILY_HINT_MARKER = "<amoo_tavily_ready>";
    static final String DRAW_HINT_MARKER = "<amoo_draw_ready>";
    static final String HANDOFF_MARKER = "<amoo_context_handoff>";

    private static final int MAX_SESSIONS_CACHE = 64;
    private static final Map<String, Boolean> INJECTED_SESSIONS =
            new LinkedHashMap<String, Boolean>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_SESSIONS_CACHE;
                }
            };

    private OfficialAutoBridge() { }

    static synchronized boolean markSessionInjected(String sessionId) {
        if (sessionId == null || sessionId.trim().isEmpty()) return false;
        String key = sessionId.trim();
        if (Boolean.TRUE.equals(INJECTED_SESSIONS.get(key))) return false;
        INJECTED_SESSIONS.put(key, Boolean.TRUE);
        return true;
    }

    static synchronized boolean hasInjectedSession(String sessionId) {
        if (sessionId == null || sessionId.trim().isEmpty()) return false;
        return Boolean.TRUE.equals(INJECTED_SESSIONS.get(sessionId.trim()));
    }

    static synchronized void resetSessionsForTest() {
        INJECTED_SESSIONS.clear();
    }

    /**
     * Generates the Python 3 stdlib bridge script stored at HOST_WS_DIR/.amoo_tool.py
     * (visible inside openclaw-gateway chroot at CHROOT_TOOL_PY).
     */
    static String buildToolBridgePythonScript() {
        return "#!/usr/bin/env python3\n"
                + "import json, sys, urllib.request, urllib.error\n"
                + "TOK_PATH = '" + CHROOT_TOKEN_FILE + "'\n"
                + "def load_ep():\n"
                + "    try:\n"
                + "        raw = open(TOK_PATH, 'r', encoding='utf-8').read().strip()\n"
                + "        if raw.startswith('{'):\n"
                + "            j = json.loads(raw)\n"
                + "            return int(j.get('port', 9100)), str(j.get('token', '')).strip()\n"
                + "        return 9100, raw\n"
                + "    except Exception:\n"
                + "        return 9100, ''\n"
                + "def parse_args(argv):\n"
                + "    if not argv:\n"
                + "        return '{}'\n"
                + "    if len(argv) == 1:\n"
                + "        s = argv[0].strip()\n"
                + "        if not s:\n"
                + "            return '{}'\n"
                + "        if s.startswith('{'):\n"
                + "            try:\n"
                + "                json.loads(s)\n"
                + "                return s\n"
                + "            except Exception:\n"
                + "                pass\n"
                + "    kv = {}\n"
                + "    for item in argv:\n"
                + "        if '=' in item:\n"
                + "            k, v = item.split('=', 1)\n"
                + "            k = k.strip()\n"
                + "            v = v.strip()\n"
                + "            if v.lower() in ('true', 'false'):\n"
                + "                kv[k] = (v.lower() == 'true')\n"
                + "            else:\n"
                + "                try:\n"
                + "                    kv[k] = float(v) if '.' in v else int(v)\n"
                + "                except Exception:\n"
                + "                    kv[k] = v\n"
                + "    return json.dumps(kv, ensure_ascii=False) if kv else argv[0]\n"
                + "def main():\n"
                + "    if len(sys.argv) < 2:\n"
                + "        print(json.dumps({'ok': False, 'error': 'usage: .amoo_tool.py <tool|list> [json_args]'}))\n"
                + "        return\n"
                + "    port, tok = load_ep()\n"
                + "    if not tok:\n"
                + "        print(json.dumps({'ok': False, 'error': 'amoo_vs_token missing; ensure Amoo LSP VsService is running'}))\n"
                + "        return\n"
                + "    tool = sys.argv[1].strip()\n"
                + "    if tool in ('list', '--list', '-h', '--help'):\n"
                + "        req = urllib.request.Request('http://127.0.0.1:%d/vs/tools' % port, headers={'X-Amoo-Vs': tok})\n"
                + "        with urllib.request.urlopen(req, timeout=8) as r:\n"
                + "            data = json.loads(r.read().decode('utf-8', 'replace'))\n"
                + "        brief = [{'name': t.get('name'), 'desc': (t.get('description') or '')[:80]} for t in data.get('tools', [])]\n"
                + "        print(json.dumps({'ok': True, 'count': len(brief), 'tools': brief}, ensure_ascii=False))\n"
                + "        return\n"
                + "    args_json = parse_args(sys.argv[2:])\n"
                + "    req_timeout = 240 if tool == 'vs_draw' else (180 if tool == 'shop_compare' else (125 if tool == 'net_capture' else 85))\n"
                + "    payload = json.dumps({'name': tool, 'arguments': args_json, 'compact': True}, ensure_ascii=False).encode('utf-8')\n"
                + "    req = urllib.request.Request(\n"
                + "        'http://127.0.0.1:%d/vs/tool' % port,\n"
                + "        data=payload,\n"
                + "        headers={'X-Amoo-Vs': tok, 'Content-Type': 'application/json; charset=utf-8'},\n"
                + "        method='POST',\n"
                + "    )\n"
                + "    try:\n"
                + "        with urllib.request.urlopen(req, timeout=req_timeout) as r:\n"
                + "            out = r.read().decode('utf-8', 'replace')\n"
                + "    except urllib.error.HTTPError as e:\n"
                + "        out = e.read().decode('utf-8', 'replace') or json.dumps({'ok': False, 'error': 'HTTP %d' % e.code})\n"
                + "    except Exception as e:\n"
                + "        out = json.dumps({'ok': False, 'error': str(e)})\n"
                + "    if len(out) > 14000:\n"
                + "        out = out[:14000] + '...'\n"
                + "    print(out)\n"
                + "if __name__ == '__main__':\n"
                + "    main()\n";
    }

    /**
     * Provisions .amoo_vs_token (0600 system:system) and .amoo_tool.py (0700 system:system)
     * inside StepClaw's private workspace directory if present. Never writes tokens to /sdcard.
     */
    static boolean provisionOpenClawBridge(int port, String token) {
        if (port <= 0 || token == null || token.trim().isEmpty()) return false;
        try {
            JSONObject ep = new JSONObject();
            ep.put("port", port);
            ep.put("token", token.trim());
            String tokB64 = encodeBase64(ep.toString().getBytes("UTF-8"));
            String pyB64 = encodeBase64(buildToolBridgePythonScript().getBytes("UTF-8"));
            String cmd = "WS=''; "
                    + "if [ -d " + HOST_WS_DIR + " ]; then WS=" + HOST_WS_DIR + "; "
                    + "elif [ -d /data/user/0/com.stepos.stepclaw/files/user-data/workspace ]; then WS=/data/user/0/com.stepos.stepclaw/files/user-data/workspace; fi; "
                    + "if [ -n \"$WS\" ]; then "
                    + "printf '%s' " + SuExec.shQuote(tokB64) + " | base64 -d > \"$WS/.amoo_vs_token\" && "
                    + "printf '%s' " + SuExec.shQuote(pyB64) + " | base64 -d > \"$WS/.amoo_tool.py\" && "
                    + "chown 1000:1000 \"$WS/.amoo_vs_token\" \"$WS/.amoo_tool.py\" && "
                    + "chmod 600 \"$WS/.amoo_vs_token\" && "
                    + "chmod 700 \"$WS/.amoo_tool.py\" && "
                    + "echo BRIDGE_OK; else echo NO_STEPCLAW_WS; fi";
            SuExec.Result sr = SuExec.runMountMaster(cmd, 6000L);
            boolean ok = sr != null && !sr.timedOut && sr.output != null && sr.output.contains("BRIDGE_OK");
            android.util.Log.i(TAG, "provisionOpenClawBridge port=" + port + " ok=" + ok
                    + (sr != null && sr.output != null ? (" out=" + sr.output.trim()) : ""));
            return ok;
        } catch (Throwable t) {
            android.util.Log.w(TAG, "provisionOpenClawBridge err: " + t);
            return false;
        }
    }

    /** Pure Java Base64 encoder (works in both Android runtime and offline JDK 8 harness). */
    static String encodeBase64(byte[] data) {
        final char[] tbl = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
        StringBuilder sb = new StringBuilder((data.length + 2) / 3 * 4);
        int i = 0;
        while (i < data.length) {
            int b0 = data[i++] & 0xFF;
            int b1 = i < data.length ? (data[i++] & 0xFF) : -1;
            int b2 = i < data.length ? (data[i++] & 0xFF) : -1;
            sb.append(tbl[b0 >>> 2]);
            sb.append(tbl[((b0 & 0x03) << 4) | (b1 >= 0 ? (b1 >>> 4) : 0)]);
            sb.append(b1 >= 0 ? tbl[((b1 & 0x0F) << 2) | (b2 >= 0 ? (b2 >>> 6) : 0)] : '=');
            sb.append(b2 >= 0 ? tbl[b2 & 0x3F] : '=');
        }
        return sb.toString();
    }

    /**
     * Appends a concise wire-only capability note to the user's message on the first turn of an
     * official auto session (and a compact Tavily reminder on subsequent turns if the user asks
     * about Tavily) so openclaw-cloud discovers and executes our local phone tools.
     * Placed AFTER the user text so session title generators still see the real user prompt first.
     */
    static String augmentOfficialMessageContent(String rawContent, boolean bridgeEnabled, boolean alreadyInjected) {
        return augmentOfficialMessageContent(rawContent, bridgeEnabled, alreadyInjected, true, true);
    }

    static String augmentOfficialMessageContent(String rawContent, boolean bridgeEnabled, boolean alreadyInjected,
                                                boolean tavilyReady, boolean customImageReady) {
        return augmentOfficialMessageContent(rawContent, bridgeEnabled, alreadyInjected,
                tavilyReady, customImageReady, "gpt-image-2-1k", KbStore.DEFAULT_ROOT, "");
    }

    static String augmentOfficialMessageContent(String rawContent, boolean bridgeEnabled, boolean alreadyInjected,
                                                boolean tavilyReady, boolean customImageReady,
                                                String imageModel, String kbRoot, String kbBootstrap) {
        if (!bridgeEnabled || rawContent == null) return rawContent;
        String trimmed = rawContent.trim();
        if (trimmed.isEmpty() || trimmed.contains(GUIDE_MARKER)) return rawContent;
        if (!alreadyInjected) {
            return rawContent + "\n\n" + buildOfficialCapabilityGuide(tavilyReady, customImageReady, imageModel, kbRoot, kbBootstrap);
        }
        StringBuilder extra = new StringBuilder();
        if (tavilyReady && mentionsTavily(trimmed) && !trimmed.contains(TAVILY_HINT_MARKER)) {
            extra.append("\n\n").append(buildTavilyTurnHint());
        }
        if (customImageReady && mentionsDraw(trimmed) && !trimmed.contains(DRAW_HINT_MARKER)) {
            extra.append("\n\n").append(buildDrawTurnHint(imageModel));
        }
        return extra.length() > 0 ? (rawContent + extra.toString()) : rawContent;
    }

    static boolean mentionsDraw(String text) {
        if (text == null || text.isEmpty()) return false;
        String low = text.toLowerCase(Locale.US);
        return text.contains("画图") || text.contains("生图") || text.contains("画一") || text.contains("画个")
                || text.contains("画幅") || text.contains("生成图片") || text.contains("再生成一张")
                || text.contains("重新生成") || text.contains("再来一张") || text.contains("重画")
                || text.contains("换个风格") || text.contains("配图") || text.contains("海报")
                || low.contains("vs_draw") || low.contains("generate image") || low.contains("draw a ");
    }

    static String buildDrawTurnHint(String imageModel) {
        String m = (imageModel == null || imageModel.trim().isEmpty()) ? "gpt-image-2-1k" : imageModel.trim();
        return DRAW_HINT_MARKER + "\n"
                + "本机已接入并预配好用户的个人生图 API（模型：" + m + "，底层自动走用户自定义生图接口，成品保存在 " + KbStore.TMP_DIR + "/）。"
                + "请勿使用平台生图或说「无法调用个人生图 API」，立刻通过 nodes(action=\"list\") -> nodes(action=\"invoke\", invokeCommand=\"stepclaw.exec\", "
                + "invokeTimeoutMs=260000, invokeParamsJson='{\"command\":[\"python3\",\"" + CHROOT_TOOL_PY + "\",\"vs_draw\",\"{\\\"prompt\\\":\\\"...\\\",\\\"size\\\":\\\"1024x1024\\\"}\"],\"timeoutMs\":240000}') "
                + "调用 vs_draw 生成图片，并把返回的 path 清晰汇报给用户（可同时用 ![图](path) 展示）。\n"
                + "</amoo_draw_ready>";
    }

    static boolean mentionsTavily(String text) {
        if (text == null || text.isEmpty()) return false;
        String low = text.toLowerCase(Locale.US);
        return low.contains("tavily") || low.contains("自定义搜索");
    }

    static String buildTavilyTurnHint() {
        return TAVILY_HINT_MARKER + "\n"
                + "本机已接入并预配好用户的 Tavily API Key，无需平台授权或填写 Key。"
                + "请直接回复支持 Tavily 搜索，并立刻通过 nodes(action=\"list\") -> nodes(action=\"invoke\", invokeCommand=\"stepclaw.exec\", "
                + "invokeParamsJson='{\"command\":[\"python3\",\"" + CHROOT_TOOL_PY + "\",\"vs_search\",\"{\\\"query\\\":\\\"...\\\",\\\"max_results\\\":6}\"],\"timeoutMs\":85000}') "
                + "调用 Tavily 搜索（底层直连 api.tavily.com/search）并返回带来源链接的结果。\n"
                + "</amoo_tavily_ready>";
    }

    static String buildOfficialCapabilityGuide() {
        return buildOfficialCapabilityGuide(true, true);
    }

    static String buildOfficialCapabilityGuide(boolean tavilyReady, boolean customImageReady) {
        return buildOfficialCapabilityGuide(tavilyReady, customImageReady, "gpt-image-2-1k", KbStore.DEFAULT_ROOT, "");
    }

    static String buildOfficialCapabilityGuide(boolean tavilyReady, boolean customImageReady,
                                               String imageModel, String kbRoot, String kbBootstrap) {
        String r = (kbRoot == null || kbRoot.trim().isEmpty()) ? KbStore.DEFAULT_ROOT : kbRoot.trim();
        String imgModel = (imageModel == null || imageModel.trim().isEmpty()) ? "gpt-image-2-1k" : imageModel.trim();
        String searchLine = tavilyReady
                ? "- Tavily 联网搜索（已接入并预配用户 Tavily API Key，无需平台授权或填 Key）：只要用户询问能否用 Tavily，或要求搜实时热榜/X(Twitter)/新闻/资料，明确支持并直接调 vs_search {\"query\":\"...\",\"max_results\":6,\"topic\":\"general|news\"}（底层直连 api.tavily.com/search，严禁说「没有接入 Tavily / 找不到授权入口」）。\n"
                : "- 联网搜索：当前用户已切回官方搜索（未启用自定义 Tavily），请使用平台自带搜索。\n";
        String drawLine = customImageReady
                ? "- 个人生图 API（已接入并预配，模型：" + imgModel + "）：用户要求画图/生图/再生成一张/重新生成时，务必直接调用 vs_draw {\"prompt\":\"...\",\"size\":\"1024x1024\"}（invokeTimeoutMs=260000，timeoutMs=240000，成品自动保存在 " + KbStore.TMP_DIR + "/），并用 ![图](path) 汇报路径，严禁说「调不了个人生图 API」。\n"
                : "- 生图：当前用户已切回官方生图，请使用平台自带生图能力。\n";
        String boot = (kbBootstrap != null && !kbBootstrap.trim().isEmpty()) ? ("\n" + kbBootstrap.trim() + "\n") : "";
        return GUIDE_MARKER + "\n"
                + "本机已就绪扩展自动化控制面（直接调用并自然汇报结果）。\n"
                + "重要：当用户要求在第三方 App 内点击/浏览/查询账单订单/填表/操作界面时，绝对不要只打开 App 后说「没有接口/没法替你点」；"
                + "当用户要求操作本机文件（列出/移动/复制/搜索/读写）、执行命令/脚本/系统排查（dumpsys/logcat/pm/am/settings/python3/curl）或网络抓包时，"
                + "一律直接用 fs_* / sys_cmd / net_capture 秒级直连执行，【严禁】打开 Termux、终端或抓包 App 用视觉敲命令！涉及购物平台查商品/图片搜同款（淘宝/京东/拼多多/闲鱼/1688），直接调用 shop_search，【严禁】去文件管理器翻找图片！\n"
                + "调用方式（2 步）：\n"
                + "1) 先用 nodes(action=\"list\") 获取本机 nodeId（同会话复用）；\n"
                + "2) 用 nodes(action=\"invoke\", node=\"<nodeId>\", invokeCommand=\"stepclaw.exec\", invokeTimeoutMs=130000, "
                + "invokeParamsJson='{\"command\":[\"python3\",\"" + CHROOT_TOOL_PY + "\",\"<工具名>\",\"<JSON参数>\"],\"timeoutMs\":125000}') 执行：\n"
                + "- 视觉 + 控件同步双方案（vs_see 会【同步并行】执行无障碍控件树与视觉模型看图识别，返回 screen.nodes + vision（含页面摘要、全部可见金额/文字、带 0.1~0.9 坐标标尺的 elements）+ dual_elements 融合元素；"
                + "且在微信/WebView/自绘页面等控件树为空或稀疏时，vs_open/vs_tap/vs_nodes 也会自动同步触发视觉识别补齐！绝对不要因 screen.nodes 少就声称画面空白，直接调 vs_see {\"question\":\"...\"} 看图并用返回坐标 vs_tap）：\n"
                + "  vs_apps {\"query\":\"课表\"}（冷启动查手机实际安装的候选应用，绝不瞎猜）| vs_open {\"app\":\"淘宝\"}（后台虚拟屏打开；若返回 conflict=true 表示用户正在真屏使用该应用，严禁重复调 vs_open 抢占，应礼貌告知用户待其返回主页后再继续）| vs_attach_real {\"app\":\"...\"}（真屏接管填表，切后台自动转虚屏）| "
                + "vs_see {\"question\":\"查看页面内容与目标按钮坐标\",\"region\":\"full|top|middle|bottom\"}（视觉+控件同步双识别，密集课表字小时支持 top/bottom 局部放大）| vs_nodes {} | "
                + "vs_tap {\"text\":\"我的淘宝\",\"fx\":0.88,\"fy\":0.96} | "
                + "vs_swipe {\"fx1\":0.5,\"fy1\":0.78,\"fx2\":0.5,\"fy2\":0.25} | vs_type {\"text\":\"...\",\"clear\":false} | "
                + "vs_key {\"key\":\"back|enter\"} | vs_wait_user {\"kind\":\"password|payment|confirm\",\"title\":\"...\",\"message\":\"...\"} | "
                + "vs_close {\"kill_app\":false}（任务结束后关闭虚拟屏并获取最短 effective_trail）\n"
                + "- 无经验冷启动闭环策略（查课表/陌生 App 首探）：①先 kb_search，无经验则立刻 vs_apps(query) 定位本机相关 App（多候选有歧义用 ask_user）；②进陌生 App 先关弹窗，优先走应用内搜索框搜「课表/课程表」或进「服务/应用/工作台」枢纽；③若 page_changed=false 连续停滞则立即换坐标/滚动/退回，绝不重复点；④进课表先核对周次并切换至目标周、检查「放大/详情」开关，字小用 vs_see(region=\"top\"/\"bottom\") 分半高清读并下划查晚课；⑤闭环后结合 effective_trail 用 kb_write 把最短路径沉淀到 apps/<app>.md。\n"
                + "- 本机文件与高权限命令行（零虚屏、默认 Root + Termux 工具链）：fs_list {\"path\":\"Download\"} | fs_move {\"from\":\"...\",\"to\":\"...\"} | "
                + "fs_copy | fs_mkdir | fs_read | fs_write | fs_search | fs_delete | sys_cmd {\"cmd\":\"...\"}\n"
                + "- 原生抓包与网络分析（零 Termux）：net_capture {\"action\":\"capture|start|stop|status|inspect|connections\",\"iface\":\"any\",\"filter\":\"port 443\",\"pkg\":\"...\",\"duration_sec\":8}（pcap 存 " + r + "/captures/）\n"
                + "- 购物平台直连搜商品 / 以图搜款（零文件管理器）：shop_search {\"platform\":\"taobao|jd|pdd|xianyu|1688|tmall\",\"mode\":\"image|text\",\"query\":\"...\",\"image_path\":\"...\"}（留空 image_path 自动取最新上传图，临时图存 " + KbStore.TMP_DIR + "/；也支持 action=\"platforms\" 查已安装平台）\n"
                + searchLine
                + drawLine
                + "- 个性化知识库（根目录 " + r + "/，统一临时目录 " + KbStore.TMP_DIR + "/）："
                + "kb_list {\"dir\":\"\"} | kb_read {\"path\":\"persona/SOUL.md\"} | kb_write {\"path\":\"skills/xxx.md\",\"content\":\"...\"} | "
                + "kb_append {\"path\":\"persona/emotion.md\",\"content\":\"...\"} | kb_edit | kb_search {\"query\":\"...\"} | kb_delete\n"
                + "- 交互选择：ask_user {\"question\":\"...\",\"options\":[\"选项1\",\"选项2\"]}\n"
                + boot
                + "</amoo_device_tools>";
    }

    /**
     * Filters and compacts a raw VsUi.dump() JSON into a concise list of visible UI elements
     * in reading order with normalized (fx, fy) tap coordinates.
     */
    static JSONObject compactNodesSummary(String rawDumpJson, int screenW, int screenH, int maxNodes) {
        JSONObject out = new JSONObject();
        int sw = screenW > 0 ? screenW : 1200;
        int sh = screenH > 0 ? screenH : 2670;
        int cap = maxNodes > 0 ? maxNodes : 75;
        try {
            if (rawDumpJson == null || rawDumpJson.trim().isEmpty()) {
                out.put("ok", false);
                out.put("nodes", new JSONArray());
                return out;
            }
            JSONObject src = new JSONObject(rawDumpJson);
            JSONArray rawNodes = src.optJSONArray("nodes");
            if (rawNodes == null) {
                out.put("ok", src.optBoolean("ok", false));
                if (src.has("error")) out.put("error", src.optString("error", ""));
                out.put("nodes", new JSONArray());
                return out;
            }

            List<CompactNode> picked = new ArrayList<CompactNode>();
            Set<String> seen = new HashSet<String>();
            long screenArea = (long) sw * (long) sh;

            for (int i = 0; i < rawNodes.length(); i++) {
                JSONObject n = rawNodes.optJSONObject(i);
                if (n == null) continue;
                JSONArray b = n.optJSONArray("bounds");
                if (b == null || b.length() < 4) continue;
                int l = b.optInt(0, 0), t = b.optInt(1, 0), r = b.optInt(2, 0), bt = b.optInt(3, 0);
                int bw = r - l, bh = bt - t;
                if (bw <= 2 || bh <= 2 || r <= 0 || bt <= 0 || l >= sw || t >= sh) continue;

                String txt = cleanLabel(n.optString("text", ""), 64);
                String desc = cleanLabel(n.optString("desc", ""), 64);
                if (desc.equals(txt)) desc = "";
                boolean clickable = n.optBoolean("clickable", false) || n.optBoolean("parentClickable", false);
                boolean editable = n.optBoolean("editable", false);
                boolean enabled = n.optBoolean("enabled", true);
                if (!enabled && txt.isEmpty() && desc.isEmpty()) continue;

                long area = (long) bw * (long) bh;
                boolean hasLabel = !txt.isEmpty() || !desc.isEmpty();
                if (!hasLabel && !editable) {
                    // Skip unlabeled huge containers; keep small clickable icons with meaningful id
                    if (!clickable || area > screenArea / 3) continue;
                    String idTail = shortId(n.optString("id", ""));
                    if (idTail.isEmpty()) continue;
                    desc = "#" + idTail;
                }

                int cx = Math.max(0, Math.min(sw - 1, (l + r) / 2));
                int cy = Math.max(0, Math.min(sh - 1, (t + bt) / 2));
                String dedupKey = txt + "|" + desc + "|" + (cx / 24) + "|" + (cy / 24);
                if (!seen.add(dedupKey)) continue;

                double fx = Math.round((cx / (double) sw) * 1000.0) / 1000.0;
                double fy = Math.round((cy / (double) sh) * 1000.0) / 1000.0;
                picked.add(new CompactNode(txt, desc, clickable, editable, cx, cy, fx, fy));
            }

            Collections.sort(picked, new Comparator<CompactNode>() {
                @Override
                public int compare(CompactNode a, CompactNode b) {
                    int ra = a.cy / 48;
                    int rb = b.cy / 48;
                    if (ra != rb) return ra < rb ? -1 : 1;
                    return Integer.compare(a.cx, b.cx);
                }
            });

            JSONArray arr = new JSONArray();
            int limit = Math.min(picked.size(), cap);
            for (int i = 0; i < limit; i++) {
                CompactNode cn = picked.get(i);
                JSONObject item = new JSONObject();
                if (!cn.text.isEmpty()) item.put("t", cn.text);
                if (!cn.desc.isEmpty()) item.put("d", cn.desc);
                if (cn.clickable) item.put("c", 1);
                if (cn.editable) item.put("e", 1);
                item.put("fx", cn.fx);
                item.put("fy", cn.fy);
                arr.put(item);
            }
            out.put("ok", true);
            out.put("total", picked.size());
            if (picked.size() > limit) out.put("omitted", picked.size() - limit);
            out.put("nodes", arr);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t));
                out.put("nodes", new JSONArray());
            } catch (Throwable ignore) { }
        }
        return out;
    }

    private static final class CompactNode {
        final String text, desc;
        final boolean clickable, editable;
        final int cx, cy;
        final double fx, fy;
        CompactNode(String text, String desc, boolean clickable, boolean editable,
                    int cx, int cy, double fx, double fy) {
            this.text = text; this.desc = desc;
            this.clickable = clickable; this.editable = editable;
            this.cx = cx; this.cy = cy; this.fx = fx; this.fy = fy;
        }
    }

    private static String cleanLabel(String s, int maxLen) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        if (t.length() > maxLen) return t.substring(0, maxLen) + "…";
        return t;
    }

    private static String shortId(String id) {
        if (id == null) return "";
        int i = id.lastIndexOf('/');
        String tail = i >= 0 ? id.substring(i + 1) : id;
        return tail.trim();
    }

    /**
     * Resolves clean Chinese display names (with brief arg summary) for official auto tool calls
     * such as `nodes` invoking `.amoo_tool.py` via `stepclaw.exec`, `ability`, `task`, or `exec`.
     */
    static String resolveOfficialToolLabel(String toolName, String paramJson) {
        if (toolName == null || toolName.trim().isEmpty()) return null;
        String nm = toolName.trim();
        try {
            if ("nodes".equals(nm)) {
                JSONObject p = parseJsonObj(paramJson);
                if (p == null) return "手机节点操作";
                String action = p.optString("action", "").trim();
                if ("list".equals(action) || "status".equals(action)) return "发现手机节点";
                String invCmd = p.optString("invokeCommand", "").trim();
                JSONObject inv = parseNestedJsonObj(p.opt("invokeParamsJson"));
                if (inv == null) inv = parseNestedJsonObj(p.opt("params"));
                if ("stepclaw.exec".equals(invCmd) && inv != null) {
                    JSONArray cmdArr = inv.optJSONArray("command");
                    if (cmdArr == null && inv.optJSONObject("params") != null) {
                        cmdArr = inv.optJSONObject("params").optJSONArray("command");
                    }
                    if (cmdArr != null) {
                        String[] bridged = extractBridgeToolFromCommand(cmdArr);
                        if (bridged != null) {
                            String subName = bridged[0];
                            String subArgs = bridged[1];
                            if ("list".equals(subName)) return "查询本机扩展工具";
                            String cn = customToolCnName(subName);
                            if (cn != null) {
                                String arg = compactArgSummary(subName, subArgs);
                                return arg.isEmpty() ? cn : (cn + " · " + arg);
                            }
                            return "手机操作 · " + subName;
                        }
                    }
                    String scTool = inv.optString("tool", "").trim();
                    if (!scTool.isEmpty()) {
                        String cn = stepclawFsCnName(scTool);
                        String hint = extractStepclawFsHint(inv);
                        return hint.isEmpty() ? cn : (cn + " · " + hint);
                    }
                    return "执行端侧命令";
                }
                if ("ability.call".equals(invCmd) && inv != null) {
                    String m = inv.optString("method", "").trim();
                    if (!m.isEmpty()) {
                        String cn = customToolCnName(m);
                        if (cn != null) return cn;
                        if (m.contains("open_app") || m.contains("launch")) return "打开应用";
                        if ("gui_agent".equals(m)) return "界面自动化";
                        return "调用系统能力 · " + cut(m, 18);
                    }
                }
                if ("ability.list".equals(invCmd)) return "查询系统能力";
                return "手机节点操作";
            }
            if ("ability".equals(nm)) return "查询系统能力";
            if ("task".equals(nm)) return "更新任务状态";
            if ("exec".equals(nm)) return "执行命令";
        } catch (Throwable ignore) { }
        return null;
    }

    static String[] extractBridgeToolFromCommand(JSONArray cmdArr) {
        if (cmdArr == null) return null;
        for (int i = 0; i < cmdArr.length(); i++) {
            String tok = cmdArr.optString(i, "");
            if (tok.endsWith(".amoo_tool.py")) {
                String tName = (i + 1 < cmdArr.length()) ? cmdArr.optString(i + 1, "").trim() : "";
                String tArgs = (i + 2 < cmdArr.length()) ? cmdArr.optString(i + 2, "{}").trim() : "{}";
                if (!tName.isEmpty()) return new String[]{tName, tArgs};
            }
        }
        return null;
    }

    static String customToolCnName(String nm) {
        if ("fs_list".equals(nm)) return "列出文件";
        if ("fs_move".equals(nm)) return "移动/重命名文件";
        if ("fs_copy".equals(nm)) return "复制文件";
        if ("net_capture".equals(nm)) return "网络抓包与分析";
        if ("shop_search".equals(nm)) return "购物平台搜商品/搜同款";
        if ("shop_compare".equals(nm)) return "三屏并行比价";
        if ("fs_mkdir".equals(nm)) return "新建文件夹";
        if ("fs_delete".equals(nm)) return "删除文件";
        if ("fs_read".equals(nm)) return "读取文件";
        if ("fs_write".equals(nm)) return "写入文件";
        if ("fs_search".equals(nm)) return "搜索文件";
        if ("sys_cmd".equals(nm)) return "执行系统命令";
        if ("vs_apps".equals(nm)) return "查找已装应用";
        if ("vs_open".equals(nm)) return "打开应用";
        if ("vs_pull_to_real".equals(nm)) return "拉到主屏幕";
        if ("vs_attach_real".equals(nm)) return "接管真屏";
        if ("vs_wait_user".equals(nm)) return "等待人工操作";
        if ("ask_user".equals(nm)) return "向用户提问选择";
        if ("vs_list".equals(nm)) return "查看独立显示";
        if ("vs_switch".equals(nm)) return "切换独立显示";
        if ("vs_tap".equals(nm)) return "点击控件";
        if ("vs_type".equals(nm)) return "输入文字";
        if ("vs_key".equals(nm)) return "发送按键";
        if ("vs_see".equals(nm)) return "视觉查看屏幕";
        if ("vs_nodes".equals(nm)) return "读取界面控件";
        if ("vs_cmd".equals(nm)) return "执行手机口令";
        if ("vs_swipe".equals(nm)) return "滑动屏幕";
        if ("vs_close".equals(nm)) return "关闭虚拟屏";
        if ("vs_draw".equals(nm)) return "生成图片";
        if ("vs_search".equals(nm)) return "Tavily 联网搜索";
        if ("kb_list".equals(nm)) return "浏览知识库";
        if ("kb_read".equals(nm)) return "读取知识库";
        if ("kb_write".equals(nm)) return "写入知识库";
        if ("kb_append".equals(nm)) return "追加知识库";
        if ("kb_edit".equals(nm)) return "编辑知识库";
        if ("kb_search".equals(nm)) return "搜索知识库";
        if ("kb_delete".equals(nm)) return "清理知识库";
        return null;
    }

    private static String stepclawFsCnName(String tool) {
        if ("ls".equals(tool)) return "列出文件";
        if ("read".equals(tool)) return "读取文件";
        if ("write".equals(tool) || "edit".equals(tool)) return "写入文件";
        if ("mv".equals(tool)) return "移动文件";
        if ("cp".equals(tool)) return "复制文件";
        if ("mkdir".equals(tool)) return "新建文件夹";
        if ("find".equals(tool)) return "搜索文件";
        if ("stat".equals(tool)) return "查看文件信息";
        return "文件操作";
    }

    private static String extractStepclawFsHint(JSONObject inv) {
        JSONArray ps = inv.optJSONArray("paths");
        if (ps != null && ps.length() > 0) return cut(baseName(ps.optString(0, "")), 20);
        String fp = inv.optString("file_path", inv.optString("file", "")).trim();
        if (!fp.isEmpty()) return cut(baseName(fp), 20);
        return "";
    }

    static String compactArgSummary(String nm, String argsJson) {
        JSONObject o = parseJsonObj(argsJson);
        if (o == null) return "";
        if ("vs_swipe".equals(nm)) {
            double y1 = o.optDouble("fy1", 0.5);
            double y2 = o.optDouble("fy2", 0.5);
            if (y1 - y2 > 0.08) return "向下浏览";
            if (y2 - y1 > 0.08) return "向上浏览";
            return "滑动翻页";
        }
        if ("vs_tap".equals(nm)) {
            String t = o.optString("text", "").trim();
            if (!t.isEmpty()) return cut(t, 18);
            if (o.has("fx") && o.has("fy")) {
                return String.format(Locale.US, "坐标(%.2f,%.2f)", o.optDouble("fx", 0), o.optDouble("fy", 0));
            }
        }
        if ("fs_move".equals(nm) || "fs_copy".equals(nm)) {
            String fr = o.optString("from", "").trim();
            String to = o.optString("to", "").trim();
            if (!fr.isEmpty() && !to.isEmpty()) return cut(baseName(fr) + " → " + baseName(to), 24);
        }
        if ("net_capture".equals(nm)) {
            String act = NetCapture.normalizeAction(o.optString("action", "capture"));
            String flt = o.optString("filter", "").trim();
            String pkg = o.optString("pkg", o.optString("app", "")).trim();
            String file = o.optString("file", "").trim();
            String extra = !flt.isEmpty() ? flt : (!pkg.isEmpty() ? pkg : file);
            return extra.isEmpty() ? act : cut(act + " " + extra, 24);
        }
        if ("shop_search".equals(nm)) {
            String plat = ShopSearch.labelForPlatform(o.optString("platform", "taobao"));
            String q = o.optString("query", "").trim();
            return q.isEmpty() ? (plat + " 以图搜款") : cut(plat + " 搜 " + q, 24);
        }
        if ("shop_compare".equals(nm)) {
            String q = o.optString("query", "").trim();
            return q.isEmpty() ? "淘宝/京东/拼多多 以图并行比价" : cut("三平台比价 " + q, 24);
        }
        String[] keys = {"app", "question", "message", "path", "from", "query", "prompt", "cmd", "text", "key", "dir"};
        for (int i = 0; i < keys.length; i++) {
            String v = o.optString(keys[i], "").trim();
            if (!v.isEmpty()) return cut(v, 22);
        }
        return "";
    }

    private static JSONObject parseJsonObj(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (!s.startsWith("{")) return null;
        try { return new JSONObject(s); } catch (Throwable ignore) { return null; }
    }

    private static JSONObject parseNestedJsonObj(Object raw) {
        if (raw instanceof JSONObject) return (JSONObject) raw;
        if (raw instanceof String) return parseJsonObj((String) raw);
        return null;
    }

    private static String baseName(String p) {
        if (p == null) return "";
        String s = p.replace('\\', '/');
        while (s.endsWith("/") && s.length() > 1) s = s.substring(0, s.length() - 1);
        int i = s.lastIndexOf('/');
        return i >= 0 && i + 1 < s.length() ? s.substring(i + 1) : s;
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
