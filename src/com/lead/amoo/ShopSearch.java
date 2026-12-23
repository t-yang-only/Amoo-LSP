package com.lead.amoo;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;

/**
 * 购物平台直连检索引擎（零文件管理器转圈、直达搜索结果页 / 拍立淘 / 拍照购）：
 * <ul>
 *   <li>关键词搜（{@code mode="text"}）：通过平台原生 deep-link（{@code taobao://} / {@code openapp.jdmobile://} /
 *       {@code pinduoduo://} / {@code fleamarket://}）在后台虚拟屏直达搜索结果页，跳过首页广告与输入步骤；</li>
 *   <li>以图搜款（{@code mode="image"}）：自动选取本轮/会话最新上传图片（兜底 {@code /storage/emulated/0/tmp/} 与
 *       {@code /storage/emulated/0/LLM/uploads/}），临时文件统一落盘 {@code /storage/emulated/0/tmp/}，
 *       并经 {@code ACTION_SEND image/*} 直连淘宝 {@code IrpActivity} / 京东 {@code PhotoBuyActivity} 等以图搜款入口；</li>
 *   <li>列出平台（{@code action="platforms"}）：自动探测手机已安装的购物 App 与支持能力。</li>
 * </ul>
 */
final class ShopSearch {
    private static final String TAG = "AmooShop";
    static final String TMP_DIR = "/storage/emulated/0/tmp";

    private static final Object STAGE_LOCK = new Object();
    private static String sCachedSrcKey = "";
    private static String sCachedTmpPath = "";
    private static String sCachedContentUri = "";

    private ShopSearch() { }

