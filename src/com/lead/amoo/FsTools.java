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
 * 本机文件管理与命令行工具（零虚拟屏、默认开启高权限 Root + Termux 工具链）：
 * 1. fs_* 采用纯 Java File I/O，聚焦 /storage/emulated/0（用户内部存储），秒级整理文件；
 * 2. sys_cmd 默认以 Root + Termux 工具链 PATH（su -mm）运行，支持系统诊断、网络排查、脚本运行，
 *    同时强制硬拦截破坏分区/刷机/清空系统根分区/关机重启等危险指令，并接受权限策略与完整审计。
 */
final class FsTools {
    private static final String TAG = "AmooFsTools";
    static final String STORAGE_ROOT = "/storage/emulated/0";
    private static final int MAX_LIST_ENTRIES = 200;
    private static final int MAX_SEARCH_HITS = 80;
    private static final int MAX_READ_CHARS = 32000;
    private static final int MAX_CMD_CHARS = 24000;

    private static final Set<String> PROTECTED_DELETE_PATHS = new HashSet<String>(Arrays.asList(
            "/", "/storage", "/storage/emulated", STORAGE_ROOT,
            STORAGE_ROOT + "/DCIM", STORAGE_ROOT + "/Pictures", STORAGE_ROOT + "/Download",
            STORAGE_ROOT + "/Downloads", STORAGE_ROOT + "/Documents", STORAGE_ROOT + "/Music",
            STORAGE_ROOT + "/Movies", STORAGE_ROOT + "/Android", STORAGE_ROOT + "/LLM",
            STORAGE_ROOT + "/Alarms", STORAGE_ROOT + "/Notifications", STORAGE_ROOT + "/Ringtones"
    ));

    /** 所有模式（含高权限命令行与完全访问）一律硬拦截的破坏性/刷机/分区指令。 */
    private static final Pattern PAT_DESTRUCTIVE = Pattern.compile(
            "(^|[\\s;&|`(])(?:(?:busybox|toybox)\\s+)?(?:(?:/[\\w.-]+)*/)?(mkfs\\w*|mke2fs|fastboot|flash_image|wipefs|blkdiscard|sgdisk|parted|fdisk|"
                    + "insmod|rmmod|modprobe|reboot|shutdown|poweroff|svc\\s+power|setprop\\s+sys\\.powerctl)(\\s|$|[;&|)])",
            Pattern.CASE_INSENSITIVE);

    /** 私有系统目录：无论是否开启 root_cmd，命令文本一律不得直接访问（防止跨应用隐私读取）。 */
    private static final Pattern PAT_PRIVATE_DIRS = Pattern.compile(
            "/(?:data/data|data/user|data/user_de|data/adb|data/misc|data/misc_de|data/system|data/system_ce|dev/block)(?:/|\\s|$|[;&|)])",
            Pattern.CASE_INSENSITIVE);

    /** 仅在关闭高权限命令行（root_cmd=false）时生效的非 Root 提权拦截（覆盖绝对路径如 /system/bin/su）。 */
    private static final Pattern PAT_NONROOT_PRIVESC = Pattern.compile(
            "(^|[\\s;&|`(])(?:(?:/[\\w.-]+)*/)?(su|sudo|ksud|magisk|magiskpolicy|supolicy|nsenter|chroot|setenforce|mount|umount)(\\s|$|[;&|)])",
            Pattern.CASE_INSENSITIVE);

    /** 拦截对根分区或核心系统分区的递归删除（如 rm -rf /、rm -rf /system、rm -rf /data 等；在归一化去引号文本上匹配）。 */
    private static final Pattern PAT_WIPE_CORE_FS = Pattern.compile(
            "(^|[\\s;&|`(])(?:(?:busybox|toybox)\\s+)?(?:(?:/[\\w.-]+)*/)?rm\\s+[^;|&\\n]*-[a-z]*r[^;|&\\n]*\\s+(/|/(?:system|vendor|product|system_ext|odm|boot|dev|proc|sys|etc|apex|data)(?:/|\\s|$|[;&|)]))",
            Pattern.CASE_INSENSITIVE);

