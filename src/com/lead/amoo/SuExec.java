package com.lead.amoo;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded-timeout root shell helper.
 * Prevents runaway/hung su subprocesses from wedging server threads or OOMing com.lead.amoo.
 */
final class SuExec {
    static final long DEFAULT_TIMEOUT_MS = 10000L;
    static final int DEFAULT_MAX_BYTES = 512 * 1024;
    private static final Object SHELL_LOCK = new Object();
    private static final AtomicLong SHELL_SEQ = new AtomicLong(1L);
    private static Process sShellProc = null;
    private static OutputStream sShellIn = null;
    private static BufferedReader sShellOut = null;

    private SuExec() { }

    static final class Result {
        final int code;
        final String output;
        final boolean timedOut;
        final boolean truncated;

        Result(int code, String output, boolean timedOut, boolean truncated) {
            this.code = code;
            this.output = output;
            this.timedOut = timedOut;
            this.truncated = truncated;
        }
    }

    static String shQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    static Result run(String cmd) throws Exception {
        return run(cmd, DEFAULT_TIMEOUT_MS, DEFAULT_MAX_BYTES);
    }

    static Result run(String cmd, long timeoutMs) throws Exception {
        return run(cmd, timeoutMs, DEFAULT_MAX_BYTES);
    }

    /** True when the command contains a real background "&" (not "&&", not redirections like 2>&1 or &>). */
    static boolean hasBackgroundAmpersand(String cmd) {
        if (cmd == null) return false;
        for (int i = 0; i < cmd.length(); i++) {
            char ch = cmd.charAt(i);
            if (ch != '&') continue;
            char prev = i > 0 ? cmd.charAt(i - 1) : ' ';
            char next = i + 1 < cmd.length() ? cmd.charAt(i + 1) : ' ';
            if (next == '&' || prev == '&') continue;       // && logical and
            if (prev == '>' || prev == '<' || next == '>') continue; // 2>&1, >&, &> redirection
            return true;
        }
        return false;
    }

    /** Commands that safely execute inside a reused root shell (no background daemons, exec, or exit). */
    static boolean isPersistentSafe(String cmd) {
        if (cmd == null) return false;
        String t = cmd.trim();
        if (t.isEmpty() || t.length() > 8000) return false;
        if (t.contains("nohup ") || t.contains("exec ") || hasBackgroundAmpersand(t)) return false;
        if (t.matches("(?s).*\\bexit\\b.*")) return false;
        return true;
    }

    private static void resetShellLocked() {
        try { if (sShellIn != null) sShellIn.close(); } catch (Throwable ignore) { }
        try { if (sShellOut != null) sShellOut.close(); } catch (Throwable ignore) { }
        try { if (sShellProc != null) sShellProc.destroyForcibly(); } catch (Throwable ignore) { }
        sShellIn = null;
        sShellOut = null;
        sShellProc = null;
    }

    private static boolean ensureShellLocked() {
        if (sShellProc != null) {
            try {
                sShellProc.exitValue();
                resetShellLocked(); // exited unexpectedly
            } catch (IllegalThreadStateException alive) {
                return true;
            }
        }
        try {
            ProcessBuilder pb = new ProcessBuilder("su").redirectErrorStream(true);
            Process p = pb.start();
            OutputStream os = p.getOutputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            String readyMarker = "__AMOO_SHELL_READY_" + SHELL_SEQ.getAndIncrement() + "__";
            os.write(("echo " + readyMarker + "\n").getBytes("UTF-8"));
            os.flush();
            long deadline = System.currentTimeMillis() + 3000L;
            String ln;
            while (System.currentTimeMillis() < deadline) {
                if (br.ready()) {
                    ln = br.readLine();
                    if (ln == null) break;
                    if (ln.contains(readyMarker)) {
                        sShellProc = p;
                        sShellIn = os;
                        sShellOut = br;
                        return true;
                    }
                } else {
                    try { Thread.sleep(10L); } catch (InterruptedException ie) { break; }
                }
            }
            try { os.close(); } catch (Throwable ignore) { }
            try { br.close(); } catch (Throwable ignore) { }
            p.destroyForcibly();
        } catch (Throwable ignore) { }
        return false;
    }

