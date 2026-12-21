package com.lead.amoo;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 从已配置的第三方 API（base_url + api_key）拉取 /v1/models 列表。
 * 自动过滤图像/视频生成模型，仅保留对话模型；结果按进程缓存。
 */
final class ModelApi {
    private static final String TAG = "AmooModelApi";
    private static volatile List<String> sCache;
    private static volatile String sErr;
    private static volatile boolean sLoading;

    interface Done { void onDone(); }

    private ModelApi() { }

    static List<String> cached() { return sCache; }
    static void clear() { sCache = null; sErr = null; }
    static String error() { return sErr; }
    static boolean loading() { return sLoading; }

    /** 过滤生图/图像/视频模型，避免混入对话模型选择列表。 */
    static boolean isImageModel(String id, JSONObject cfg) {
        if (id == null) return true;
        String s = id.trim().toLowerCase(Locale.US);
        if (s.isEmpty()) return true;
        if (cfg != null) {
            String imgCfg = Store.str(cfg, Store.K_IMAGE_MODEL, "").trim().toLowerCase(Locale.US);
            if (!imgCfg.isEmpty() && s.equals(imgCfg)) return true;
        }
        return s.equals("image")
                || s.equals("images")
                || s.contains("image")
                || s.contains("imagen")
                || s.contains("dall-e")
                || s.contains("dalle")
                || s.contains("flux")
                || s.contains("midjourney")
                || s.startsWith("mj-")
                || s.startsWith("mj_")
                || s.contains("stable-diffusion")
                || s.startsWith("sdxl")
                || s.startsWith("sd-")
                || s.startsWith("sd3")
                || s.contains("seedream")
                || s.contains("cogview")
                || s.contains("wanx")
                || s.contains("kolors")
                || s.contains("ideogram")
                || s.contains("recraft")
                || s.contains("jimeng")
                || s.contains("playground-v");
    }

    static void load(final Context ctx, final Done done, final boolean force) {
        if (sLoading) return;
        if (!force && sCache != null) { if (done != null) done.onDone(); return; }
        sLoading = true;
        sErr = null;
        final JSONObject cfg = CfgClient.get(ctx);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String base = Store.str(cfg, Store.K_BASE_URL, "").trim();
                    String key = Store.str(cfg, Store.K_API_KEY, "").trim();
                    if (base.isEmpty()) { sErr = "未配置 Base URL"; return; }
                    String u = base.endsWith("/") ? base : base + "/";
                    if (u.endsWith("/v1/")) u = u + "models";
                    else if (u.endsWith("/v1")) u = u + "/models";
                    else u = u + "v1/models";
                    Log.i(TAG, "GET " + u);
                    HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(25000);
                    c.setUseCaches(false);
                    c.setRequestMethod("GET");
                    c.setRequestProperty("Connection", "close");
                    if (!key.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + key);
                    int code = c.getResponseCode();
                    if (code / 100 != 2) { sErr = "HTTP " + code; return; }
                    InputStream in = c.getInputStream();
                    BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                    r.close();
                    c.disconnect();
                    JSONArray data = new JSONObject(sb.toString()).optJSONArray("data");
                    List<String> ids = new ArrayList<String>();
                    if (data != null) {
                        for (int i = 0; i < data.length(); i++) {
                            JSONObject m = data.optJSONObject(i);
                            String id = m == null ? "" : m.optString("id", "").trim();
                            if (!id.isEmpty() && !isImageModel(id, cfg) && !ids.contains(id)) {
                                ids.add(id);
                            }
                        }
                    }
                    if (ids.isEmpty()) sErr = "列表为空";
                    else sCache = ids;
                } catch (Throwable t) {
                    sErr = String.valueOf(t);
                    Log.w(TAG, "fetch failed: " + t);
                } finally {
                    sLoading = false;
                    if (done != null) done.onDone();
                }
            }
        }).start();
    }
}
