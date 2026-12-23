package com.lead.amoo;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 原生抓包与网络取证引擎（零视觉终端，直跑 Root tcpdump / ss / ip / NetProbe 日志）：
 * <ul>
 *   <li>{@code action="capture"}：一次性可控抓包（按网卡 / BPF / 包名 UID / 时长 / 包数），自动存 pcap 至
 *       {@code /storage/emulated/0/LLM/captures/} 并返回协议分布、Top 端点、DNS 域名与明文 HTTP 摘要；</li>
 *   <li>{@code action="start"} / {@code "stop"}：后台异步抓包，可在抓包期间并行触发 App 操作再停包出摘要；</li>
 *   <li>{@code action="status"}：查询当前后台抓包状态、tcpdump 路径与最近 pcap 列表；</li>
 *   <li>{@code action="inspect"}：离线解析已有 pcap（支持 BPF 二次过滤与 payload 预览）或读取 {@code amoo_net.log}；</li>
 *   <li>{@code action="connections"}：瞬时查看活跃 TCP/UDP 连接、网卡地址与默认路由（无需等待抓包时长）。</li>
 * </ul>
 */
final class NetCapture {
    private static final String TAG = "AmooNetCap";
    static final String CAPTURES_DIR = "/storage/emulated/0/LLM/captures";
    static final String AMOO_NET_LOG = "/data/data/com.stepos.ailauncher/files/amoo_net.log";
    private static final String ACTIVE_PID_FILE_LEGACY = "/storage/emulated/0/tmp/.amoo_tcpdump.pid";

    /** App-private PID file (never world-writable). */
    static String activePidFile(Context ctx) {
        try {
            File d = new File(ctx.getFilesDir(), "netcap");
            if (!d.exists()) d.mkdirs();
            return new File(d, "tcpdump.pid").getAbsolutePath();
        } catch (Throwable t) {
            return "/data/data/com.lead.amoo/files/netcap/tcpdump.pid";
        }
    }

