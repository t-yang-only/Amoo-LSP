package com.lead.amoo;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 本机降权文件管理与非 Root 轻量命令工具（零虚拟屏、零 su 提权）：
 * 1. fs_* 全部采用纯 Java File I/O，严格囚禁在 /storage/emulated/0（用户内部存储），
 *    不调用 su、不拼接 shell 命令、绝不接触 /data/data、/data/adb、/system 等系统分区；
 * 2. sys_cmd 通过 SuExec.runUnprivileged（普通 App UID + untrusted_app SELinux）运行，
 *    并在调用前强制拦截一切提权（su/ksud/magisk/sudo）和破坏性指令。
 */
final class FsTools {
    private static final String TAG = "AmooFsTools";
    static final String STORAGE_ROOT = "/storage/emulated/0";
    private static final int MAX_LIST_ENTRIES = 200;
    private static final int MAX_SEARCH_HITS = 80;
    private static final int MAX_READ_CHARS = 32000;
    private static final int MAX_CMD_CHARS = 16000;

    private static final Set<String> PROTECTED_DELETE_PATHS = new HashSet<String>(Arrays.asList(
            "/", "/storage", "/storage/emulated", STORAGE_ROOT,
            STORAGE_ROOT + "/DCIM", STORAGE_ROOT + "/Pictures", STORAGE_ROOT + "/Download",
            STORAGE_ROOT + "/Downloads", STORAGE_ROOT + "/Documents", STORAGE_ROOT + "/Music",
            STORAGE_ROOT + "/Movies", STORAGE_ROOT + "/Android", STORAGE_ROOT + "/LLM",
            STORAGE_ROOT + "/Alarms", STORAGE_ROOT + "/Notifications", STORAGE_ROOT + "/Ringtones"
    ));

    private static final Pattern PAT_PRIVESC = Pattern.compile(
            "(^|[\\s;&|`(])(su|sudo|ksud|magisk|magiskpolicy|supolicy|nsenter|chroot|setenforce|mount|umount|insmod|rmmod|modprobe|mkfs\\w*|fastboot|reboot|shutdown|poweroff|svc\\s+power)(\\s|$|[;&|)])",
            Pattern.CASE_INSENSITIVE);

    private static final Set<String> READONLY_BINS = new HashSet<String>(Arrays.asList(
            "ls", "ll", "dir", "pwd", "id", "whoami", "uname", "date", "uptime",
            "df", "du", "free", "stat", "wc", "head", "tail", "cat", "grep", "egrep", "fgrep",
            "find", "getprop", "which", "basename", "dirname", "realpath", "readlink",
            "md5sum", "sha1sum", "sha256sum", "file", "echo", "printf", "sort", "uniq", "cut", "tr", "ps"
    ));

    private FsTools() { }

    /**
     * 解析路径：相对路径、~、/sdcard/... 与常见中文目录别名统一归一到 /storage/emulated/0/...；
     * 规范化 "." / ".."，阻断空字节。
     */
    static String resolvePath(String raw) {
        if (raw == null) return STORAGE_ROOT;
        String s = raw.trim().replace('\\', '/');
        if (s.indexOf('\0') >= 0) return null;
        if (s.isEmpty() || ".".equals(s) || "~".equals(s) || "~/".equals(s)) return STORAGE_ROOT;
        if (s.startsWith("~/")) s = STORAGE_ROOT + "/" + s.substring(2);
        else if (s.equals("/sdcard") || s.equals("/sdcard/")) s = STORAGE_ROOT;
        else if (s.startsWith("/sdcard/")) s = STORAGE_ROOT + s.substring("/sdcard".length());
        else if (s.equals("sdcard") || s.equals("sdcard/")) s = STORAGE_ROOT;
        else if (s.startsWith("sdcard/")) s = STORAGE_ROOT + "/" + s.substring("sdcard/".length());
        else if (!s.startsWith("/")) {
            if (s.equals("下载") || s.startsWith("下载/")) s = "Download" + s.substring(2);
            else if (s.equals("相册") || s.startsWith("相册/")) s = "DCIM" + s.substring(2);
            else if (s.equals("图片") || s.startsWith("图片/")) s = "Pictures" + s.substring(2);
            else if (s.equals("文档") || s.startsWith("文档/")) s = "Documents" + s.substring(2);
            else if (s.equals("音乐") || s.startsWith("音乐/")) s = "Music" + s.substring(2);
            else if (s.equals("电影") || s.startsWith("电影/")) s = "Movies" + s.substring(2);
            else if (s.equals("Downloads") || s.startsWith("Downloads/")) s = "Download" + s.substring(9);
            s = STORAGE_ROOT + "/" + s;
        }
        String[] parts = s.split("/");
        List<String> stack = new ArrayList<String>();
        for (String p : parts) {
            if (p.isEmpty() || ".".equals(p)) continue;
            if ("..".equals(p)) {
                if (!stack.isEmpty()) stack.remove(stack.size() - 1);
            } else {
                stack.add(p);
            }
        }
        if (stack.isEmpty()) return "/";
        StringBuilder sb = new StringBuilder();
        for (String seg : stack) sb.append('/').append(seg);
        return sb.toString();
    }

