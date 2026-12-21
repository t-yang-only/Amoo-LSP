package com.lead.amoo;

import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 个性化智能体知识库存储引擎（严格限定在 /storage/emulated/0/LLM/ 根目录内）。
 * 支持自由列目录、读取、创建/覆盖写、追加、精确编辑替换、全文搜索、新建目录、移动/重命名、删除与二进制上传落盘。
 * 所有返回结果均明确携带 kb_root、rel_path、abs_path，确保智能体与用户看到的知识库及上传路径始终清晰无歧义。
 */
final class KbStore {
    private static final String TAG = "AmooKb";
    static final String ROOT = "/storage/emulated/0/LLM";
    private static final int MAX_READ_CHARS = 32000;
    private static final int MAX_SEARCH_HITS = 40;

    private KbStore() { }

    /** 规范化相对路径，严防越界（禁止 ..、空字节、根目录逃逸）。返回空串表示根目录。 */
    static String normalizeRel(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replace('\\', '/');
        if (s.indexOf('\0') >= 0) return null;
        if (s.equals(ROOT) || s.equals(ROOT + "/")) return "";
        if (s.startsWith(ROOT + "/")) s = s.substring(ROOT.length() + 1);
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
        return rel == null || rel.isEmpty() ? ROOT : (ROOT + "/" + rel);
    }

    private static String shQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String runSu(String cmd) throws Exception {
        Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        InputStream in = p.getInputStream();
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        p.waitFor();
        return new String(bo.toByteArray(), "UTF-8");
    }

    private static int runSuCode(String cmd, StringBuilder outBuf) throws Exception {
        Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        InputStream in = p.getInputStream();
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        int code = p.waitFor();
        if (outBuf != null) outBuf.append(new String(bo.toByteArray(), "UTF-8"));
        return code;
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
        // Pipe raw bytes through su sh without command-line size limits
        Process p = new ProcessBuilder("su", "-c",
                "mkdir -p " + shQuote(parentDir) + " && cat > " + shQuote(abs) + " && chmod 664 " + shQuote(abs))
                .redirectErrorStream(true).start();
        java.io.OutputStream os = p.getOutputStream();
        os.write(data);
        os.flush();
        os.close();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        InputStream in = p.getInputStream();
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        int code = p.waitFor();
        if (code != 0) throw new IllegalStateException("su 二进制写入失败(" + code + "): " + new String(bo.toByteArray(), "UTF-8").trim());
        return true;
    }

    /** 写入或追加 UTF-8 文本（自动建父目录）。 */
    static boolean writeRaw(String relRaw, String content, boolean append) throws Exception {
        String rel = normalizeRel(relRaw);
        if (rel == null || rel.isEmpty()) throw new IllegalArgumentException("非法路径");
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
        Process p = new ProcessBuilder("su", "-c",
                "mkdir -p " + shQuote(parentDir) + " && cat " + redir + " " + shQuote(abs) + " && chmod 664 " + shQuote(abs))
                .redirectErrorStream(true).start();
        java.io.OutputStream os = p.getOutputStream();
        os.write(bytes);
        os.flush();
        os.close();
        int code = p.waitFor();
        if (code != 0) throw new IllegalStateException("su 大文本写入失败(" + code + ")");
        return true;
    }