    private static Result runPersistentOrFallback(String cmd, long timeoutMs, int maxBytes) throws Exception {
        if (!isPersistentSafe(cmd) || timeoutMs > 20000L) {
            return runWithStdin(cmd, null, timeoutMs, maxBytes);
        }
        long limitMs = timeoutMs > 0L ? timeoutMs : DEFAULT_TIMEOUT_MS;
        int cap = maxBytes > 0 ? maxBytes : DEFAULT_MAX_BYTES;
        synchronized (SHELL_LOCK) {
            if (!ensureShellLocked()) {
                return runWithStdin(cmd, null, timeoutMs, maxBytes);
            }
            long seq = SHELL_SEQ.getAndIncrement();
            String marker = "__AMOO_DONE_" + seq + ":";
            try {
                String payload = cmd + "\n__amoo_rc=$?\necho \"" + marker + "${__amoo_rc}__\"\n";
                sShellIn.write(payload.getBytes("UTF-8"));
                sShellIn.flush();
                StringBuilder out = new StringBuilder();
                boolean trunc = false;
                long deadline = System.currentTimeMillis() + limitMs;
                while (System.currentTimeMillis() < deadline) {
                    if (!sShellOut.ready()) {
                        try {
                            sShellProc.exitValue();
                            resetShellLocked();
                            return runWithStdin(cmd, null, timeoutMs, maxBytes);
                        } catch (IllegalThreadStateException alive) {
                            try { Thread.sleep(6L); } catch (InterruptedException ie) {
                                resetShellLocked();
                                Thread.currentThread().interrupt();
                                throw ie;
                            }
                            continue;
                        }
                    }
                    String ln = sShellOut.readLine();
                    if (ln == null) {
                        resetShellLocked();
                        return runWithStdin(cmd, null, timeoutMs, maxBytes);
                    }
                    int mi = ln.indexOf(marker);
                    if (mi >= 0) {
                        if (mi > 0 && out.length() < cap) {
                            out.append(ln, 0, mi);
                        }
                        int end = ln.indexOf("__", mi + marker.length());
                        String rcStr = (end > mi) ? ln.substring(mi + marker.length(), end) : ln.substring(mi + marker.length());
                        int rc;
                        try { rc = Integer.parseInt(rcStr.trim()); } catch (Throwable ignore) { rc = -1; }
                        return new Result(rc, out.toString(), false, trunc);
                    }
                    if (out.length() < cap) {
                        int room = cap - out.length();
                        if (ln.length() + 1 <= room) {
                            out.append(ln).append('\n');
                        } else {
                            out.append(ln, 0, Math.max(0, room));
                            trunc = true;
                        }
                    } else {
                        trunc = true;
                    }
                }
                resetShellLocked();
                return new Result(-1, out.toString(), true, trunc);
            } catch (InterruptedException ie) {
                resetShellLocked();
                Thread.currentThread().interrupt();
                throw ie;
            } catch (Throwable t) {
                resetShellLocked();
                return runWithStdin(cmd, null, timeoutMs, maxBytes);
            }
        }
    }

    static Result run(String cmd, long timeoutMs, int maxBytes) throws Exception {
        return runPersistentOrFallback(cmd, timeoutMs, maxBytes);
    }

