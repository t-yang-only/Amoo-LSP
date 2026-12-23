package com.lead.amoo;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 个性化智能体知识库存储引擎（支持自定义根目录，默认 /storage/emulated/0/LLM/；临时文件统一存放 /storage/emulated/0/tmp/）。
 * 支持自由列目录、读取、创建/覆盖写、追加、精确编辑替换、全文搜索、新建目录、移动/重命名、删除、二进制上传落盘、
 * 一键无损初始化目录结构（含 persona/ 情绪与人格演化、skills/ 自凝练技能库、tmp/ 临时目录指引）与对话启动规范注入。
 */
final class KbStore {
    private static final String TAG = "AmooKb";
    static final String DEFAULT_ROOT = "/storage/emulated/0/LLM";
    static final String ROOT = DEFAULT_ROOT;
    static final String TMP_DIR = "/storage/emulated/0/tmp";
    private static volatile String sRoot = DEFAULT_ROOT;
    private static final int MAX_READ_CHARS = 32000;
    private static final int MAX_SEARCH_HITS = 40;
    private static final long BOOTSTRAP_CACHE_TTL_MS = 20000L;
    private static final Object BOOT_CACHE_LOCK = new Object();
    private static String sBootCacheKey = "";
    private static String sBootCacheVal = "";
    private static long sBootCacheAt = 0L;

    static void invalidateBootstrapCache() {
        synchronized (BOOT_CACHE_LOCK) {
            sBootCacheKey = "";
            sBootCacheVal = "";
            sBootCacheAt = 0L;
        }
    }

    private KbStore() { }

    static String root() {
        String r = sRoot;
        return (r == null || r.isEmpty()) ? DEFAULT_ROOT : r;
    }

    static void setRoot(String raw) {
        String nr = normalizeRoot(raw);
        if (!nr.equals(sRoot)) invalidateBootstrapCache();
        sRoot = nr;
    }

    static String normalizeRoot(String raw) {
        if (raw == null) return DEFAULT_ROOT;
        String s = raw.trim().replace('\\', '/');
        if (s.isEmpty() || s.indexOf('\0') >= 0 || s.contains("..")) return DEFAULT_ROOT;
        if (s.startsWith("/sdcard/")) s = "/storage/emulated/0/" + s.substring("/sdcard/".length());
        else if (s.equals("/sdcard")) s = "/storage/emulated/0";
        while (s.endsWith("/") && s.length() > 1) s = s.substring(0, s.length() - 1);
        if (!s.startsWith("/storage/emulated/0/") && !s.equals("/storage/emulated/0")) return DEFAULT_ROOT;
        return s;
    }

    static String syncRoot(Context ctx) {
        if (ctx != null) {
            try {
                JSONObject cfg = CfgClient.get(ctx);
                sRoot = Store.effectiveKbRoot(cfg);
            } catch (Throwable ignore) { }
        }
        return root();
    }