    /** 严格沙箱：仅允许访问用户内部存储 /storage/emulated/0（禁止 /data、/system、/proc 等系统区）。 */
    static boolean isInsideUserStorage(String abs) {
        if (abs == null || abs.isEmpty()) return false;
        return abs.equals(STORAGE_ROOT) || abs.startsWith(STORAGE_ROOT + "/");
    }

    static boolean isWritableSafe(String abs) {
        return isInsideUserStorage(abs);
    }

    static boolean isDeletableSafe(String abs) {
        if (!isInsideUserStorage(abs)) return false;
        return !PROTECTED_DELETE_PATHS.contains(abs);
    }

    /**
     * 静态安全分级：评估 sys_cmd 命令风险（供 FsTools 硬拦截与 PermissionGate 替我批准审核器共用）。
     * 返回：
     *   - "BLOCKED:<原因>"       ：所有模式一律硬拦截（含提权、破坏分区、访问系统私有目录）
     *   - "SAFE_READONLY"        ：纯只读无副作用命令（替我批准模式下可自动放行）
     *   - "NEEDS_APPROVAL:<原因>"：涉及写入/变更/复杂脚本（需按权限模式决定是否弹窗确认）
     */
    static String auditSysCmdRisk(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return "BLOCKED:命令为空";
        String c = cmd.trim();
        String low = c.toLowerCase(Locale.US);

        if (PAT_PRIVESC.matcher(c).find()) {
            return "BLOCKED:禁止通过 sys_cmd 提权（su/sudo/magisk/ksud）或执行系统级电源/挂载指令";
        }
        if (low.contains("/data/adb") || low.contains("/data/system") || low.contains("/data/data/")
                || low.contains("/data/user/") || low.contains("/dev/block")) {
            return "BLOCKED:禁止访问受保护的系统私有目录或块设备";
        }
        if (low.contains("rm -rf /") && !low.contains("/storage/emulated/0/") && !low.contains("/sdcard/")) {
            return "BLOCKED:禁止对根目录执行递归删除";
        }
        if (low.contains("dd if=") && low.contains("of=/dev")) {
            return "BLOCKED:禁止写入底层设备文件";
        }

        // Reject shell redirection, command substitution, multi-statement chaining for auto-readonly classification
        if (c.contains(">") || c.contains("`") || c.contains("$(") || c.contains(";") || c.contains("&&") || c.contains("||") || c.contains("\n")) {
            return "NEEDS_APPROVAL:包含重定向、子命令或串联语句";
        }

        // Split simple pipeline and inspect every stage's executable name
        String[] stages = c.split("\\|");
        for (String st : stages) {
            String t = st.trim();
            if (t.isEmpty()) return "NEEDS_APPROVAL:包含空管道段";
            String[] toks = t.split("\\s+");
            String bin = toks[0];
            int sl = bin.lastIndexOf('/');
            if (sl >= 0) bin = bin.substring(sl + 1);
            bin = bin.toLowerCase(Locale.US);
            if (!READONLY_BINS.contains(bin)) {
                return "NEEDS_APPROVAL:命令 " + bin + " 不在纯只读白名单内";
            }
            if ("find".equals(bin) && (t.contains("-delete") || t.contains("-exec") || t.contains("-ok"))) {
                return "NEEDS_APPROVAL:find 包含写入/执行动作";
            }
        }
        return "SAFE_READONLY";
    }