    /**
     * Execute a shell command strictly UNPRIVILEGED (no su, normal app UID & untrusted_app SELinux).
     * Used by FsTools.sysCmd so AI-driven commands can never obtain uid=0 root privileges.
     */
    static Result runUnprivileged(String cmd, long timeoutMs, int maxBytes) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("sh", "-c", cmd);
        File workDir = new File("/storage/emulated/0");
        if (workDir.isDirectory()) pb.directory(workDir);
        Map<String, String> env = pb.environment();
        env.put("PATH", "/system/bin:/vendor/bin");
        env.put("HOME", "/storage/emulated/0");
        env.put("TMPDIR", "/storage/emulated/0/tmp");
        pb.redirectErrorStream(true);
        return execBounded(pb, null, timeoutMs, maxBytes, "amoo-sh");
    }

    /**
     * Execute a privileged root shell command with Termux/KSU/Magisk toolchain PATH & LD_LIBRARY_PATH
     * inside the global mount namespace so bash/python3/curl/tcpdump/dumpsys/logcat work natively
     * without ever launching a visual Termux GUI window.
     */
    static Result runPrivileged(String cmd, long timeoutMs, int maxBytes) throws Exception {
        String wrapped = buildPrivilegedEnvPrefix() + "\n" + (cmd == null ? "" : cmd);
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-mm", "-c", wrapped).redirectErrorStream(true);
            Result r = execBounded(pb, null, timeoutMs, maxBytes, "amoo-su-priv");
            if (r.timedOut || r.code == 0 || (r.output != null && !r.output.contains("unknown option"))) {
                return r;
            }
        } catch (Throwable ignore) { }
        return run(wrapped, timeoutMs, maxBytes);
    }

    static String buildPrivilegedEnvPrefix() {
        return "export PATH=\"/data/data/com.termux/files/usr/bin:/data/data/com.termux/files/usr/bin/applets:"
                + "/data/adb/ksu/bin:/data/adb/magisk:/data/adb/ap/bin:"
                + "/system/bin:/system/xbin:/vendor/bin:/product/bin:$PATH\"; "
                + "if [ -d /data/data/com.termux/files/usr/lib ]; then "
                + "export PREFIX=\"/data/data/com.termux/files/usr\"; "
                + "fi; "
                + "unset LD_LIBRARY_PATH; "
                + "export HOME=\"/storage/emulated/0\"; "
                + "mkdir -p /storage/emulated/0/tmp /storage/emulated/0/LLM/captures 2>/dev/null; "
                + "export TMPDIR=\"/storage/emulated/0/tmp\"; "
                + "cd /storage/emulated/0 2>/dev/null || true;";
    }

    static Result runWithStdin(String cmd, final byte[] stdinBytes, long timeoutMs, final int maxBytes) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true);
        return execBounded(pb, stdinBytes, timeoutMs, maxBytes, "amoo-su");
    }

    /**
     * Execute a root shell command in the global init mount namespace (su -mm -c) so paths under
     * other apps' /data/data/<pkg> (hidden by Android AppDataIsolation) are accessible.
     */
    static Result runMountMaster(String cmd, long timeoutMs) throws Exception {
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-mm", "-c", cmd).redirectErrorStream(true);
            Result r = execBounded(pb, null, timeoutMs, DEFAULT_MAX_BYTES, "amoo-su-mm");
            if (!r.timedOut && r.code == 0) return r;
        } catch (Throwable ignore) { }
        return run("nsenter -t 1 -m -- sh -c " + shQuote(cmd), timeoutMs, DEFAULT_MAX_BYTES);
    }

    private static Result execBounded(ProcessBuilder pb, final byte[] stdinBytes, long timeoutMs, final int maxBytes, String threadPrefix) throws Exception {
        long limitMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        final int cap = maxBytes > 0 ? maxBytes : DEFAULT_MAX_BYTES;
        final Process p = pb.start();
        final ByteArrayOutputStream bo = new ByteArrayOutputStream();
        final boolean[] trunc = new boolean[]{false};

        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                InputStream in = p.getInputStream();
                byte[] buf = new byte[4096];
                int total = 0;
                try {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (total < cap) {
                            int take = Math.min(n, cap - total);
                            bo.write(buf, 0, take);
                            total += take;
                            if (take < n) trunc[0] = true;
                        } else {
                            trunc[0] = true;
                        }
                    }
                } catch (Throwable ignore) {
                } finally {
                    try { in.close(); } catch (Throwable ignore) { }
                }
            }
        }, threadPrefix + "-read");
        reader.setDaemon(true);
        reader.start();

        if (stdinBytes != null) {
            Thread writer = new Thread(new Runnable() {
                @Override public void run() {
                    OutputStream os = p.getOutputStream();
                    try {
                        os.write(stdinBytes);
                        os.flush();
                    } catch (Throwable ignore) {
                    } finally {
                        try { os.close(); } catch (Throwable ignore) { }
                    }
                }
            }, threadPrefix + "-write");
            writer.setDaemon(true);
            writer.start();
        } else {
            try { p.getOutputStream().close(); } catch (Throwable ignore) { }
        }

        boolean finished;
        try {
            finished = p.waitFor(limitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw ie;
        }
        if (!finished) {
            p.destroyForcibly();
            try { reader.join(500L); } catch (InterruptedException ignore) { }
            return new Result(-1, new String(bo.toByteArray(), "UTF-8"), true, trunc[0]);
        }
        try { reader.join(1500L); } catch (InterruptedException ignore) { }
        return new Result(p.exitValue(), new String(bo.toByteArray(), "UTF-8"), false, trunc[0]);
    }
}
