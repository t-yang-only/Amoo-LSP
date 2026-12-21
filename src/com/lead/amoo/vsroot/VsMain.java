package com.lead.amoo.vsroot;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;

/** Root helper: runs the virtual screen in a root app_process (immune to app freeze). */
public final class VsMain {
    static VirtualDisplay vd;
    static ImageReader reader;
    static int displayId = -1, width = 0, height = 0, dpi = 0, port = 9100;
    static String token = "";
    static volatile Bitmap latest;
    static volatile long lastRequest = System.currentTimeMillis();
    static long idleMs = 120000L;
    static Context appCtx;
    static String markPath;

    public static void main(String[] args) {
        try {
            for (int i = 0; i < args.length; i++) {
                if ("--port".equals(args[i]) && i + 1 < args.length) port = Integer.parseInt(args[++i]);
                if ("--token".equals(args[i]) && i + 1 < args.length) token = args[++i];
                if ("--idle".equals(args[i]) && i + 1 < args.length) idleMs = Long.parseLong(args[++i]);
                if ("--mark".equals(args[i]) && i + 1 < args.length) markPath = args[++i];
            }
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override public void uncaughtException(Thread t, Throwable e) {
                    System.err.println("VsMain uncaught in " + t.getName() + ": " + e);
                    e.printStackTrace();
                }
            });
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
            final Context ctx = systemContext();
            appCtx = ctx;
            Thread wd = new Thread(new Runnable() { @Override public void run() {
                while (true) {
                    try { Thread.sleep(10000L); } catch (InterruptedException ignored) { }
                    if (System.currentTimeMillis() - lastRequest > idleMs) {
                        System.out.println("amoo-vs-root idle exit after " + idleMs + "ms");
                        close();
                        if (markPath != null) try { new java.io.File(markPath).delete(); } catch (Throwable ignore) { }
                        System.exit(0);
                    }
                }
            } }, "vs-idle");
            wd.setDaemon(true);
            wd.start();
            new Thread(new Runnable() { @Override public void run() {
                try { serve(ctx); } catch (Throwable t) { System.err.println("serve: " + t); }
            } }).start();
            Looper.loop();
        } catch (Throwable t) {
            System.err.println("VsMain fatal: " + t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    static Context systemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        return (Context) at.getMethod("getSystemContext").invoke(thread);
    }

    static int shortEdge(int v) {
        int x = v > 0 ? v : 1008;
        int units = Math.round(x / 144f);
        if (units < 1) units = 1;
        if (units > 10) units = 10;
        return units * 144;
    }

    static String create(Context ctx, int w, int h, int d) {
        int se = shortEdge(Math.min(w > 0 ? w : (h > 0 ? h : 0), h > 0 ? h : (w > 0 ? w : 0)));
        boolean landscape = w > 0 && h > 0 && w > h;
        int nw = landscape ? (int) (se * 16f / 9f) : se;
        int nh = landscape ? se : (int) (se * 16f / 9f);
        int nd = d > 0 ? d : 320;
        if (displayId >= 0) close();
        try {
            reader = ImageReader.newInstance(nw, nh, PixelFormat.RGBA_8888, 3);
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override public void onImageAvailable(ImageReader r) {
                    Image img = null;
                    try {
                        img = r.acquireLatestImage();
                        if (img == null) return;
                        Image.Plane p = img.getPlanes()[0];
                        int w2 = img.getWidth(), h2 = img.getHeight();
                        int pixelStride = p.getPixelStride(), rowStride = p.getRowStride();
                        int rowPadding = rowStride - pixelStride * w2;
                        Bitmap padded = Bitmap.createBitmap(w2 + rowPadding / pixelStride, h2, Bitmap.Config.ARGB_8888);
                        padded.copyPixelsFromBuffer(p.getBuffer());
                        Bitmap bmp = (rowPadding == 0) ? padded : Bitmap.createBitmap(padded, 0, 0, w2, h2);
                        if (bmp != padded) padded.recycle();
                        Bitmap old = latest; latest = bmp;
                        if (old != null) old.recycle();
                    } catch (Throwable t) {
                        System.err.println("frame: " + t);
                    } finally { if (img != null) img.close(); }
                }
            }, new Handler(Looper.getMainLooper()));
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
            vd = dm.createVirtualDisplay("amoo-vs-root", nw, nh, nd, reader.getSurface(), flags);
            displayId = vd.getDisplay().getDisplayId();
            width = nw; height = nh; dpi = nd;
            return "{\"ok\":true,\"displayId\":" + displayId + ",\"width\":" + nw + ",\"height\":" + nh + "}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + esc(String.valueOf(t)) + "\"}";
        }
    }

    static String run(String cmd) {
        try {
            Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String l; while ((l = r.readLine()) != null) sb.append(l).append('\n');
            p.waitFor();
            return sb.toString().trim();
        } catch (Throwable t) { return String.valueOf(t); }
    }

    static String launch(String pkg) {
        if (displayId < 0) return "{\"ok\":false,\"error\":\"no display\"}";
        String out = run("am start --display " + displayId + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " + pkg);
        return out.contains("Error") ? "{\"ok\":false,\"error\":\"" + esc(out) + "\"}" : "{\"ok\":true,\"out\":\"" + esc(out) + "\"}";
    }

    static String see() {
        if (displayId < 0) return "{\"ok\":false,\"error\":\"no display\"}";
        for (int i = 0; i < 50 && latest == null; i++) try { Thread.sleep(50); } catch (InterruptedException ignored) { }
        Bitmap b = latest;
        if (b == null) return "{\"ok\":false,\"error\":\"no frame\"}";
        try {
            String path = "/data/local/tmp/amoo-vs-root.png";
            FileOutputStream fos = new FileOutputStream(path);
            b.compress(Bitmap.CompressFormat.PNG, 100, fos);
            fos.close();
            return "{\"ok\":true,\"path\":\"" + path + "\",\"w\":" + b.getWidth() + ",\"h\":" + b.getHeight() + "}";
        } catch (Throwable t) { return "{\"ok\":false,\"error\":\"" + esc(String.valueOf(t)) + "\"}"; }
    }

    static String input(String action, String... args) {
        if (displayId < 0) return "{\"ok\":false,\"error\":\"no display\"}";
        StringBuilder sb = new StringBuilder("/system/bin/input -d ").append(displayId).append(' ').append(action);
        for (String a : args) sb.append(' ').append(a);
        String out = run(sb.toString());
        return out.contains("Error") || out.contains("Exception") ? "{\"ok\":false,\"error\":\"" + esc(out) + "\"}" : "{\"ok\":true}";
    }

    static String type(String text) {
        boolean ascii = true;
        for (int i = 0; i < text.length(); i++) { char c = text.charAt(i); if (c < 0x20 || c > 0x7e) { ascii = false; break; } }
        if (ascii) return input("text", "'" + text.replace(" ", "%s").replace("'", "'\\''") + "'");
        try {
            ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("amoo-vs-root", text));
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"clipboard: " + esc(String.valueOf(t)) + "\"}";
        }
        String r = input("keyevent", "279");
        if (r.contains("\"ok\":false")) return r;
        return "{\"ok\":true,\"via\":\"clipboard+paste\"}";
    }

    static void close() {
        try { if (vd != null) vd.release(); } catch (Throwable ignore) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignore) { }
        vd = null; reader = null; displayId = -1; width = height = dpi = 0;
        Bitmap b = latest; latest = null; if (b != null) b.recycle();
    }

    static String esc(String s) { return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " "); }

    static void serve(final Context ctx) throws Exception {
        ServerSocket ss = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
        System.out.println("amoo-vs-root listening " + port + " displayId=" + displayId);
        while (true) {
            final Socket s = ss.accept();
            new Thread(new Runnable() { @Override public void run() { handle(ctx, s); } }).start();
        }
    }

    static void handle(Context ctx, Socket s) {
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
            String line = r.readLine();
            Map<String, String> headers = new HashMap<String, String>();
            String hl;
            while ((hl = r.readLine()) != null && !hl.isEmpty()) {
                int i = hl.indexOf(':'); if (i > 0) headers.put(hl.substring(0, i).trim().toLowerCase(), hl.substring(i + 1).trim());
            }
            if (line == null) return;
            lastRequest = System.currentTimeMillis();
            String target = line.split(" ")[1];
            if (!token.isEmpty() && !token.equals(headers.get("x-amoo-vs"))) {
                respond(s, 403, "{\"ok\":false,\"error\":\"bad token\"}"); return;
            }
            String path = target, q = "";
            int qi = target.indexOf('?'); if (qi >= 0) { path = target.substring(0, qi); q = target.substring(qi + 1); }
            Map<String, String> p = parse(q);
            String out;
            if ("/vs/ping".equals(path)) out = "{\"ok\":true,\"build\":\"amoo-vs-root-0.1\"}";
            else if ("/vs/status".equals(path)) out = "{\"ok\":true,\"displayId\":" + displayId + ",\"w\":" + width + ",\"h\":" + height + "}";
            else if ("/vs/create".equals(path)) out = create(ctx, n(p, "w"), n(p, "h"), n(p, "d"));
            else if ("/vs/launch".equals(path)) out = launch(p.get("pkg"));
            else if ("/vs/see".equals(path)) out = see();
            else if ("/vs/tap".equals(path)) {
                if (p.get("fx") != null) out = input("tap", String.valueOf((int) (Float.parseFloat(p.get("fx")) * width)), String.valueOf((int) (Float.parseFloat(p.get("fy")) * height)));
                else out = input("tap", n(p, "x") + "", n(p, "y") + "");
            }
            else if ("/vs/swipe".equals(path)) {
                if (p.get("fx1") != null) out = input("swipe", String.valueOf((int) (Float.parseFloat(p.get("fx1")) * width)), String.valueOf((int) (Float.parseFloat(p.get("fy1")) * height)), String.valueOf((int) (Float.parseFloat(p.get("fx2")) * width)), String.valueOf((int) (Float.parseFloat(p.get("fy2")) * height)), p.get("dur") == null ? "300" : p.get("dur"));
                else out = input("swipe", n(p, "x1") + "", n(p, "y1") + "", n(p, "x2") + "", n(p, "y2") + "", p.get("dur") == null ? "300" : p.get("dur"));
            }
            else if ("/vs/key".equals(path)) out = input("keyevent", n(p, "keycode") + "");
            else if ("/vs/type".equals(path)) out = type(dec(p.get("text")));
            else if ("/vs/close".equals(path)) { close(); out = "{\"ok\":true}"; }
            else out = "{\"ok\":false,\"error\":\"unknown\"}";
            respond(s, 200, out);
        } catch (Throwable t) { try { respond(s, 500, "{\"ok\":false,\"error\":\"" + esc(t.toString()) + "\"}"); } catch (Throwable ignore) { } }
        finally { try { s.close(); } catch (Throwable ignore) { } }
    }

    static Map<String, String> parse(String q) {
        Map<String, String> m = new HashMap<String, String>();
        if (q == null || q.isEmpty()) return m;
        for (String kv : q.split("&")) { int i = kv.indexOf('='); if (i < 0) m.put(kv, ""); else m.put(kv.substring(0, i), kv.substring(i + 1)); }
        return m;
    }
    static int n(Map<String, String> p, String k) { try { return Integer.parseInt(p.get(k)); } catch (Throwable t) { return 0; } }
    static String dec(String s) { try { return URLDecoder.decode(s, "UTF-8"); } catch (Throwable t) { return s; } }
    static void respond(Socket s, int code, String body) throws Exception {
        OutputStream o = s.getOutputStream();
        byte[] b = body.getBytes("UTF-8");
        o.write(("HTTP/1.1 " + code + " OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        o.write(b); o.flush();
    }
}
