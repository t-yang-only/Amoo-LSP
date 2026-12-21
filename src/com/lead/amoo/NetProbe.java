package com.lead.amoo;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 网络取证探针（研究用，默认关闭；只有配置 net_probe=true 才安装 hook）。
 *
 * 挂点依据（docs/AMOO-方案-虚拟屏_安装_API.md F14/F17/F18）：
 *  - REST：io.ktor.client.engine.cio.CIOEngine#execute(HttpRequestData, Continuation)
 *  - WS 出站：io.ktor.websocket.RawWebSocketCommon#send(Frame, Continuation)
 *  - WS 入站：io.ktor.websocket.FrameParser#frame(ByteBuffer)（原始块，用 duplicate 读取不改位置）
 *
 * 落盘：<Amoo files 目录>/amoo_net.log（应用进程无权写 /data/local/tmp，取日志用 root cat）。
 */
final class NetProbe {

    private static final String TAG = "AmooProbe";
    private static final String FILE = "amoo_net.log";
    private static final long MAX_BYTES = 4L * 1024 * 1024;
    private static final int MAX_TEXT = 8192;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static volatile boolean sInstalled;
    private static File sFile;
    private static FileOutputStream sOut;

    private NetProbe() { }

    static synchronized void install(Context ctx, ClassLoader cl) {
        if (sInstalled) return;
        try {
            sFile = new File(ctx.getFilesDir(), FILE);
            sOut = new FileOutputStream(sFile, true);
        } catch (Throwable t) {
            HookBridge.log("probe open log", t);
            return;
        }
        sInstalled = true;
        hookRest(cl);
        hookWsFrames(cl);
        write("META", "probe installed");
    }

    // ---------------------------------------------------------------- hooks

    private static void hookRest(ClassLoader cl) {
        try {
            Class<?> engine = Class.forName("io.ktor.client.engine.cio.CIOEngine", false, cl);
            for (final Method m : engine.getDeclaredMethods()) {
                if (!"execute".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 2) continue;
                if (!ps[0].getName().toLowerCase().contains("httprequestdata")) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Object req = p.args[0];
                            write("REST>", describeRequest(req));
                        } catch (Throwable t) {
                            HookBridge.log("probe rest before", t);
                        }
                    }

                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object r = p.getResult();
                            if (r == null) return;
                            String cls = r.getClass().getName();
                            if (!cls.toLowerCase().contains("httpresponsedata")) return;
                            write("REST<", "status=" + statusOf(r));
                        } catch (Throwable t) {
                            HookBridge.log("probe rest after", t);
                        }
                    }
                });
                HookBridge.log("probe hooked CIOEngine#" + m.getName(), null);
                return;
            }
            HookBridge.log("probe: CIOEngine#execute not found", null);
        } catch (Throwable t) {
            HookBridge.log("probe hookRest", t);
        }
    }

    private static void hookWsFrames(ClassLoader cl) {
        try {
            Class<?> kt = Class.forName("io.ktor.websocket.RawWebSocketCommonKt", false, cl);
            for (final Method m : kt.getDeclaredMethods()) {
                if ("readFrame".equals(m.getName()) && m.getParameterTypes().length == 4) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                Object f = p.getResult();
                                if (f != null && f.getClass().getName().endsWith("Frame")) write("WS<", frameText(f));
                            } catch (Throwable t) {
                                HookBridge.log("probe readFrame", t);
                            }
                        }
                    });
                    HookBridge.log("probe hooked RawWebSocketCommonKt#readFrame", null);
                }
                if ("writeFrame".equals(m.getName()) && m.getParameterTypes().length == 4) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                if (p.args.length > 1) write("WS>", frameText(p.args[1]));
                            } catch (Throwable t) {
                                HookBridge.log("probe writeFrame", t);
                            }
                        }
                    });
                    HookBridge.log("probe hooked RawWebSocketCommonKt#writeFrame", null);
                }
            }
        } catch (Throwable t) {
            HookBridge.log("probe hookWsFrames", t);
        }
    }
    // ---------------------------------------------------------------- describe

    private static String describeRequest(Object req) {
        StringBuilder sb = new StringBuilder();
        try {
            Object url = call(req, "getUrl");
            Object method = call(url, "getMethod");
            sb.append(method).append(' ').append(url);
            Object body = call(req, "getBody");
            sb.append(" body=").append(bodyOf(body));
        } catch (Throwable t) {
            sb.append("describe-error:").append(t);
        }
        return sb.toString();
    }

    private static String bodyOf(Object body) {
        if (body == null) return "null";
        String cls = body.getClass().getName();
        if (cls.contains("ByteArrayContent")) {
            try {
                Object bytes = call(body, "bytes");
                if (bytes instanceof byte[]) return clip(new String((byte[]) bytes, UTF8));
            } catch (Throwable ignore) { }
        }
        if (cls.contains("TextContent")) {
            try {
                Object text = call(body, "getText");
                if (text instanceof String) return clip((String) text);
            } catch (Throwable ignore) { }
        }
        return "[" + cls + "]";
    }

    private static String frameText(Object frame) {
        if (frame == null) return "null";
        String cls = frame.getClass().getName();
        try {
            if (cls.contains("Text")) {
                Object t = call(frame, "getText");
                if (t instanceof String) return "TEXT " + clip((String) t);
            }
            if (cls.contains("Binary")) {
                Object d = call(frame, "getData");
                if (d instanceof byte[]) return "BIN " + clip(new String((byte[]) d, UTF8));
                Object b = call(frame, "getBuffer");
                if (b instanceof ByteBuffer) return "BIN " + preview((ByteBuffer) b);
            }
        } catch (Throwable ignore) { }
        return cls + " " + clip(String.valueOf(frame));
    }

    private static String statusOf(Object response) {
        try {
            Object st = call(response, "getStatus");
            Object v = call(st, "getValue");
            return String.valueOf(v);
        } catch (Throwable t) {
            return "status-error:" + t;
        }
    }

    private static Object call(Object target, String name) throws Exception {
        Method m = target.getClass().getMethod(name);
        m.setAccessible(true);
        return m.invoke(target);
    }

    private static Object safe(Object target, String name) {
        try {
            Object v = call(target, name);
            return String.valueOf(v);
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String preview(ByteBuffer bb) {
        try {
            ByteBuffer dup = bb.duplicate();
            byte[] b = new byte[dup.remaining()];
            dup.get(b);
            return clip(new String(b, UTF8));
        } catch (Throwable t) {
            return "buf-error";
        }
    }

    private static String clip(String s) {
        if (s == null) return "null";
        String one = s.replace('\r', ' ').replace('\n', ' ');
        return one.length() > MAX_TEXT ? one.substring(0, MAX_TEXT) + "…" : one;
    }

    // ---------------------------------------------------------------- write

    private static synchronized void write(String kind, String text) {
        try {
            if (sOut == null) return;
            if (sFile != null && sFile.length() > MAX_BYTES) {
                sOut.close();
                File old = new File(sFile.getParentFile(), FILE + ".1");
                if (old.exists()) old.delete();
                sFile.renameTo(old);
                sOut = new FileOutputStream(sFile, true);
            }
            String line = android.os.SystemClock.elapsedRealtime() + " " + kind + " " + text + "\n";
            sOut.write(line.getBytes(UTF8));
            sOut.flush();
        } catch (IOException ignore) { }
    }
}