    private static void scanMedia(Context ctx, String... paths) {
        if (ctx == null || paths == null) return;
        List<String> list = new ArrayList<String>();
        for (String p : paths) {
            if (p != null && p.startsWith(STORAGE_ROOT + "/")) list.add(p);
        }
        if (list.isEmpty()) return;
        try {
            MediaScannerConnection.scanFile(ctx.getApplicationContext(),
                    list.toArray(new String[list.size()]), null, null);
        } catch (Throwable ignore) { }
    }

    private static String storagePermHint(String abs) {
        return "无权访问 " + abs + "（已降级为非 Root 沙箱，请在系统设置中为 Amoo LSP 授予「所有文件访问权限」）";
    }

    static String list(String rawPath, boolean recursive, int maxDepth, int limit) {
        try {
            String abs = resolvePath(rawPath);
            if (abs == null || !isInsideUserStorage(abs)) {
                return "{\"ok\":false,\"error\":\"安全沙箱限制：仅允许访问内部存储 /storage/emulated/0\"}";
            }
            File target = new File(abs);
            if (!target.exists()) {
                return "{\"ok\":false,\"path\":\"" + VsScreen.esc(abs) + "\",\"error\":\"路径不存在: " + VsScreen.esc(abs) + "\"}";
            }
            int depth = recursive ? Math.max(1, Math.min(maxDepth > 0 ? maxDepth : 3, 5)) : 1;
            int cap = limit > 0 ? Math.min(limit, MAX_LIST_ENTRIES) : MAX_LIST_ENTRIES;
            JSONArray entries = new JSONArray();
            boolean[] truncated = new boolean[]{false};

            if (target.isFile()) {
                entries.put(fileEntry(target));
            } else {
                File[] top = target.listFiles();
                if (top == null && !target.canRead()) {
                    return "{\"ok\":false,\"path\":\"" + VsScreen.esc(abs) + "\",\"error\":\"" + VsScreen.esc(storagePermHint(abs)) + "\"}";
                }
                walkList(target, 1, depth, cap, entries, truncated);
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("privilege", "non-root");
            out.put("path", abs);
            out.put("count", entries.length());
            out.put("truncated", truncated[0]);
            out.put("entries", entries);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    private static void walkList(File dir, int curDepth, int maxDepth, int cap, JSONArray out, boolean[] truncated) {
        File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        for (File f : children) {
            if (out.length() >= cap) { truncated[0] = true; return; }
            try { out.put(fileEntry(f)); } catch (Throwable ignore) { }
            if (f.isDirectory() && curDepth < maxDepth) {
                if ("Android".equals(f.getName()) && STORAGE_ROOT.equals(dir.getAbsolutePath())) continue;
                walkList(f, curDepth + 1, maxDepth, cap, out, truncated);
                if (truncated[0]) return;
            }
        }
    }

    private static JSONObject fileEntry(File f) throws Exception {
        JSONObject item = new JSONObject();
        item.put("name", f.getName());
        item.put("path", f.getAbsolutePath());
        item.put("type", f.isDirectory() ? "dir" : "file");
        if (!f.isDirectory()) item.put("bytes", f.length());
        long mt = f.lastModified() / 1000L;
        if (mt > 0) item.put("mtime", mt);
        return item;
    }

    static String move(Context ctx, String rawFrom, String rawTo, boolean overwrite) {
        try {
            if (rawFrom == null || rawFrom.trim().isEmpty() || rawTo == null || rawTo.trim().isEmpty()) {
                return "{\"ok\":false,\"error\":\"缺少 from 或 to 路径\"}";
            }
            String src = resolvePath(rawFrom);
            String dst = resolvePath(rawTo);
            if (src == null || dst == null) return "{\"ok\":false,\"error\":\"非法路径\"}";
            if (!isDeletableSafe(src)) return "{\"ok\":false,\"error\":\"源路径受保护，禁止移动: " + VsScreen.esc(src) + "\"}";
            if (!isWritableSafe(dst)) return "{\"ok\":false,\"error\":\"目标路径超出安全沙箱: " + VsScreen.esc(dst) + "\"}";
            if (src.equals(dst)) {
                return "{\"ok\":true,\"privilege\":\"non-root\",\"action\":\"move\",\"from\":\"" + VsScreen.esc(src)
                        + "\",\"to\":\"" + VsScreen.esc(dst) + "\",\"note\":\"源与目标相同\"}";
            }

            File srcFile = new File(src);
            if (!srcFile.exists()) return "{\"ok\":false,\"error\":\"源路径不存在: " + VsScreen.esc(src) + "\"}";

            File dstFile = new File(dst);
            if (dstFile.isDirectory()) {
                dstFile = new File(dstFile, srcFile.getName());
            } else {
                File par = dstFile.getParentFile();
                if (par != null && !par.exists() && !par.mkdirs()) {
                    return "{\"ok\":false,\"error\":\"" + VsScreen.esc(storagePermHint(par.getAbsolutePath())) + "\"}";
                }
            }
            String finalPath = dstFile.getAbsolutePath();
            if (!isWritableSafe(finalPath)) return "{\"ok\":false,\"error\":\"目标路径超出安全沙箱\"}";
            if (dstFile.exists()) {
                if (!overwrite) return "{\"ok\":false,\"error\":\"目标已存在: " + VsScreen.esc(finalPath) + "\"}";
                deleteRecursive(dstFile);
            }

            boolean moved = srcFile.renameTo(dstFile);
            if (!moved) {
                copyRecursive(srcFile, dstFile);
                if (!deleteRecursive(srcFile)) {
                    return "{\"ok\":false,\"error\":\"文件已复制到目标但清理源文件失败: " + VsScreen.esc(src) + "\"}";
                }
            }
            scanMedia(ctx, src, finalPath);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("privilege", "non-root");
            out.put("action", "move");
            out.put("from", src);
            out.put("to", finalPath);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String copy(Context ctx, String rawFrom, String rawTo, boolean overwrite) {
        try {
            if (rawFrom == null || rawFrom.trim().isEmpty() || rawTo == null || rawTo.trim().isEmpty()) {
                return "{\"ok\":false,\"error\":\"缺少 from 或 to 路径\"}";
            }
            String src = resolvePath(rawFrom);
            String dst = resolvePath(rawTo);
            if (src == null || dst == null) return "{\"ok\":false,\"error\":\"非法路径\"}";
            if (!isInsideUserStorage(src) || !isWritableSafe(dst)) {
                return "{\"ok\":false,\"error\":\"路径超出内部存储沙箱\"}";
            }
            File srcFile = new File(src);
            if (!srcFile.exists()) return "{\"ok\":false,\"error\":\"源路径不存在: " + VsScreen.esc(src) + "\"}";

            File dstFile = new File(dst);
            if (dstFile.isDirectory()) {
                dstFile = new File(dstFile, srcFile.getName());
            } else {
                File par = dstFile.getParentFile();
                if (par != null && !par.exists()) par.mkdirs();
            }
            String finalPath = dstFile.getAbsolutePath();
            if (dstFile.exists()) {
                if (!overwrite) return "{\"ok\":false,\"error\":\"目标已存在: " + VsScreen.esc(finalPath) + "\"}";
                deleteRecursive(dstFile);
            }
            copyRecursive(srcFile, dstFile);
            scanMedia(ctx, finalPath);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("privilege", "non-root");
            out.put("action", "copy");
            out.put("from", src);
            out.put("to", finalPath);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    private static void copyRecursive(File src, File dst) throws Exception {
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) throw new Exception("无法创建目录: " + dst.getAbsolutePath());
            File[] kids = src.listFiles();
            if (kids != null) {
                for (File k : kids) copyRecursive(k, new File(dst, k.getName()));
            }
            return;
        }
        File par = dst.getParentFile();
        if (par != null && !par.exists()) par.mkdirs();
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) { }
            if (out != null) try { out.close(); } catch (Throwable ignore) { }
        }
    }

    private static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    if (!deleteRecursive(k)) return false;
                }
            }
        }
        return f.delete();
    }

    static String mkdir(String rawPath) {
        try {
            String abs = resolvePath(rawPath);
            if (abs == null || !isWritableSafe(abs)) {
                return "{\"ok\":false,\"error\":\"路径超出安全沙箱或非法: " + VsScreen.esc(rawPath) + "\"}";
            }
            File dir = new File(abs);
            if (!dir.exists() && !dir.mkdirs()) {
                return "{\"ok\":false,\"error\":\"" + VsScreen.esc(storagePermHint(abs)) + "\"}";
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("privilege", "non-root");
            out.put("action", "mkdir");
            out.put("path", abs);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String delete(Context ctx, String rawPath, boolean recursive) {
        try {
            String abs = resolvePath(rawPath);
            if (abs == null || !isDeletableSafe(abs)) {
                return "{\"ok\":false,\"error\":\"路径受保护或超出沙箱，禁止删除: " + VsScreen.esc(rawPath) + "\"}";
            }
            File f = new File(abs);
            if (!f.exists()) return "{\"ok\":false,\"error\":\"路径不存在: " + VsScreen.esc(abs) + "\"}";
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null && kids.length > 0 && !recursive) {
                    return "{\"ok\":false,\"error\":\"目录非空，需传 recursive=true 才可递归删除\"}";
                }
            }
            boolean ok = recursive ? deleteRecursive(f) : f.delete();
            if (!ok) return "{\"ok\":false,\"error\":\"" + VsScreen.esc(storagePermHint(abs)) + "\"}";
            scanMedia(ctx, abs);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("privilege", "non-root");
            out.put("action", "delete");
            out.put("path", abs);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String read(String rawPath, int maxChars) {
        try {
            String abs = resolvePath(rawPath);
            if (abs == null || !isInsideUserStorage(abs)) {
                return "{\"ok\":false,\"error\":\"安全沙箱限制：仅允许读取内部存储 /storage/emulated/0\"}";
            }
            File f = new File(abs);
            if (!f.exists() || !f.isFile()) {
                return "{\"ok\":false,\"error\":\"文件不存在或不是普通文件: " + VsScreen.esc(abs) + "\"}";
            }
            int cap = maxChars > 0 ? Math.min(maxChars, MAX_READ_CHARS) : MAX_READ_CHARS;
            int maxBytes = cap * 3;
            byte[] buf = new byte[Math.min(maxBytes + 1, 131072)];
            FileInputStream in = new FileInputStream(f);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            boolean truncated = false;
            try {
                int total = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (total + n > maxBytes) {
                        bo.write(buf, 0, Math.max(0, maxBytes - total));
                        truncated = true;
                        break;
                    }
                    bo.write(buf, 0, n);
                    total += n;
                }
            } finally {
                try { in.close(); } catch (Throwable ignore) { }
            }
            String txt = new String(bo.toByteArray(), "UTF-8");
            if (txt.length() > cap) {
                txt = txt.substring(0, cap) + "\n…[已截断]";
                truncated = true;
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("privilege", "non-root");
            out.put("path", abs);
            out.put("length", txt.length());
            out.put("truncated", truncated);
            out.put("text", txt);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String write(Context ctx, String rawPath, String content, boolean append) {
        try {
            String abs = resolvePath(rawPath);
            if (abs == null || !isWritableSafe(abs) || STORAGE_ROOT.equals(abs)) {
                return "{\"ok\":false,\"error\":\"目标路径超出沙箱或不可写: " + VsScreen.esc(rawPath) + "\"}";
            }
            File f = new File(abs);
            File par = f.getParentFile();
            if (par != null && !par.exists() && !par.mkdirs()) {
                return "{\"ok\":false,\"error\":\"" + VsScreen.esc(storagePermHint(par.getAbsolutePath())) + "\"}";
            }
            byte[] bytes = (content == null ? "" : content).getBytes("UTF-8");
            FileOutputStream fos = new FileOutputStream(f, append);
            try {
                fos.write(bytes);
                fos.flush();
            } finally {
                try { fos.close(); } catch (Throwable ignore) { }
            }
            scanMedia(ctx, abs);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("privilege", "non-root");
            out.put("action", append ? "append" : "write");
            out.put("path", abs);
            out.put("bytes", bytes.length);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String search(String query, String rawDir, String type, int maxResults) {
        try {
            if (query == null || query.trim().isEmpty()) {
                return "{\"ok\":false,\"error\":\"缺少 query 搜索关键词\"}";
            }
            String dir = resolvePath(rawDir);
            if (dir == null || !isInsideUserStorage(dir)) {
                return "{\"ok\":false,\"error\":\"安全沙箱限制：仅允许在 /storage/emulated/0 内搜索\"}";
            }
            File root = new File(dir);
            if (!root.isDirectory()) return "{\"ok\":false,\"error\":\"目录不存在: " + VsScreen.esc(dir) + "\"}";
            int cap = maxResults > 0 ? Math.min(maxResults, MAX_SEARCH_HITS) : 40;
            String needle = query.trim().toLowerCase(Locale.US).replace("*", "");
            boolean wantFile = "file".equalsIgnoreCase(type) || "f".equalsIgnoreCase(type);
            boolean wantDir = "dir".equalsIgnoreCase(type) || "d".equalsIgnoreCase(type);
            boolean skipAndroid = !dir.startsWith(STORAGE_ROOT + "/Android");
            JSONArray hits = new JSONArray();
            walkSearch(root, 0, 6, needle, wantFile, wantDir, skipAndroid, cap, hits);

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("privilege", "non-root");
            out.put("dir", dir);
            out.put("query", query.trim());
            out.put("count", hits.length());
            out.put("hits", hits);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    private static void walkSearch(File dir, int depth, int maxDepth, String needle,
                                   boolean wantFile, boolean wantDir, boolean skipAndroid, int cap, JSONArray hits) {
        if (depth > maxDepth || hits.length() >= cap) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (hits.length() >= cap) return;
            boolean isDir = f.isDirectory();
            if (isDir && skipAndroid && "Android".equals(f.getName()) && STORAGE_ROOT.equals(dir.getAbsolutePath())) {
                continue;
            }
            if (f.getName().toLowerCase(Locale.US).contains(needle)) {
                if ((!wantFile && !wantDir) || (wantFile && !isDir) || (wantDir && isDir)) {
                    try {
                        JSONObject item = new JSONObject();
                        item.put("path", f.getAbsolutePath());
                        item.put("type", isDir ? "dir" : "file");
                        if (!isDir) item.put("bytes", f.length());
                        hits.put(item);
                    } catch (Throwable ignore) { }
                }
            }
            if (isDir && depth < maxDepth) {
                walkSearch(f, depth + 1, maxDepth, needle, wantFile, wantDir, skipAndroid, cap, hits);
            }
        }
    }

    /**
     * 非 Root 轻量系统命令执行：严格以普通 App 权限（untrusted_app，绝不走 su）执行，
     * 受提权/破坏黑名单与 20 秒超时约束。
     */
    static String sysCmd(String cmd, int timeoutSec) {
        try {
            String audit = auditSysCmdRisk(cmd);
            if (audit.startsWith("BLOCKED:")) {
                return "{\"ok\":false,\"blocked\":true,\"error\":\"安全拦截：" + VsScreen.esc(audit.substring(8)) + "\"}";
            }
            String c = cmd.trim();
            long ms = Math.max(2000L, Math.min((timeoutSec > 0 ? timeoutSec : 12) * 1000L, 20000L));
            Log.i(TAG, "sys_cmd(non-root): " + (c.length() > 160 ? c.substring(0, 160) : c));
            SuExec.Result r = SuExec.runUnprivileged(c, ms, MAX_CMD_CHARS * 2);
            String outStr = r.output;
            boolean truncated = r.truncated;
            if (outStr.length() > MAX_CMD_CHARS) {
                outStr = outStr.substring(0, MAX_CMD_CHARS) + "\n…[输出已截断]";
                truncated = true;
            }
            JSONObject out = new JSONObject();
            out.put("ok", !r.timedOut && r.code == 0);
            out.put("privilege", "non-root");
            out.put("exitCode", r.code);
            out.put("timedOut", r.timedOut);
            out.put("truncated", truncated);
            out.put("output", outStr);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }
}