    /** Runtime root_cmd switch: privileged root calls are forbidden unless the user enabled root_cmd. */
    static boolean rootAllowed(Context ctx) {
        try {
            JSONObject cfg = (ctx != null) ? CfgClient.get(ctx) : null;
            if (cfg == null) return false;
            return Store.isRootCmd(cfg);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Runs a shell command; uses elevated helpers only when root_cmd is enabled, otherwise unprivileged sh. */
    private static SuExec.Result runShell(Context ctx, String cmd, long timeoutMs, int maxBytes) throws Exception {
        if (rootAllowed(ctx)) return SuExec.runPrivileged(cmd, timeoutMs, maxBytes);
        return SuExec.runUnprivileged(cmd, timeoutMs, maxBytes);
    }

    private static String rootRequiredJson(String action) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", false);
        o.put("action", action);
        o.put("root_required", true);
        o.put("error", "该操作需要高权限（root_cmd 当前关闭）；请在 Amoo LSP 设置中开启「高权限命令行」后重试");
        return o.toString();
    }

    /** Validated kill of the background tcpdump PID stored in the private pid file. */
    static String killActiveTcpdumpCmd(String pidFile) {
        String q = SuExec.shQuote(pidFile);
        return "if [ -f " + q + " ]; then TPID=$(tr -d ' \\r\\n' < " + q + " 2>/dev/null); "
                + "case \"$TPID\" in ''|*[!0-9]*) TPID='';; esac; "
                + "if [ -n \"$TPID\" ] && [ \"$TPID\" -gt 1 ]; then "
                + "CMD=$(tr '\\0' ' ' < /proc/$TPID/cmdline 2>/dev/null); "
                + "case \"$CMD\" in *tcpdump*) kill -INT $TPID 2>/dev/null || true; sleep 0.4; kill -TERM $TPID 2>/dev/null || true;; esac; "
                + "fi; rm -f " + q + "; fi";
    }

    /** Shell snippet: resolves TPID from the private pid file and validates /proc/$TPID/cmdline contains tcpdump. */
    static String validatedTcpdumpPidSnippet(String pidFile) {
        String q = SuExec.shQuote(pidFile);
        return "TPID=''; if [ -f " + q + " ]; then T=$(tr -d ' \\r\\n' < " + q + " 2>/dev/null); "
                + "case \"$T\" in ''|*[!0-9]*) ;; *) if [ \"$T\" -gt 1 ]; then "
                + "C=$(tr '\\0' ' ' < /proc/$T/cmdline 2>/dev/null); case \"$C\" in *tcpdump*) TPID=\"$T\";; esac; fi;; esac; fi; ";
    }

    private static final Pattern PAT_IFACE = Pattern.compile("^[A-Za-z0-9_.:-]{1,32}$");
    private static final Pattern PAT_PKG = Pattern.compile("^[A-Za-z0-9._-]{2,128}$");
    private static final Pattern PAT_IP_PORT = Pattern.compile(
            "((?:\\d{1,3}\\.){3}\\d{1,3})\\.(\\d{1,5})\\s*>\\s*((?:\\d{1,3}\\.){3}\\d{1,3})\\.(\\d{1,5})");
    private static final Pattern PAT_DNS_Q = Pattern.compile(
            "\\b(?:A|AAAA|HTTPS|CNAME|TXT|SRV|PTR)\\?\\s+([A-Za-z0-9._-]+?)\\.?\\s");
    private static final Pattern PAT_HTTP_LINE = Pattern.compile(
            "(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\s+(/[^\\s]{0,180})\\s+HTTP/\\d\\.\\d");
    private static final Pattern PAT_HTTP_HOST = Pattern.compile("(?i)Host:\\s*([A-Za-z0-9._:-]{1,120})");

    private static final Object BG_LOCK = new Object();
    private static String sActiveId = "";
    private static String sActivePcap = "";
    private static String sActiveIface = "";
    private static String sActiveFilter = "";
    private static String sActivePkg = "";
    private static long sActiveStartedAt = 0L;
    private static int sActiveMaxDuration = 0;

    private NetCapture() { }

    static String normalizeAction(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "capture";
        String a = raw.trim().toLowerCase(Locale.US);
        if ("capture".equals(a) || "start".equals(a) || "stop".equals(a)
                || "status".equals(a) || "inspect".equals(a) || "connections".equals(a)) {
            return a;
        }
        if ("conn".equals(a) || "sockets".equals(a) || "ss".equals(a) || "netstat".equals(a)) return "connections";
        if ("read".equals(a) || "parse".equals(a) || "analyze".equals(a) || "probe".equals(a)) return "inspect";
        if ("list".equals(a) || "info".equals(a)) return "status";
        return "capture";
    }

    static String validateIface(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "any";
        String s = raw.trim();
        if (!PAT_IFACE.matcher(s).matches()) return null;
        return s;
    }

    /** 校验 BPF 过滤表达式（允许常见 tcpdump BPF 语法，拦截空字节/控制符与超长串；最终由 shQuote 安全引用）。 */
    static String sanitizeBpfFilter(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (s.isEmpty()) return "";
        if (s.length() > 400) return null;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch == 0x7F) return null;
        }
        return s;
    }

    static String buildCaptureFilename(String tag, long nowMs) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
        String ts = sdf.format(new Date(nowMs));
        String cleanTag = "";
        if (tag != null && !tag.trim().isEmpty()) {
            cleanTag = tag.trim().replaceAll("[^A-Za-z0-9._-]", "_");
            if (cleanTag.length() > 28) cleanTag = cleanTag.substring(0, 28);
            if (!cleanTag.isEmpty()) cleanTag = "_" + cleanTag;
        }
        return "cap_" + ts + cleanTag + ".pcap";
    }

    /**
     * 若调用方仅过滤 port 443 / 80 / tcp 而未显式包含 53/dns/not/and，
     * 自动补上 `or udp port 53`，避免抓包丢掉关键 DNS 域名导致后续反复 retry。
     */
    static String expandFilterWithDns(String bpfFilter) {
        if (bpfFilter == null) return "";
        String f = bpfFilter.trim();
        if (f.isEmpty()) return "";
        String low = f.toLowerCase(Locale.US);
        if (low.contains("53") || low.contains("dns") || low.contains("not ") || low.contains(" and ")) {
            return f;
        }
        if (low.contains("443") || low.contains("80") || low.contains("tcp")) {
            return "(" + f + ") or udp port 53";
        }
        return f;
    }

    /** 构造安全 shell-quoted 的 tcpdump 命令行（纯静态方法，便于离线单测校验）。 */
    static String buildTcpdumpCommand(String tcpdumpBin, String iface, int maxPackets, int snaplen,
                                      String pcapPath, String bpfFilter) {
        String bin = (tcpdumpBin == null || tcpdumpBin.trim().isEmpty()) ? "tcpdump" : tcpdumpBin.trim();
        String ifc = validateIface(iface);
        if (ifc == null) ifc = "any";
        int capPkts = Math.max(1, Math.min(maxPackets > 0 ? maxPackets : 300, 5000));
        int capSnap = Math.max(96, Math.min(snaplen > 0 ? snaplen : 256, 65535));
        StringBuilder sb = new StringBuilder();
        sb.append(SuExec.shQuote(bin))
                .append(" -i ").append(SuExec.shQuote(ifc))
                .append(" -nn -s ").append(capSnap)
                .append(" -c ").append(capPkts)
                .append(" -w ").append(SuExec.shQuote(pcapPath));
        String flt = sanitizeBpfFilter(bpfFilter);
        if (flt != null && !flt.isEmpty()) {
            sb.append(" -- ").append(SuExec.shQuote(flt));
        }
        return sb.toString();
    }

    /**
     * 主入口：同时服务 ChatRelay、OfficialAutoBridge (/vs/tool) 与 VsServer (/vs/net/capture)。
     */
    static String execute(Context ctx, String argsJson) {
        try {
            JSONObject a = PermissionGate.parseArgsQuiet(argsJson);
            String action = normalizeAction(a.optString("action", "capture"));
            if ("connections".equals(action)) {
                return inspectConnections(ctx, a.optString("pkg", a.optString("app", "")),
                        a.optString("grep", ""));
            }
            if ("status".equals(action)) {
                return statusJson(ctx);
            }
            if ("inspect".equals(action)) {
                String file = a.optString("file", a.optString("path", "")).trim();
                String filter = a.optString("filter", "").trim();
                String grep = a.optString("grep", "").trim();
                int limit = optInt(a, "limit", 120, 10, 500);
                boolean fullPayload = optBool(a, "full_payload", false);
                return inspectCapture(ctx, file, filter, grep, limit, fullPayload);
            }
            if ("stop".equals(action)) {
                boolean fullPayload = optBool(a, "full_payload", false);
                return stopBackgroundCapture(ctx, fullPayload);
            }
            String iface = validateIface(a.optString("iface", "any"));
            if (iface == null) {
                return "{\"ok\":false,\"error\":\"非法网卡名 iface，仅允许字母/数字/._:-\"}";
            }
            String rawFilter = a.optString("filter", "");
            String bpfFilter = sanitizeBpfFilter(rawFilter);
            if (bpfFilter == null) {
                return "{\"ok\":false,\"error\":\"非法 BPF 过滤表达式（长度超限或含控制字符）\"}";
            }
            String pkgInput = a.optString("pkg", a.optString("app", "")).trim();
            String resolvedPkg = resolvePackageName(ctx, pkgInput);
            int maxPkts = optInt(a, "max_packets", "start".equals(action) ? 1000 : 300, 1, 5000);
            boolean fullPayload = optBool(a, "full_payload", false);
            int snaplen = optInt(a, "snaplen", fullPayload ? 65535 : 256, 96, 65535);

            if ("start".equals(action)) {
                int dur = optInt(a, "duration_sec", 45, 5, 180);
                return startBackgroundCapture(ctx, iface, bpfFilter, resolvedPkg, dur, maxPkts, snaplen);
            }
            int dur = optInt(a, "duration_sec", 8, 1, 60);
            return runOneShotCapture(ctx, iface, bpfFilter, resolvedPkg, dur, maxPkts, snaplen, fullPayload);
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 探测本机可用的 tcpdump 二进制路径（兼容 Termux、系统、KSU/Magisk、/data/local/tmp）；遵守 root_cmd 开关。 */
    static String findTcpdumpBin() {
        return findTcpdumpBin(null);
    }

    static String findTcpdumpBin(Context ctx) {
        try {
            String probe = "for p in "
                    + "/data/data/com.termux/files/usr/bin/tcpdump "
                    + "/system/xbin/tcpdump /system/bin/tcpdump /vendor/bin/tcpdump "
                    + "/data/adb/ksu/bin/tcpdump /data/local/tmp/tcpdump; do "
                    + "if [ -x \"$p\" ]; then echo \"$p\"; exit 0; fi; done; "
                    + "command -v tcpdump 2>/dev/null || true";
            SuExec.Result r = runShell(ctx, probe, 5000L, 4096);
            if (!r.timedOut && r.output != null) {
                String[] lines = r.output.split("\n");
                for (String ln : lines) {
                    String s = ln.trim();
                    if (s.startsWith("/") && s.contains("tcpdump")) return s;
                }
            }
        } catch (Throwable ignore) { }
        return "";
    }

    private static String runOneShotCapture(Context ctx, String iface, String bpfFilter, String pkg,
                                            int durationSec, int maxPackets, int snaplen, boolean fullPayload) throws Exception {
        if (!rootAllowed(ctx)) return rootRequiredJson("capture");
        String bin = findTcpdumpBin(ctx);
        if (bin.isEmpty()) {
            JSONObject fb = new JSONObject();
            fb.put("ok", false);
            fb.put("tcpdump_missing", true);
            fb.put("error", "未检测到 tcpdump 可执行文件，无法执行链路层 pcap 抓包");
            fb.put("install_hint", "可通过 sys_cmd 在 Termux 安装（pkg install -y root-repo && pkg install -y tcpdump），或放置静态 arm64 tcpdump 到 /data/local/tmp/tcpdump 并 chmod +x");
            fb.put("fallback_connections", new JSONObject(inspectConnections(ctx, pkg, "")));
            return fb.toString();
        }

        // 若指定了目标应用且用户未手动提供 BPF，尝试解析其当前活跃连接/UID 供参考（不强制过滤以免漏掉新建连接）
        String uidNote = "";
        int pkgUid = resolvePackageUid(ctx, pkg);
        if (!pkg.isEmpty() && pkgUid > 0) {
            uidNote = "target=" + pkg + "(uid=" + pkgUid + ")";
        }

        String effFilter = expandFilterWithDns(bpfFilter);
        String fname = buildCaptureFilename(pkg.isEmpty() ? iface : pkg, System.currentTimeMillis());
        String pcapPath = CAPTURES_DIR + "/" + fname;
        String tdCmd = buildTcpdumpCommand(bin, iface, maxPackets, snaplen, pcapPath, effFilter);

        // 使用后台子进程 + 精准时长后发 SIGINT（保证 pcap 尾块完整落盘不损坏）
        String sh = "mkdir -p " + SuExec.shQuote(CAPTURES_DIR) + "; "
                + tdCmd + " >/dev/null 2>" + SuExec.shQuote(pcapPath + ".err") + " & "
                + "TPID=$!; "
                + "EL=0; while [ $EL -lt " + durationSec + " ]; do "
                + "kill -0 $TPID 2>/dev/null || break; sleep 1; EL=$((EL+1)); done; "
                + "kill -INT $TPID 2>/dev/null || true; "
                + "sleep 0.3; kill -TERM $TPID 2>/dev/null || true; wait $TPID 2>/dev/null || true; "
                + "ls -la " + SuExec.shQuote(pcapPath) + " 2>/dev/null || true";

        long t0 = System.currentTimeMillis();
        Log.i(TAG, "capture start dur=" + durationSec + "s iface=" + iface + " max=" + maxPackets + " flt=" + effFilter);
        SuExec.Result capRes = runShell(ctx, sh, (durationSec + 12L) * 1000L, 65536);
        long dt = System.currentTimeMillis() - t0;

        JSONObject summary = analyzePcapFile(ctx, bin, pcapPath, "", 80, fullPayload);
        summary.put("action", "capture");
        summary.put("iface", iface);
        summary.put("filter", bpfFilter);
        if (!effFilter.equals(bpfFilter)) summary.put("effective_filter", effFilter);
        if (!uidNote.isEmpty()) summary.put("target_app", uidNote);
        summary.put("duration_ms", dt);
        summary.put("tcpdump_bin", bin);
        if (capRes.timedOut) summary.put("capture_timed_out", true);
        if (pkgUid > 0) {
            try {
                summary.put("app_connections", new JSONObject(inspectConnections(ctx, pkg, "")));
            } catch (Throwable ignore) { }
        }
        return summary.toString();
    }

    private static String startBackgroundCapture(Context ctx, String iface, String bpfFilter, String pkg,
                                                 int maxDurSec, int maxPackets, int snaplen) throws Exception {
        if (!rootAllowed(ctx)) return rootRequiredJson("start");
        String bin = findTcpdumpBin(ctx);
        if (bin.isEmpty()) {
            return "{\"ok\":false,\"tcpdump_missing\":true,\"error\":\"未检测到 tcpdump，请先通过 sys_cmd 安装（pkg install -y root-repo && pkg install -y tcpdump）\"}";
        }
        // 如有残留后台抓包，先干净停止
        synchronized (BG_LOCK) {
            if (!sActiveId.isEmpty()) {
                try { stopBackgroundCapture(ctx, false); } catch (Throwable ignore) { }
            }
        }

        String effFilter = expandFilterWithDns(bpfFilter);
        long now = System.currentTimeMillis();
        String capId = "cap_" + (now % 1000000L);
        String fname = buildCaptureFilename(pkg.isEmpty() ? iface : pkg, now);
        String pcapPath = CAPTURES_DIR + "/" + fname;
        String tdCmd = buildTcpdumpCommand(bin, iface, maxPackets, snaplen, pcapPath, effFilter);

        // 后台启动 tcpdump 并附带 watchdog（超时自动 SIGINT 收尾，防孤儿进程）
        String pidFile = activePidFile(ctx);
        String sh = "mkdir -p " + SuExec.shQuote(CAPTURES_DIR) + " " + SuExec.shQuote(new File(pidFile).getParent()) + "; "
                + "rm -f " + SuExec.shQuote(pidFile) + "; "
                + "nohup sh -c " + SuExec.shQuote(
                tdCmd + " >/dev/null 2>" + SuExec.shQuote(pcapPath + ".err") + " & "
                        + "TPID=$!; echo $TPID > " + SuExec.shQuote(pidFile) + "; "
                        + "(sleep " + maxDurSec + "; C=$(tr \"\\0\" \" \" < /proc/$TPID/cmdline 2>/dev/null); case \"$C\" in *tcpdump*) kill -INT $TPID 2>/dev/null || true;; esac) >/dev/null 2>&1 & "
                        + "wait $TPID 2>/dev/null || true")
                + " >/dev/null 2>&1 & "
                + "sleep 0.35; cat " + SuExec.shQuote(pidFile) + " 2>/dev/null || echo NO_PID";

        SuExec.Result r = runShell(ctx, sh, 8000L, 4096);
        String pidStr = r.output == null ? "" : r.output.trim();
        boolean started = pidStr.matches("\\d+");
        synchronized (BG_LOCK) {
            if (started) {
                sActiveId = capId;
                sActivePcap = pcapPath;
                sActiveIface = iface;
                sActiveFilter = effFilter;
                sActivePkg = pkg;
                sActiveStartedAt = now;
                sActiveMaxDuration = maxDurSec;
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", started);
        out.put("action", "start");
        out.put("capture_id", capId);
        out.put("pid", pidStr);
        out.put("iface", iface);
        out.put("filter", bpfFilter);
        if (!effFilter.equals(bpfFilter)) out.put("effective_filter", effFilter);
        out.put("pcap_path", pcapPath);
        out.put("max_duration_sec", maxDurSec);
        out.put("max_packets", maxPackets);
        out.put("note", started
                ? "后台抓包已启动，现在可触发目标操作或请求，结束后调用 net_capture(action=\"stop\") 获取结构化摘要"
                : ("后台抓包启动失败：" + pidStr));
        return out.toString();
    }

    private static String stopBackgroundCapture(Context ctx, boolean fullPayload) throws Exception {
        String pcapPath;
        String capId;
        String iface;
        String filter;
        long startedAt;
        synchronized (BG_LOCK) {
            capId = sActiveId;
            pcapPath = sActivePcap;
            iface = sActiveIface;
            filter = sActiveFilter;
            startedAt = sActiveStartedAt;
            sActiveId = "";
            sActivePcap = "";
            sActiveIface = "";
            sActiveFilter = "";
            sActivePkg = "";
            sActiveStartedAt = 0L;
            sActiveMaxDuration = 0;
        }
        if (!rootAllowed(ctx)) return rootRequiredJson("stop");
        if (ctx != null) {
            try { runShell(ctx, killActiveTcpdumpCmd(activePidFile(ctx)), 6000L, 4096); } catch (Throwable ignore) { }
        }

        if (pcapPath == null || pcapPath.isEmpty()) {
            return "{\"ok\":true,\"action\":\"stop\",\"was_running\":false,\"note\":\"当前没有运行中的后台抓包\"}";
        }
        String bin = findTcpdumpBin(ctx);
        JSONObject summary = analyzePcapFile(ctx, bin, pcapPath, "", 100, fullPayload);
        summary.put("action", "stop");
        summary.put("capture_id", capId);
        summary.put("iface", iface);
        summary.put("filter", filter);
        summary.put("duration_ms", startedAt > 0 ? Math.max(0L, System.currentTimeMillis() - startedAt) : 0L);
        return summary.toString();
    }

    private static String statusJson(Context ctx) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("action", "status");
        String bin = findTcpdumpBin(ctx);
        out.put("tcpdump_available", !bin.isEmpty());
        out.put("tcpdump_bin", bin);
        out.put("root_allowed", rootAllowed(ctx));

        boolean running = false;
        String capId, pcap, iface, filter;
        long startedAt;
        synchronized (BG_LOCK) {
            capId = sActiveId;
            pcap = sActivePcap;
            iface = sActiveIface;
            filter = sActiveFilter;
            startedAt = sActiveStartedAt;
        }
        if (!capId.isEmpty() && ctx != null && rootAllowed(ctx)) {
            String pf = activePidFile(ctx);
            String sh = validatedTcpdumpPidSnippet(pf)
                    + "if [ -n \"$TPID\" ]; then kill -0 $TPID 2>/dev/null && echo ALIVE || echo DEAD; else echo DEAD; fi";
            SuExec.Result chk = runShell(ctx, sh, 4000L, 1024);
            running = chk.output != null && chk.output.contains("ALIVE");
        }
        out.put("running", running);
        if (running) {
            out.put("capture_id", capId);
            out.put("pcap_path", pcap);
            out.put("iface", iface);
            out.put("filter", filter);
            out.put("elapsed_sec", Math.max(0L, (System.currentTimeMillis() - startedAt) / 1000L));
        }

        // 列出最近的 pcap 文件
        JSONArray files = new JSONArray();
        File dir = new File(CAPTURES_DIR);
        if (dir.isDirectory()) {
            File[] list = dir.listFiles();
            if (list != null) {
                Arrays.sort(list, new Comparator<File>() {
                    @Override public int compare(File a, File b) {
                        return Long.compare(b.lastModified(), a.lastModified());
                    }
                });
                int n = 0;
                for (File f : list) {
                    if (!f.isFile() || !f.getName().endsWith(".pcap")) continue;
                    JSONObject fi = new JSONObject();
                    fi.put("name", f.getName());
                    fi.put("path", f.getAbsolutePath());
                    fi.put("bytes", f.length());
                    files.put(fi);
                    if (++n >= 20) break;
                }
            }
        }
        out.put("captures_dir", CAPTURES_DIR);
        out.put("recent_pcaps", files);
        return out.toString();
    }

    private static String inspectCapture(Context ctx, String file, String filter, String grep, int limit, boolean fullPayload) throws Exception {
        if ("amoo_net".equalsIgnoreCase(file) || "net_probe".equalsIgnoreCase(file)
                || file.endsWith("amoo_net.log")) {
            return inspectAmooNetLog(ctx, grep, limit);
        }
        if (!rootAllowed(ctx)) return rootRequiredJson("inspect");
        String target = file;
        if (target.isEmpty()) {
            // 默认选最新一份 pcap
            File dir = new File(CAPTURES_DIR);
            File latest = null;
            if (dir.isDirectory()) {
                File[] list = dir.listFiles();
                if (list != null) {
                    for (File f : list) {
                        if (f.isFile() && f.getName().endsWith(".pcap")) {
                            if (latest == null || f.lastModified() > latest.lastModified()) latest = f;
                        }
                    }
                }
            }
            if (latest == null) {
                return "{\"ok\":false,\"error\":\"captures 目录中暂无 pcap 文件，可先调用 net_capture(action=\\\"capture\\\") 抓包，或传 file=\\\"amoo_net\\\" 查看 NetProbe 日志\"}";
            }
            target = latest.getAbsolutePath();
        } else if (!target.startsWith("/")) {
            target = CAPTURES_DIR + "/" + target;
        }
        String resolved = FsTools.resolvePath(target);
        if (resolved == null || !FsTools.isInsideUserStorage(resolved)) {
            return "{\"ok\":false,\"error\":\"仅允许读取 /storage/emulated/0 内的 pcap 文件\"}";
        }
        String bin = findTcpdumpBin(ctx);
        if (bin.isEmpty()) {
            return "{\"ok\":false,\"tcpdump_missing\":true,\"error\":\"未找到 tcpdump，无法离线解析 pcap\"}";
        }
        String bpf = sanitizeBpfFilter(filter);
        if (bpf == null) return "{\"ok\":false,\"error\":\"非法 BPF 过滤表达式\"}";
        JSONObject summary = analyzePcapFile(ctx, bin, resolved, bpf, limit, fullPayload);
        summary.put("action", "inspect");
        return summary.toString();
    }

    private static String inspectAmooNetLog(Context ctx, String grep, int limit) throws Exception {
        int cap = Math.max(10, Math.min(limit, 300));
        String cmd;
        if (grep != null && !grep.trim().isEmpty()) {
            cmd = "if [ -f " + SuExec.shQuote(AMOO_NET_LOG) + " ]; then "
                    + "grep -iF -- " + SuExec.shQuote(grep.trim()) + " " + SuExec.shQuote(AMOO_NET_LOG)
                    + " | tail -n " + cap + "; else echo NO_AMOO_NET_LOG; fi";
        } else {
            cmd = "if [ -f " + SuExec.shQuote(AMOO_NET_LOG) + " ]; then "
                    + "tail -n " + cap + " " + SuExec.shQuote(AMOO_NET_LOG)
                    + "; else echo NO_AMOO_NET_LOG; fi";
        }
        SuExec.Result r = runShell(ctx, cmd, 8000L, 128 * 1024);
        String txt = r.output == null ? "" : r.output.trim();
        if ("NO_AMOO_NET_LOG".equals(txt)) {
            return "{\"ok\":false,\"action\":\"inspect\",\"source\":\"amoo_net.log\",\"error\":\"未找到 amoo_net.log（请在 Amoo LSP 设置中开启「网络取证探针」并重启 Amoo 后再试）\"}";
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("action", "inspect");
        out.put("source", AMOO_NET_LOG);
        out.put("grep", grep == null ? "" : grep.trim());
        out.put("text", AuditStore.redactSecrets(txt));
        return out.toString();
    }

    private static String inspectConnections(Context ctx, String pkgInput, String grep) throws Exception {
        String pkg = resolvePackageName(ctx, pkgInput);
        int uid = resolvePackageUid(ctx, pkg);
        StringBuilder sh = new StringBuilder();
        sh.append("echo '=== INTERFACES ==='; ip -brief addr 2>/dev/null || ifconfig 2>/dev/null | head -n 40; ");
        sh.append("echo '=== ROUTES ==='; ip route 2>/dev/null | head -n 20; ");
        sh.append("echo '=== SOCKETS ==='; ");
        if (uid > 0) {
            sh.append("(ss -tunape 2>/dev/null | grep -E 'uid:").append(uid).append("\\b|State' | head -n 80) || ");
            sh.append("(netstat -tunap 2>/dev/null | head -n 80)");
        } else if (grep != null && !grep.trim().isEmpty()) {
            sh.append("(ss -tunap 2>/dev/null || netstat -tunap 2>/dev/null) | grep -iF -- ")
                    .append(SuExec.shQuote(grep.trim())).append(" | head -n 80");
        } else {
            sh.append("(ss -tunap 2>/dev/null || netstat -tunap 2>/dev/null) | head -n 80");
        }
        SuExec.Result r = rootAllowed(ctx) ? SuExec.runPrivileged(sh.toString(), 10000L, 64 * 1024)
                : SuExec.runUnprivileged(sh.toString(), 10000L, 64 * 1024);
        JSONObject out = new JSONObject();
        out.put("ok", !r.timedOut);
        out.put("action", "connections");
        out.put("privilege", rootAllowed(ctx) ? "root" : "non-root");
        if (!pkg.isEmpty()) {
            out.put("package", pkg);
            out.put("uid", uid);
        }
        out.put("output", r.output == null ? "" : r.output.trim());
        return out.toString();
    }

    private static JSONObject analyzePcapFile(Context ctx, String tcpdumpBin, String pcapPath, String extraFilter,
                                              int sampleLimit, boolean fullPayload) throws Exception {
        File pf = new File(pcapPath);
        long bytes = pf.isFile() ? pf.length() : 0L;
        String qp = SuExec.shQuote(pcapPath);
        String qb = SuExec.shQuote(tcpdumpBin);
        String fltArg = (extraFilter != null && !extraFilter.isEmpty()) ? (" -- " + SuExec.shQuote(extraFilter)) : "";

        // 3-section single-shell pass:
        // 1) All packet headers via -q (no truncation of a 20-30s capture to 1.4s!)
        // 2) Full DNS query names via 'udp port 53' without -q
        // 3) Plaintext HTTP request/Host lines only on common HTTP ports (no Cookie/Authorization!)
        StringBuilder readCmd = new StringBuilder();
        readCmd.append(qb).append(" -r ").append(qp).append(" -nn -tt -q").append(fltArg)
                .append(" 2>/dev/null | head -n 2000; ");
        readCmd.append("echo '__AMOO_DNS__'; ");
        readCmd.append(qb).append(" -r ").append(qp).append(" -nn -tt 'udp port 53' 2>/dev/null | head -n 160; ");
        if (fullPayload) {
            readCmd.append("echo '__AMOO_HTTP__'; ");
            readCmd.append(qb).append(" -r ").append(qp)
                    .append(" -nn -tt -A 'tcp port 80 or tcp port 8080 or tcp port 8000' 2>/dev/null")
                    .append(" | grep -E '^(GET |POST |PUT |DELETE |PATCH |Host: |HTTP/1\\.|Content-Type: )'")
                    .append(" | head -n 120");
        }
        SuExec.Result rr = runShell(ctx, readCmd.toString(), 12000L, 256 * 1024);

        // 也检查捕获期 stderr（若 0 包且有语法错误可精准反馈给模型）
        String capErr = "";
        try {
            File ef = new File(pcapPath + ".err");
            if (ef.isFile() && ef.length() > 0 && ef.length() < 8192) {
                SuExec.Result er = runShell(ctx, "cat " + SuExec.shQuote(pcapPath + ".err"), 3000L, 4096);
                capErr = er.output == null ? "" : er.output.trim();
            }
        } catch (Throwable ignore) { }

        String rawAll = rr.output == null ? "" : rr.output;
        String summaryRaw = rawAll;
        String dnsRaw = "";
        String httpRaw = "";
        int dnsIdx = rawAll.indexOf("__AMOO_DNS__");
        if (dnsIdx >= 0) {
            summaryRaw = rawAll.substring(0, dnsIdx);
            String rest = rawAll.substring(dnsIdx + "__AMOO_DNS__".length());
            int httpIdx = rest.indexOf("__AMOO_HTTP__");
            if (httpIdx >= 0) {
                dnsRaw = rest.substring(0, httpIdx);
                httpRaw = rest.substring(httpIdx + "__AMOO_HTTP__".length());
            } else {
                dnsRaw = rest;
            }
        }

        JSONObject parsed = parseTcpdumpSummary(summaryRaw, dnsRaw, httpRaw, sampleLimit, fullPayload);
        parsed.put("pcap_path", pcapPath);
        parsed.put("pcap_bytes", bytes);
        JSONObject protos = parsed.optJSONObject("protocols");
        int tlsCount = protos != null ? protos.optInt("TLS/443", 0) : 0;
        JSONArray httpArr = parsed.optJSONArray("http_requests");
        int httpCount = httpArr != null ? httpArr.length() : 0;
        if (tlsCount > 0 && httpCount == 0) {
            parsed.put("tls_encrypted", true);
            parsed.put("tls_hint", "主要业务流量为 HTTPS/TLS 443 加密（被动 tcpdump 可提取 DNS 域名与端点，但无法读取加密正文；若需获取课程表/页面数据，请直接切至 vs_open/vs_tap/vs_see 读取页面或查知识库 skills/，勿重复盲抓）。");
        }
        if (!capErr.isEmpty() && parsed.optInt("total_packets", 0) == 0) {
            parsed.put("tcpdump_stderr", capErr);
            if (bytes == 0L || capErr.contains("CANNOT LINK") || capErr.contains("syntax error")
                    || capErr.contains("Permission denied") || capErr.contains("not found")) {
                parsed.put("ok", false);
                parsed.put("error", capErr);
            }
        }
        return parsed;
    }

    /**
     * 纯 Java 结构化解析 tcpdump 文本输出（零 Android 依赖，供真机与 V03CoreHarness 共用）：
     * 提取包总数、协议分布、Top 通信端点、DNS 查询域名、明文 HTTP 请求/Host 及精选样本行。
     */
    static JSONObject parseTcpdumpSummary(String rawText, int maxSamples, boolean includePayloadSnippet) {
        return parseTcpdumpSummary(rawText, "", rawText, maxSamples, includePayloadSnippet);
    }

    static JSONObject parseTcpdumpSummary(String summaryText, String dnsText, String httpText,
                                          int maxSamples, boolean includePayloadSnippet) {
        JSONObject out = new JSONObject();
        try {
            int totalPackets = 0;
            Map<String, Integer> protoCounts = new LinkedHashMap<String, Integer>();
            Map<String, Integer> endpointCounts = new HashMap<String, Integer>();
            Set<String> dnsDomains = new LinkedHashSet<String>();
            Set<String> httpReqs = new LinkedHashSet<String>();
            JSONArray samples = new JSONArray();
            int sampleCap = Math.max(10, Math.min(maxSamples > 0 ? maxSamples : 60, 200));

            // 1. 提取 DNS 域名（来自专用 udp port 53 段落，不重复计入 totalPackets）
            if (dnsText != null && !dnsText.isEmpty()) {
                for (String rawLn : dnsText.split("\n")) {
                    Matcher md = PAT_DNS_Q.matcher(rawLn);
                    if (md.find() && dnsDomains.size() < 60) {
                        String dom = md.group(1);
                        if (dom != null && dom.contains(".")) dnsDomains.add(dom);
                    }
                }
            }

            // 2. 提取明文 HTTP Host / 请求行（来自专用 HTTP 端口 -A 段落）
            if (includePayloadSnippet && httpText != null && !httpText.isEmpty()) {
                String lastHost = "";
                for (String rawLn : httpText.split("\n")) {
                    String ln = rawLn.replace('\r', ' ').trim();
                    if (ln.isEmpty()) continue;
                    Matcher mh = PAT_HTTP_HOST.matcher(ln);
                    if (mh.find()) lastHost = mh.group(1).trim();
                    Matcher mr = PAT_HTTP_LINE.matcher(ln);
                    if (mr.find() && httpReqs.size() < 40) {
                        String req = mr.group(1) + " " + mr.group(2);
                        if (!lastHost.isEmpty()) req = lastHost + " " + req;
                        httpReqs.add(req);
                    }
                }
            }

            String[] lines = summaryText == null ? new String[0] : summaryText.split("\n");
            for (int i = 0; i < lines.length; i++) {
                String ln = lines[i].replace('\r', ' ').trim();
                if (ln.isEmpty()) continue;

                // tcpdump -tt 包头行以 Unix 时间戳开头（如 1734812345.123456 ...）
                if (!Character.isDigit(ln.charAt(0)) || !ln.contains(" > ")) {
                    continue;
                }
                totalPackets++;
                if (samples.length() < sampleCap) {
                    samples.put(ln.length() > 240 ? ln.substring(0, 240) + "…" : ln);
                }

                // 协议归类
                String proto = classifyPacketProto(ln);
                inc(protoCounts, proto);

                // DNS 域名提取
                Matcher md = PAT_DNS_Q.matcher(ln);
                if (md.find() && dnsDomains.size() < 60) {
                    String dom = md.group(1);
                    if (dom != null && dom.contains(".")) dnsDomains.add(dom);
                }

                // 统计通信端点
                Matcher mp = PAT_IP_PORT.matcher(ln);
                if (mp.find()) {
                    String dst = mp.group(3) + ":" + mp.group(4);
                    String src = mp.group(1) + ":" + mp.group(2);
                    int sp = parsePort(mp.group(2));
                    int dp = parsePort(mp.group(4));
                    // 优先统计服务端端口（<= 10000 或常见服务端口）
                    String key = (dp <= sp) ? dst : src;
                    inc(endpointCounts, key);
                }
            }

            // 按包数降序输出 Top 15 端点
            List<Map.Entry<String, Integer>> eps = new ArrayList<Map.Entry<String, Integer>>(endpointCounts.entrySet());
            Collections.sort(eps, new Comparator<Map.Entry<String, Integer>>() {
                @Override public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                    return Integer.compare(b.getValue().intValue(), a.getValue().intValue());
                }
            });
            JSONArray topArr = new JSONArray();
            for (int i = 0; i < Math.min(15, eps.size()); i++) {
                JSONObject e = new JSONObject();
                e.put("endpoint", eps.get(i).getKey());
                e.put("packets", eps.get(i).getValue().intValue());
                topArr.put(e);
            }

            JSONObject protosObj = new JSONObject();
            for (Map.Entry<String, Integer> pe : protoCounts.entrySet()) {
                protosObj.put(pe.getKey(), pe.getValue().intValue());
            }

            JSONArray dnsArr = new JSONArray();
            for (String d : dnsDomains) dnsArr.put(d);

            JSONArray httpArr = new JSONArray();
            for (String h : httpReqs) httpArr.put(AuditStore.redactSecrets(h));

            out.put("ok", true);
            out.put("total_packets", totalPackets);
            out.put("protocols", protosObj);
            out.put("top_endpoints", topArr);
            out.put("dns_queries", dnsArr);
            if (httpArr.length() > 0) out.put("http_requests", httpArr);
            out.put("sample_lines", samples);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t));
            } catch (Throwable ignore) { }
        }
        return out;
    }

    private static String classifyPacketProto(String ln) {
        String low = ln.toLowerCase(Locale.US);
        if (low.contains(".53:") || low.contains(".53 ") || low.contains(" domain") || PAT_DNS_Q.matcher(ln).find()) return "DNS";
        if (low.contains(".443:") || low.contains(".443 ")) {
            return low.contains("udp") ? "QUIC/443" : "TLS/443";
        }
        if (low.contains(".80:") || low.contains(".80 ")) return "HTTP/80";
        if (low.contains("icmp")) return "ICMP";
        if (low.contains("udp")) return "UDP";
        if (low.contains("tcp")) return "TCP";
        if (low.contains("arp")) return "ARP";
        return "OTHER";
    }

    private static void inc(Map<String, Integer> map, String k) {
        Integer old = map.get(k);
        map.put(k, Integer.valueOf(old == null ? 1 : (old.intValue() + 1)));
    }

    private static int parsePort(String s) {
        try { return Integer.parseInt(s); } catch (Throwable ignore) { return 65535; }
    }

    private static String resolvePackageName(Context ctx, String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String s = raw.trim();
        if (s.indexOf('.') > 0 && PAT_PKG.matcher(s).matches()) return s;
        if (ctx == null) return "";
        try {
            PackageManager pm = ctx.getPackageManager();
            List<ResolveInfo> ris = pm.queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
            if (ris != null) {
                for (ResolveInfo ri : ris) {
                    if (ri.activityInfo == null) continue;
                    CharSequence n = ri.loadLabel(pm);
                    if (n != null && n.toString().trim().equalsIgnoreCase(s)) return ri.activityInfo.packageName;
                }
                for (ResolveInfo ri : ris) {
                    if (ri.activityInfo == null) continue;
                    CharSequence n = ri.loadLabel(pm);
                    if (n != null && n.toString().trim().contains(s)) return ri.activityInfo.packageName;
                }
            }
        } catch (Throwable ignore) { }
        return "";
    }

    private static int resolvePackageUid(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return -1;
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            return ai != null ? ai.uid : -1;
        } catch (Throwable ignore) {
            return -1;
        }
    }

    private static int optInt(JSONObject o, String key, int def, int min, int max) {
        if (o == null || !o.has(key) || o.isNull(key)) return def;
        try {
            int v = Integer.parseInt(String.valueOf(o.opt(key)).trim());
            return Math.max(min, Math.min(v, max));
        } catch (Throwable ignore) {
            return def;
        }
    }

    private static boolean optBool(JSONObject o, String key, boolean def) {
        if (o == null || !o.has(key) || o.isNull(key)) return def;
        String v = String.valueOf(o.opt(key)).trim();
        if ("true".equalsIgnoreCase(v) || "1".equals(v)) return true;
        if ("false".equalsIgnoreCase(v) || "0".equals(v)) return false;
        return def;
    }
}