    static String normalizePlatform(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "taobao";
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.contains("淘宝") || "tb".equals(s) || "taobao".equals(s) || "com.taobao.taobao".equals(s)) return "taobao";
        if (s.contains("京东") || "jd".equals(s) || "jingdong".equals(s) || "com.jingdong.app.mall".equals(s)) return "jd";
        if (s.contains("拼多多") || "pdd".equals(s) || "pinduoduo".equals(s) || "com.xunmeng.pinduoduo".equals(s)) return "pdd";
        if (s.contains("闲鱼") || "xy".equals(s) || "xianyu".equals(s) || "idlefish".equals(s) || "com.taobao.idlefish".equals(s)) return "xianyu";
        if (s.contains("1688") || s.contains("阿里巴巴") || "alibaba".equals(s) || "com.alibaba.wireless".equals(s)) return "1688";
        if (s.contains("天猫") || "tmall".equals(s) || "com.tmall.wireless".equals(s)) return "tmall";
        if (s.contains("美团") || "meituan".equals(s) || "com.sankuai.meituan".equals(s)) return "meituan";
        return "taobao";
    }

    static String packageForPlatform(String platform) {
        String p = normalizePlatform(platform);
        if ("jd".equals(p)) return "com.jingdong.app.mall";
        if ("pdd".equals(p)) return "com.xunmeng.pinduoduo";
        if ("xianyu".equals(p)) return "com.taobao.idlefish";
        if ("1688".equals(p)) return "com.alibaba.wireless";
        if ("tmall".equals(p)) return "com.tmall.wireless";
        if ("meituan".equals(p)) return "com.sankuai.meituan";
        return "com.taobao.taobao";
    }

    static String labelForPlatform(String platform) {
        String p = normalizePlatform(platform);
        if ("jd".equals(p)) return "京东";
        if ("pdd".equals(p)) return "拼多多";
        if ("xianyu".equals(p)) return "闲鱼";
        if ("1688".equals(p)) return "1688";
        if ("tmall".equals(p)) return "天猫";
        if ("meituan".equals(p)) return "美团";
        return "淘宝";
    }

    /** 已在真机 query-activities + 实机截屏验证过的以图搜款直达组件（目前仅淘宝 IrpActivity 实机直出拍立淘结果）。 */
    static String imageSearchComponent(String platform) {
        String p = normalizePlatform(platform);
        if ("taobao".equals(p)) return "com.taobao.taobao/com.etao.feimagesearch.IrpActivity";
        if ("jd".equals(p)) return "com.jingdong.app.mall/com.jingdong.app.mall.open.PhotoBuyActivity";
        if ("pdd".equals(p)) return "com.xunmeng.pinduoduo/com.xunmeng.pinduoduo.splash.link.AppLinkActivity";
        if ("xianyu".equals(p)) return "com.taobao.idlefish/com.taobao.fleamarket.home.activity.InitActivity";
        return "";
    }

    /** 实机验证可稳定直达以图搜款结果页的平台（JD PhotoBuyActivity / PDD AppLinkActivity 在 Android 16 后台虚屏会黑屏或忽略）。 */
    static boolean isDirectImageSearchReliable(String platform) {
        String p = normalizePlatform(platform);
        return "taobao".equals(p);
    }

    /** 构造各平台关键词直达搜索 Deep-Link（纯静态，供单测校验）。 */
    static String buildSearchDeepLink(String platform, String query) {
        String p = normalizePlatform(platform);
        String q = query == null ? "" : query.trim();
        String enc;
        try {
            enc = URLEncoder.encode(q, "UTF-8").replace("+", "%20");
        } catch (Throwable ignore) {
            enc = q;
        }
        if ("jd".equals(p)) {
            String params = "{\"category\":\"jump\",\"des\":\"search\",\"keyWord\":\"" + escapeJsonInline(q) + "\"}";
            try {
                return "openapp.jdmobile://virtual?params=" + URLEncoder.encode(params, "UTF-8").replace("+", "%20");
            } catch (Throwable ignore) {
                return "openapp.jdmobile://virtual?params=" + params;
            }
        }
        if ("pdd".equals(p)) return "pinduoduo://com.xunmeng.pinduoduo/search_result.html?search_key=" + enc;
        if ("xianyu".equals(p)) return "fleamarket://search?keyword=" + enc;
        if ("1688".equals(p)) return "wireless1688://ma.m.1688.com/plugin?url=https%3A%2F%2Fm.1688.com%2Foffer_search%2F-6D7033.html%3Fkeywords%3D" + enc;
        if ("tmall".equals(p)) return "tmall://page.tm/search?q=" + enc;
        if ("meituan".equals(p)) return "imeituan://www.meituan.com/search?q=" + enc;
        return "taobao://s.taobao.com/search?q=" + enc;
    }

    static String resolveImageSearchMode(String explicitMode, String query, boolean hasImage) {
        if (explicitMode != null && !explicitMode.trim().isEmpty()) {
            String m = explicitMode.trim().toLowerCase(Locale.US);
            if ("text".equals(m) || "keyword".equals(m) || "query".equals(m)) return "text";
            if ("image".equals(m) || "img".equals(m) || "photo".equals(m)) return "image";
        }
        if (query != null && !query.trim().isEmpty()) return "text";
        return hasImage ? "image" : "text";
    }

    static String execute(Context ctx, String argsJson, String sessionLastImagePath) {
        try {
            JSONObject a = PermissionGate.parseArgsQuiet(argsJson);
            String action = a.optString("action", "").trim().toLowerCase(Locale.US);
            if ("platforms".equals(action) || "list".equals(action)) {
                return listPlatformsJson(ctx);
            }
            String platform = normalizePlatform(a.optString("platform", a.optString("app", "taobao")));
            String pkg = packageForPlatform(platform);
            String label = labelForPlatform(platform);
            String query = a.optString("query", a.optString("keyword", "")).trim();
            String explicitImg = a.optString("image_path", a.optString("image", a.optString("path", ""))).trim();
            int slot = a.optInt("slot", 0);
            if (slot <= 0) slot = ChatRelay.defaultSlotOr(1);

            if (!isPackageInstalled(ctx, pkg)) {
                JSONObject miss = new JSONObject();
                miss.put("ok", false);
                miss.put("platform", platform);
                miss.put("package", pkg);
                miss.put("error", "未安装「" + label + "」（" + pkg + "）");
                miss.put("installed_platforms", listPlatformsArray(ctx));
                return miss.toString();
            }

            boolean allowFallback = !ChatRelay.hasExplicitSessionImageScope();
            String imgPath = resolveBestImagePath(explicitImg, sessionLastImagePath, allowFallback);
            String mode = resolveImageSearchMode(a.optString("mode", ""), query, !imgPath.isEmpty());

        // 确保虚拟屏存在并完成前台冲突礼让检查（不抢占全局 activeSlot）
            boolean ownedBefore = VsScreen.getSlot(slot) != null;
            String createRes = VsScreen.createSlot(ctx, slot, false, 0, 0, 0, false);
            int effSlot = slot;
            try { effSlot = new JSONObject(createRes).optInt("slot", slot); } catch (Throwable ignore) { }
            boolean createdByMe = !ownedBefore;
            VsScreen.Slot s = VsScreen.getSlot(effSlot);
            if (s == null || s.displayId < 0) {
                if (createdByMe) { try { VsScreen.closeSlot(ctx, effSlot, false, Boolean.FALSE); } catch (Throwable ignore) { } }
                return "{\"ok\":false,\"error\":\"创建虚拟屏失败: " + VsScreen.esc(createRes) + "\"}";
            }
            VsScreen.ConflictOutcome pre = VsScreen.resolveVirtualConflictForPkg(ctx, s, pkg, 25000);
            if (pre.blocked) {
                if (createdByMe) { try { VsScreen.closeSlot(ctx, effSlot, false, Boolean.FALSE); } catch (Throwable ignore) { } }
                return pre.errorJson;
            }

            String result;
            if ("image".equals(mode)) {
                if (imgPath.isEmpty()) {
                    if (!query.isEmpty()) result = runTextSearch(ctx, s, platform, pkg, label, query);
                    else result = "{\"ok\":false,\"platform\":\"" + platform + "\",\"package\":\"" + pkg
                            + "\",\"error\":\"未找到可用于搜同款的图片（请先随消息上传图片，或传入 image_path）；若只需按名称搜商品请传 query 参数。\"}";
                } else if (!isDirectImageSearchReliable(platform) && !query.isEmpty()) {
                    String res = runTextSearch(ctx, s, platform, pkg, label, query);
                    try {
                        JSONObject jo = new JSONObject(res);
                        jo.put("image_fallback_to_text", true);
                        jo.put("image_fallback_reason", label + " 后台以图搜款入口在 Android 16 虚屏不可用，已改用视觉识别关键词直搜");
                        result = jo.toString();
                    } catch (Throwable ignore) { result = res; }
                } else {
                    result = runImageSearch(ctx, s, platform, pkg, label, imgPath, query);
                }
            } else if (query.isEmpty()) {
                result = "{\"ok\":false,\"platform\":\"" + platform + "\",\"package\":\"" + pkg
                        + "\",\"error\":\"缺少 query 搜索关键词（或传 mode=\\\"image\\\" 进行以图搜款）\"}";
            } else {
                result = runTextSearch(ctx, s, platform, pkg, label, query);
            }
            // If this call created the virtual display but failed before showing any result, close it to avoid leaking empty slots.
            if (createdByMe) {
                boolean okResult = false;
                try { okResult = new JSONObject(result).optBoolean("ok", false); } catch (Throwable ignore) { }
                if (!okResult) {
                    try { VsScreen.closeSlot(ctx, effSlot, false, Boolean.FALSE); } catch (Throwable ignore) { }
                }
            }
            return result;
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    private static String runTextSearch(Context ctx, VsScreen.Slot s, String platform, String pkg, String label, String query) throws Exception {
        String uri = buildSearchDeepLink(platform, query);
        String cmd = "/system/bin/am start --display " + s.displayId
                + " -a android.intent.action.VIEW -d " + SuExec.shQuote(uri)
                + " -f 0x10000000 -p " + SuExec.shQuote(pkg);
        SuExec.Result sr = SuExec.run(cmd, 12000L);
        VsScreen.invalidateStackCache();
        boolean ok = !sr.timedOut && sr.code == 0 && (sr.output == null || !sr.output.contains("Error"));
        if (!ok) {
            // Fallback: without -p restriction (some OEM/ROM deep links fail package filter)
            cmd = "/system/bin/am start --display " + s.displayId
                    + " -a android.intent.action.VIEW -d " + SuExec.shQuote(uri)
                    + " -f 0x10000000";
            sr = SuExec.run(cmd, 12000L);
            VsScreen.invalidateStackCache();
            ok = !sr.timedOut && sr.code == 0 && (sr.output == null || !sr.output.contains("Error"));
        }
        s.lastPkg = pkg;
        s.launchedAt = android.os.SystemClock.uptimeMillis();
        s.lastActionAt = s.launchedAt;
        s.wantFreshFrame = true;
        s.seenOnVirtual = true;

        JSONObject out = new JSONObject();
        out.put("ok", ok);
        out.put("mode", "text");
        out.put("platform", platform);
        out.put("label", label);
        out.put("package", pkg);
        out.put("query", query);
        out.put("deep_link", uri);
        out.put("slot", s.slot);
        out.put("displayId", s.displayId);
        out.put("tmp_dir", TMP_DIR);
        if (!ok) out.put("error", sr.timedOut ? "timeout" : String.valueOf(sr.output).trim());
        else out.put("next_hint", "已通过直连深链打开「" + label + "」搜索结果页，直接看附带画面整理商品与价格即可，无需再去首页或文件管理器！");
        Log.i(TAG, "textSearch " + platform + " q=" + query + " disp=" + s.displayId + " ok=" + ok);
        return out.toString();
    }

    private static String[] stageAndRegisterImage(Context ctx, String srcImgPath) {
        String clean = srcImgPath == null ? "" : srcImgPath.trim();
        String key = clean;
        try {
            File f = new File(clean);
            if (f.isFile()) key = f.getAbsolutePath() + "|" + f.length() + "|" + f.lastModified();
        } catch (Throwable ignore) { }
        synchronized (STAGE_LOCK) {
            if (!key.isEmpty() && key.equals(sCachedSrcKey) && !sCachedTmpPath.isEmpty()) {
                return new String[]{sCachedTmpPath, sCachedContentUri};
            }
            // 1. 临时文件统一落盘 /storage/emulated/0/tmp/shop_<ts>.<ext>
            String stagedTmp = stageImageToTmp(clean);
            if (stagedTmp == null || stagedTmp.isEmpty()) stagedTmp = clean;
            // 2. 同时注册 MediaStore content:// URI（供跨应用读取，避免 Android 16 file:// 权限异常）
            String contentUri = insertIntoMediaStore(ctx, stagedTmp);
            sCachedSrcKey = key;
            sCachedTmpPath = stagedTmp;
            sCachedContentUri = contentUri == null ? "" : contentUri;
            return new String[]{sCachedTmpPath, sCachedContentUri};
        }
    }

    private static String runImageSearch(Context ctx, VsScreen.Slot s, String platform, String pkg, String label,
                                         String srcImgPath, String fallbackQuery) throws Exception {
        if (!isAllowedImagePath(srcImgPath)) {
            return "{\"ok\":false,\"error\":\"image_path 被安全策略拒绝：仅允许 /storage/emulated/0 或 Amoo 私有 inbox/uploads 下的图片\"}";
        }
        String comp = imageSearchComponent(platform);
        String[] staged = stageAndRegisterImage(ctx, srcImgPath);
        String stagedTmp = staged[0];
        String contentUri = staged[1];
        String streamUri = (contentUri != null && !contentUri.isEmpty()) ? contentUri : ("file://" + stagedTmp);

        StringBuilder cmd = new StringBuilder();
        cmd.append("/system/bin/am start --display ").append(s.displayId)
                .append(" -a android.intent.action.SEND -t 'image/*'")
                .append(" --eu android.intent.extra.STREAM ").append(SuExec.shQuote(streamUri))
                .append(" -f 0x10000001"); // FLAG_ACTIVITY_NEW_TASK | FLAG_GRANT_READ_URI_PERMISSION
        if (!comp.isEmpty()) cmd.append(" -n ").append(SuExec.shQuote(comp));
        else cmd.append(" -p ").append(SuExec.shQuote(pkg));

        SuExec.Result sr = SuExec.run(cmd.toString(), 12000L);
        VsScreen.invalidateStackCache();
        boolean ok = !sr.timedOut && sr.code == 0 && (sr.output == null || !sr.output.contains("Error"));
        String usedMethod = "action_send";

        if (!ok && !comp.isEmpty()) {
            // Fallback: try package-level ACTION_SEND without hard component name
            String fb = "/system/bin/am start --display " + s.displayId
                    + " -a android.intent.action.SEND -t 'image/*'"
                    + " --eu android.intent.extra.STREAM " + SuExec.shQuote(streamUri)
                    + " -f 0x10000001 -p " + SuExec.shQuote(pkg);
            sr = SuExec.run(fb, 12000L);
            VsScreen.invalidateStackCache();
            ok = !sr.timedOut && sr.code == 0 && (sr.output == null || !sr.output.contains("Error"));
            usedMethod = "action_send_pkg";
        }
        if (!ok && fallbackQuery != null && !fallbackQuery.trim().isEmpty()) {
            // Final fallback: keyword deep-link
            return runTextSearch(ctx, s, platform, pkg, label, fallbackQuery.trim());
        }

        s.lastPkg = pkg;
        s.launchedAt = android.os.SystemClock.uptimeMillis();
        s.lastActionAt = s.launchedAt;
        s.wantFreshFrame = true;
        s.seenOnVirtual = true;

        JSONObject out = new JSONObject();
        out.put("ok", ok);
        out.put("mode", "image");
        out.put("method", usedMethod);
        out.put("platform", platform);
        out.put("label", label);
        out.put("package", pkg);
        if (!comp.isEmpty()) out.put("component", comp);
        out.put("source_image", srcImgPath);
        out.put("tmp_image", stagedTmp);
        out.put("stream_uri", streamUri);
        out.put("tmp_dir", TMP_DIR);
        out.put("slot", s.slot);
        out.put("displayId", s.displayId);
        if (!ok) {
            out.put("error", sr.timedOut ? "timeout" : String.valueOf(sr.output).trim());
        } else {
            out.put("next_hint", "已将图片直传「" + label + "」以图搜款页面（临时图已放 " + stagedTmp
                    + "）。请直接看附带画面读取相似商品与价格；若页面刚加载中可再等 1 次 vs_see，严禁去文件管理器找图！");
        }
        Log.i(TAG, "imageSearch " + platform + " method=" + usedMethod + " uri=" + streamUri + " ok=" + ok);
        return out.toString();
    }

    /** Allowed roots for image_path inputs: user storage + this module's private inbox/uploads. */
    static boolean isAllowedImagePath(String p) {
        if (p == null) return false;
        String t = p.trim();
        if (t.isEmpty() || t.indexOf('\0') >= 0 || t.contains("..")) return false;
        // Reject glob/wildcard/shell-meta characters in paths
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == ']' || c == '`' || c == '$' || c == ';' || c == '|'
                    || c == '&' || c == '<' || c == '>' || c == '\n' || c == '\r' || c == '\'' || c == '"' || c == '\\') {
                return false;
            }
        }
        String norm;
        try {
            java.nio.file.Path pth = java.nio.file.Paths.get(t).normalize();
            norm = pth.toString().replace('\\', '/');
        } catch (Throwable ignore) {
            norm = t.replace('\\', '/');
        }
        if (norm.startsWith("/storage/emulated/0/")) return true;
        if (norm.startsWith("/data/user/0/com.lead.amoo/files/inbox/")) return true;
        if (norm.startsWith("/data/user/0/com.lead.amoo/files/uploads/")) return true;
        return false;
    }

    static String resolveBestImagePath(String explicitPath, String sessionLastImage) {
        return resolveBestImagePath(explicitPath, sessionLastImage, true);
    }

    static String resolveBestImagePath(String explicitPath, String sessionLastImage, boolean allowFallbackScan) {
        if (isAllowedImagePath(explicitPath) && isReadableImage(explicitPath)) return explicitPath.trim();
        if (isAllowedImagePath(sessionLastImage) && isReadableImage(sessionLastImage)) return sessionLastImage.trim();
        if (!allowFallbackScan) return "";
        // Fallback (official_auto bridge without explicit session scope): only accept recent (<10 min) non-temp/non-screenshot images
        String newestTmp = findNewestImageInDir(TMP_DIR, 600_000L);
        if (newestTmp != null) return newestTmp;
        String newestKb = findNewestImageInDir(KbStore.absPath("uploads"), 600_000L);
        if (newestKb != null) return newestKb;
        return "";
    }

    private static boolean isReadableImage(String p) {
        if (p == null || p.trim().isEmpty()) return false;
        if (!isAllowedImagePath(p)) return false;
        String low = p.trim().toLowerCase(Locale.US);
        if (!low.endsWith(".jpg") && !low.endsWith(".jpeg") && !low.endsWith(".png") && !low.endsWith(".webp")) {
            return false;
        }
        try {
            File f = new File(p.trim());
            if (f.isFile() && f.length() > 128L) return true;
            SuExec.Result sr = SuExec.run("[ -f " + SuExec.shQuote(p.trim()) + " ] && echo YES || echo NO", 3000L);
            return sr.output != null && sr.output.contains("YES");
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static String findNewestImageInDir(String dirPath, long maxAgeMs) {
        long cutoff = maxAgeMs > 0L ? (System.currentTimeMillis() - maxAgeMs) : 0L;
        try {
            File d = new File(dirPath);
            if (d.isDirectory()) {
                File[] fs = d.listFiles();
                if (fs != null && fs.length > 0) {
                    Arrays.sort(fs, new Comparator<File>() {
                        @Override public int compare(File a, File b) {
                            return Long.compare(b.lastModified(), a.lastModified());
                        }
                    });
                    for (File f : fs) {
                        if (!f.isFile() || f.length() < 256L) continue;
                        if (cutoff > 0L && f.lastModified() < cutoff) continue;
                        String n = f.getName().toLowerCase(Locale.US);
                        if (isIgnoredTempImageName(n)) continue;
                        if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp")) {
                            return f.getAbsolutePath();
                        }
                    }
                }
            }
        } catch (Throwable ignore) { }
        try {
            int maxMin = maxAgeMs > 0L ? Math.max(1, (int) (maxAgeMs / 60000L)) : 0;
            String ageFilter = maxMin > 0 ? (" -mmin -" + maxMin) : "";
            // Sort by actual mtime (newest first) instead of relying on find's directory order.
            SuExec.Result sr = SuExec.run(
                    "ls -t " + SuExec.shQuote(dirPath) + " 2>/dev/null"
                            + " | grep -Ei '\\.(jpg|jpeg|png|webp)$'"
                            + " | grep -Ev '^(vs-s|shop_|main-|chat_|after_pick|final|cur\\.|m[0-9]|t[0-9])' | head -n 1",
                    3000L);
            if (sr.output != null) {
                String line = sr.output.trim();
                if (!line.isEmpty() && !line.contains("\n")) {
                    String full = line.startsWith("/") ? line : (dirPath.endsWith("/") ? dirPath + line : dirPath + "/" + line);
                    if (maxAgeMs > 0L) {
                        SuExec.Result st = SuExec.run("stat -c %Y " + SuExec.shQuote(full) + " 2>/dev/null", 1500L);
                        long mt = 0L;
                        try { mt = Long.parseLong(st.output.trim()) * 1000L; } catch (Throwable ignore) { }
                        if (mt <= 0L || cutoff - mt > 0L) return null;
                    }
                    return full;
                }
            }
        } catch (Throwable ignore) { }
        return null;
    }

    static boolean isIgnoredTempImageName(String lowerName) {
        if (lowerName == null || lowerName.isEmpty()) return true;
        return lowerName.startsWith("vs-s") || lowerName.startsWith("shop_")
                || lowerName.startsWith("main-") || lowerName.startsWith("chat_")
                || lowerName.startsWith("after_pick") || lowerName.startsWith("final")
                || lowerName.startsWith("ask_img") || lowerName.equals("cur.png");
    }

    /** 将待搜图片统一暂存到 /storage/emulated/0/tmp/shop_<ts>.<ext> 并清理旧的 shop_* 临时文件。 */
    private static String stageImageToTmp(String srcPath) {
        try {
            String clean = srcPath.trim();
            String ext = ".jpg";
            String low = clean.toLowerCase(Locale.US);
            if (low.endsWith(".png")) ext = ".png";
            else if (low.endsWith(".webp")) ext = ".webp";
            if (clean.startsWith(TMP_DIR + "/shop_")) return clean;
            String dest = TMP_DIR + "/shop_" + System.currentTimeMillis() + ext;
            String cmd = "mkdir -p " + SuExec.shQuote(TMP_DIR)
                    + " && cp -f " + SuExec.shQuote(clean) + " " + SuExec.shQuote(dest)
                    + " && chmod 644 " + SuExec.shQuote(dest)
                    + " && ls -t " + SuExec.shQuote(TMP_DIR) + "/shop_* 2>/dev/null | tail -n +11 | xargs -r rm -f";
            SuExec.Result r = SuExec.run(cmd, 6000L);
            if (!r.timedOut && r.code == 0) return dest;
        } catch (Throwable t) {
            Log.w(TAG, "stageImageToTmp err: " + t);
        }
        return srcPath;
    }

    private static String insertIntoMediaStore(Context ctx, String filePath) {
        if (ctx == null || filePath == null || filePath.isEmpty()) return "";
        try {
            File f = new File(filePath);
            String mime = filePath.toLowerCase(Locale.US).endsWith(".png") ? "image/png" : "image/jpeg";
            if (Build.VERSION.SDK_INT >= 29 && f.isFile() && f.canRead()) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, f.getName());
                cv.put(MediaStore.Images.Media.MIME_TYPE, mime);
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AmooTmp");
                cv.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = ctx.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                    FileInputStream is = new FileInputStream(f);
                    if (os != null) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                        os.flush();
                        os.close();
                    }
                    is.close();
                    cv.clear();
                    cv.put(MediaStore.Images.Media.IS_PENDING, 0);
                    ctx.getContentResolver().update(uri, cv, null, null);
                    return uri.toString();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "MediaStore insert fallback: " + t);
        }
        try {
            MediaScannerConnection.scanFile(ctx, new String[]{filePath}, null, null);
        } catch (Throwable ignore) { }
        return "";
    }

    private static boolean isPackageInstalled(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return false;
        try {
            return ctx.getPackageManager().getPackageInfo(pkg, 0) != null;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static JSONArray listPlatformsArray(Context ctx) {
        JSONArray arr = new JSONArray();
        String[] all = new String[]{"taobao", "jd", "pdd", "xianyu", "1688", "tmall", "meituan"};
        for (String p : all) {
            String pkg = packageForPlatform(p);
            if (!isPackageInstalled(ctx, pkg)) continue;
            try {
                JSONObject o = new JSONObject();
                o.put("platform", p);
                o.put("label", labelForPlatform(p));
                o.put("package", pkg);
                o.put("supports_image_search", !imageSearchComponent(p).isEmpty());
                o.put("supports_text_search", true);
                arr.put(o);
            } catch (Throwable ignore) { }
        }
        return arr;
    }

    private static String listPlatformsJson(Context ctx) throws Exception {
        JSONArray arr = listPlatformsArray(ctx);
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("count", arr.length());
        out.put("tmp_dir", TMP_DIR);
        out.put("platforms", arr);
        return out.toString();
    }

    private static String escapeJsonInline(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
