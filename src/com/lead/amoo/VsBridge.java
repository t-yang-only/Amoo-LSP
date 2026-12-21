package com.lead.amoo;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Amoo-side conduit: ask the module (content provider) where the root helper is, then talk to it.
 * Runs inside Amoo's process, so it must not touch the helper directly.
 */
final class VsBridge {
    private static final String TAG = "AmooVsBridge";

    static final class Endpoint {
        int port;
        String token;
        boolean running;
    }

    static Endpoint endpoint(Context ctx) {
        Endpoint e = new Endpoint();
        try {
            Bundle b = ctx.getContentResolver().call(Uri.parse(Store.URI), "vs", null, null);
            if (b != null) {
                e.port = b.getInt("port", 0);
                e.token = b.getString("token", "");
                e.running = b.getBoolean("running", false);
            }
        } catch (Throwable t) {
            Log.w(TAG, "provider vs failed: " + t);
        }
        return e;
    }

    static String get(Context ctx, String path) {
        Endpoint e = endpoint(ctx);
        if (e.port <= 0) return "{\"ok\":false,\"error\":\"no endpoint\"}";
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + e.port + path).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(8000);
            c.setRequestProperty("X-Amoo-Vs", e.token);
            InputStream in = c.getInputStream();
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
            in.close();
            return sb.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + String.valueOf(t).replace("\"", "'") + "\"}";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static String post(Context ctx, String path, String jsonBody) {
        Endpoint e = endpoint(ctx);
        if (e.port <= 0) return "{\"ok\":false,\"error\":\"no endpoint\"}";
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + e.port + path).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(5000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("X-Amoo-Vs", e.token);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bytes = (jsonBody == null ? "{}" : jsonBody).getBytes("UTF-8");
            java.io.OutputStream os = c.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();
            InputStream in = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "{\"ok\":true}";
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
            in.close();
            return sb.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + String.valueOf(t).replace("\"", "'") + "\"}";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static void postAsync(final Context ctx, final String path, final String jsonBody) {
        if (ctx == null) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try { post(ctx, path, jsonBody); } catch (Throwable ignore) { }
            }
        }, "amoo-vs-post");
        t.setDaemon(true);
        t.start();
    }

    /** 确保存活：通过 ConfigProvider 触发本机控制面静默自启（已在线时 <3ms 返回）。 */
    static boolean ensureReady(Context ctx) {
        if (ctx == null) return false;
        Endpoint e = endpoint(ctx);
        return e.running && e.port > 0;
    }

    /** One-shot probe at Amoo start: proves Amoo -> provider -> root helper. */
    static void probe(Context ctx) {
        Endpoint e = endpoint(ctx);
        Log.i(TAG, "endpoint port=" + e.port + " running=" + e.running + " tokenLen=" + (e.token == null ? 0 : e.token.length()));
        if (e.running) Log.i(TAG, "ping=" + get(ctx, "/vs/ping"));
    }

    /** Debug autotest (pref vs_autotest): create -> launch -> see -> close, all from Amoo's process. */
    static void autotest(Context ctx) {
        Log.i(TAG, "autotest create=" + get(ctx, "/vs/create"));
        Log.i(TAG, "autotest launch=" + get(ctx, "/vs/launch?pkg=com.android.settings"));
        try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
        Log.i(TAG, "autotest see=" + get(ctx, "/vs/see"));
        Log.i(TAG, "autotest close=" + get(ctx, "/vs/close"));
    }
}
