package com.lead.amoo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Bounded-timeout root shell helper.
 * Prevents runaway/hung su subprocesses from wedging server threads or OOMing com.lead.amoo.
 */
final class SuExec {
    static final long DEFAULT_TIMEOUT_MS = 10000L;
    static final int DEFAULT_MAX_BYTES = 512 * 1024;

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

    static Result run(String cmd, long timeoutMs, int maxBytes) throws Exception {
        return runWithStdin(cmd, null, timeoutMs, maxBytes);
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