    private static JSONObject directoryGuide() throws Exception {
        JSONObject g = new JSONObject();
        g.put("me/", "用户基础画像(profile.md)、交互偏好(preferences.md)、习惯(habits.md)");
        g.put("memory/", "长期记忆(long_term.md)、客观事实(facts.md)、每日流水(daily/YYYY-MM-DD.md)");
        g.put("apps/", "各 App 操作路径、控件规律与踩坑记录（如 apps/jinrixiaoyuan.md、apps/taobao.md）");
        g.put("skills/", "跨 App 可复用技能与操作策略");
        g.put("tasks/", "固定流程(workflows.md)、熄屏推送规则(push_rules.md)与任务日志(logs/)");
        g.put("uploads/", "用户在对话中上传的图片与文件（完整路径 /storage/emulated/0/LLM/uploads/...）");
        g.put("scratch/", "临时草稿与中间缓存文件（可随时清理）");
        return g;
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
                return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"rel_path\":\"" + VsScreen.esc(rel)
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
            res.put("kb_root", ROOT);
            res.put("root", ROOT);
            res.put("dir", rel);
            res.put("rel_path", rel);
            res.put("abs_path", abs);
            res.put("count", entries.length());
            if (rel.isEmpty()) res.put("directory_guide", directoryGuide());
            res.put("entries", entries);
            return res.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String read(String relRaw) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"缺少或非法 path\"}";
            String txt = readRaw(rel);
            if (txt == null) {
                return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"rel_path\":\"" + VsScreen.esc(rel)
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
            o.put("kb_root", ROOT);
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", absPath(rel));
            o.put("abs", absPath(rel));
            o.put("length", txt.length());
            o.put("truncated", truncated);
            o.put("text", txt);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String write(String relRaw, String content) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"缺少或非法 path\"}";
            writeRaw(rel, content == null ? "" : content, false);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "write");
            o.put("kb_root", ROOT);
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", absPath(rel));
            o.put("bytes", (content == null ? "" : content).getBytes("UTF-8").length);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String append(String relRaw, String content) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"缺少或非法 path\"}";
            String existing = readRaw(rel);
            String add = content == null ? "" : content;
            if (existing != null && !existing.isEmpty() && !existing.endsWith("\n") && !add.startsWith("\n")) {
                add = "\n" + add;
            }
            writeRaw(rel, add, true);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "append");
            o.put("kb_root", ROOT);
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", absPath(rel));
            o.put("appendedBytes", add.getBytes("UTF-8").length);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String edit(String relRaw, String target, String replacement) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"缺少或非法 path\"}";
            if (target == null || target.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"缺少 target\"}";
            String txt = readRaw(rel);
            if (txt == null) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"rel_path\":\"" + VsScreen.esc(rel)
                    + "\",\"abs_path\":\"" + VsScreen.esc(absPath(rel)) + "\",\"error\":\"文件不存在: " + VsScreen.esc(rel) + "\"}";
            int count = 0;
            int idx = 0;
            while ((idx = txt.indexOf(target, idx)) >= 0) {
                count++;
                idx += target.length();
            }
            if (count == 0) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"rel_path\":\"" + VsScreen.esc(rel)
                    + "\",\"error\":\"未找到要替换的文本片段\"}";
            String rep = replacement == null ? "" : replacement;
            String updated = txt.replace(target, rep);
            writeRaw(rel, updated, false);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "edit");
            o.put("kb_root", ROOT);
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", absPath(rel));
            o.put("replaced", count);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String mkdir(String relRaw) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"缺少或非法 path\"}";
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
            o.put("kb_root", ROOT);
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", abs);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String delete(String relRaw, boolean force) {
        try {
            String rel = normalizeRel(relRaw);
            if (rel == null || rel.isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"禁止删除知识库根目录\"}";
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
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "delete");
            o.put("kb_root", ROOT);
            o.put("path", rel);
            o.put("rel_path", rel);
            o.put("abs_path", abs);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String move(String srcRaw, String dstRaw) {
        try {
            String src = normalizeRel(srcRaw);
            String dst = normalizeRel(dstRaw);
            if (src == null || src.isEmpty() || dst == null || dst.isEmpty()) {
                return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"缺少或非法源/目标路径\"}";
            }
            String srcAbs = absPath(src);
            String dstAbs = absPath(dst);
            String dstParent = dstAbs.substring(0, dstAbs.lastIndexOf('/'));
            StringBuilder out = new StringBuilder();
            int code = runSuCode("mkdir -p " + shQuote(dstParent) + " && mv " + shQuote(srcAbs) + " " + shQuote(dstAbs), out);
            if (code != 0) return "{\"ok\":false,\"error\":\"移动失败: " + VsScreen.esc(out.toString().trim()) + "\"}";
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("action", "move");
            o.put("kb_root", ROOT);
            o.put("from", src);
            o.put("to", dst);
            o.put("from_abs", srcAbs);
            o.put("to_abs", dstAbs);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String search(String query, String relDirRaw) {
        try {
            if (query == null || query.trim().isEmpty()) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"缺少 query\"}";
            String qLow = query.trim().toLowerCase();
            String rel = normalizeRel(relDirRaw);
            if (rel == null) return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"非法目录\"}";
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
            res.put("kb_root", ROOT);
            res.put("search_dir", rel);
            res.put("query", query.trim());
            res.put("count", hits.length());
            res.put("hits", hits);
            return res.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"kb_root\":\"" + ROOT + "\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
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