    private static final Set<String> READONLY_BINS = new HashSet<String>(Arrays.asList(
            "ls", "ll", "dir", "pwd", "id", "whoami", "uname", "date", "uptime",
            "df", "du", "free", "stat", "wc", "head", "tail", "cat", "grep", "egrep", "fgrep",
            "find", "getprop", "getenforce", "which", "type", "basename", "dirname", "realpath", "readlink",
            "md5sum", "sha1sum", "sha256sum", "file", "echo", "printf", "sort", "uniq", "cut", "tr",
            "jq", "strings", "xxd", "hexdump", "od", "printenv",
            "ps", "pidof", "pgrep", "lsof", "dumpsys",
            "ip", "ss", "netstat", "ifconfig", "route", "arp", "ping", "ping6",
            "traceroute", "nslookup", "dig", "host"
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
     *   - "BLOCKED:<原因>"       ：所有模式一律硬拦截（含破坏分区、刷机、写块设备、清空核心系统目录、关机重启）
     *   - "SAFE_READONLY"        ：纯只读无副作用命令（替我批准模式下秒级自动放行，不弹窗卡顿）
     *   - "NEEDS_APPROVAL:<原因>"：涉及写入/变更/复杂脚本（按权限模式或 AI 审批决定）
     */
    static String auditSysCmdRisk(String cmd) {
        return auditSysCmdRisk(cmd, true);
    }

    /** Removes shell quotes, collapses //, resolves /./ and ../ segments for path checks (lowercased). */
    static String squashForPathScan(String cmd) {
        if (cmd == null) return "";
        StringBuilder out = new StringBuilder();
        String[] toks = cmd.split("\\s+");
        for (int i = 0; i < toks.length; i++) {
            String t = toks[i];
            if (i > 0) out.append(' ');
            if (t.startsWith("/") || t.contains("/")) {
                out.append(normalizePathToken(t));
            } else {
                out.append(t);
            }
        }
        return out.toString().replace("\"", "").replace("'", "").toLowerCase(Locale.US);
    }

    /** Normalizes an absolute path token: strips quotes, collapses //, resolves . and ... */
    static String normalizePathToken(String raw) {
        String t = raw == null ? "" : raw.replace("\"", "").replace("'", "");
        // Strip trailing shell operators
        String suffix = "";
        while (t.length() > 0 && ";&|)".indexOf(t.charAt(t.length() - 1)) >= 0) {
            suffix = t.charAt(t.length() - 1) + suffix;
            t = t.substring(0, t.length() - 1);
        }
        boolean abs = t.startsWith("/");
        if (!abs) return t + suffix;
        String[] segs = t.split("/");
        List<String> stack = new ArrayList<String>();
        for (String sg : segs) {
            if (sg.isEmpty() || ".".equals(sg)) continue;
            if ("..".equals(sg)) {
                if (!stack.isEmpty()) stack.remove(stack.size() - 1);
            } else {
                stack.add(sg);
            }
        }
        StringBuilder sb = new StringBuilder("/");
        for (int i = 0; i < stack.size(); i++) {
            if (i > 0) sb.append('/');
            sb.append(stack.get(i));
        }
        return sb.toString() + suffix;
    }

    /** Splits a shell stage respecting single/double quotes (returns raw tokens; quotes preserved in token text). */
    static List<String> splitShellTokens(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                cur.append(ch);
                if (ch == quote) quote = 0;
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
                cur.append(ch);
            } else if (Character.isWhitespace(ch)) {
                if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
            } else {
                cur.append(ch);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /** Strict allowlist for sed: only -n/-E/-r and simple p/q/d or s/// without e/w flags. Anything else is rejected. */
    static boolean isSafeSedInvocation(String stage) {
        if (stage == null) return false;
        if (stage.contains(" -i") || stage.contains("--in-place") || stage.contains(" -f") || stage.contains("--file")) return false;
        List<String> toks = splitShellTokens(stage);
        int i = 1;
        // skip env assignments
        while (i < toks.size() && toks.get(i).contains("=") && !toks.get(i).startsWith("-")) i++;
        List<String> scripts = new ArrayList<String>();
        boolean explicitScript = false;
        for (; i < toks.size(); i++) {
            String tk = toks.get(i);
            if (tk.startsWith("--")) {
                if ("--quiet".equals(tk) || "--silent".equals(tk) || "--regexp-extended".equals(tk)) continue;
                return false; // reject unknown long options
            }
            if (tk.startsWith("-") && tk.length() > 1) {
                String body = tk.substring(1);
                if (body.startsWith("e")) {
                    String rest = body.substring(1);
                    if (rest.isEmpty()) { if (i + 1 < toks.size()) scripts.add(toks.get(++i)); else return false; }
                    else scripts.add(rest);
                    explicitScript = true;
                    continue;
                }
                for (int k = 0; k < body.length(); k++) {
                    char ch = body.charAt(k);
                    if (ch != 'n' && ch != 'E' && ch != 'r') return false;
                }
                continue;
            }
            // first non-option token is the script (unless -e was used); later tokens are file operands
            if (!explicitScript && scripts.isEmpty()) scripts.add(tk);
        }
        if (scripts.isEmpty()) return false;
        for (String sc : scripts) {
            if (!isSafeSedScript(sc)) return false;
        }
        return true;
    }

    private static boolean isSafeSedScript(String raw) {
        if (raw == null) return false;
        String sc = raw.trim();
        if (sc.length() >= 2 && ((sc.startsWith("'") && sc.endsWith("'")) || (sc.startsWith("\"") && sc.endsWith("\"")))) {
            sc = sc.substring(1, sc.length() - 1).trim();
        }
        if (sc.isEmpty()) return false;
        String[] parts = sc.split("[;\n]");
        for (String part : parts) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            // print / delete / quit with optional single address or range, e.g. 1,5p / 10d / $p
            if (p.matches("^(\\d+|\\$)?(\\s*,\\s*(\\d+|\\$))?\\s*[pdq]$")) continue;
            // substitution without e/w flags: s<delim>pat<delim>rep<delim>flags
            if (p.matches("^s(.).*\\1.*\\1[gpiI0-9]*$")) {
                // ensure flags contain no e/w/W and script body has no nested e command markers after flags
                int last = p.lastIndexOf(p.charAt(1));
                if (last > 0 && last < p.length() - 1) {
                    String flags = p.substring(last + 1);
                    if (flags.matches("^[gpiI0-9]*$")) continue;
                }
                return false;
            }
            return false;
        }
        return true;
    }

    /** Strict tcpdump read-only check: only -r reads, never -w/-z/-G/-C combined short flags. */
    static boolean isSafeTcpdumpInvocation(String stage) {
        if (stage == null) return false;
        List<String> toks = splitShellTokens(stage);
        boolean hasR = false;
        for (int i = 1; i < toks.size(); i++) {
            String tk = toks.get(i);
            if (!tk.startsWith("-") || tk.equals("-")) continue;
            String body = tk.startsWith("--") ? tk.substring(2) : tk.substring(1);
            if ("version".equals(body) || "help".equals(body)) continue;
            if (tk.startsWith("--")) return false;
            for (int k = 0; k < body.length(); k++) {
                char ch = body.charAt(k);
                if (ch == 'z' || ch == 'w' || ch == 'G' || ch == 'C' || ch == 'W' || ch == 'Z') return false;
                if (ch == 'r') hasR = true;
            }
        }
        return hasR;
    }

    static boolean isNetStateChange(String stage, String bin) {
        String t = stage == null ? "" : stage.toLowerCase(Locale.US);
        if ("ifconfig".equals(bin)) {
            return t.contains(" down") || t.contains(" up") || t.contains(" netmask") || t.contains(" mtu")
                    || t.contains(" hw ") || t.contains(" promisc") || t.contains(" -promisc");
        }
        if ("route".equals(bin)) {
            return t.contains(" add ") || t.contains(" del ") || t.contains(" flush") || t.contains(" change ");
        }
        if ("arp".equals(bin)) {
            return t.contains(" -s") || t.contains(" -d") || t.contains(" -f");
        }
        return false;
    }

    static String auditSysCmdRisk(String cmd, boolean rootMode) {
        if (cmd == null || cmd.trim().isEmpty()) return "BLOCKED:命令为空";
        String c = cmd.trim();
        String low = c.toLowerCase(Locale.US);

        // 0. 所有模式下不可突破的破坏性底线（分区/刷机/写块设备/清空核心目录/重启/fork 炸弹）
        if (PAT_DESTRUCTIVE.matcher(c).find()) {
            return "BLOCKED:禁止执行破坏分区、刷机、内核模块或关机重启等危险系统指令";
        }
        if (c.contains(":(){") || c.contains(":() {")) {
            return "BLOCKED:检测到疑似 Fork 炸弹指令，已拦截";
        }
        if (low.contains("dd ") && (low.contains("of=/dev") || low.contains("of=/system") || low.contains("of=/boot"))) {
            return "BLOCKED:禁止向底层块设备或系统分区执行 dd 写入";
        }
        if (low.contains("/dev/block") && (low.contains("rm ") || low.contains("dd ") || low.contains(">") || low.contains("mkfs") || low.contains("wipe"))) {
            return "BLOCKED:禁止对块设备 /dev/block 执行破坏性写入";
        }
        String squash = squashForPathScan(c);
        if (PAT_WIPE_CORE_FS.matcher(squash).find()) {
            return "BLOCKED:禁止对根分区或核心系统分区执行递归删除";
        }

        // 跨应用私有目录：无论 root_cmd 开关如何，命令文本一律硬拦截（fs_* 工具本身也只允许 /storage/emulated/0）
        // 匹配前先做路径归一化（折叠 //、/./、../、去引号），并拒绝通配符绕过
        if (PAT_PRIVATE_DIRS.matcher(squash).find() || squash.contains("/data/d?ta") || squash.contains("/data/*")
                || squash.contains("d?ta/data") || squash.contains("da?a/adb")) {
            return "BLOCKED:禁止通过命令行访问 /data/data、/data/adb 等系统或其它应用私有目录";
        }
        // 若用户显式关闭高权限命令行（root_cmd=false），额外维持非 Root 提权拦截
        if (!rootMode) {
            if (PAT_NONROOT_PRIVESC.matcher(squash).find()) {
                return "BLOCKED:当前已关闭高权限命令行，禁止提权（su/sudo/magisk/ksud）";
            }
        }

        // Reject shell redirection, command substitution, multi-statement chaining for auto-readonly classification
        if (c.contains(">") || c.contains("`") || c.contains("$(") || c.contains(";") || c.contains("&&") || c.contains("||") || c.contains("\n")) {
            return "NEEDS_APPROVAL:包含重定向、子命令或串联语句";
        }

        // Split simple pipeline and inspect every stage's executable name + subcommand
        String[] stages = c.split("\\|");
        for (String st : stages) {
            String t = st.trim();
            if (t.isEmpty()) return "NEEDS_APPROVAL:包含空管道段";
            String[] toks = t.split("\\s+");
            int idx = 0;
            while (idx < toks.length && toks[idx].contains("=") && !toks[idx].startsWith("-") && !toks[idx].startsWith("/")) {
                idx++;
            }
            if (idx >= toks.length) return "NEEDS_APPROVAL:无有效可执行命令";
            String bin = toks[idx];
            int sl = bin.lastIndexOf('/');
            if (sl >= 0) bin = bin.substring(sl + 1);
            bin = bin.toLowerCase(Locale.US);
            String sub = (idx + 1 < toks.length) ? toks[idx + 1].toLowerCase(Locale.US) : "";

            if ("sed".equals(bin)) {
                if (t.contains(" -i") || t.contains("--in-place")) return "NEEDS_APPROVAL:sed 原地修改文件";
                // 严格白名单：仅允许 -n/-E/-r 与简单 p/q/d 或 s///（无 e,w,W 标志）；任何 -f/地址/无引号/合并短参保守拒绝
                if (!isSafeSedInvocation(t)) return "NEEDS_APPROVAL:sed 脚本/参数不在只读白名单（含执行/写入风险）";
                continue;
            }
            if ("pm".equals(bin)) {
                if ("list".equals(sub) || "path".equals(sub) || "dump".equals(sub) || "get-max-users".equals(sub)) continue;
                return "NEEDS_APPROVAL:pm 变更类子命令 " + sub;
            }
            if ("settings".equals(bin)) {
                if ("get".equals(sub) || "list".equals(sub)) continue;
                return "NEEDS_APPROVAL:settings 写入类子命令 " + sub;
            }
            if ("logcat".equals(bin)) {
                if ((t.contains(" -d") || t.endsWith(" -d")) && !t.contains(" -c") && !t.contains("--clear")) continue;
                return "NEEDS_APPROVAL:logcat 非一次性导出或包含清空参数";
            }
            if ("wm".equals(bin)) {
                // 仅允许无参查询：wm size / wm density（不带任何修改参数或额外 token）
                boolean pureRead = ("size".equals(sub) || "density".equals(sub)) && toks.length == idx + 2;
                if (pureRead) continue;
                return "NEEDS_APPROVAL:wm 变更类子命令 " + sub;
            }
            if ("tcpdump".equals(bin)) {
                if (isSafeTcpdumpInvocation(t)) continue;
                return "NEEDS_APPROVAL:tcpdump 实时抓包或写文件/执行后处理建议优先使用 net_capture 工具";
            }
            if (!READONLY_BINS.contains(bin)) {
                return "NEEDS_APPROVAL:命令 " + bin + " 不在纯只读白名单内";
            }
            if ("find".equals(bin) && (t.contains("-delete") || t.contains("-exec") || t.contains("-ok")
                    || t.contains("-fprint") || t.contains("-fprintf") || t.contains("-fls"))) {
                return "NEEDS_APPROVAL:find 包含写入/执行动作";
            }
            if ("sort".equals(bin) && (t.contains(" -o") || t.contains("--output"))) {
                return "NEEDS_APPROVAL:sort 写文件参数 -o";
            }
            if ("xxd".equals(bin) && (t.contains(" -r") || t.contains("--revert"))) {
                return "NEEDS_APPROVAL:xxd 反向写入参数 -r";
            }
            if (("ifconfig".equals(bin) || "route".equals(bin) || "arp".equals(bin)) && isNetStateChange(t, bin)) {
                return "NEEDS_APPROVAL:" + bin + " 包含网络状态变更参数";
            }
            if (("ifconfig".equals(bin) || "route".equals(bin) || "arp".equals(bin)) && toks.length > idx + 1) {
                // 仅允许无参或纯查询形式（ifconfig <iface> / ip route 之类）；修改型直接拒
                String tail = t.substring(t.indexOf(bin) + bin.length()).trim();
                if (!tail.isEmpty() && !"show".equals(tail) && !"-a".equals(tail) && !"-n".equals(tail)) {
                    // ifconfig wlan0 / route -n / arp -n 属于只读
                    String[] tt = tail.split("\\s+");
                    boolean pureQuery = tt.length == 1 && ("-a".equals(tt[0]) || "-n".equals(tt[0]) || "-an".equals(tt[0])
                            || tt[0].matches("^[A-Za-z0-9_.:-]+$") && !"down".equals(tt[0]) && !"up".equals(tt[0]));
                    if (pureQuery) continue;
                    return "NEEDS_APPROVAL:" + bin + " 非只读参数需确认";
                }
            }
            if ("ip".equals(bin) && ("add".equals(sub) || "del".equals(sub) || "set".equals(sub) || "flush".equals(sub)
                    || t.contains(" add ") || t.contains(" del ") || t.contains(" set ") || t.contains(" flush ")
                    || t.contains(" down") || t.contains(" up") || t.contains(" change ") || t.contains(" replace ") || t.contains(" link set"))) {
                return "NEEDS_APPROVAL:ip 包含网络配置变更参数";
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
     * 系统命令行执行：默认走高权限 Root + Termux 工具链（su -mm，可在设置中切换为非 Root），
     * 始终受破坏分区/刷机硬拦截与 90 秒超时上限约束。
     */
    static String sysCmd(String cmd, int timeoutSec) {
        return sysCmd(null, cmd, timeoutSec);
    }

    static String sysCmd(Context ctx, String cmd, int timeoutSec) {
        try {
            boolean rootMode = false;
            if (ctx != null) {
                try {
                    rootMode = Store.isRootCmd(CfgClient.get(ctx));
                } catch (Throwable ignore) { }
            }
            String audit = auditSysCmdRisk(cmd, rootMode);
            if (audit.startsWith("BLOCKED:")) {
                return "{\"ok\":false,\"blocked\":true,\"error\":\"安全拦截：" + VsScreen.esc(audit.substring(8)) + "\"}";
            }
            String c = cmd.trim();
            long ms = Math.max(2000L, Math.min((timeoutSec > 0 ? timeoutSec : 20) * 1000L, 90000L));
            long t0 = System.currentTimeMillis();
            SuExec.Result r;
            String priv;
            if (rootMode) {
                Log.i(TAG, "sys_cmd(root): " + (c.length() > 160 ? c.substring(0, 160) : c));
                r = SuExec.runPrivileged(c, ms, MAX_CMD_CHARS * 2);
                priv = "root";
            } else {
                Log.i(TAG, "sys_cmd(non-root): " + (c.length() > 160 ? c.substring(0, 160) : c));
                r = SuExec.runUnprivileged(c, ms, MAX_CMD_CHARS * 2);
                priv = "non-root";
            }
            long dt = System.currentTimeMillis() - t0;
            String outStr = r.output == null ? "" : r.output;
            boolean truncated = r.truncated;
            if (outStr.length() > MAX_CMD_CHARS) {
                outStr = outStr.substring(0, MAX_CMD_CHARS) + "\n…[输出已截断]";
                truncated = true;
            }
            JSONObject out = new JSONObject();
            out.put("ok", !r.timedOut && r.code == 0);
            out.put("privilege", priv);
            out.put("exitCode", r.code);
            out.put("timedOut", r.timedOut);
            out.put("truncated", truncated);
            out.put("durationMs", dt);
            out.put("output", outStr);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }
}