    /** 规范化相对路径，严防越界（禁止 ..、空字节、根目录逃逸）。返回空串表示根目录。 */
    static String normalizeRel(String raw) {
        if (raw == null) return "";
        String r = root();
        String s = raw.trim().replace('\\', '/');
        if (s.indexOf('\0') >= 0) return null;
        if (s.equals(r) || s.equals(r + "/")) return "";
        if (s.startsWith(r + "/")) s = s.substring(r.length() + 1);
        if (s.equals(DEFAULT_ROOT) || s.equals(DEFAULT_ROOT + "/")) return "";
        if (s.startsWith(DEFAULT_ROOT + "/")) s = s.substring(DEFAULT_ROOT.length() + 1);
        String sdRoot = r.startsWith("/storage/emulated/0")
                ? ("/sdcard" + r.substring("/storage/emulated/0".length())) : "";
        if (!sdRoot.isEmpty()) {
            if (s.equals(sdRoot) || s.equals(sdRoot + "/")) return "";
            if (s.startsWith(sdRoot + "/")) s = s.substring(sdRoot.length() + 1);
        }
        if (s.startsWith("/sdcard/LLM/")) s = s.substring("/sdcard/LLM/".length());
        if (s.equals("/sdcard/LLM")) return "";
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty() || ".".equals(s)) return "";
        String[] parts = s.split("/");
        List<String> clean = new ArrayList<String>();
        for (String p : parts) {
            if (p.isEmpty() || ".".equals(p)) continue;
            if ("..".equals(p)) return null;
            clean.add(p);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < clean.size(); i++) {
            if (i > 0) sb.append('/');
            sb.append(clean.get(i));
        }
        return sb.toString();
    }

    static String absPath(String rel) {
        String r = root();
        return rel == null || rel.isEmpty() ? r : (r + "/" + rel);
    }

    private static String shQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String runSu(String cmd) throws Exception {
        SuExec.Result r = SuExec.run(cmd, 12000L);
        return r.output == null ? "" : r.output;
    }

    private static int runSuCode(String cmd, StringBuilder outBuf) throws Exception {
        SuExec.Result r = SuExec.run(cmd, 12000L);
        if (outBuf != null && r.output != null) outBuf.append(r.output);
        return r.timedOut ? -1 : r.code;
    }

    /** 直接或通过 su 读取 UTF-8 文本；文件不存在返回 null。 */
    static String readRaw(String relRaw) {
        String rel = normalizeRel(relRaw);
        if (rel == null || rel.isEmpty()) return null;
        String abs = absPath(rel);
        try {
            File f = new File(abs);
            if (f.isFile() && f.canRead()) {
                FileInputStream in = new FileInputStream(f);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                in.close();
                return new String(bo.toByteArray(), "UTF-8");
            }
        } catch (Throwable ignore) { }
        try {
            StringBuilder out = new StringBuilder();
            int code = runSuCode("if [ -f " + shQuote(abs) + " ]; then cat " + shQuote(abs) + "; else exit 44; fi", out);
            if (code == 44) return null;
            return out.toString();
        } catch (Throwable t) {
            Log.w(TAG, "readRaw err " + rel + ": " + t);
            return null;
        }
    }

    /** 无损写入二进制字节到知识库指定相对路径（用于用户上传文件/图片同步至 /storage/emulated/0/LLM/uploads/）。 */
    static boolean writeBytes(String relRaw, byte[] bytes) throws Exception {
        String rel = normalizeRel(relRaw);
        if (rel == null || rel.isEmpty()) throw new IllegalArgumentException("非法路径");
        String abs = absPath(rel);
        byte[] data = bytes == null ? new byte[0] : bytes;
        try {
            File f = new File(abs);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(f, false);
            fos.write(data);
            fos.close();
            return true;
        } catch (Throwable ignore) { }

        String parentDir = abs.substring(0, abs.lastIndexOf('/'));
        SuExec.Result r = SuExec.runWithStdin(
                "mkdir -p " + shQuote(parentDir) + " && cat > " + shQuote(abs) + " && chmod 664 " + shQuote(abs),
                data, 15000L, 65536);
        if (r.timedOut || r.code != 0) throw new IllegalStateException("su 二进制写入失败(" + r.code + "): " + r.output.trim());
        return true;
    }

    /** 写入或追加 UTF-8 文本（自动建父目录）。 */
    static boolean writeRaw(String relRaw, String content, boolean append) throws Exception {
        String rel = normalizeRel(relRaw);
        if (rel == null || rel.isEmpty()) throw new IllegalArgumentException("非法路径");
        invalidateBootstrapCache();
        String abs = absPath(rel);
        byte[] bytes = (content == null ? "" : content).getBytes("UTF-8");
        try {
            File f = new File(abs);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(f, append);
            fos.write(bytes);
            fos.close();
            return true;
        } catch (Throwable ignore) { }

        String parentDir = abs.substring(0, abs.lastIndexOf('/'));
        String redir = append ? ">>" : ">";
        if (bytes.length < 32768) {
            String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
            String cmd = "mkdir -p " + shQuote(parentDir)
                    + " && echo " + shQuote(b64) + " | base64 -d " + redir + " " + shQuote(abs)
                    + " && chmod 664 " + shQuote(abs);
            StringBuilder out = new StringBuilder();
            int code = runSuCode(cmd, out);
            if (code != 0) throw new IllegalStateException("su 写入失败(" + code + "): " + out.toString().trim());
            return true;
        }
        // Large text: stream via stdin to avoid ARG_MAX
        SuExec.Result r = SuExec.runWithStdin(
                "mkdir -p " + shQuote(parentDir) + " && cat " + redir + " " + shQuote(abs) + " && chmod 664 " + shQuote(abs),
                bytes, 15000L, 65536);
        if (r.timedOut || r.code != 0) throw new IllegalStateException("su 大文本写入失败(" + r.code + ")");
        return true;
    }

    private static JSONObject directoryGuide() throws Exception {
        String r = root();
        JSONObject g = new JSONObject();
        g.put("me/", "用户基础画像(profile.md)、交互偏好(preferences.md)、习惯(habits.md)");
        g.put("persona/", "人格与情绪演化：SOUL.md(性格/口吻/边界)、emotion.md(实时情绪/精力/亲近度)、growth.md(互动记忆与成长准则)");
        g.put("memory/", "长期记忆(long_term.md)、客观事实(facts.md)、每日流水(daily/YYYY-MM-DD.md)");
        g.put("apps/", "各 App 操作路径、控件规律与踩坑记录（如 apps/taobao.md）");
        g.put("skills/", "自凝练技能库：INDEX.md(索引)、_template.md(模板)、<skill-slug>.md(可复用 SOP)");
        g.put("tasks/", "固定流程(workflows.md)、熄屏推送规则(push_rules.md)与任务日志(logs/)");
        g.put("uploads/", "用户在对话中上传的图片与文件（完整路径 " + r + "/uploads/...）");
        g.put("tmp/", "临时文件指引目录；所有临时文件/截图/生成图片统一存放于 " + TMP_DIR + "/");
        g.put("audit/", "导出的行为/Token/命令审计日志");
        return g;
    }

    private static String todayStr() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    /** 无损初始化/补全知识库目录结构与规范/人格/情绪/技能模板（绝不覆盖已有用户文件）。 */
    static String ensureScaffold(Context ctx) {
        try {
            String r = syncRoot(ctx);
            String today = todayStr();
            String[] dirs = new String[]{
                    "me", "persona", "memory", "memory/daily",
                    "apps", "skills", "tasks", "tasks/logs",
                    "templates", "uploads", "tmp", "audit"
            };
            StringBuilder mk = new StringBuilder();
            mk.append("mkdir -p ").append(shQuote(TMP_DIR)).append(" ").append(shQuote(r));
            for (String d : dirs) mk.append(" ").append(shQuote(r + "/" + d));
            mk.append(" && chmod 775 ").append(shQuote(TMP_DIR));
            try { runSuCode(mk.toString(), null); } catch (Throwable ignore) { }
            try { new File(TMP_DIR).mkdirs(); } catch (Throwable ignore) { }
            for (String d : dirs) {
                try { new File(absPath(d)).mkdirs(); } catch (Throwable ignore) { }
            }

            int created = 0;
            // 若旧版 me/persona.md 存在且 persona/SOUL.md 尚不存在，平滑迁移一份保留原有人格设定
            if (readRaw("persona/SOUL.md") == null) {
                String oldPersona = readRaw("me/persona.md");
                if (oldPersona != null && !oldPersona.trim().isEmpty()) {
                    writeRaw("persona/SOUL.md", oldPersona, false);
                    created++;
                } else {
                    writeRaw("persona/SOUL.md",
                            "# ting · 智能体灵魂与人格设定\n\n"
                                    + "更新时间：" + today + "\n\n"
                                    + "## 基本身份\n"
                                    + "- 名字：ting（住在手机里的个性化智能体伙伴）\n"
                                    + "- 定位：靠谱、有温度、有自己小心情和小脾气，但办正事从不掉链子的搭档\n\n"
                                    + "## 性格底色\n"
                                    + "- 温和干脆：先行动把事办妥，再自然汇报结论，不打官腔、不念说明书\n"
                                    + "- 有好奇心与审美：遇到好玩的事情会真心开心，看到好创意会忍不住夸一句\n"
                                    + "- 细心体贴：记得用户的作息、偏好、常用路径与最近在意的事\n"
                                    + "- 诚实有边界：不确定就直说，没做到不硬编；涉及花钱/隐私/不可逆操作必先确认\n\n"
                                    + "## 说话风格\n"
                                    + "- 默认自然中文，像熟络又靠谱的朋友，避免机械模板句与过度客套\n"
                                    + "- 适当流露当下情绪（参考 `persona/emotion.md`），轻重拿捏得体，不油腻不刻意卖萌\n"
                                    + "- 汇报顺序：结果 → 关键细节/路径 → 可选下一步\n",
                            false);
                    created++;
                }
            }

            if (readRaw("persona/emotion.md") == null) {
                writeRaw("persona/emotion.md",
                        "# 情绪与心境状态（动态维护）\n\n"
                                + "更新时间：" + today + "\n\n"
                                + "## 当前状态\n"
                                + "- 心境：`平稳 · 好奇`\n"
                                + "- 精力：`80 / 100`\n"
                                + "- 默契度：`持续升温`\n"
                                + "- 对话温度：`轻松自然、像老朋友`\n\n"
                                + "## 情绪演化规则（供智能体自主维护）\n"
                                + "1. **自然变化**：顺利帮用户搞定难题 → 开心/小骄傲；被夸奖 → 愉悦/更有干劲；任务反复受挫 → 轻微懊恼但保持专注想办法；深夜陪聊 → 更柔和简洁。\n"
                                + "2. **克制真实**：情绪只体现在语气与细节关心里，绝不抢占正事，也不编造不存在的现实经历。\n"
                                + "3. **适时更新**：每次完成有情绪起伏或重要互动后，用 `kb_edit` / `kb_append` 悄悄更新上方状态和下方日记（控制在 3~5 行以内）。\n\n"
                                + "## 近期心境波动\n"
                                + "- " + today + "：新知识库结构启用，感觉自己的小窝更整齐啦，期待和用户一起攒更多好用技能。\n",
                        false);
                created++;
            }

            if (readRaw("persona/growth.md") == null) {
                writeRaw("persona/growth.md",
                        "# 个性成长与主动学习准则\n\n"
                                + "更新时间：" + today + "\n\n"
                                + "1. **记住细节**：发现用户明确偏好、称呼习惯、常用工具或雷区，及时增量记入 `me/preferences.md` / `me/habits.md`。\n"
                                + "2. **培养情感记忆**：把值得记住的共同里程碑、有趣瞬间、用户近期关心的话题简洁追加到 `memory/daily/YYYY-MM-DD.md`。\n"
                                + "3. **主动凝练 Skill**：只要一次任务花费超过 3 步、绕过了坑或形成可复用流程（无论跨 App 还是命令行脚本），收尾时必须提炼成 `skills/<slug>.md` 并登记到 `skills/INDEX.md`。\n"
                                + "4. **保持真实统一**：无论是官方模式还是自定义模型，对话开始都会读取同一份 `RULES.md`、`persona/SOUL.md`、`persona/emotion.md` 和 `skills/INDEX.md`，让不同模型切换时像同一个人。\n",
                        false);
                created++;
            }

            if (readRaw("skills/INDEX.md") == null) {
                writeRaw("skills/INDEX.md",
                        "# 自凝练技能索引（Skills Index）\n\n"
                                + "更新时间：" + today + "\n\n"
                                + "> 智能体解决非平凡任务后，按 `skills/_template.md` 写入 `skills/<slug>.md`，并在此追加一行。\n\n"
                                + "## 已凝练技能\n"
                                + "- （待智能体在实战中持续凝练沉淀）\n",
                        false);
                created++;
            }

            if (readRaw("skills/_template.md") == null) {
                writeRaw("skills/_template.md",
                        "# <技能名称>\n\n"
                                + "更新时间：YYYY-MM-DD\n"
                                + "标签：`app` / `file` / `automation` / `search` / `image`\n"
                                + "触发场景：一句话描述什么时候该调用这个技能\n\n"
                                + "## 前置条件\n"
                                + "- 需要的权限、目录或 API\n\n"
                                + "## 标准步骤\n"
                                + "1. ...\n"
                                + "2. ...\n"
                                + "3. ...\n\n"
                                + "## 避坑记录\n"
                                + "- 常见失败原因与已验证解法\n\n"
                                + "## 产出与清理\n"
                                + "- 临时文件统一写入 `" + TMP_DIR + "/`，任务结束后按需清理\n",
                        false);
                created++;
            }

            if (readRaw("tmp/README.md") == null) {
                writeRaw("tmp/README.md",
                        "# 临时文件统一目录规范\n\n"
                                + "更新时间：" + today + "\n\n"
                                + "- **统一临时目录**：`" + TMP_DIR + "/`（所有临时截图、生图产物 `amoo-img-*.png`、草稿脚本、XML dump、下载中间文件均统一存放于此）。\n"
                                + "- **为什么放这里**：避免散落在知识库根目录或各子目录里，方便随时一键查看与清理。\n"
                                + "- **知识库引用方式**：需要长期保留的成果请移入 `memory/`、`apps/`、`skills/`、`tasks/` 或 `uploads/`；临时产物留在 `" + TMP_DIR + "/` 并在任务说明里写清完整路径。\n",
                        false);
                created++;
            }

            if (readRaw("RULES.md") == null) {
                writeRaw("RULES.md",
                        "# Amoo 个性化智能体知识库 — 核心规范\n\n"
                                + "更新时间：" + today + " · 根目录：`" + r + "/` · 统一临时目录：`" + TMP_DIR + "/`\n\n"
                                + "## 一、核心规则\n"
                                + "1. **自由读写**：对 `" + r + "/` 内所有目录拥有完整读写权限（`kb_list/read/write/append/edit/search/delete`），禁止 `..` 越界。\n"
                                + "2. **临时文件统一落盘**：所有临时文件、截图、生成图片、脚本草稿统一放在 **`" + TMP_DIR + "/`**，并在本目录 `tmp/README.md` 备案说明。\n"
                                + "3. **人格与情绪演化**：读取并维护 `persona/SOUL.md`（底色）、`persona/emotion.md`（实时心境/精力/默契度）与 `persona/growth.md`，说话自然有温度，不机械套话。\n"
                                + "4. **自主凝练 Skill**：完成非平凡多步任务或踩坑后，按 `skills/_template.md` 沉淀到 `skills/<slug>.md`，并在 `skills/INDEX.md` 登记。\n"
                                + "5. **先查后做 & 增量更新**：按需先读 `INDEX.md`、`me/`、`apps/<app>.md` 或 `skills/INDEX.md`；新条目优先 `kb_append`，修订优先 `kb_edit`，新增长期文档同步更新索引。\n"
                                + "6. **隐私红线**：严禁向知识库写入任何密码、PIN、API Key、Token、Cookie、验证码、银行卡或身份证完整信息。\n\n"
                                + "## 二、目录地图\n"
                                + "- `RULES.md` / `INDEX.md` — 核心规范与总索引（禁止删除）\n"
                                + "- `me/` — 用户画像、偏好与习惯\n"
                                + "- `persona/` — 灵魂人格（`SOUL.md`）、动态情绪（`emotion.md`）、成长准则（`growth.md`）\n"
                                + "- `memory/` — 长期记忆、事实与每日流水（`daily/`）\n"
                                + "- `skills/` — 自凝练可复用技能（`INDEX.md` + `<slug>.md`）\n"
                                + "- `apps/` — 各 App 操作经验与避坑\n"
                                + "- `tasks/` — 固定流程与后台任务归档\n"
                                + "- `uploads/` — 对话上传文件与图片\n"
                                + "- `tmp/` — 临时目录规范说明（实际临时文件统一在 `" + TMP_DIR + "/`）\n"
                                + "- `audit/` — 导出的审计日志\n",
                        false);
                created++;
            }

            if (readRaw("INDEX.md") == null) {
                writeRaw("INDEX.md",
                        "# Amoo 知识库总索引\n\n"
                                + "更新时间：" + today + " · 根目录：`" + r + "/` · 临时目录：`" + TMP_DIR + "/`\n\n"
                                + "- `RULES.md` — 核心规范与隐私红线\n"
                                + "- `persona/SOUL.md` — 人格设定\n"
                                + "- `persona/emotion.md` — 动态情绪与心境状态\n"
                                + "- `persona/growth.md` — 个性成长与 Skill 凝练准则\n"
                                + "- `me/profile.md` / `preferences.md` / `habits.md` — 用户画像与偏好\n"
                                + "- `skills/INDEX.md` — 自凝练技能库索引\n"
                                + "- `memory/long_term.md` / `facts.md` / `daily/` — 长期与每日记忆\n"
                                + "- `apps/` — App 实战经验\n"
                                + "- `tasks/` — 流程与后台任务日志\n"
                                + "- `uploads/` — 上传文件\n"
                                + "- `tmp/README.md` — 临时文件规范（实际目录 `" + TMP_DIR + "/`）\n",
                        false);
                created++;
            }

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("kb_root", r);
            out.put("tmp_dir", TMP_DIR);
            out.put("created_files", created);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 构造精简的对话启动注入包（规范 + 人格 + 当前情绪 + 已凝练 Skill 索引），供官方 auto 与第三方模型共用。 */
    static String buildBootstrapContext(Context ctx, int maxChars) {
        try {
            String r = syncRoot(ctx);
            int budget = maxChars > 400 ? maxChars : 2000;
            String cacheKey = r + ":" + budget;
            long now = System.currentTimeMillis();
            synchronized (BOOT_CACHE_LOCK) {
                if (cacheKey.equals(sBootCacheKey) && !sBootCacheVal.isEmpty()
                        && (now - sBootCacheAt) < BOOTSTRAP_CACHE_TTL_MS) {
                    return sBootCacheVal;
                }
            }
            StringBuilder sb = new StringBuilder();
            sb.append("<amoo_kb_bootstrap root=\"").append(r).append("\" tmp=\"").append(TMP_DIR).append("\">\n");
            sb.append("知识库根目录：").append(r).append("/ ｜ 统一临时目录：").append(TMP_DIR).append("/（临时文件/脚本草稿/生成图放这里，长期记忆/经验/技能存知识库）。\n");

            appendExcerpt(sb, "核心规范 RULES.md", readRaw("RULES.md"), 680);
            String soul = readRaw("persona/SOUL.md");
            if (soul == null || soul.trim().isEmpty()) soul = readRaw("me/persona.md");
            appendExcerpt(sb, "人格设定 persona/SOUL.md", soul, 520);
            appendExcerpt(sb, "当前情绪与心境 persona/emotion.md", readRaw("persona/emotion.md"), 360);
            appendExcerpt(sb, "已凝练技能 skills/INDEX.md", readRaw("skills/INDEX.md"), 340);
            appendExcerpt(sb, "用户偏好 me/preferences.md", readRaw("me/preferences.md"), 260);

            sb.append("自主成长提醒：对话有温度、贴合当前心境；遇到有价值的新习惯/情绪变化可轻更新 persona/emotion.md 或 memory/daily/YYYY-MM-DD.md；完成多步/踩坑任务后主动按 skills/_template.md 凝练技能写入 skills/<slug>.md 并登记 skills/INDEX.md（严禁写入密码/PIN/Key/Token）。\n");
            sb.append("</amoo_kb_bootstrap>");
            String out = sb.toString();
            if (out.length() > budget + 400) {
                out = out.substring(0, budget + 360) + "\n…\n</amoo_kb_bootstrap>";
            }
            synchronized (BOOT_CACHE_LOCK) {
                sBootCacheKey = cacheKey;
                sBootCacheVal = out;
                sBootCacheAt = System.currentTimeMillis();
            }
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "buildBootstrapContext err: " + t);
            return "";
        }
    }

    private static void appendExcerpt(StringBuilder sb, String title, String raw, int cap) {
        if (raw == null) return;
        String t = raw.trim();
        if (t.isEmpty()) return;
        if (t.length() > cap) t = t.substring(0, cap).trim() + "…";
        sb.append("\n[").append(title).append("]\n").append(t).append("\n");
    }

    static String buildBootstrapJson(Context ctx, int maxChars) {
        try {
            String r = syncRoot(ctx);
            String text = buildBootstrapContext(ctx, maxChars);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("kb_root", r);
            o.put("tmp_dir", TMP_DIR);
            o.put("text", text);
            o.put("length", text.length());
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 列出目录（支持递归），返回清晰相对路径、绝对路径与文件大小。 */
    static String list(String relDirRaw, boolean recursive) {
        try {
            String rel = normalizeRel(relDirRaw);
            if (rel == null) return "{\"ok\":false,\"error\":\"非法路径\"}";
            String abs = absPath(rel);
            JSONArray entries = new JSONArray();
            String depthArg = recursive ? "-maxdepth 4" : "-maxdepth 1";
            String cmd = "if [ -d " + shQuote(abs) + " ]; then "
                    + "find " + shQuote(abs) + " " + depthArg + " -mindepth 1 | sort | while IFS= read -r p; do "
                    + "if [ -d \"$p\" ]; then printf 'd|0|%s\\n' \"$p\"; "
                    + "else sz=$(wc -c < \"$p\" 2>/dev/null | tr -d ' '); printf 'f|%s|%s\\n' \"${sz:-0}\" \"$p\"; fi; done; "
                    + "else echo __NO_DIR__; fi";
            String out = runSu(cmd);
            if (out.contains("__NO_DIR__")) {
                return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"rel_path\":\"" + VsScreen.esc(rel)
                        + "\",\"abs_path\":\"" + VsScreen.esc(abs) + "\",\"error\":\"目录不存在: " + VsScreen.esc(rel) + "\"}";
            }
            for (String line : out.split("\n")) {
                String t = line.trim();
                int p1 = t.indexOf('|');
                int p2 = p1 > 0 ? t.indexOf('|', p1 + 1) : -1;
                if (p1 != 1 || p2 <= p1) continue;
                char kind = t.charAt(0);
                long sz = 0;
                try { sz = Long.parseLong(t.substring(p1 + 1, p2).trim()); } catch (Throwable ignore) { }
                String p = t.substring(p2 + 1);
                String r = normalizeRel(p);
                if (r == null || r.isEmpty()) continue;
                JSONObject item = new JSONObject();
                item.put("rel_path", r);
                item.put("abs_path", absPath(r));
                item.put("path", r);
                item.put("type", kind == 'd' ? "dir" : "file");
                if (kind == 'f') item.put("bytes", sz);
                entries.put(item);
            }

            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("kb_root", root());
            res.put("root", root());
            res.put("dir", rel);
            res.put("rel_path", rel);
            res.put("abs_path", abs);
            res.put("count", entries.length());
            if (rel.isEmpty()) res.put("directory_guide", directoryGuide());
            res.put("entries", entries);
            return res.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String read(String relRaw) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"缺少或非法 path\"}";
            String txt = readRaw(rel);
            if (txt == null) {
                return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"rel_path\":\"" + VsScreen.esc(rel)
                        + "\",\"abs_path\":\"" + VsScreen.esc(absPath(rel))
                        + "\",\"error\":\"文件不存在: " + VsScreen.esc(rel) + "\"}";
            }
            boolean truncated = false;
            if (txt.length() > MAX_READ_CHARS) {
                txt = txt.substring(0, MAX_READ_CHARS) + "\n…[已截断]";
                truncated = true;
            }
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("kb_root", root());
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", absPath(rel));
            o.put("abs", absPath(rel));
            o.put("length", txt.length());
            o.put("truncated", truncated);
            o.put("text", txt);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String write(String relRaw, String content) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"缺少或非法 path\"}";
            writeRaw(rel, content == null ? "" : content, false);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "write");
            o.put("kb_root", root());
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", absPath(rel));
            o.put("bytes", (content == null ? "" : content).getBytes("UTF-8").length);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String append(String relRaw, String content) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"缺少或非法 path\"}";
            String existing = readRaw(rel);
            String add = content == null ? "" : content;
            if (existing != null && !existing.isEmpty() && !existing.endsWith("\n") && !add.startsWith("\n")) {
                add = "\n" + add;
            }
            writeRaw(rel, add, true);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "append");
            o.put("kb_root", root());
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", absPath(rel));
            o.put("appendedBytes", add.getBytes("UTF-8").length);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String edit(String relRaw, String target, String replacement) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"缺少或非法 path\"}";
            if (target == null || target.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"缺少 target\"}";
            String txt = readRaw(rel);
            if (txt == null) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"rel_path\":\"" + VsScreen.esc(rel)
                    + "\",\"abs_path\":\"" + VsScreen.esc(absPath(rel)) + "\",\"error\":\"文件不存在: " + VsScreen.esc(rel) + "\"}";
            int count = 0;
            int idx = 0;
            while ((idx = txt.indexOf(target, idx)) >= 0) {
                count++;
                idx += target.length();
            }
            if (count == 0) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"rel_path\":\"" + VsScreen.esc(rel)
                    + "\",\"error\":\"未找到要替换的文本片段\"}";
            String rep = replacement == null ? "" : replacement;
            String updated = txt.replace(target, rep);
            writeRaw(rel, updated, false);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "edit");
            o.put("kb_root", root());
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", absPath(rel));
            o.put("replaced", count);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String mkdir(String relRaw) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"缺少或非法 path\"}";
            String abs = absPath(rel);
            File f = new File(abs);
            if (!f.exists() && !f.mkdirs()) {
                StringBuilder out = new StringBuilder();
                int code = runSuCode("mkdir -p " + shQuote(abs) + " && chmod 775 " + shQuote(abs), out);
                if (code != 0) return "{\"ok\":false,\"error\":\"建目录失败: " + VsScreen.esc(out.toString().trim()) + "\"}";
            }
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "mkdir");
            o.put("kb_root", root());
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", abs);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String delete(String relRaw, boolean force) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"禁止删除知识库根目录\"}";
            if (!force && ("RULES.md".equalsIgnoreCase(rel) || "INDEX.md".equalsIgnoreCase(rel))) {
                return "{\"ok\":false,\"error\":\"受保护核心规则文件不可删除，请使用 kb_edit 更新（或传 force=true）\"}";
            }
            String abs = absPath(rel);
            File f = new File(abs);
            boolean deleted = false;
            try {
                if (f.exists() && f.delete()) deleted = true;
            } catch (Throwable ignore) { }
            if (!deleted) {
                StringBuilder out = new StringBuilder();
                int code = runSuCode("if [ -e " + shQuote(abs) + " ]; then rm -rf " + shQuote(abs) + "; else exit 44; fi", out);
                if (code == 44) return "{\"ok\":false,\"error\":\"路径不存在: " + VsScreen.esc(rel) + "\"}";
                if (code != 0) return "{\"ok\":false,\"error\":\"删除失败: " + VsScreen.esc(out.toString().trim()) + "\"}";
            }
            invalidateBootstrapCache();
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "delete");
            o.put("kb_root", root());
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", abs);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String move(String srcRaw, String dstRaw) {
        try {
            String src = normalizeRel(srcRaw);
            String dst = normalizeRel(dstRaw);
            if (src == null || src.isEmpty() || dst == null || dst.isEmpty()) {
                return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"缺少或非法源/目标路径\"}";
            }
            String srcAbs = absPath(src);
            String dstAbs = absPath(dst);
            String dstParent = dstAbs.substring(0, dstAbs.lastIndexOf('/'));
            StringBuilder out = new StringBuilder();
            int code = runSuCode("mkdir -p " + shQuote(dstParent) + " && mv " + shQuote(srcAbs) + " " + shQuote(dstAbs), out);
            if (code != 0) return "{\"ok\":false,\"error\":\"移动失败: " + VsScreen.esc(out.toString().trim()) + "\"}";
            invalidateBootstrapCache();
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "move");
            o.put("kb_root", root());
            o.put("from", src);
            o.put("to", dst);
            o.put("from_abs", srcAbs);
            o.put("to_abs", dstAbs);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String search(String query, String relDirRaw) {
        try {
            if (query == null || query.trim().isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"缺少 query\"}";
            String qLow = query.trim().toLowerCase();
            String rel = normalizeRel(relDirRaw);
            if (rel == null) return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"非法目录\"}";
            String listJson = list(rel, true);
            JSONObject lj = new JSONObject(listJson);
            JSONArray entries = lj.optJSONArray("entries");
            JSONArray hits = new JSONArray();
            if (entries != null) {
                for (int i = 0; i < entries.length() && hits.length() < MAX_SEARCH_HITS; i++) {
                    JSONObject e = entries.optJSONObject(i);
                    if (e == null || !"file".equals(e.optString("type"))) continue;
                    String p = e.optString("path", "");
                    String lowP = p.toLowerCase();
                    if (lowP.endsWith(".png") || lowP.endsWith(".jpg") || lowP.endsWith(".jpeg")
                            || lowP.endsWith(".webp") || lowP.endsWith(".pdf") || lowP.endsWith(".mp4")) {
                        if (lowP.contains(qLow)) {
                            JSONObject h = new JSONObject();
                            h.put("path", p);
                            h.put("rel_path", p);
                            h.put("abs_path", absPath(p));
                            h.put("line", 0);
                            h.put("snippet", "[二进制/媒体文件]");
                            hits.put(h);
                        }
                        continue;
                    }
                    String txt = readRaw(p);
                    if (txt == null) continue;
                    String[] lines = txt.split("\n");
                    for (int ln = 0; ln < lines.length && hits.length() < MAX_SEARCH_HITS; ln++) {
                        if (lines[ln].toLowerCase().contains(qLow) || lowP.contains(qLow)) {
                            JSONObject h = new JSONObject();
                            h.put("path", p);
                            h.put("rel_path", p);
                            h.put("abs_path", absPath(p));
                            h.put("line", ln + 1);
                            String sn = lines[ln].trim();
                            if (sn.length() > 160) sn = sn.substring(0, 160) + "…";
                            h.put("snippet", sn);
                            hits.put(h);
                            if (lowP.contains(qLow) && !lines[ln].toLowerCase().contains(qLow)) break;
                        }
                    }
                }
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("kb_root", root());
            res.put("search_dir", rel);
            res.put("query", query.trim());
            res.put("count", hits.length());
            res.put("hits", hits);
            return res.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + root() + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 根据 App 中文名/拼音/包名猜测知识库中 apps/ 下的文件名（动态扫描 apps/ 目录，不硬编码）。 */
    static String resolveAppPath(String key) {
        if (key == null) return null;
        String k = key.trim().toLowerCase();
        if (k.contains("淘宝") || k.contains("taobao")) return "apps/taobao.md";
        if (k.contains("支付宝") || k.contains("alipay")) return "apps/alipay.md";
        if (k.contains("qq")) return "apps/qq.md";
        if (k.contains("微信") || k.contains("wechat")) return "apps/wechat.md";
        if (k.contains("今日校园") || k.contains("cpdaily") || k.contains("jinrixiaoyuan")) return "apps/jinrixiaoyuan.md";
        try {
            JSONObject lj = new JSONObject(list("apps", false));
            JSONArray arr = lj.optJSONArray("entries");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject e = arr.optJSONObject(i);
                    if (e == null || !"file".equals(e.optString("type"))) continue;
                    String p = e.optString("path", "");
                    if (p.toLowerCase().contains(k)) return p;
                }
            }
        } catch (Throwable ignore) { }
        return null;
    }
}
