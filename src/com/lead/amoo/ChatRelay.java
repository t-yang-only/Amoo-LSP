package com.lead.amoo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

/**
 * Coze 兼容中转（OpenAI 兼容上游 + 虚拟屏多槽位 + 个性化知识库 + 视觉识别 + 文件上传）：
 * 1. 严格按 conversation_id 隔离会话，/v1/conversation/create 每次分配唯一 UUID，杜绝跨话题串台；
 * 2. 统一目标上下文窗口默认 64K（65536 tokens），按模型上限自动适配，并在超预算/报超长时触发结构化上下文压缩；
 * 3. 每步工具调用向模型与 UI 发送编号化、带槽位/当前应用/耗时/参数摘要的详细执行步骤；
 * 4. 完整支持 /v1/files/upload、object_string 多模态上传与 vs_see 实时截图视觉识别（自动降级纯文本兼容）。
 */
final class ChatRelay {
    private static final String TAG = "AmooChatRelay";
    private static final Object LOCK = new Object();
    private static final Object UPLOAD_LOCK = new Object();

    private static Map<String, SessionState> sSessions;
    private static final int DEFAULT_CTX_TOKENS = 65536; // 统一目标 64K
    private static final int MIN_CTX_TOKENS = 8192;
    private static final int MAX_CTX_TOKENS = 262144;
    private static final int HIST_MAX_MSGS = 48;
    private static final int HIST_MAX_CIDS = 24;
    private static final int HIST_MSG_MAX_CHARS = 6000;
    private static final int KEEP_RECENT_TURNS = 6;
    private static final int KEEP_RECENT_IMAGES = 2;
    private static final int KEEP_RECENT_CROP_IMAGES = 4;

    private static final int UPSTREAM_CONNECT_TIMEOUT_MS = 30000;
    private static final int UPSTREAM_FIRST_READ_TIMEOUT_MS = 45000;
    private static final int UPSTREAM_READ_TIMEOUT_MS = 95000;
    private static final int UPSTREAM_MAX_ATTEMPTS = 3;
    private static final int TOOL_CONTENT_HOLD_LIMIT = 400;

    private static final ThreadLocal<Integer> TL_DEFAULT_SLOT = new ThreadLocal<Integer>();
    private static final ThreadLocal<String> TL_USER_PROMPT = new ThreadLocal<String>();
    private static final ThreadLocal<String> TL_SESSION_ID = new ThreadLocal<String>();
    private static final ThreadLocal<String> TL_ROUTE = new ThreadLocal<String>();
    private static final ThreadLocal<String> TL_MODEL = new ThreadLocal<String>();
    private static final ThreadLocal<String> TL_LAST_IMG = new ThreadLocal<String>();
    private static final ThreadLocal<DeltaSink> TL_PROGRESS_SINK = new ThreadLocal<DeltaSink>();
    private static volatile String sLastUploadedImagePath = "";

    static int defaultSlotOr(int fallback) {
        Integer tl = TL_DEFAULT_SLOT.get();
        return (tl != null && tl.intValue() > 0) ? tl.intValue() : fallback;
    }

    static DeltaSink currentProgressSink() { return TL_PROGRESS_SINK.get(); }
    static String currentRoute() { String r = TL_ROUTE.get(); return r == null || r.isEmpty() ? "custom_relay" : r; }
    static String currentUserPrompt() { String p = TL_USER_PROMPT.get(); return p == null ? "" : p; }

    static void bindSubAgentContext(int slot, String subSid, String route, String prompt, String model, String imgPath) {
        TL_DEFAULT_SLOT.set(Integer.valueOf(slot));
        TL_SESSION_ID.set(subSid == null ? "" : subSid);
        TL_ROUTE.set(route == null || route.isEmpty() ? "shop_subagent" : route);
        TL_USER_PROMPT.set(prompt == null ? "" : prompt);
        TL_MODEL.set(model == null ? "" : model);
        if (imgPath != null && !imgPath.isEmpty()) TL_LAST_IMG.set(imgPath);
    }

    static void clearSubAgentContext() {
        TL_DEFAULT_SLOT.remove();
        TL_SESSION_ID.remove();
        TL_ROUTE.remove();
        TL_USER_PROMPT.remove();
        TL_MODEL.remove();
        TL_LAST_IMG.remove();
    }

    static boolean hasExplicitSessionImageScope() {
        return TL_LAST_IMG.get() != null;
    }

    static String latestUploadedImagePath() {
        String tl = TL_LAST_IMG.get();
        if (tl != null) return tl;
        return sLastUploadedImagePath;
    }
    private static final Map<String, Integer> RUNTIME_MODEL_MAX_CTX = new ConcurrentHashMap<String, Integer>();
    private static final Pattern CTX_LIMIT_PAT = Pattern.compile("(?:maximum context length(?:\\s+is)?\\s*[:=]?\\s*|context_length_exceeded[^0-9]{0,40}|max[^0-9]{0,24}tokens?[^0-9]{0,12})(\\d{4,7})", Pattern.CASE_INSENSITIVE);

    private ChatRelay() { }

    static final class SessionState {
        final List<JSONObject> messages = new ArrayList<JSONObject>();
        String summary = "";
        String lastUploadedImagePath = "";
        long updatedAt = System.currentTimeMillis();
    }

    static final class UserTurn {
        String plainText = "";
        String displayText = "";
        String lastImagePath = "";
        final List<String> imageDataUrls = new ArrayList<String>();
        final List<JSONObject> attachments = new ArrayList<JSONObject>();
    }

    /** 供 TaskPushEngine 在熄屏无头模式下直接驱动完整 AI 智能体工具循环（绑定独立虚屏槽位）。 */
    static String runHeadlessTask(Context ctx, String taskId, int slot, String prompt) throws Exception {
        TL_DEFAULT_SLOT.set(Integer.valueOf(slot));
        TL_ROUTE.set("headless");
        long t0 = SystemClock.uptimeMillis();
        String cid = "agent:task:" + taskId;
        try {
            DeltaSink silent = new DeltaSink() {
                @Override public void delta(String part) { }
                @Override public void reasoning(String part) { }
                @Override public void tool(String callId, String name, String displayName, String args, String result) {
                    Log.i(TAG, "headless[" + taskId + "] " + displayName + " -> " + cut(result, 120));
                }
            };
            UserTurn ut = new UserTurn();
            ut.plainText = prompt == null ? "" : prompt;
            ut.displayText = ut.plainText;
            String ans = agentStream(ctx, cid, ut, silent);
            AuditStore.recordTurn(ctx, "headless", cid, TL_MODEL.get(), ut.plainText, "", true, SystemClock.uptimeMillis() - t0, "");
            return ans;
        } catch (Exception e) {
            AuditStore.recordTurn(ctx, "headless", cid, TL_MODEL.get(), prompt, "", false, SystemClock.uptimeMillis() - t0, String.valueOf(e));
            throw e;
        } finally {
            TL_DEFAULT_SLOT.remove();
            TL_ROUTE.remove();
        }
    }

    static final class Reply {
        final int code; final String type; final String body;
        Reply(int c, String t, String b) { code = c; type = t; body = b; }
    }

    interface DeltaSink {
        void delta(String part);
        void reasoning(String part);
        void tool(String callId, String name, String displayName, String args, String result);
    }

    // ---------------- 非 chat 的 Coze 端点 ----------------

    static Reply route(Context ctx, String method, String path, String query, String body) {
        try {
            if (path.endsWith("/v1/conversation/create")) {
                // 每次新建对话都分配独立 UUID，彻底隔离上下文，绝不复用静态 cv-relay
                String newCid = "agent:main:" + UUID.randomUUID().toString();
                long nowSec = System.currentTimeMillis() / 1000L;
                return new Reply(200, "application/json; charset=utf-8",
                        "{\"code\":0,\"msg\":\"\",\"data\":{\"id\":\"" + newCid + "\",\"created_at\":" + nowSec + "}}");
            }
            if (path.contains("/v1/bots/")) {
                String bot = path.substring(path.lastIndexOf('/') + 1);
                return new Reply(200, "application/json; charset=utf-8",
                        "{\"code\":0,\"data\":{\"bot_id\":\"" + VsScreen.esc(bot)
                                + "\",\"name\":\"Amoo 智能体助手\",\"description\":\"Custom API relay with virtual-screen, vision & KB\",\"icon_url\":\"\"}}");
            }
            if (path.endsWith("/feedback")) {
                return new Reply(200, "application/json; charset=utf-8", "{\"code\":0}");
            }
            return new Reply(404, "application/json; charset=utf-8", "{\"code\":-1,\"msg\":\"not found\"}");
        } catch (Throwable t) {
            Log.w(TAG, "route err: " + t);
            return new Reply(500, "application/json; charset=utf-8",
                    "{\"code\":-1,\"msg\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}");
        }
    }

    // ---------------- /v1/files/upload：完整 multipart 二进制上传 ----------------

    static Reply handleFileUpload(Context ctx, Map<String, String> headers, byte[] rawBody) {
        try {
            if (rawBody == null || rawBody.length == 0) {
                return new Reply(400, "application/json; charset=utf-8", "{\"code\":-1,\"msg\":\"empty upload body\"}");
            }
            String ct = headers == null ? "" : headers.get("content-type");
            if (ct == null) ct = "";
            String boundary = extractBoundary(ct);
            String origName = "upload_" + System.currentTimeMillis() + ".bin";
            String partMime = "application/octet-stream";
            byte[] fileBytes = rawBody;

            if (boundary != null && !boundary.isEmpty()) {
                MultipartFile mp = parseMultipartFile(rawBody, boundary);
                if (mp != null) {
                    if (mp.filename != null && !mp.filename.isEmpty()) origName = mp.filename;
                    if (mp.contentType != null && !mp.contentType.isEmpty()) partMime = mp.contentType;
                    if (mp.data != null) fileBytes = mp.data;
                }
            }

            // Normalize filename (CozeClient sometimes passes full path as filename)
            String baseName = origName.replace('\\', '/');
            int slash = baseName.lastIndexOf('/');
            if (slash >= 0) baseName = baseName.substring(slash + 1);
            baseName = baseName.replaceAll("[\\r\\n\\t\"'*?<>|:]", "_").trim();
            if (baseName.isEmpty()) baseName = "file_" + System.currentTimeMillis() + ".bin";
            if ("application/octet-stream".equals(partMime)) partMime = guessMime(baseName);

            String fileId = "f-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 6);
            String datePrefix = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
            String kbRel = "uploads/" + datePrefix + "_" + fileId + "_" + baseName;
            String kbAbs = KbStore.absPath(kbRel);

            // 1. Save local app cache copy (fast zero-su read for vision & text inspection)
            File cacheDir = new File(ctx.getFilesDir(), "uploads");
            if (!cacheDir.exists()) cacheDir.mkdirs();
            File cacheFile = new File(cacheDir, fileId + "_" + baseName);
            FileOutputStream fos = new FileOutputStream(cacheFile);
            fos.write(fileBytes);
            fos.close();

            // 2. Mirror into user-visible KB directory (or /storage/emulated/0/tmp/ for temporary images!)
            boolean isImgUpload = partMime.startsWith("image/");
            String tmpUploadPath = "";
            if (isImgUpload) {
                try {
                    String tmpDest = KbStore.TMP_DIR + "/" + fileId + "_" + baseName;
                    SuExec.Result tr = SuExec.run("mkdir -p " + SuExec.shQuote(KbStore.TMP_DIR)
                            + " && cp -f " + SuExec.shQuote(cacheFile.getAbsolutePath()) + " " + SuExec.shQuote(tmpDest)
                            + " && chmod 644 " + SuExec.shQuote(tmpDest), 5000L);
                    if (!tr.timedOut && tr.code == 0) {
                        tmpUploadPath = tmpDest;
                        sLastUploadedImagePath = tmpDest;
                    }
                } catch (Throwable ignore) { }
            }
            boolean kbSaved = false;
            try {
                KbStore.writeBytes(kbRel, fileBytes);
                kbSaved = true;
            } catch (Throwable t) {
                Log.w(TAG, "upload mirror to KB failed: " + t);
            }

            long nowSec = System.currentTimeMillis() / 1000L;
            JSONObject rec = new JSONObject();
            rec.put("id", fileId);
            rec.put("file_name", baseName);
            rec.put("mime", partMime);
            rec.put("bytes", fileBytes.length);
            rec.put("rel_path", kbRel);
            rec.put("abs_path", !tmpUploadPath.isEmpty() ? tmpUploadPath : (kbSaved ? kbAbs : cacheFile.getAbsolutePath()));
            if (!tmpUploadPath.isEmpty()) rec.put("tmp_path", tmpUploadPath);
            rec.put("kb_saved", kbSaved);
            rec.put("cache_path", cacheFile.getAbsolutePath());
            rec.put("created_at", nowSec);
            saveUploadRecord(ctx, rec);

            JSONObject resp = new JSONObject();
            resp.put("code", 0);
            resp.put("msg", "");
            resp.put("data", rec);
            Log.i(TAG, "upload ok id=" + fileId + " name=" + baseName + " bytes=" + fileBytes.length + " abs=" + rec.optString("abs_path"));
            return new Reply(200, "application/json; charset=utf-8", resp.toString());
        } catch (Throwable t) {
            Log.w(TAG, "handleFileUpload err: " + t, t);
            return new Reply(500, "application/json; charset=utf-8",
                    "{\"code\":-1,\"msg\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}");
        }
    }

    private static final class MultipartFile {
        String filename;
        String contentType;
        byte[] data;
    }

    private static String extractBoundary(String ct) {
        if (ct == null) return null;
        int i = ct.toLowerCase(Locale.US).indexOf("boundary=");
        if (i < 0) return null;
        String b = ct.substring(i + 9).trim();
        int semi = b.indexOf(';');
        if (semi >= 0) b = b.substring(0, semi).trim();
        if (b.startsWith("\"") && b.endsWith("\"") && b.length() >= 2) b = b.substring(1, b.length() - 1);
        return b;
    }

    private static int indexOfBytes(byte[] hay, byte[] needle, int from) {
        if (hay == null || needle == null || needle.length == 0 || from >= hay.length) return -1;
        int limit = hay.length - needle.length;
        outer:
        for (int i = Math.max(0, from); i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static MultipartFile parseMultipartFile(byte[] raw, String boundary) throws Exception {
        byte[] marker = ("--" + boundary).getBytes("ISO-8859-1");
        byte[] hdrEnd = new byte[]{'\r', '\n', '\r', '\n'};
        int pos = indexOfBytes(raw, marker, 0);
        while (pos >= 0) {
            int partStart = pos + marker.length;
            if (partStart + 2 <= raw.length && raw[partStart] == '-' && raw[partStart + 1] == '-') break;
            if (partStart + 2 <= raw.length && raw[partStart] == '\r' && raw[partStart + 1] == '\n') partStart += 2;
            int he = indexOfBytes(raw, hdrEnd, partStart);
            if (he < 0) break;
            String hdrText = new String(raw, partStart, he - partStart, "UTF-8");
            int dataStart = he + 4;
            int nextMarker = indexOfBytes(raw, marker, dataStart);
            int dataEnd = nextMarker >= 0 ? nextMarker : raw.length;
            if (dataEnd >= 2 && raw[dataEnd - 2] == '\r' && raw[dataEnd - 1] == '\n') dataEnd -= 2;
            if (hdrText.toLowerCase(Locale.US).contains("filename=") || hdrText.toLowerCase(Locale.US).contains("name=\"file\"")) {
                MultipartFile mf = new MultipartFile();
                Matcher fm = Pattern.compile("filename=\"([^\"]+)\"").matcher(hdrText);
                if (fm.find()) mf.filename = fm.group(1);
                Matcher cm = Pattern.compile("(?i)content-type:\\s*([^\\r\\n;]+)").matcher(hdrText);
                if (cm.find()) mf.contentType = cm.group(1).trim();
                int len = Math.max(0, dataEnd - dataStart);
                mf.data = new byte[len];
                System.arraycopy(raw, dataStart, mf.data, 0, len);
                return mf;
            }
            pos = nextMarker;
        }
        return null;
    }

    private static String guessMime(String name) {
        String low = name == null ? "" : name.toLowerCase(Locale.US);
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".gif")) return "image/gif";
        if (low.endsWith(".md") || low.endsWith(".txt")) return "text/plain";
        if (low.endsWith(".json")) return "application/json";
        if (low.endsWith(".csv")) return "text/csv";
        if (low.endsWith(".pdf")) return "application/pdf";
        return "application/octet-stream";
    }

    /** 圈选/相册等本地附件不走 /v1/files/upload 时，object_string 里的 file_id 不在 uploads_index。
     *  兜底：在限时窗内取 Amoo app cache 最近生成的本地图片（圈选 circle_select / 相册 galleryCache / 相册上传 image_upload），
     *  复制到本模块私有 inbox，文件名带 file_id 便于追溯。每个 fid 只恢复一次（同轮多图不重复绑同一张），
     *  并受限 root_cmd 开关约束（关闭时不走 su -mm）。 */
    private static final String AMOO_CACHE_ROOT = "/data/data/com.stepos.ailauncher/cache";
    private static final long RECOVER_IMG_MAX_AGE_MS = 5 * 60 * 1000L;
    private static final int INBOX_MAX_FILES = 60;
    /** 已被某轮消费过的候选源文件（绝对路径），避免同一张图被后续未索引 fid 重复绑定。 */
    private static final int MAX_RECOVERED_SOURCES = 200;
    private static final java.util.Set<String> RECOVERED_SOURCES = java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(new java.util.LinkedHashMap<String, Boolean>() {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_RECOVERED_SOURCES;
                }
            }));

    /** 只允许恢复最近 5 分钟内生成的、尚未被消费过的图片；最多尝试 INBOX 上限清理。 */
    private static boolean isAllowedRecoverExt(String p) {
        String low = p == null ? "" : p.toLowerCase(Locale.US);
        return low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png") || low.endsWith(".webp");
    }

    private static void pruneInbox(File inbox) {
        try {
            File[] list = inbox.listFiles();
            if (list == null || list.length <= INBOX_MAX_FILES) return;
            Arrays.sort(list, new java.util.Comparator<File>() {
                @Override public int compare(File a, File b) { return Long.compare(a.lastModified(), b.lastModified()); }
            });
            int toDelete = list.length - INBOX_MAX_FILES;
            for (int i = 0; i < toDelete; i++) {
                try { list[i].delete(); } catch (Throwable ignore) { }
            }
        } catch (Throwable ignore) { }
    }

    private static String recoverUnindexedImage(Context ctx, String fid) {
        try {
            JSONObject cfg = CfgClient.get(ctx);
            boolean rootOk = Store.isRootCmd(cfg);
            long now = System.currentTimeMillis();
            // AppDataIsolation hides /data/data/<amoo> from plain `su -c`; use the global mount namespace (`su -mm`).
            // 每个目录取最新一张 -> 合并后按 mtime 取全局最新，确保命中本轮刚生成的那张（绝不跨目录拿旧图）。
            String cmd = "for d in " + AMOO_CACHE_ROOT + "/circle_select " + AMOO_CACHE_ROOT + "/galleryCache "
                    + AMOO_CACHE_ROOT + "/image_upload; do "
                    + "f=$(ls -t \"$d\"/*.jpg \"$d\"/*.jpeg \"$d\"/*.png \"$d\"/*.webp \"$d\"/*.JPG \"$d\"/*.JPEG \"$d\"/*.PNG 2>/dev/null | head -n 1); "
                    + "[ -n \"$f\" ] && echo \"$(stat -c %Y \"$f\" 2>/dev/null)|$f\"; "
                    + "done | sort -rn | head -n 1";
            SuExec.Result lr = rootOk ? SuExec.runPrivileged(cmd, 5000L, 16384)
                    : SuExec.runUnprivileged(cmd, 5000L, 16384);
            String raw = (lr == null || lr.output == null) ? "" : lr.output.trim();
            String line = raw;
            int nl = line.indexOf('\n');
            if (nl >= 0) line = line.substring(0, nl).trim();
            int bar = line.indexOf('|');
            String src = bar >= 0 ? line.substring(bar + 1).trim() : "";
            long mtime = 0L;
            if (bar > 0) {
                try { mtime = Long.parseLong(line.substring(0, bar).trim()) * 1000L; } catch (Throwable ignore) { }
            }
            boolean inAllowedDir = src.startsWith(AMOO_CACHE_ROOT + "/circle_select/")
                    || src.startsWith(AMOO_CACHE_ROOT + "/galleryCache/")
                    || src.startsWith(AMOO_CACHE_ROOT + "/image_upload/");
            if (src.isEmpty() || !inAllowedDir || !isAllowedRecoverExt(src)) {
                Log.i(TAG, "recoverUnindexedImage skip: no local attachment image fid=" + fid + " raw=" + cut(raw, 120));
                return "";
            }
            if (RECOVERED_SOURCES.contains(src)) {
                Log.i(TAG, "recoverUnindexedImage skip: source already bound to another image fid=" + fid + " src=" + src);
                return "";
            }
            if (mtime <= 0L) {
                Log.i(TAG, "recoverUnindexedImage skip: no mtime for " + src);
                return "";
            }
            if (now - mtime > RECOVER_IMG_MAX_AGE_MS || mtime - now > 60000L) {
                Log.i(TAG, "recoverUnindexedImage skip: stale " + src + " ageMs=" + (now - mtime));
                return "";
            }
            File inbox = new File(ctx.getFilesDir(), "inbox");
            if (!inbox.exists()) inbox.mkdirs();
            String safeFid = fid.replaceAll("[^A-Za-z0-9_.-]", "_");
            if (safeFid.isEmpty()) safeFid = String.valueOf(now);
            String lowSrc = src.toLowerCase(Locale.US);
            String ext = lowSrc.endsWith(".png") ? ".png" : (lowSrc.endsWith(".webp") ? ".webp" : (lowSrc.endsWith(".jpeg") ? ".jpeg" : ".jpg"));
            File dest = new File(inbox, "recovered_" + safeFid + ext);
            SuExec.Result cp;
            // cp then chmod 0644 so the app process itself (non-root) can read the recovered file even when
            // the source is an app-private 0600 cache file copied by root.
            String cpCmd = "cp -f " + SuExec.shQuote(src) + " " + SuExec.shQuote(dest.getAbsolutePath())
                    + " && chmod 0644 " + SuExec.shQuote(dest.getAbsolutePath());
            cp = rootOk ? SuExec.runPrivileged(cpCmd, 5000L, 4096) : SuExec.runUnprivileged(cpCmd, 5000L, 4096);
            if (!dest.isFile() || dest.length() <= 0L) {
                Log.i(TAG, "recoverUnindexedImage copy failed src=" + src + " dest=" + dest.getAbsolutePath()
                        + " rc=" + (cp == null ? -99 : cp.code) + " out=" + cut(cp == null ? "" : String.valueOf(cp.output), 120));
                return "";
            }
            RECOVERED_SOURCES.add(src);
            pruneInbox(inbox);
            Log.i(TAG, "recoverUnindexedImage ok fid=" + fid + " src=" + src + " dest=" + dest.getAbsolutePath()
                    + " bytes=" + dest.length() + " ageMs=" + (now - mtime));
            return dest.getAbsolutePath();
        } catch (Throwable t) {
            Log.w(TAG, "recoverUnindexedImage err: " + t);
            return "";
        }
    }

    private static void saveUploadRecord(Context ctx, JSONObject rec) {
        synchronized (UPLOAD_LOCK) {
            try {
                JSONObject idx = loadUploadsIndex(ctx);
                idx.put(rec.optString("id"), rec);
                // Keep most recent 60 upload metadata entries
                if (idx.length() > 60) {
                    List<String> ks = new ArrayList<String>();
                    Iterator<String> it = idx.keys();
                    while (it.hasNext()) ks.add(it.next());
                    Collections.sort(ks);
                    while (ks.size() > 60) {
                        idx.remove(ks.remove(0));
                    }
                }
                File f = new File(ctx.getFilesDir(), "uploads_index.json");
                FileOutputStream fos = new FileOutputStream(f);
                fos.write(idx.toString().getBytes("UTF-8"));
                fos.close();
            } catch (Throwable t) { Log.w(TAG, "saveUploadRecord err: " + t); }
        }
    }

    private static JSONObject loadUploadsIndex(Context ctx) {
        try {
            File f = new File(ctx.getFilesDir(), "uploads_index.json");
            if (!f.exists()) return new JSONObject();
            return new JSONObject(readAll(new FileInputStream(f)));
        } catch (Throwable ignore) {
            return new JSONObject();
        }
    }

    static String listUploadsJson(Context ctx) {
        synchronized (UPLOAD_LOCK) {
            try {
                JSONObject idx = loadUploadsIndex(ctx);
                JSONArray arr = new JSONArray();
                Iterator<String> it = idx.keys();
                while (it.hasNext()) {
                    JSONObject r = idx.optJSONObject(it.next());
                    if (r != null) arr.put(r);
                }
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("uploads_dir", KbStore.absPath("uploads"));
                out.put("count", arr.length());
                out.put("files", arr);
                return out.toString();
            } catch (Throwable t) {
                return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
            }
        }
    }

    static String recordCrossRouteMessage(Context ctx, String cidRaw, String roleRaw, String routeRaw, String msgIdRaw, String textRaw) {
        try {
            String text = textRaw == null ? "" : textRaw.trim();
            if (text.isEmpty()) return "{\"ok\":false,\"error\":\"empty text\"}";
            String role = (roleRaw == null || roleRaw.trim().isEmpty()) ? "user" : roleRaw.trim().toLowerCase(Locale.US);
            if (!"user".equals(role) && !"assistant".equals(role)) role = "user";
            String route = (routeRaw == null || routeRaw.trim().isEmpty()) ? "official_auto" : routeRaw.trim();
            String msgId = msgIdRaw == null ? "" : msgIdRaw.trim();
            String cid = cidRaw == null ? "" : cidRaw.trim();
            // Strict: never fall back to whichever official session happened to be active most recently —
            // that mis-files replies from re-bound history rows into the current conversation.
            if (cid.isEmpty() || "cv-relay".equals(cid)) return "{\"ok\":false,\"error\":\"missing cid\"}";

            boolean added = false;
            synchronized (LOCK) {
                SessionState st = sessionLoad(ctx, cid);
                String trimmed = cut(text, HIST_MSG_MAX_CHARS);
                // Deduplicate by msgId OR identical consecutive message with same role
                for (int i = st.messages.size() - 1; i >= Math.max(0, st.messages.size() - 6); i--) {
                    JSONObject prev = st.messages.get(i);
                    if (!msgId.isEmpty() && msgId.equals(prev.optString("_mid", ""))) {
                        return "{\"ok\":true,\"dedup\":true,\"cid\":\"" + VsScreen.esc(cid) + "\"}";
                    }
                }
                if (!st.messages.isEmpty()) {
                    JSONObject last = st.messages.get(st.messages.size() - 1);
                    if (role.equals(last.optString("role")) && trimmed.equals(last.optString("content", ""))) {
                        return "{\"ok\":true,\"dedup\":true,\"cid\":\"" + VsScreen.esc(cid) + "\"}";
                    }
                }
                JSONObject m = new JSONObject();
                m.put("role", role);
                m.put("content", trimmed);
                m.put("_route", route);
                m.put("_ts", System.currentTimeMillis());
                if (!msgId.isEmpty()) m.put("_mid", msgId);
                m.put("_seen_off", "official_auto".equals(route));
                st.messages.add(m);
                while (st.messages.size() > HIST_MAX_MSGS) st.messages.remove(0);
                st.updatedAt = System.currentTimeMillis();
                added = true;
            }
            if (added) persistSessions(ctx);
            return "{\"ok\":true,\"added\":" + added + ",\"cid\":\"" + VsScreen.esc(cid) + "\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /**
     * When switching from custom_relay back to official auto within the same conversation,
     * returns a concise handoff summary of un-synced custom_relay turns and marks them seen.
     */
    static String buildOfficialHandoffJson(Context ctx, String cidRaw) {
        return buildOfficialHandoffJson(ctx, cidRaw, false);
    }

    /**
     * @param commit when false (peek) no messages are marked seen; when true only the returned
     *               window (last 8 un-synced custom turns) is marked seen after the official send succeeded.
     */
    static String buildOfficialHandoffJson(Context ctx, String cidRaw, boolean commit) {
        try {
            String cid = cidRaw == null ? "" : cidRaw.trim();
            if (cid.isEmpty() || "cv-relay".equals(cid)) {
                return "{\"ok\":true,\"has_handoff\":false,\"text\":\"\"}";
            }
            StringBuilder sb = new StringBuilder();
            int count = 0;
            boolean dirty = false;
            synchronized (LOCK) {
                Map<String, SessionState> map = sessions(ctx);
                SessionState st = map.get(cid);
                if (st == null || st.messages.isEmpty()) {
                    return "{\"ok\":true,\"has_handoff\":false,\"text\":\"\"}";
                }
                List<JSONObject> pending = new ArrayList<JSONObject>();
                for (int i = 0; i < st.messages.size(); i++) {
                    JSONObject m = st.messages.get(i);
                    String rt = m.optString("_route", "custom_relay");
                    boolean seen = m.optBoolean("_seen_off", false);
                    if ("custom_relay".equals(rt) && !seen) {
                        pending.add(m);
                    }
                }
                if (!pending.isEmpty()) {
                    int start = Math.max(0, pending.size() - 8);
                    sb.append(OfficialAutoBridge.HANDOFF_MARKER).append("\n");
                    sb.append("以下是同一对话中刚刚由其他模型完成的上下文记录，请自然衔接继续回答：\n");
                    for (int i = start; i < pending.size(); i++) {
                        JSONObject m = pending.get(i);
                        String role = "assistant".equals(m.optString("role")) ? "助手" : "用户";
                        sb.append(role).append("：").append(cut(m.optString("content", ""), 600)).append("\n");
                        count++;
                    }
                    sb.append("</amoo_context_handoff>");
                    if (commit) {
                        // Mark the entire un-synced backlog seen (the returned window is the newest 8); older items
                        // are superseded by that window and must not be re-injected in reverse order on later turns.
                        for (int i = 0; i < pending.size(); i++) {
                            try { pending.get(i).put("_seen_off", true); dirty = true; } catch (Throwable ignore) { }
                        }
                    }
                }
            }
            if (dirty) persistSessions(ctx);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("has_handoff", count > 0);
            out.put("count", count);
            out.put("text", sb.toString());
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"has_handoff\":false,\"text\":\"\",\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String clearHistoryJson(Context ctx, String cid) {
        synchronized (LOCK) {
            try {
                Map<String, SessionState> map = sessions(ctx);
                int before = map.size();
                if (cid == null || cid.trim().isEmpty() || "all".equalsIgnoreCase(cid.trim())) {
                    map.clear();
                } else {
                    map.remove(cid.trim());
                }
                persistSessions(ctx);
                return "{\"ok\":true,\"cleared\":true,\"before\":" + before + ",\"after\":" + map.size() + "}";
            } catch (Throwable t) {
                return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
            }
        }
    }

    // ---------------- /v3/chat：流式 SSE ----------------

    static void handleChat(Context ctx, OutputStream out, String body, String query) throws Exception {
        JSONObject req = new JSONObject(body == null || body.isEmpty() ? "{}" : body);
        UserTurn userTurn = parseUserTurn(ctx, req);
        String cid = param(query, "conversation_id");
        if (cid.isEmpty()) cid = req.optString("conversation_id", "");
        if (cid.isEmpty() || "cv-relay".equals(cid)) {
            // Never bind an anonymous / cv-relay conversation to whichever official session happened to be active:
            // always allocate a fresh isolated conversation id (prevents cross-conversation context leakage).
            cid = "agent:main:" + UUID.randomUUID().toString();
        }
        Log.i(TAG, "chat cid=" + cid + " user=" + cut(userTurn.displayText, 100)
                + " imgs=" + userTurn.imageDataUrls.size() + " files=" + userTurn.attachments.size());
        String bot = req.optString("bot_id", "");
        if (bot.isEmpty()) bot = param(query, "bot_id");
        if (bot.isEmpty()) bot = "bot-relay";
        String chatId = "chat-relay-" + System.currentTimeMillis();
        final long tNow = System.currentTimeMillis();
        final String msgId = "msg-relay-" + tNow;

        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/event-stream; charset=utf-8\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.flush();

        final Object outLock = new Object();
        final int[] idx = new int[]{0};
        sendFrame(out, outLock, idx, "conversation.chat.created", baseJson(chatId, cid, bot, "created").toString());
        sendFrame(out, outLock, idx, "conversation.chat.in_progress", baseJson(chatId, cid, bot, "in_progress").toString());

        final AtomicBoolean streamActive = new AtomicBoolean(true);
        Thread keepAlive = new Thread(new Runnable() {
            @Override public void run() {
                while (streamActive.get()) {
                    try { Thread.sleep(15000L); } catch (InterruptedException ie) { break; }
                    if (!streamActive.get()) break;
                    try {
                        synchronized (outLock) {
                            if (!streamActive.get()) break;
                            out.write(": keepalive\n\n".getBytes("UTF-8"));
                            out.flush();
                        }
                    } catch (Throwable t) {
                        streamActive.set(false);
                        break;
                    }
                }
            }
        }, "amoo-sse-ka");
        keepAlive.setDaemon(true);
        keepAlive.start();

        final String fcid = cid;
        final String fbot = bot;
        final StringBuilder emitted = new StringBuilder();
        DeltaSink sink = new DeltaSink() {
            @Override public void delta(String part) {
                try {
                    if (part == null || part.isEmpty()) return;
                    emitted.append(part);
                    JSONObject d = new JSONObject();
                    d.put("id", msgId); d.put("conversation_id", fcid); d.put("bot_id", fbot);
                    d.put("role", "assistant"); d.put("type", "answer"); d.put("content", part);
                    d.put("created_at", System.currentTimeMillis() / 1000L);
                    sendFrame(out, outLock, idx, "conversation.message.delta", d.toString());
                } catch (Throwable t) { streamActive.set(false); }
            }
            @Override public void reasoning(String part) {
                try {
                    if (part == null || part.isEmpty()) return;
                    JSONObject d = new JSONObject();
                    d.put("id", msgId); d.put("conversation_id", fcid); d.put("bot_id", fbot);
                    d.put("role", "assistant"); d.put("type", "answer");
                    d.put("content", "");
                    d.put("reasoning_content", part);
                    d.put("created_at", System.currentTimeMillis() / 1000L);
                    sendFrame(out, outLock, idx, "conversation.message.delta", d.toString());
                } catch (Throwable t) { streamActive.set(false); }
            }
            @Override public void tool(String callId, String name, String displayName, String args, String result) {
                try {
                    long ts = System.currentTimeMillis() / 1000L;
                    long ns = System.nanoTime();
                    String cid2 = (callId == null || callId.isEmpty()) ? ("call-" + ns) : callId;
                    JSONObject meta = new JSONObject();
                    meta.put("call_id", cid2);
                    JSONObject fc = new JSONObject();
                    fc.put("id", "fc-" + ns); fc.put("conversation_id", fcid); fc.put("bot_id", fbot);
                    fc.put("role", "assistant"); fc.put("type", "function_call");
                    JSONObject cj = new JSONObject();
                    String dn = (displayName == null || displayName.isEmpty()) ? friendlyName(name) : displayName;
                    cj.put("name", name);
                    cj.put("arguments", args == null ? "{}" : args);
                    cj.put("displayName", dn);
                    cj.put("display_name", dn);
                    fc.put("content", cj.toString());
                    fc.put("meta_data", meta);
                    fc.put("created_at", ts);
                    sendFrame(out, outLock, idx, "conversation.message.completed", fc.toString());

                    JSONObject tr = new JSONObject();
                    tr.put("id", "tr-" + ns); tr.put("conversation_id", fcid); tr.put("bot_id", fbot);
                    tr.put("role", "assistant"); tr.put("type", "tool_response");
                    tr.put("content", result == null ? "" : result);
                    tr.put("meta_data", meta);
                    tr.put("created_at", ts);
                    sendFrame(out, outLock, idx, "conversation.message.completed", tr.toString());
                } catch (Throwable t) { streamActive.set(false); }
            }
        };

        String answer = "";
        long turnStartMs = SystemClock.uptimeMillis();
        boolean isSlash = userTurn.imageDataUrls.isEmpty() && isDirectCommand(userTurn.plainText);
        boolean turnOk = true;
        String turnErr = "";
        try {
            if (isSlash) {
                TL_ROUTE.set("slash_cmd");
                TL_USER_PROMPT.set(userTurn.plainText == null ? "" : userTurn.plainText);
                TL_SESSION_ID.set(cid);
                answer = tryDirectCommand(ctx, userTurn.plainText, sink);
            } else {
                TL_ROUTE.set("custom_relay");
                answer = agentStream(ctx, cid, userTurn, sink, streamActive);
            }
        } catch (Throwable t) {
            turnOk = false;
            turnErr = String.valueOf(t);
            Log.w(TAG, "agent err: " + t, t);
            if (t instanceof SocketTimeoutException) {
                answer = "（上游接口响应超时，已自动重试 " + UPSTREAM_MAX_ATTEMPTS + " 次仍未响应，请稍后重试或切换其他模型）";
            } else {
                answer = "（中转失败：" + String.valueOf(t) + "）";
            }
        } finally {
            streamActive.set(false);
            try { keepAlive.interrupt(); } catch (Throwable ignore) { }
            try {
                JSONObject cNow = CfgClient.get(ctx);
                String mUsed = isSlash ? "local:slash" : Store.str(cNow, Store.K_MODEL, Store.str(cNow, Store.K_THIRD_MODEL, ""));
                AuditStore.recordTurn(ctx, isSlash ? "slash_cmd" : "custom_relay", cid, mUsed,
                        userTurn.plainText, Store.str(cNow, Store.K_THINK, "follow"),
                        turnOk, SystemClock.uptimeMillis() - turnStartMs, turnErr);
            } catch (Throwable ignore) { }
            TL_ROUTE.remove();
            TL_USER_PROMPT.remove();
            TL_SESSION_ID.remove();
            TL_MODEL.remove();
        }

        if (emitted.length() == 0 && answer != null && !answer.isEmpty()) sink.delta(answer);
        String full = emitted.toString();

        JSONObject done = new JSONObject();
        done.put("id", msgId); done.put("conversation_id", cid); done.put("bot_id", bot);
        done.put("role", "assistant"); done.put("type", "answer");
        done.put("content", full); done.put("content_type", "text");
        done.put("created_at", System.currentTimeMillis() / 1000L);
        sendFrame(out, outLock, idx, "conversation.message.completed", done.toString());
        JSONObject fin = baseJson(chatId, cid, bot, "completed");
        JSONObject usage = new JSONObject();
        usage.put("token_count", estimateTokens(full));
        usage.put("output_count", estimateTokens(full));
        usage.put("input_count", estimateTokens(userTurn.displayText));
        fin.put("usage", usage);
        sendFrame(out, outLock, idx, "conversation.chat.completed", fin.toString());
        synchronized (outLock) { out.flush(); }
    }

    private static JSONObject baseJson(String chatId, String cid, String bot, String status) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", chatId); o.put("conversation_id", cid); o.put("bot_id", bot); o.put("status", status);
        o.put("created_at", System.currentTimeMillis() / 1000L);
        return o;
    }

    private static void sendFrame(OutputStream out, Object outLock, int[] idx, String event, String data) throws Exception {
        synchronized (outLock) {
            idx[0]++;
            String frame = "id: " + idx[0] + "\nevent: " + event + "\ndata: " + data + "\n\n";
            out.write(frame.getBytes("UTF-8"));
            out.flush();
        }
    }

    // ---------------- 会话历史（严格按 cid 隔离 + 摘要持久化） ----------------

    private static Map<String, SessionState> sessions(Context ctx) {
        if (sSessions == null) {
            sSessions = readSessions(ctx);
        }
        return sSessions;
    }

    private static SessionState sessionLoad(Context ctx, String cid) {
        synchronized (LOCK) {
            Map<String, SessionState> map = sessions(ctx);
            SessionState st = map.get(cid);
            if (st == null) {
                st = new SessionState();
                map.put(cid, st);
            }
            st.updatedAt = System.currentTimeMillis();
            return st;
        }
    }

    private static void persistSessions(Context ctx) {
        synchronized (LOCK) {
            try {
                Map<String, SessionState> map = sessions(ctx);
                // Evict oldest sessions beyond HIST_MAX_CIDS
                if (map.size() > HIST_MAX_CIDS) {
                    List<Map.Entry<String, SessionState>> entries = new ArrayList<Map.Entry<String, SessionState>>(map.entrySet());
                    Collections.sort(entries, new java.util.Comparator<Map.Entry<String, SessionState>>() {
                        @Override public int compare(Map.Entry<String, SessionState> a, Map.Entry<String, SessionState> b) {
                            return Long.compare(b.getValue().updatedAt, a.getValue().updatedAt);
                        }
                    });
                    Map<String, SessionState> kept = new LinkedHashMap<String, SessionState>();
                    for (int i = 0; i < Math.min(HIST_MAX_CIDS, entries.size()); i++) {
                        kept.put(entries.get(i).getKey(), entries.get(i).getValue());
                    }
                    map.clear();
                    map.putAll(kept);
                }
                JSONObject root = new JSONObject();
                for (Map.Entry<String, SessionState> e : map.entrySet()) {
                    SessionState st = e.getValue();
                    JSONObject obj = new JSONObject();
                    obj.put("summary", st.summary == null ? "" : st.summary);
                    obj.put("updatedAt", st.updatedAt);
                    JSONArray a = new JSONArray();
                    int start = Math.max(0, st.messages.size() - HIST_MAX_MSGS);
                    for (int i = start; i < st.messages.size(); i++) a.put(st.messages.get(i));
                    obj.put("messages", a);
                    root.put(e.getKey(), obj);
                }
                File f = new File(ctx.getFilesDir(), "relay_history.json");
                FileOutputStream fo = new FileOutputStream(f);
                fo.write(root.toString().getBytes("UTF-8"));
                fo.close();
            } catch (Throwable t) { Log.w(TAG, "persistSessions err: " + t); }
        }
    }

    private static Map<String, SessionState> readSessions(Context ctx) {
        Map<String, SessionState> out = new LinkedHashMap<String, SessionState>();
        try {
            File f = new File(ctx.getFilesDir(), "relay_history.json");
            if (!f.exists()) return out;
            JSONObject root = new JSONObject(readAll(new FileInputStream(f)));
            Iterator<String> it = root.keys();
            while (it.hasNext() && out.size() < HIST_MAX_CIDS) {
                String cid = it.next();
                if ("cv-relay".equals(cid)) continue; // 丢弃旧版共享串台键
                Object raw = root.opt(cid);
                SessionState st = new SessionState();
                if (raw instanceof JSONObject) {
                    JSONObject jo = (JSONObject) raw;
                    st.summary = jo.optString("summary", "");
                    st.updatedAt = jo.optLong("updatedAt", System.currentTimeMillis());
                    JSONArray a = jo.optJSONArray("messages");
                    if (a != null) {
                        for (int i = 0; i < a.length(); i++) {
                            JSONObject m = a.optJSONObject(i);
                            if (m != null) st.messages.add(m);
                        }
                    }
                } else if (raw instanceof JSONArray) {
                    JSONArray a = (JSONArray) raw;
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject m = a.optJSONObject(i);
                        if (m != null) st.messages.add(m);
                    }
                }
                out.put(cid, st);
            }
        } catch (Throwable t) { Log.w(TAG, "readSessions err: " + t); }
        return out;
    }

    // ---------------- 上下文窗口预算与自动结构化压缩 ----------------

    private static int configuredCtxTokens(JSONObject cfg) {
        int want = DEFAULT_CTX_TOKENS;
        try {
            int v = Integer.parseInt(Store.str(cfg, Store.K_CTX_TOKENS, String.valueOf(DEFAULT_CTX_TOKENS)).trim());
            if (v >= MIN_CTX_TOKENS && v <= MAX_CTX_TOKENS) want = v;
        } catch (Throwable ignore) { }
        return want;
    }

    /** 按已知模型上限与运行期动态学习上限自适应，确保绝不超出模型自身最大上下文。 */
    static int modelMaxContextTokens(String model) {
        if (model == null) return DEFAULT_CTX_TOKENS;
        String m = model.trim().toLowerCase(Locale.US);
        Integer learned = RUNTIME_MODEL_MAX_CTX.get(m);
        if (learned != null && learned.intValue() >= 4096) return learned.intValue();
        if (m.contains("ui-tars") || m.contains("doubao-1.5-ui")) return 32768;
        if (m.equals("gpt-4") || m.startsWith("gpt-4-0")) return 8192;
        if (m.contains("gpt-4-32k")) return 32768;
        if (m.startsWith("gpt-3.5")) return 16384;
        if (m.contains("deepseek")) return 65536;
        if (m.contains("gpt-4o") || m.contains("gpt-5") || m.contains("claude")
                || m.contains("gemini") || m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4")) {
            return 131072;
        }
        if (m.contains("qwen") || m.contains("glm") || m.contains("kimi") || m.contains("moonshot")) return 65536;
        return DEFAULT_CTX_TOKENS;
    }

    static int effectiveCtxBudget(JSONObject cfg, String model) {
        return Math.min(configuredCtxTokens(cfg), modelMaxContextTokens(model));
    }

    static int estimateTokens(String s) {
        if (s == null || s.isEmpty()) return 0;
        int cjk = 0;
        int other = 0;
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char ch = s.charAt(i);
            if (ch >= 0x2E80 && ch <= 0x9FFF || ch >= 0xF900 && ch <= 0xFAFF || ch >= 0xFF00) cjk++;
            else other++;
        }
        return (int) Math.ceil(cjk / 1.45 + other / 3.8);
    }

    static int estimateMessagesTokens(JSONArray messages) {
        if (messages == null) return 0;
        int total = 0;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            total += 8;
            Object c = m.opt("content");
            if (c instanceof String) {
                total += estimateTokens((String) c);
            } else if (c instanceof JSONArray) {
                JSONArray parts = (JSONArray) c;
                for (int j = 0; j < parts.length(); j++) {
                    JSONObject pt = parts.optJSONObject(j);
                    if (pt == null) continue;
                    String tp = pt.optString("type", "");
                    if ("image_url".equals(tp)) total += 1200;
                    else total += estimateTokens(pt.optString("text", ""));
                }
            }
            JSONArray tcs = m.optJSONArray("tool_calls");
            if (tcs != null) total += estimateTokens(tcs.toString());
        }
        return total;
    }

    private static int parseContextLimitFromError(String err) {
        if (err == null || err.isEmpty()) return -1;
        Matcher m = CTX_LIMIT_PAT.matcher(err);
        if (m.find()) {
            try {
                int v = Integer.parseInt(m.group(1));
                if (v >= 4096 && v <= 2000000) return v;
            } catch (Throwable ignore) { }
        }
        return -1;
    }

    private static boolean isContextLengthError(String err) {
        if (err == null || err.isEmpty()) return false;
        String low = err.toLowerCase(Locale.US);
        return low.contains("context_length") || low.contains("maximum context length")
                || low.contains("context window") || low.contains("too many tokens")
                || low.contains("prompt is too long") || low.contains("token limit");
    }

    private static boolean isVisionUnsupportedError(String err) {
        if (err == null || err.isEmpty()) return false;
        String low = err.toLowerCase(Locale.US);
        return low.contains("image_url") || low.contains("vision") || low.contains("multimodal")
                || low.contains("content must be a string") || low.contains("does not support image");
    }

    /** 将较早的持久化对话历史结构化压缩到 session.summary，始终保留最近 KEEP_RECENT_TURNS 条原文。 */
    private static void compactSessionHistoryIfNeeded(
            Context ctx, String cid, SessionState session,
            String url, String key, String model,
            int budgetTokens, boolean compressOn, boolean allowReasoning, DeltaSink sink) {
        List<JSONObject> toFold = null;
        String prevSummary = "";
        int approxHistTokens = 0;
        synchronized (LOCK) {
            for (JSONObject m : session.messages) {
                approxHistTokens += estimateTokens(m.optString("content", "")) + 10;
            }
            approxHistTokens += estimateTokens(session.summary);
            int trigger = Math.max(4096, (int) (budgetTokens * 0.55));
            if (!compressOn || (approxHistTokens < trigger && session.messages.size() <= 18)) return;
            if (session.messages.size() <= KEEP_RECENT_TURNS) return;
            int cutIdx = session.messages.size() - KEEP_RECENT_TURNS;
            toFold = new ArrayList<JSONObject>(session.messages.subList(0, cutIdx));
            prevSummary = session.summary == null ? "" : session.summary;
        }
        if (toFold == null || toFold.isEmpty()) return;

        String newSummary = summarizeTurnsUpstream(ctx, cid, url, key, model, prevSummary, toFold);
        synchronized (LOCK) {
            if (session.messages.size() > KEEP_RECENT_TURNS) {
                int removeCount = Math.min(toFold.size(), session.messages.size() - KEEP_RECENT_TURNS);
                for (int i = 0; i < removeCount; i++) session.messages.remove(0);
            }
            session.summary = newSummary;
            session.updatedAt = System.currentTimeMillis();
        }
        persistSessions(ctx);
        int afterTok = estimateTokens(newSummary);
        Log.i(TAG, "compacted history cid=" + cid + " before~" + approxHistTokens + "tok -> summary~" + afterTok + "tok");
        if (allowReasoning && sink != null) {
            sink.reasoning("已自动压缩较早对话上下文（约 " + (approxHistTokens / 1000) + "K → "
                    + Math.max(1, afterTok / 1000) + "K tokens，上限 " + (budgetTokens / 1024) + "K）\n");
        }
    }

    private static String summarizeTurnsUpstream(Context ctx, String cid, String url, String key, String model, String prevSummary, List<JSONObject> turns) {
        StringBuilder transcript = new StringBuilder();
        if (prevSummary != null && !prevSummary.trim().isEmpty()) {
            transcript.append("【已有历史摘要】\n").append(prevSummary.trim()).append("\n\n");
        }
        transcript.append("【待压缩对话记录】\n");
        for (int i = 0; i < turns.size(); i++) {
            JSONObject m = turns.get(i);
            transcript.append(m.optString("role", "user")).append(": ")
                    .append(cut(m.optString("content", ""), 900)).append("\n");
        }
        String fallback = deterministicSummary(prevSummary, turns);
        HttpURLConnection conn = null;
        long t0 = SystemClock.uptimeMillis();
        try {
            JSONArray msgs = new JSONArray();
            msgs.put(msg("system", "你是上下文压缩器。请把给定对话压缩成精炼中文结构化摘要（不超过 500 字），严格保留："
                    + "1) 用户当前明确目标；2) 已验证的事实/结论/文件路径；3) 未完成事项。严禁引入无关历史话题，不要输出多余寒暄。"));
            msgs.put(msg("user", cut(transcript.toString(), 14000)));
            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("messages", msgs);
            body.put("stream", false);
            body.put("max_tokens", 900);
            byte[] bytes = body.toString().getBytes("UTF-8");
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(25000);
            conn.setUseCaches(false);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Connection", "close");
            if (!key.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + key);
            OutputStream os = conn.getOutputStream();
            os.write(bytes); os.flush(); os.close();
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                JSONObject resp = new JSONObject(readAll(conn.getInputStream()));
                JSONArray ch = resp.optJSONArray("choices");
                String s = "";
                if (ch != null && ch.length() > 0) {
                    s = ch.getJSONObject(0).getJSONObject("message").optString("content", "").trim();
                }
                JSONObject usage = resp.optJSONObject("usage");
                int pTok = usage != null ? usage.optInt("prompt_tokens", 0) : 0;
                int cTok = usage != null ? usage.optInt("completion_tokens", 0) : 0;
                int rTok = (usage != null && usage.optJSONObject("completion_tokens_details") != null)
                        ? usage.optJSONObject("completion_tokens_details").optInt("reasoning_tokens", 0) : 0;
                boolean exact = pTok > 0 || cTok > 0;
                if (!exact) {
                    pTok = estimateTokens(transcript.toString());
                    cTok = estimateTokens(s);
                }
                AuditStore.recordTokenUsage(ctx, "custom_relay", "compaction", cid, model,
                        pTok, cTok, rTok, 0, exact, SystemClock.uptimeMillis() - t0);
                if (!s.isEmpty()) return cut(s, 2200);
            }
        } catch (Throwable t) {
            Log.w(TAG, "summarizeTurnsUpstream fallback: " + t);
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) { }
        }
        return fallback;
    }

    private static String deterministicSummary(String prevSummary, List<JSONObject> turns) {
        StringBuilder sb = new StringBuilder();
        if (prevSummary != null && !prevSummary.trim().isEmpty()) {
            sb.append(cut(prevSummary.trim(), 600)).append("\n");
        }
        for (int i = 0; i < turns.size(); i++) {
            JSONObject m = turns.get(i);
            String role = "user".equals(m.optString("role")) ? "用户" : "助手";
            sb.append("- ").append(role).append("：").append(cut(m.optString("content", "").replace('\n', ' '), 160)).append("\n");
            if (sb.length() > 1800) break;
        }
        return sb.toString().trim();
    }

    /** 清理较早截图（仅保留最新 KEEP_RECENT_IMAGES 张活图），并折叠较早工具输出 + 在超预算时压缩工具循环中间轮次。 */
    private static void compactLoopMessages(JSONArray messages, int budgetTokens, boolean compressOn) {
        // 1. Prune old base64 images beyond latest KEEP_RECENT_IMAGES so multimodal vision stays within budget
        int imgMsgsSeen = 0;
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            Object c = m.opt("content");
            if (!(c instanceof JSONArray)) continue;
            JSONArray parts = (JSONArray) c;
            boolean hasImg = false;
            StringBuilder textOnly = new StringBuilder();
            for (int j = 0; j < parts.length(); j++) {
                JSONObject pt = parts.optJSONObject(j);
                if (pt == null) continue;
                if ("image_url".equals(pt.optString("type"))) hasImg = true;
                else if ("text".equals(pt.optString("type"))) {
                    if (textOnly.length() > 0) textOnly.append('\n');
                    textOnly.append(pt.optString("text", ""));
                }
            }
            if (hasImg) {
                imgMsgsSeen++;
                String capTxt = textOnly.toString();
                int keepCap = capTxt.contains("局部放大") ? KEEP_RECENT_CROP_IMAGES : KEEP_RECENT_IMAGES;
                if (imgMsgsSeen > keepCap) {
                    try {
                        m.put("content", capTxt + "\n[较早截图像素已自动释放以节省上下文，如需再次查看可调用 vs_see]");
                    } catch (Throwable ignore) { }
                }
            }
        }

        // 2. Shrink verbose tool results older than latest 6 tool calls (preserve kb_read skill/app guides up to 2800 chars!)
        int seenTools = 0;
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null || !"tool".equals(m.optString("role"))) continue;
            seenTools++;
            if (seenTools > 6) {
                String c = m.optString("content", "");
                boolean keepLong = c.contains("\"tool\":\"kb_read\"") || c.contains("\"tool\":\"net_capture\"");
                int cap = keepLong ? 2800 : 700;
                if (c.length() > cap) {
                    try { m.put("content", c.substring(0, cap) + "…[较早步骤详细输出已压缩]"); } catch (Throwable ignore) { }
                }
            }
        }

        // 3. Hard token budget enforcement (trigger at 75% of effective context budget)
        int limit = Math.max(4096, (int) (budgetTokens * 0.75));
        int est = estimateMessagesTokens(messages);
        if (!compressOn || est <= limit || messages.length() <= 6) return;

        // Keep index 0 (system) + anchor user message + tail messages; fold middle into one structured summary note
        int keepHead = Math.min(2, messages.length());
        int keepTail = Math.min(8, messages.length() - keepHead);
        // Never split an assistant(tool_calls) away from its tool messages
        int tailStart = messages.length() - keepTail;
        while (tailStart > keepHead && "tool".equals(messages.optJSONObject(tailStart).optString("role"))) {
            tailStart--;
        }
        if (tailStart <= keepHead + 1) return;

        StringBuilder folded = new StringBuilder("[较早执行步骤已自动压缩，共折叠 " + (tailStart - keepHead) + " 条消息]\n");
        for (int i = keepHead; i < tailStart; i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String r = m.optString("role", "");
            if ("assistant".equals(r) && m.has("tool_calls")) {
                JSONArray tcs = m.optJSONArray("tool_calls");
                if (tcs != null) {
                    for (int k = 0; k < tcs.length(); k++) {
                        JSONObject fn = tcs.optJSONObject(k) != null ? tcs.optJSONObject(k).optJSONObject("function") : null;
                        if (fn != null) {
                            folded.append("- 调用 ").append(fn.optString("name"))
                                    .append("(").append(cut(fn.optString("arguments", ""), 80)).append(")\n");
                        }
                    }
                }
            } else if ("tool".equals(r)) {
                folded.append("  → ").append(cut(m.optString("content", "").replace('\n', ' '), 140)).append("\n");
            } else {
                folded.append("- ").append(r).append(": ").append(cut(contentToPlain(m.opt("content")).replace('\n', ' '), 160)).append("\n");
            }
            if (folded.length() > 3600) {
                folded.append("…(更多较早步骤略)\n");
                break;
            }
        }

        try {
            JSONArray rebuilt = new JSONArray();
            for (int i = 0; i < keepHead; i++) rebuilt.put(messages.get(i));
            rebuilt.put(msg("user", folded.toString()));
            for (int i = tailStart; i < messages.length(); i++) rebuilt.put(messages.get(i));
            // Mutate messages in place
            while (messages.length() > 0) messages.remove(messages.length() - 1);
            for (int i = 0; i < rebuilt.length(); i++) messages.put(rebuilt.get(i));
            Log.i(TAG, "compacted loop messages: " + est + "tok -> " + estimateMessagesTokens(messages) + "tok (limit=" + budgetTokens + ")");
        } catch (Throwable ignore) { }
    }

    /** 纯文本模型不支持 image_url 时的无痛降级：把全部多模态消息扁平化为纯文本。 */
    static void pruneOldImagesInPlace(JSONArray messages, int keepMax) {
        int imgMsgsSeen = 0;
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            Object c = m.opt("content");
            if (!(c instanceof JSONArray)) continue;
            JSONArray parts = (JSONArray) c;
            boolean hasImg = false;
            StringBuilder textOnly = new StringBuilder();
            for (int j = 0; j < parts.length(); j++) {
                JSONObject pt = parts.optJSONObject(j);
                if (pt == null) continue;
                if ("image_url".equals(pt.optString("type"))) hasImg = true;
                else if ("text".equals(pt.optString("type"))) {
                    if (textOnly.length() > 0) textOnly.append('\n');
                    textOnly.append(pt.optString("text", ""));
                }
            }
            if (hasImg) {
                imgMsgsSeen++;
                if (imgMsgsSeen > keepMax) {
                    try {
                        m.put("content", textOnly.toString() + "\n[较早截图像素已自动释放]");
                    } catch (Throwable ignore) { }
                }
            }
        }
    }

    static void flattenAllImagesToText(JSONArray messages) {
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            Object c = m.opt("content");
            if (!(c instanceof JSONArray)) continue;
            try {
                m.put("content", contentToPlain(c) + "\n[当前模型不支持直接看图，已降级为纯文本模式]");
            } catch (Throwable ignore) { }
        }
    }

    private static String contentToPlain(Object c) {
        if (c == null) return "";
        if (c instanceof String) return (String) c;
        if (c instanceof JSONArray) {
            JSONArray a = (JSONArray) c;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                if ("text".equals(o.optString("type"))) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(o.optString("text", ""));
                }
            }
            return sb.toString();
        }
        return String.valueOf(c);
    }

    // ---------------- 上游 agent：流式 + 详细步骤 + 视觉识别 + 工具循环 ----------------

    private static String agentStream(final Context ctx, String cid, UserTurn userTurn, DeltaSink sink) throws Exception {
        return agentStream(ctx, cid, userTurn, sink, null);
    }

    private static String agentStream(final Context ctx, String cid, UserTurn userTurn, DeltaSink sink, AtomicBoolean activeFlag) throws Exception {
        JSONObject c = CfgClient.get(ctx);
        String base = Store.str(c, Store.K_BASE_URL, "").trim();
        String key = Store.str(c, Store.K_API_KEY, "").trim();
        String model = Store.str(c, Store.K_MODEL, "").trim();
        if (model.isEmpty()) model = Store.str(c, Store.K_THIRD_MODEL, "").trim();
        if (model.isEmpty()) model = "deepseek";
        if (base.isEmpty()) return "（未配置 base_url，无法调用上游 API）";
        String url = base.endsWith("/") ? base : base + "/";
        if (url.endsWith("/v1/")) url += "chat/completions";
        else if (url.endsWith("/v1")) url += "/chat/completions";
        else url += "v1/chat/completions";

        int maxRounds = 32;
        try {
            int v = Integer.parseInt(Store.str(c, "relay_max_rounds", "32").trim());
            if (v > 0 && v <= 80) maxRounds = v;
        } catch (Throwable ignore) { }

        String thinkLevel = Store.str(c, Store.K_THINK, "follow").trim().toLowerCase(Locale.US);
        boolean allowReasoning = !"off".equals(thinkLevel);
        boolean compressOn = Store.bool(c, Store.K_CTX_COMPRESS, true);
        int ctxBudget = effectiveCtxBudget(c, model);
        Log.i(TAG, "agentStream cid=" + cid + " model=" + model + " think=" + thinkLevel
                + " ctxBudget=" + ctxBudget + " compress=" + compressOn);

        SessionState session = sessionLoad(ctx, cid);
        boolean isFreshChat;
        synchronized (LOCK) {
            isFreshChat = session.messages.isEmpty() && (session.summary == null || session.summary.trim().isEmpty());
        }
        if (!isFreshChat) {
            compactSessionHistoryIfNeeded(ctx, cid, session, url, key, model, ctxBudget, compressOn, allowReasoning, sink);
        }

        JSONArray messages = new JSONArray();
        boolean useCustomImg = Store.isCustomImageReady(c);
        boolean useCustomSearch = Store.isCustomSearchReady(c);
        String kbBoot = Store.bool(c, Store.K_KB_AUTO_INJECT, true) ? KbStore.buildBootstrapContext(ctx, 2200) : "";
        KbStore.syncRoot(ctx);
        messages.put(msg("system", buildSystemPrompt(useCustomImg, useCustomSearch, ctxBudget, Store.effectiveImageModel(c), KbStore.root(), kbBoot)));

        appendSessionHistory(messages, session, ctxBudget);

        // Build current user message (multimodal if user uploaded images)
        String userPromptText = userTurn.displayText;
        if (isFreshChat) {
            userPromptText = "[新对话开始：请仅专注本次用户需求，不要沿用任何其他无关话题；若独立显示上残留其他 App，请直接用 vs_open 打开本任务目标应用]\n\n"
                    + userPromptText;
        }
        if (userTurn.imageDataUrls.isEmpty()) {
            messages.put(msg("user", userPromptText));
        } else {
            messages.put(buildMultimodalUserMsg(userPromptText, userTurn.imageDataUrls));
        }

        String finalAnswer = "";
        String prevSig = "";
        int sameSigStreak = 0;
        int sameFrameSeeStreak = 0;
        String lastSeenImgPath = "";
        int[] reasoningDowngrade = new int[]{0};
        boolean[] visionDisabled = new boolean[]{false};
        boolean[] streamOptionsDisabled = new boolean[]{false};
        boolean[] hadPriorReasoning = new boolean[]{false};
        int stepNo = 0;

        TL_USER_PROMPT.set(userTurn.plainText == null ? "" : userTurn.plainText);
        TL_SESSION_ID.set(cid == null ? "" : cid);
        TL_MODEL.set(model);
        TL_PROGRESS_SINK.set(sink);
        if (userTurn.lastImagePath != null && !userTurn.lastImagePath.isEmpty()) {
            session.lastUploadedImagePath = userTurn.lastImagePath;
            sLastUploadedImagePath = userTurn.lastImagePath;
            TL_LAST_IMG.set(userTurn.lastImagePath);
        } else if (session.lastUploadedImagePath != null && !session.lastUploadedImagePath.isEmpty()) {
            TL_LAST_IMG.set(session.lastUploadedImagePath);
        } else {
            // Explicitly block cross-session stale image leaks into shop_search / shop_compare
            TL_LAST_IMG.set("");
        }
        String effRoute = TL_ROUTE.get();
        if (effRoute == null || effRoute.isEmpty()) effRoute = "custom_relay";
        try {
            for (int round = 0; round < maxRounds; round++) {
                if (activeFlag != null && !activeFlag.get()) {
                    Log.i(TAG, "agentStream aborted: client disconnected cid=" + cid);
                    break;
                }
                ctxBudget = effectiveCtxBudget(c, model);
                compactLoopMessages(messages, ctxBudget, compressOn);
                if (visionDisabled[0]) flattenAllImagesToText(messages);

                JSONObject reqBody = new JSONObject();
                reqBody.put("model", model);
                reqBody.put("messages", messages);
                reqBody.put("tools", toolDefs(useCustomImg, useCustomSearch));
                reqBody.put("tool_choice", "auto");
                reqBody.put("stream", true);

                StringBuilder content = new StringBuilder();
                Map<Integer, String[]> calls = new HashMap<Integer, String[]>();
                String httpErr = streamUpstreamWithRetry(
                        ctx, effRoute, cid,
                        url, key, model, reqBody, messages, ctxBudget, compressOn,
                        thinkLevel, reasoningDowngrade, visionDisabled, streamOptionsDisabled,
                        allowReasoning, true, hadPriorReasoning,
                        content, calls, sink, round);
                if (httpErr != null) {
                    if (content.length() > 0) {
                        finalAnswer = content.toString();
                        break;
                    }
                    return httpErr;
                }

                if (calls.isEmpty()) { finalAnswer = content.toString(); break; }

                StringBuilder sig = new StringBuilder();
                List<Integer> keys = new ArrayList<Integer>(calls.keySet());
                Collections.sort(keys);
                for (Integer k : keys) { String[] cur = calls.get(k); sig.append(cur[1]).append('|').append(cur[2]).append(';'); }
                String sigStr = sig.toString();
                if (sigStr.equals(prevSig)) {
                    sameSigStreak++;
                    if (sameSigStreak >= 4) { break; }
                } else {
                    prevSig = sigStr;
                    sameSigStreak = 0;
                }

                JSONArray tcArr = new JSONArray();
                for (Integer k : keys) {
                    String[] cur = calls.get(k);
                    JSONObject fnObj = new JSONObject();
                    fnObj.put("name", cur[1]);
                    fnObj.put("arguments", cur[2].isEmpty() ? "{}" : cur[2]);
                    JSONObject tc = new JSONObject();
                    tc.put("id", cur[0].isEmpty() ? ("call_" + round + "_" + k) : cur[0]);
                    tc.put("type", "function");
                    tc.put("function", fnObj);
                    tcArr.put(tc);
                }
                JSONObject am = new JSONObject();
                am.put("role", "assistant");
                am.put("content", content.toString());
                am.put("tool_calls", tcArr);
                messages.put(am);

                // Collect screenshots from any vs_see or Act-then-Observe action in this round; append as multimodal vision message AFTER all tool messages
                List<JSONObject> pendingVisionShots = new ArrayList<JSONObject>();
                boolean turnHasExplicitSee = false;
                boolean allParallelSafe = keys.size() >= 2;
                for (Integer k : keys) {
                    String[] curCheck = calls.get(k);
                    if ("vs_see".equals(curCheck[1])) turnHasExplicitSee = true;
                    if (!isParallelSafeTool(curCheck[1], curCheck[2])) allParallelSafe = false;
                }

                // Parallelize independent read-only / net_capture(start) calls in the same turn (e.g. kb_read + net_capture + vs_list)
                final Map<Integer, String> precomputedOuts = new ConcurrentHashMap<Integer, String>();
                final Map<Integer, Long> precomputedElapsed = new ConcurrentHashMap<Integer, Long>();
                // Every parallel key that was submitted gets a final result (its own output or a timeout marker) so the
                // sequential loop below never re-executes a still-running tool.
                final java.util.Set<Integer> submittedParallel = new java.util.HashSet<Integer>();
                if (allParallelSafe) {
                    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(keys.size());
                    final String fPrompt = TL_USER_PROMPT.get();
                    final String fSid = TL_SESSION_ID.get();
                    final String fRoute = effRoute;
                    final String fModel = model;
                    for (final Integer k : keys) {
                        final String[] curP = calls.get(k);
                        final String pArgs = curP[2].isEmpty() ? "{}" : curP[2];
                        submittedParallel.add(k);
                        Thread worker = new Thread(new Runnable() {
                            @Override public void run() {
                                long pt0 = SystemClock.uptimeMillis();
                                String pr;
                                try {
                                    TL_MODEL.set(fModel);
                                    pr = execTool(ctx, curP[1], pArgs, fPrompt, fSid, fRoute);
                                } catch (Throwable pt) {
                                    pr = "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(pt)) + "\"}";
                                } finally {
                                    TL_MODEL.remove();
                                }
                                long pdt = SystemClock.uptimeMillis() - pt0;
                                precomputedOuts.put(k, pr);
                                precomputedElapsed.put(k, Long.valueOf(pdt));
                                latch.countDown();
                            }
                        }, "amoo-tool-p-" + k);
                        worker.setDaemon(true);
                        worker.start();
                    }
                    try { latch.await(30L, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignore) { }
                }
                // Timeout safety: mark any submitted-but-unfinished key so it is NOT executed a second time.
                for (Integer k : submittedParallel) {
                    if (!precomputedOuts.containsKey(k)) {
                        String prev = precomputedOuts.putIfAbsent(k, "{\"ok\":false,\"timeout\":true,\"error\":\"并行工具执行超过 30s 仍未返回，已防止重复执行\"}");
                        if (prev == null) precomputedElapsed.put(k, Long.valueOf(30000L));
                    }
                }

                for (Integer k : keys) {
                    if (activeFlag != null && !activeFlag.get()) {
                        Log.i(TAG, "agentStream tool loop aborted: client disconnected cid=" + cid);
                        break;
                    }
                    stepNo++;
                    String[] cur = calls.get(k);
                    String name = cur[1];
                    String args = cur[2].isEmpty() ? "{}" : cur[2];
                    String tcid = cur[0].isEmpty() ? ("call_" + round + "_" + k) : cur[0];
                    String rawOut;
                    long elapsedMs;
                    if (precomputedOuts.containsKey(k)) {
                        rawOut = precomputedOuts.get(k);
                        Long pe = precomputedElapsed.get(k);
                        elapsedMs = pe == null ? 0L : pe.longValue();
                    } else {
                        long st0 = SystemClock.uptimeMillis();
                        rawOut = execTool(ctx, name, args);
                        elapsedMs = SystemClock.uptimeMillis() - st0;
                    }

                    int usedSlot = parseSlotFromArgs(args);
                    VsScreen.Slot slotObj = VsScreen.getSlot(usedSlot);
                    int effSlot = slotObj != null ? slotObj.slot : usedSlot;
                    int effDisp = slotObj != null ? slotObj.activeDisplay() : -1;
                    String activeApp = (slotObj != null && slotObj.lastPkg != null) ? slotObj.lastPkg : "";
                    int sw = VsScreen.screenW(effSlot) > 0 ? VsScreen.screenW(effSlot) : 1200;
                    int sh = VsScreen.screenH(effSlot) > 0 ? VsScreen.screenH(effSlot) : 2670;
                    boolean isNavAction = "vs_open".equals(name) || "vs_attach_real".equals(name)
                            || "vs_tap".equals(name) || "vs_swipe".equals(name)
                            || "vs_type".equals(name) || "vs_key".equals(name);
                    String beforeFp = isNavAction ? ExploreTracker.getLastFingerprint(effSlot) : "";
                    String argTargetHint = "";
                    double argFx = -1.0, argFy = -1.0;
                    try {
                        JSONObject ao = new JSONObject(args);
                        argTargetHint = ao.optString("text", "").trim();
                        if (argTargetHint.isEmpty()) argTargetHint = ao.optString("desc", "").trim();
                        if (argTargetHint.isEmpty()) argTargetHint = ao.optString("app", "").trim();
                        if (argTargetHint.isEmpty()) argTargetHint = ao.optString("key", "").trim();
                        if (ao.has("fx") && ao.has("fy") && !ao.isNull("fx") && !ao.isNull("fy")) {
                            argFx = optDoubleFlexible(ao, "fx", -1.0);
                            argFy = optDoubleFlexible(ao, "fy", -1.0);
                        }
                    } catch (Throwable ignore) { }

                    String stepTitle = buildStepDisplayName(stepNo, name, args);
                    // 1) Navigation actions: wait for page settle FIRST, then record page_changed / stagnant_streak / recovery_hint.
                    ExploreTracker.ScreenState settledState = null;
                    ExploreTracker.DiffOutcome settledDiff = null;
                    if (isNavAction && effDisp >= 0) {
                        try {
                            JSONObject check = new JSONObject(rawOut);
                            if (check.optBoolean("ok", false)) {
                                int waitMs = ("vs_open".equals(name) || "vs_attach_real".equals(name)) ? 2400 : 1400;
                                settledState = ExploreTracker.waitForPageSettle(effDisp, beforeFp, waitMs);
                                settledDiff = ExploreTracker.recordAndEvaluate(
                                        effSlot, activeApp, name, argTargetHint, argFx, argFy, beforeFp, settledState);
                            }
                        } catch (Throwable ignore) { }
                    }
                    // 2) Act-then-Observe: when vs_open/vs_tap/vs_swipe/vs_key succeeds (and turn didn't explicitly call vs_see),
                    // attach the fresh (already settled) frame + compact nodes in the SAME turn to halve LLM rounds.
                    boolean isLastActCall = (k.equals(keys.get(keys.size() - 1)));
                    boolean autoObserve = !visionDisabled[0] && !turnHasExplicitSee && isLastActCall
                            && effDisp >= 0 && shouldAutoObserve(name, args, rawOut);
                    boolean attachShotForSparseNodes = false;
                    String observeShotJson = null;
                    String effectiveRawOut = rawOut;
                    if ("vs_see".equals(name) && effDisp >= 0) {
                        observeShotJson = rawOut;
                    } else if (autoObserve) {
                        // Navigation actions already settled above; only lightweight actions need a short settle before capture.
                        if (!isNavAction) {
                            long settleMs = "shop_search".equals(name) ? 1200L
                                    : ("vs_open".equals(name) ? 800L : ("vs_swipe".equals(name) ? 300L : 650L));
                            sleepQuiet(settleMs);
                        }
                        try {
                            observeShotJson = VsScreen.see(ctx, effSlot);
                        } catch (Throwable ignore) { }
                    }
                    if (observeShotJson != null && effDisp >= 0) {
                        try {
                            JSONObject so = new JSONObject(observeShotJson);
                            if (so.optBoolean("ok", false)) {
                                String dump;
                                if (settledState != null && settledState.rawDump != null && !settledState.rawDump.trim().isEmpty()) {
                                    dump = settledState.rawDump;
                                } else {
                                    dump = VsUi.dump(effDisp);
                                }
                                JSONObject compactNodes = OfficialAutoBridge.compactNodesSummary(
                                        dump, so.optInt("screenW", sw), so.optInt("screenH", sh), 75);
                                JSONObject ro = new JSONObject(rawOut);
                                ro.put("screen", compactNodes);
                                ro.put("dual_channel", "a11y+vision");
                                if ("vs_see".equals(name) && settledState == null) {
                                    ExploreTracker.ScreenState st = ExploreTracker.analyzeDump(dump);
                                    ExploreTracker.updateBaseline(effSlot, st);
                                    if (st.isTimetableLike) ro.put("timetable_detected", true);
                                    if (!st.weekHint.isEmpty()) ro.put("week_hint", st.weekHint);
                                }
                                if (autoObserve) {
                                    ro.put("auto_observed", true);
                                    ro.put("blankFrame", so.optBoolean("blankFrame", false));
                                }
                                effectiveRawOut = ro.toString();
                            }
                        } catch (Throwable ignore) { }
                    } else if ("vs_nodes".equals(name) && effDisp >= 0) {
                        try {
                            ExploreTracker.ScreenState ns = ExploreTracker.analyzeDump(rawOut);
                            ExploreTracker.updateBaseline(effSlot, ns);
                            if (ns.nodeCount <= 4 && !visionDisabled[0]) {
                                attachShotForSparseNodes = true;
                            }
                        } catch (Throwable ignore) { }
                    }
                    if (settledState != null && settledDiff != null) {
                        try {
                            JSONObject ro = new JSONObject(effectiveRawOut);
                            if (ro.optBoolean("ok", false)) {
                                if (!ro.has("screen")) {
                                    ro.put("screen", OfficialAutoBridge.compactNodesSummary(settledState.rawDump, sw, sh, 75));
                                }
                                ro.put("page_changed", settledDiff.pageChanged);
                                ro.put("stagnant_streak", settledDiff.stagnantStreak);
                                if (settledDiff.isTimetableLike) ro.put("timetable_detected", true);
                                if (!settledDiff.weekHint.isEmpty()) ro.put("week_hint", settledDiff.weekHint);
                                if (!settledDiff.recoveryHint.isEmpty()) ro.put("recovery_hint", settledDiff.recoveryHint);
                                effectiveRawOut = ro.toString();
                                if (settledState.nodeCount <= 4 && !visionDisabled[0] && !autoObserve) {
                                    attachShotForSparseNodes = true;
                                }
                            }
                        } catch (Throwable ignore) { }
                    }
                    String detailedToolJson = buildDetailedStepPayload(stepNo, name, stepTitle, args, effectiveRawOut, effSlot, effDisp, activeApp, elapsedMs);
                    Log.i(TAG, "step#" + stepNo + " " + name + " " + cut(args, 90) + " (" + elapsedMs + "ms" + (autoObserve ? "+obs" : "") + ") -> " + cut(rawOut, 140));

                    try {
                        sink.tool(tcid, name, stepTitle, formatArgsForUi(args), cut(detailedToolJson, 2200));
                    } catch (Throwable ignore) { }

                    JSONObject tm = new JSONObject();
                    tm.put("role", "tool");
                    tm.put("tool_call_id", tcid);
                    tm.put("content", cut(detailedToolJson, 8000));
                    messages.put(tm);

                    // Attach real screenshot image (with 0.1/0.05 normalized coordinate grid ruler) for visual recognition!
                    if (("vs_see".equals(name) || autoObserve || attachShotForSparseNodes) && !visionDisabled[0]) {
                        try {
                            String shotJson = observeShotJson != null ? observeShotJson
                                    : ("vs_see".equals(name) ? rawOut : VsScreen.see(ctx, effSlot));
                            JSONObject ro = new JSONObject(shotJson);
                            if (ro.optBoolean("ok", false)) {
                                String imgPath = ro.optString("path", "");
                                if ("vs_see".equals(name)) {
                                    sameFrameSeeStreak++;
                                } else {
                                    sameFrameSeeStreak = 0;
                                }
                                double cfx1 = 0.0, cfy1 = 0.0, cfx2 = 1.0, cfy2 = 1.0;
                                boolean hasCrop = false;
                                if ("vs_see".equals(name)) {
                                    try {
                                        JSONObject sa = new JSONObject(args);
                                        if (sa.has("fx1") && sa.has("fy1") && sa.has("fx2") && sa.has("fy2")) {
                                            cfx1 = optDoubleFlexible(sa, "fx1", 0.0);
                                            cfy1 = optDoubleFlexible(sa, "fy1", 0.0);
                                            cfx2 = optDoubleFlexible(sa, "fx2", 1.0);
                                            cfy2 = optDoubleFlexible(sa, "fy2", 1.0);
                                            hasCrop = normalizeCropRect(cfx1, cfy1, cfx2, cfy2, 1000, 1000) != null;
                                        } else {
                                            String rgn = sa.optString("region", "").trim().toLowerCase(Locale.US);
                                            float[] rb = resolveRegionBounds(rgn);
                                            if (rb[1] - rb[0] < 0.99f) {
                                                cfx1 = 0.0; cfx2 = 1.0; cfy1 = rb[0]; cfy2 = rb[1];
                                                hasCrop = true;
                                            }
                                        }
                                    } catch (Throwable ignore) { }
                                }
                                int maxW = hasCrop ? 1080 : 960;
                                int qual = hasCrop ? 84 : 78;
                                String detail = hasCrop ? "high" : "auto";
                                String dataUrl = hasCrop
                                        ? encodeScreenshotAsJpegDataUrl(imgPath, maxW, qual, true, cfx1, cfy1, cfx2, cfy2)
                                        : encodeScreenshotAsJpegDataUrl(imgPath, maxW, qual, true);
                                if (dataUrl != null) {
                                    JSONObject vi = new JSONObject();
                                    vi.put("step", stepNo);
                                    vi.put("slot", ro.optInt("slot", effSlot));
                                    vi.put("displayId", ro.optInt("displayId", effDisp));
                                    vi.put("activeApp", activeApp);
                                    vi.put("screenW", ro.optInt("screenW", 1200));
                                    vi.put("screenH", ro.optInt("screenH", 2670));
                                    vi.put("path", imgPath);
                                    vi.put("dataUrl", dataUrl);
                                    vi.put("detail", detail);
                                    vi.put("autoObserved", autoObserve);
                                    vi.put("hasCrop", hasCrop);
                                    if (hasCrop) {
                                        vi.put("cropDesc", String.format(Locale.US, "[%.2f,%.2f]-[%.2f,%.2f]", cfx1, cfy1, cfx2, cfy2));
                                    }
                                    vi.put("sameFrameStreak", sameFrameSeeStreak);
                                    pendingVisionShots.add(vi);
                                }
                            }
                        } catch (Throwable vt) {
                            Log.w(TAG, "vision encode err: " + vt);
                        }
                    }
                }

                // Append vision image message(s) after ALL tool responses of this assistant turn (valid OpenAI message order)
                for (int viIdx = 0; viIdx < pendingVisionShots.size(); viIdx++) {
                    JSONObject vi = pendingVisionShots.get(viIdx);
                    String stallWarn = "";
                    int streak = vi.optInt("sameFrameStreak", 0);
                    if (streak >= 3) {
                        stallWarn = "\n⚠ 你已连续查看/裁剪同一静止画面 " + streak + " 次！请停止继续局部裁剪，立即根据已经看到的内容（或向下滑动一次查看下半部）整理并输出最终答案！";
                    }
                    String cap = "[步骤 #" + vi.optInt("step")
                            + (vi.optBoolean("autoObserved") ? " 动作后自动附带最新截图" : " 实时屏幕截图")
                            + (vi.optBoolean("hasCrop") ? ("（局部放大 " + vi.optString("cropDesc") + "，标尺仍为全屏坐标）") : "（含 0.1/0.05 坐标标尺）")
                            + "] 槽位=" + vi.optInt("slot")
                            + " displayId=" + vi.optInt("displayId")
                            + " 当前应用=" + vi.optString("activeApp")
                            + " 原始分辨率=" + vi.optInt("screenW") + "x" + vi.optInt("screenH")
                            + " 文件路径=" + vi.optString("path")
                            + "\n请直接视觉识别图中文字/按钮/表格（无需再单独调 vs_see 确认同屏画面）；若已看清某区域内容，请在思考中立刻记下要点，切勿反复重裁同一区域。标尺坐标可直接传给 vs_tap。"
                            + stallWarn;
                    messages.put(buildMultimodalUserMsg(cap, Collections.singletonList(vi.optString("dataUrl")), vi.optString("detail", "auto")));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "agentStream err: " + t);
            if (finalAnswer.isEmpty()) throw t;
        } finally {
            TL_USER_PROMPT.remove();
            TL_SESSION_ID.remove();
            TL_LAST_IMG.remove();
            TL_PROGRESS_SINK.remove();
        }

        if ((finalAnswer == null || finalAnswer.isEmpty()) && (activeFlag == null || activeFlag.get())) {
            try {
                compactLoopMessages(messages, ctxBudget, compressOn);
                JSONArray msgs2 = new JSONArray();
                for (int i = 0; i < messages.length(); i++) msgs2.put(messages.get(i));
                msgs2.put(msg("user", "请根据以上全部操作与视觉识别结果，直接用清晰中文整理并回答用户的问题，不要再调用工具。"));
                JSONObject rb = new JSONObject();
                rb.put("model", model); rb.put("messages", msgs2); rb.put("stream", true);
                StringBuilder sum = new StringBuilder();
                Map<Integer, String[]> ignoredCalls = new HashMap<Integer, String[]>();
                streamUpstreamWithRetry(
                        ctx, effRoute, cid,
                        url, key, model, rb, msgs2, ctxBudget, compressOn,
                        thinkLevel, reasoningDowngrade, visionDisabled, streamOptionsDisabled,
                        allowReasoning, false, hadPriorReasoning,
                        sum, ignoredCalls, sink, -1);
                finalAnswer = stripDsmlLeak(sum.toString());
            } catch (Throwable t) {
                Log.w(TAG, "summary err: " + t);
            }
        }

        if (finalAnswer != null && !finalAnswer.trim().isEmpty()) {
            synchronized (LOCK) {
                try {
                    JSONObject um = msg("user", cut(userTurn.displayText, HIST_MSG_MAX_CHARS));
                    um.put("_route", "custom_relay");
                    um.put("_ts", System.currentTimeMillis());
                    um.put("_seen_off", false);
                    JSONObject am = msg("assistant", cut(finalAnswer, HIST_MSG_MAX_CHARS));
                    am.put("_route", "custom_relay");
                    am.put("_ts", System.currentTimeMillis());
                    am.put("_seen_off", false);
                    session.messages.add(um);
                    session.messages.add(am);
                    while (session.messages.size() > HIST_MAX_MSGS) session.messages.remove(0);
                    session.updatedAt = System.currentTimeMillis();
                } catch (Throwable ignore) { }
            }
            persistSessions(ctx);
        }
        return finalAnswer;
    }

    static boolean isParallelSafeTool(String name, String argsJson) {
        if (name == null) return false;
        if ("kb_list".equals(name) || "kb_read".equals(name) || "kb_search".equals(name)
                || "fs_list".equals(name) || "fs_read".equals(name) || "fs_search".equals(name)
                || "vs_list".equals(name) || "vs_search".equals(name)) {
            return true;
        }
        if ("net_capture".equals(name)) {
            try {
                JSONObject o = new JSONObject(argsJson == null || argsJson.isEmpty() ? "{}" : argsJson);
                String act = NetCapture.normalizeAction(o.optString("action", "capture"));
                // start writes the shared tcpdump pid file; two parallel starts would race — keep only read-only actions parallel-safe.
                return "status".equals(act) || "connections".equals(act) || "inspect".equals(act);
            } catch (Throwable ignore) {
                return false;
            }
        }
        return false;
    }

    static boolean shouldAutoObserve(String name, String argsJson, String rawOut) {
        if (name == null || rawOut == null || !rawOut.contains("\"ok\":true")) return false;
        if (!"vs_open".equals(name) && !"vs_tap".equals(name) && !"vs_swipe".equals(name)
                && !"vs_key".equals(name) && !"shop_search".equals(name)) {
            return false;
        }
        if (argsJson != null && argsJson.contains("\"observe\"")) {
            try {
                JSONObject o = new JSONObject(argsJson);
                if ("false".equalsIgnoreCase(String.valueOf(o.opt("observe")))) return false;
            } catch (Throwable ignore) { }
        }
        return true;
    }

    /** Validates normalized crop rectangle [fx1, fy1, fx2, fy2] and converts to pixel rect [x, y, w, h]. Returns null if invalid or essentially full-screen. */
    static int[] normalizeCropRect(double fx1, double fy1, double fx2, double fy2, int imgW, int imgH) {
        if (imgW <= 0 || imgH <= 0) return null;
        if (Double.isNaN(fx1) || Double.isNaN(fy1) || Double.isNaN(fx2) || Double.isNaN(fy2)) return null;
        double x1 = Math.max(0.0, Math.min(1.0, Math.min(fx1, fx2)));
        double x2 = Math.max(0.0, Math.min(1.0, Math.max(fx1, fx2)));
        double y1 = Math.max(0.0, Math.min(1.0, Math.min(fy1, fy2)));
        double y2 = Math.max(0.0, Math.min(1.0, Math.max(fy1, fy2)));
        if ((x2 - x1) < 0.08 || (y2 - y1) < 0.03) return null;
        if ((x2 - x1) > 0.96 && (y2 - y1) > 0.96) return null;
        int px1 = (int) Math.floor(x1 * imgW);
        int py1 = (int) Math.floor(y1 * imgH);
        int px2 = (int) Math.ceil(x2 * imgW);
        int py2 = (int) Math.ceil(y2 * imgH);
        int cw = Math.max(1, Math.min(imgW - px1, px2 - px1));
        int ch = Math.max(1, Math.min(imgH - py1, py2 - py1));
        return new int[]{px1, py1, cw, ch};
    }

    static JSONObject buildMultimodalUserMsg(String text, List<String> dataUrls) throws Exception {
        return buildMultimodalUserMsg(text, dataUrls, "auto");
    }

    static JSONObject buildMultimodalUserMsg(String text, List<String> dataUrls, String detail) throws Exception {
        JSONArray parts = new JSONArray();
        JSONObject tp = new JSONObject();
        tp.put("type", "text");
        tp.put("text", text == null ? "" : text);
        parts.put(tp);
        String effDetail = (detail == null || detail.isEmpty()) ? "auto" : detail;
        for (int i = 0; i < dataUrls.size(); i++) {
            String u = dataUrls.get(i);
            if (u == null || u.isEmpty()) continue;
            JSONObject iu = new JSONObject();
            iu.put("url", u);
            iu.put("detail", effDetail);
            JSONObject ip = new JSONObject();
            ip.put("type", "image_url");
            ip.put("image_url", iu);
            parts.put(ip);
        }
        JSONObject m = new JSONObject();
        m.put("role", "user");
        m.put("content", parts);
        return m;
    }

    /** 解析局部裁剪区域对应的纵向比例区间 [fyStart, fyEnd]（支持 full / top / middle / bottom）。 */
    static float[] resolveRegionBounds(String region) {
        String r = region == null ? "" : region.trim().toLowerCase(Locale.US);
        if ("top".equals(r)) return new float[] {0.0f, 0.58f};
        if ("middle".equals(r)) return new float[] {0.22f, 0.78f};
        if ("bottom".equals(r)) return new float[] {0.42f, 1.0f};
        return new float[] {0.0f, 1.0f};
    }

    /** 把本地 PNG/JPG 缩放到不超过 maxWidth 并编成 data:image/jpeg;base64,...；drawGrid=true 时仅在内存副本叠加 0.1/0.05 坐标标尺。 */
    static String encodeScreenshotAsJpegDataUrl(String path, int maxWidth, int quality, boolean drawGrid) {
        return encodeScreenshotAsJpegDataUrl(path, maxWidth, quality, drawGrid, 0.0, 0.0, 1.0, 1.0);
    }

    static String encodeScreenshotAsJpegDataUrl(String path, int maxWidth, int quality, boolean drawGrid,
                                                double cropFx1, double cropFy1, double cropFx2, double cropFy2) {
        if (path == null || path.isEmpty()) return null;
        Bitmap src = null;
        Bitmap cropped = null;
        Bitmap scaled = null;
        Bitmap mutable = null;
        try {
            File f = new File(path);
            if (!f.exists() || !f.canRead()) return null;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = drawGrid ? Bitmap.Config.ARGB_8888 : Bitmap.Config.RGB_565;
            src = BitmapFactory.decodeFile(path, opts);
            if (src == null) return null;
            int fullW = src.getWidth();
            int fullH = src.getHeight();
            Bitmap out = src;
            double rFx1 = 0.0, rFy1 = 0.0, rFx2 = 1.0, rFy2 = 1.0;
            int[] crop = normalizeCropRect(cropFx1, cropFy1, cropFx2, cropFy2, fullW, fullH);
            if (crop != null) {
                // Prevent ultra-thin unreadable slivers (e.g. 120x1389) by widening narrow tall crops to at least 0.25 * cropH
                int cx = crop[0], cy = crop[1], cw = crop[2], ch = crop[3];
                int minW = Math.min(fullW, Math.round(ch * 0.30f));
                if (cw < minW && ch > 400) {
                    int add = minW - cw;
                    cx = Math.max(0, cx - add / 2);
                    cw = Math.min(fullW - cx, minW);
                }
                cropped = Bitmap.createBitmap(src, cx, cy, cw, ch);
                out = cropped;
                rFx1 = cx / (double) fullW;
                rFy1 = cy / (double) fullH;
                rFx2 = (cx + cw) / (double) fullW;
                rFy2 = (cy + ch) / (double) fullH;
            }
            int w = out.getWidth();
            int h = out.getHeight();
            int maxH = (crop != null) ? 1440 : maxWidth * 3;
            if (crop != null && w > 0 && w < 720 && h > 0 && h < 1200) {
                // Upscale small crop regions up to 2.5x, capped by maxH so we never produce a 450x3540 noodle!
                float scale = Math.min(2.5f, Math.min(720f / (float) w, (float) maxH / (float) h));
                if (scale > 1.05f) {
                    int nw = Math.max(1, Math.round(w * scale));
                    int nh = Math.max(1, Math.round(h * scale));
                    scaled = Bitmap.createScaledBitmap(out, nw, nh, true);
                    out = scaled;
                }
            } else if ((w > maxWidth && maxWidth > 0) || (h > maxH && maxH > 0)) {
                float sx = (maxWidth > 0 && w > maxWidth) ? (maxWidth / (float) w) : 1.0f;
                float sy = (maxH > 0 && h > maxH) ? (maxH / (float) h) : 1.0f;
                float s = Math.min(sx, sy);
                int nw = Math.max(1, Math.round(w * s));
                int nh = Math.max(1, Math.round(h * s));
                scaled = Bitmap.createScaledBitmap(out, nw, nh, true);
                out = scaled;
            }
            if (drawGrid) {
                if (!out.isMutable() || out.getConfig() != Bitmap.Config.ARGB_8888) {
                    mutable = out.copy(Bitmap.Config.ARGB_8888, true);
                    out = mutable;
                }
                drawCoordinateRuler(out, rFx1, rFy1, rFx2, rFy2);
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, quality, bo);
            byte[] jpeg = bo.toByteArray();
            Log.i(TAG, "vision jpeg " + out.getWidth() + "x" + out.getHeight() + " crop=" + (crop != null) + " grid=" + drawGrid + " bytes=" + jpeg.length);
            return "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP);
        } catch (Throwable t) {
            Log.w(TAG, "encodeScreenshot err: " + t);
            return null;
        } finally {
            if (mutable != null && mutable != scaled && mutable != cropped && mutable != src) try { mutable.recycle(); } catch (Throwable ignore) { }
            if (scaled != null && scaled != cropped && scaled != src) try { scaled.recycle(); } catch (Throwable ignore) { }
            if (cropped != null && cropped != src) try { cropped.recycle(); } catch (Throwable ignore) { }
            if (src != null) try { src.recycle(); } catch (Throwable ignore) { }
        }
    }

    private static void drawCoordinateRuler(Bitmap bmp, double fx1, double fy1, double fx2, double fy2) {
        if (bmp == null || !bmp.isMutable()) return;
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w < 160 || h < 120) return;
        double spanX = fx2 - fx1;
        double spanY = fy2 - fy1;
        if (spanX <= 0.01 || spanY <= 0.01) return;
        Canvas cv = new Canvas(bmp);

        Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(Math.max(1.2f, w / 850f));
        linePaint.setColor(0x5200B8D4);

        Paint minorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        minorPaint.setStyle(Paint.Style.STROKE);
        minorPaint.setStrokeWidth(Math.max(1.2f, w / 950f));
        minorPaint.setColor(0x52FF7043);

        Paint minorLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        minorLinePaint.setStyle(Paint.Style.STROKE);
        minorLinePaint.setStrokeWidth(Math.max(0.9f, w / 1200f));
        minorLinePaint.setColor(0x30FF7043);

        Paint pillBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        pillBg.setStyle(Paint.Style.FILL);
        pillBg.setColor(0xBA111622);

        Paint txtPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        txtPaint.setColor(0xFF00F0FF);
        float ts = Math.max(16f, w * 0.019f);
        txtPaint.setTextSize(ts);
        txtPaint.setFakeBoldText(true);
        txtPaint.setTextAlign(Paint.Align.CENTER);

        Paint minorTxtPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        minorTxtPaint.setColor(0xFFFFAB91);
        float mts = Math.max(12f, w * 0.013f);
        minorTxtPaint.setTextSize(mts);
        minorTxtPaint.setTextAlign(Paint.Align.CENTER);

        Paint.FontMetrics fm = txtPaint.getFontMetrics();
        float txtH = fm.descent - fm.ascent;
        float padX = ts * 0.34f;
        float padY = ts * 0.16f;

        Paint.FontMetrics mfm = minorTxtPaint.getFontMetrics();
        float mtxtH = mfm.descent - mfm.ascent;
        float mpadX = mts * 0.28f;
        float mpadY = mts * 0.12f;

        for (int i = 1; i <= 9; i++) {
            double gx = i / 10.0;
            if (gx <= fx1 || gx >= fx2) continue;
            float x = (float) (((gx - fx1) / spanX) * w);
            cv.drawLine(x, 0, x, h, linePaint);
            String lb = "0." + i;
            float bw = txtPaint.measureText(lb) + padX * 2f;
            float bh = txtH + padY * 2f;
            RectF r = new RectF(x - bw / 2f, 4f, x + bw / 2f, 4f + bh);
            cv.drawRoundRect(r, 6f, 6f, pillBg);
            cv.drawText(lb, x, r.top + padY - fm.ascent, txtPaint);
        }
        // Subtle 0.05 grid lines + compact labels (using full-screen normalized coords even on cropped zooms!)
        for (int i = 1; i <= 19; i += 2) {
            double gx = i / 20.0;
            if (gx <= fx1 || gx >= fx2) continue;
            float x = (float) (((gx - fx1) / spanX) * w);
            cv.drawLine(x, 0, x, h, minorLinePaint);
            cv.drawLine(x, 0, x, ts * 0.85f, minorPaint);
            String lb = String.format(Locale.US, ".%02d", i * 5);
            float bw = minorTxtPaint.measureText(lb) + mpadX * 2f;
            float bh = mtxtH + mpadY * 2f;
            RectF r = new RectF(x - bw / 2f, 4f + txtH + padY * 2f + 2f, x + bw / 2f, 4f + txtH + padY * 2f + 2f + bh);
            cv.drawRoundRect(r, 4f, 4f, pillBg);
            cv.drawText(lb, x, r.top + mpadY - mfm.ascent, minorTxtPaint);
        }

        for (int i = 1; i <= 9; i++) {
            double gy = i / 10.0;
            if (gy <= fy1 || gy >= fy2) continue;
            float y = (float) (((gy - fy1) / spanY) * h);
            cv.drawLine(0, y, w, y, linePaint);
            String lb = "0." + i;
            float bw = txtPaint.measureText(lb) + padX * 2f;
            float bh = txtH + padY * 2f;
            RectF rl = new RectF(4f, y - bh / 2f, 4f + bw, y + bh / 2f);
            cv.drawRoundRect(rl, 6f, 6f, pillBg);
            cv.drawText(lb, rl.centerX(), rl.top + padY - fm.ascent, txtPaint);
            RectF rr = new RectF(w - 4f - bw, y - bh / 2f, w - 4f, y + bh / 2f);
            cv.drawRoundRect(rr, 6f, 6f, pillBg);
            cv.drawText(lb, rr.centerX(), rr.top + padY - fm.ascent, txtPaint);
        }
        for (int i = 1; i <= 19; i += 2) {
            double gy = i / 20.0;
            if (gy <= fy1 || gy >= fy2) continue;
            float y = (float) (((gy - fy1) / spanY) * h);
            cv.drawLine(0, y, w, y, minorLinePaint);
            cv.drawLine(0, y, ts * 0.85f, y, minorPaint);
            cv.drawLine(w - ts * 0.85f, y, w, y, minorPaint);
            String lb = String.format(Locale.US, ".%02d", i * 5);
            float bw = minorTxtPaint.measureText(lb) + mpadX * 2f;
            float bh = mtxtH + mpadY * 2f;
            RectF rr = new RectF(w - 4f - bw, y - bh / 2f, w - 4f, y + bh / 2f);
            cv.drawRoundRect(rr, 4f, 4f, pillBg);
            cv.drawText(lb, rr.centerX(), rr.top + mpadY - mfm.ascent, minorTxtPaint);
        }
    }

    private static String buildStepDisplayName(int stepNo, String name, String argsJson) {
        String base = friendlyName(name);
        String sum = "";
        try {
            JSONObject o = new JSONObject(argsJson == null || argsJson.isEmpty() ? "{}" : argsJson);
            if ("vs_swipe".equals(name)) {
                double y1 = o.optDouble("fy1", 0.5);
                double y2 = o.optDouble("fy2", 0.5);
                sum = (y1 - y2 > 0.08) ? "向下浏览" : ((y2 - y1 > 0.08) ? "向上浏览" : "滑动翻页");
            } else if ("vs_tap".equals(name)) {
                String t = o.optString("text", "").trim();
                if (!t.isEmpty()) sum = cut(t, 16);
                else if (o.has("fx") && o.has("fy")) {
                    sum = String.format(Locale.US, "坐标(%.2f,%.2f)", o.optDouble("fx", 0), o.optDouble("fy", 0));
                } else if (o.has("x") && o.has("y")) {
                    sum = "坐标(" + o.optInt("x", 0) + "," + o.optInt("y", 0) + ")";
                }
            } else {
                String[] keys = {"question", "message", "app", "path", "query", "prompt", "cmd", "text", "key", "dir"};
                for (String k : keys) {
                    String v = o.optString(k, "").trim();
                    if (!v.isEmpty()) { sum = cut(v, 18); break; }
                }
                if (sum.isEmpty() && o.has("slot")) {
                    String sl = o.optString("slot", "").trim();
                    if (!sl.isEmpty() && !"1".equals(sl) && !"0".equals(sl)) sum = "槽位" + sl;
                }
            }
        } catch (Throwable ignore) { }
        return sum.isEmpty() ? ("步骤 #" + stepNo + " · " + base) : ("步骤 #" + stepNo + " · " + base + " · " + sum);
    }

    private static String formatArgsForUi(String argsJson) {
        try {
            JSONObject o = new JSONObject(argsJson == null || argsJson.isEmpty() ? "{}" : argsJson);
            return o.toString(2);
        } catch (Throwable ignore) {
            return argsJson == null ? "{}" : argsJson;
        }
    }

    private static String buildDetailedStepPayload(
            int stepNo, String toolName, String actionTitle, String argsJson, String rawOut,
            int slot, int displayId, String activeApp, long elapsedMs) {
        try {
            JSONObject env = new JSONObject();
            env.put("step", stepNo);
            env.put("tool", toolName);
            env.put("action", actionTitle);
            if (slot > 0) env.put("slot", slot);
            if (displayId >= 0) env.put("displayId", displayId);
            if (activeApp != null && !activeApp.isEmpty()) env.put("activeApp", activeApp);
            env.put("elapsedMs", elapsedMs);
            try {
                JSONObject parsedArgs = new JSONObject(argsJson == null || argsJson.isEmpty() ? "{}" : argsJson);
                if (parsedArgs.length() > 0) env.put("params", parsedArgs);
            } catch (Throwable ignore) { }
            if (rawOut != null && rawOut.trim().startsWith("{")) {
                try {
                    JSONObject parsedOut = new JSONObject(rawOut);
                    env.put("ok", parsedOut.optBoolean("ok", true));
                    env.put("result", parsedOut);
                    return env.toString();
                } catch (Throwable ignore) { }
            }
            env.put("ok", true);
            env.put("result", rawOut == null ? "" : rawOut);
            return env.toString();
        } catch (Throwable t) {
            return rawOut == null ? "{}" : rawOut;
        }
    }

    private static int parseSlotFromArgs(String argsJson) {
        try {
            JSONObject a = new JSONObject(argsJson == null || argsJson.isEmpty() ? "{}" : argsJson);
            return parseSlotArg(a);
        } catch (Throwable ignore) {
            return parseSlotArg(null);
        }
    }

    // ---------------- reasoning_effort 与抗超时/超上下文重试流式请求 ----------------

    /**
     * During multi-step tool loops (round >= 1), default to "off" (reasoning_effort="none") to prevent
     * 13-19s / 2,000-token reasoning stalls on every tap/crop/swipe! Keeps full configured thinkLevel
     * for round 0 (initial planning / single-turn chat) and round -1 (fallback synthesis).
     * If upstream rejects "none" with HTTP 400, downgradeMode >= 1 automatically falls back to "low".
     */
    static String resolveRoundThinkLevel(String thinkLevel, boolean toolMode, int round, int downgradeMode) {
        if (thinkLevel == null || thinkLevel.isEmpty() || "follow".equals(thinkLevel)) return thinkLevel;
        if (toolMode && round >= 1 && ("max".equals(thinkLevel) || "high".equals(thinkLevel) || "medium".equals(thinkLevel) || "low".equals(thinkLevel))) {
            return downgradeMode == 0 ? "off" : "low";
        }
        return thinkLevel;
    }

    private static String applyThinkingParam(JSONObject reqBody, String thinkLevel, int downgradeMode) {
        reqBody.remove("reasoning_effort");
        if (downgradeMode >= 3 || thinkLevel == null || thinkLevel.isEmpty() || "follow".equals(thinkLevel)) {
            return null;
        }
        String eff = null;
        if ("off".equals(thinkLevel)) {
            eff = downgradeMode == 0 ? "none" : null;
        } else if ("low".equals(thinkLevel)) {
            eff = "low";
        } else if ("medium".equals(thinkLevel)) {
            eff = "medium";
        } else if ("high".equals(thinkLevel)) {
            eff = "high";
        } else if ("max".equals(thinkLevel)) {
            if (downgradeMode == 0) eff = "max";
            else if (downgradeMode == 1) eff = "xhigh";
            else eff = "high";
        }
        if (eff != null) {
            try { reqBody.put("reasoning_effort", eff); } catch (Throwable ignore) { }
        }
        return eff;
    }

    private static boolean isReasoningParamError(String err) {
        if (err == null || err.isEmpty()) return false;
        String low = err.toLowerCase(Locale.US);
        return low.contains("reasoning_effort") || low.contains("reasoning")
                || low.contains("xhigh") || low.contains("thinking");
    }

    private static boolean isStreamOptionsError(String err) {
        if (err == null || err.isEmpty()) return false;
        String low = err.toLowerCase(Locale.US);
        return low.contains("stream_options") || low.contains("include_usage");
    }

    private static String streamUpstreamWithRetry(
            Context ctx, String route, String sessionId,
            String url, String key, String model, JSONObject reqBody, JSONArray liveMessages,
            int ctxBudget, boolean compressOn,
            String thinkLevel, int[] reasoningDowngrade, boolean[] visionDisabled, boolean[] streamOptionsDisabled,
            boolean allowReasoning, boolean toolMode, boolean[] hadPriorReasoning,
            StringBuilder content, Map<Integer, String[]> calls,
            DeltaSink sink, int round) throws Exception {
        Throwable lastErr = null;
        for (int attempt = 1; attempt <= UPSTREAM_MAX_ATTEMPTS; attempt++) {
            HttpURLConnection conn = null;
            boolean emittedAny = false;
            boolean emittedReasoning = false;
            boolean flushedToDelta = !toolMode;
            StringBuilder pendingContent = new StringBuilder();
            StringBuilder rBuf = new StringBuilder();
            StringBuilder dBuf = new StringBuilder();
            int totalReasonChars = 0;
            int[] apiUsage = new int[]{0, 0, 0, 0, 0}; // prompt, comp, reason, cached, exact(0/1)
            long lastRFlush = SystemClock.uptimeMillis();
            long lastDFlush = lastRFlush;
            long t0 = lastRFlush;
            int roundReasonUiChars = 0;
            boolean roundReasonCapped = false;
            final int maxReasonUiChars = (toolMode && round > 0) ? 720 : 2400;
            String effectiveThink = resolveRoundThinkLevel(thinkLevel, toolMode, round, reasoningDowngrade[0]);
            String sentEffort = applyThinkingParam(reqBody, effectiveThink, reasoningDowngrade[0]);
            if (streamOptionsDisabled != null && !streamOptionsDisabled[0]) {
                try {
                    JSONObject so = new JSONObject();
                    so.put("include_usage", true);
                    reqBody.put("stream_options", so);
                } catch (Throwable ignore) { }
            } else {
                reqBody.remove("stream_options");
            }
            if (attempt == 1 && (round == 0 || round == 1)) {
                Log.i(TAG, "upstream model=" + model + " round=" + round + " reasoning_effort=" + sentEffort
                        + " estTokens=" + estimateMessagesTokens(liveMessages) + "/" + ctxBudget);
            }
            byte[] bodyBytes = reqBody.toString().getBytes("UTF-8");
            try {
                content.setLength(0);
                calls.clear();
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(UPSTREAM_CONNECT_TIMEOUT_MS);
                int effReadTimeout = (attempt == 1 && toolMode && round >= 0) ? UPSTREAM_FIRST_READ_TIMEOUT_MS : UPSTREAM_READ_TIMEOUT_MS;
                conn.setReadTimeout(effReadTimeout);
                conn.setUseCaches(false);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Accept", "text/event-stream");
                conn.setFixedLengthStreamingMode(bodyBytes.length);
                if (!key.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + key);
                OutputStream os = conn.getOutputStream();
                os.write(bodyBytes);
                os.flush();
                os.close();

                int code = conn.getResponseCode();
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                if (code >= 400) {
                    String err = readAll(in);
                    conn.disconnect();
                    conn = null;

                    // 1) 上下文超长：自动学习模型真实上限 -> 立即压缩 -> 重试
                    if (code == 400 && isContextLengthError(err) && attempt < UPSTREAM_MAX_ATTEMPTS) {
                        int parsedMax = parseContextLimitFromError(err);
                        int newCap = parsedMax > 0 ? parsedMax : Math.max(8192, ctxBudget / 2);
                        RUNTIME_MODEL_MAX_CTX.put(model.trim().toLowerCase(Locale.US), Integer.valueOf(newCap));
                        compactLoopMessages(liveMessages, newCap, true);
                        reqBody.put("messages", liveMessages);
                        Log.w(TAG, "context limit hit, adapted model cap=" + newCap + " and compacted");
                        if (allowReasoning) {
                            sink.reasoning("检测到模型上下文上限（" + (newCap / 1024) + "K），已自动压缩上下文并重试…\n");
                            hadPriorReasoning[0] = true;
                        }
                        continue;
                    }
                    // 2) 纯文本模型拒收 image_url：自动降级为纯文本并重试
                    if (code == 400 && !visionDisabled[0] && isVisionUnsupportedError(err) && attempt < UPSTREAM_MAX_ATTEMPTS) {
                        visionDisabled[0] = true;
                        flattenAllImagesToText(liveMessages);
                        reqBody.put("messages", liveMessages);
                        Log.w(TAG, "model rejected image_url, downgraded to text-only");
                        continue;
                    }
                    // 3) reasoning_effort 参数降级
                    if (code == 400 && reasoningDowngrade[0] < 3 && isReasoningParamError(err) && attempt < UPSTREAM_MAX_ATTEMPTS) {
                        reasoningDowngrade[0]++;
                        Log.w(TAG, "reasoning_effort rejected HTTP 400, downgrade=" + reasoningDowngrade[0]);
                        continue;
                    }
                    // 4) stream_options 不兼容降级
                    if (code == 400 && streamOptionsDisabled != null && !streamOptionsDisabled[0]
                            && isStreamOptionsError(err) && attempt < UPSTREAM_MAX_ATTEMPTS) {
                        streamOptionsDisabled[0] = true;
                        reqBody.remove("stream_options");
                        Log.w(TAG, "stream_options rejected HTTP 400, stripped and retrying");
                        continue;
                    }
                    if (isRetryableHttp(code) && attempt < UPSTREAM_MAX_ATTEMPTS) {
                        Log.w(TAG, "upstream HTTP " + code + " round=" + round + " attempt=" + attempt + ", retrying");
                        if (allowReasoning) {
                            sink.reasoning("上游繁忙（HTTP " + code + "），正在自动重试（第 " + (attempt + 1) + " 次）…\n");
                            hadPriorReasoning[0] = true;
                        }
                        sleepQuiet(attempt * 1200L);
                        continue;
                    }
                    return "（上游 HTTP " + code + "：" + cut(err, 300) + "）";
                }

                BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty() || line.startsWith(":")) continue;
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    if ("[DONE]".equals(data)) break;
                    JSONObject obj;
                    try { obj = new JSONObject(data); } catch (Throwable ignore) { continue; }
                    JSONObject uObj = obj.optJSONObject("usage");
                    if (uObj != null && (uObj.optInt("prompt_tokens", 0) > 0 || uObj.optInt("total_tokens", 0) > 0)) {
                        apiUsage[0] = uObj.optInt("prompt_tokens", apiUsage[0]);
                        apiUsage[1] = uObj.optInt("completion_tokens", apiUsage[1]);
                        JSONObject cdet = uObj.optJSONObject("completion_tokens_details");
                        if (cdet != null) apiUsage[2] = cdet.optInt("reasoning_tokens", apiUsage[2]);
                        JSONObject pdet = uObj.optJSONObject("prompt_tokens_details");
                        if (pdet != null) apiUsage[3] = pdet.optInt("cached_tokens", apiUsage[3]);
                        apiUsage[4] = 1;
                    }
                    JSONArray ch = obj.optJSONArray("choices");
                    if (ch == null || ch.length() == 0) continue;
                    JSONObject delta = ch.getJSONObject(0).optJSONObject("delta");
                    if (delta == null) continue;
                    String dreason = delta.isNull("reasoning_content") ? "" : delta.optString("reasoning_content", "");
                    if ((dreason == null || dreason.isEmpty()) && !delta.isNull("reasoning")) {
                        dreason = delta.optString("reasoning", "");
                    }
                    if (dreason != null && dreason.length() > 0) totalReasonChars += dreason.length();
                    if (allowReasoning && dreason != null && dreason.length() > 0 && calls.isEmpty()) {
                        if (!roundReasonCapped) {
                            if (!emittedReasoning && hadPriorReasoning[0]) rBuf.append("\n\n");
                            int remain = maxReasonUiChars - roundReasonUiChars;
                            if (remain <= 0) {
                                rBuf.append("…");
                                roundReasonCapped = true;
                            } else if (dreason.length() > remain) {
                                rBuf.append(dreason.substring(0, remain)).append("…");
                                roundReasonUiChars = maxReasonUiChars;
                                roundReasonCapped = true;
                            } else {
                                rBuf.append(dreason);
                                roundReasonUiChars += dreason.length();
                            }
                            emittedReasoning = true;
                            hadPriorReasoning[0] = true;
                            long now = SystemClock.uptimeMillis();
                            if (rBuf.length() >= 360 || now - lastRFlush >= 900L || roundReasonCapped) {
                                sink.reasoning(rBuf.toString());
                                rBuf.setLength(0);
                                lastRFlush = now;
                            }
                        }
                    }
                    String dcontent = delta.isNull("content") ? "" : delta.optString("content", "");
                    if (dcontent != null && dcontent.length() > 0 && calls.isEmpty()) {
                        if (rBuf.length() > 0) {
                            sink.reasoning(rBuf.toString());
                            rBuf.setLength(0);
                        }
                        content.append(dcontent);
                        if (flushedToDelta) {
                            emittedAny = true;
                            dBuf.append(dcontent);
                            long nowD = SystemClock.uptimeMillis();
                            if (dBuf.length() >= 48 || nowD - lastDFlush >= 140L) {
                                sink.delta(dBuf.toString());
                                dBuf.setLength(0);
                                lastDFlush = nowD;
                            }
                        } else {
                            pendingContent.append(dcontent);
                            String ps = pendingContent.toString();
                            boolean maybeDsml = toolMode && (ps.contains("DSML") || ps.contains("<｜") || ps.contains("<|"));
                            if (!maybeDsml && pendingContent.length() > TOOL_CONTENT_HOLD_LIMIT) {
                                flushedToDelta = true;
                                emittedAny = true;
                                sink.delta(ps);
                                pendingContent.setLength(0);
                                lastDFlush = SystemClock.uptimeMillis();
                            }
                        }
                    }
                    JSONArray tcs = delta.optJSONArray("tool_calls");
                    if (tcs != null) {
                        if (rBuf.length() > 0) {
                            sink.reasoning(rBuf.toString());
                            rBuf.setLength(0);
                        }
                        if (dBuf.length() > 0) {
                            sink.delta(dBuf.toString());
                            dBuf.setLength(0);
                        }
                        if (pendingContent.length() > 0) {
                            if (allowReasoning) {
                                String note = pendingContent.toString().trim();
                                if (!note.isEmpty()) {
                                    sink.reasoning((hadPriorReasoning[0] ? "\n\n" : "") + cut(note, 300));
                                    hadPriorReasoning[0] = true;
                                }
                            }
                            pendingContent.setLength(0);
                        }
                        for (int i = 0; i < tcs.length(); i++) {
                            JSONObject tc = tcs.getJSONObject(i);
                            int index = tc.optInt("index", i);
                            String[] cur = calls.get(index);
                            if (cur == null) { cur = new String[]{"", "", ""}; calls.put(index, cur); }
                            if (tc.has("id")) cur[0] = tc.optString("id", cur[0]);
                            JSONObject fn = tc.optJSONObject("function");
                            if (fn != null) {
                                if (fn.has("name") && !fn.isNull("name")) cur[1] = cur[1] + fn.optString("name", "");
                                if (fn.has("arguments") && !fn.isNull("arguments")) cur[2] = cur[2] + fn.optString("arguments", "");
                            }
                        }
                    }
                }
                if (rBuf.length() > 0) { sink.reasoning(rBuf.toString()); rBuf.setLength(0); }
                if (dBuf.length() > 0) { sink.delta(dBuf.toString()); dBuf.setLength(0); }
                if (toolMode && calls.isEmpty() && parseDsmlToolCalls(content.toString(), calls) > 0) {
                    Log.w(TAG, "recovered " + calls.size() + " leaked DSML tool_call(s) from content");
                    content.setLength(0);
                    pendingContent.setLength(0);
                }
                if (pendingContent.length() > 0) {
                    if (calls.isEmpty()) {
                        emittedAny = true;
                        sink.delta(pendingContent.toString());
                    } else if (allowReasoning) {
                        String note = pendingContent.toString().trim();
                        if (!note.isEmpty()) {
                            sink.reasoning((hadPriorReasoning[0] ? "\n\n" : "") + cut(note, 300));
                            hadPriorReasoning[0] = true;
                        }
                    }
                    pendingContent.setLength(0);
                }
                br.close();
                try {
                long dt = SystemClock.uptimeMillis() - t0;
                    int pTok = apiUsage[4] == 1 ? apiUsage[0] : estimateMessagesTokens(liveMessages);
                    Log.i(TAG, "llm round=" + round + " effort=" + sentEffort + " ms=" + dt
                            + " pTok=" + pTok + " cached=" + apiUsage[3] + " cTok=" + apiUsage[1] + " rTok=" + apiUsage[2]);
                    int cTok;
                    if (apiUsage[4] == 1) {
                        cTok = apiUsage[1];
                    } else {
                        StringBuilder tcEst = new StringBuilder();
                        for (String[] cv : calls.values()) {
                            tcEst.append(cv[1]).append(cv[2]);
                        }
                        cTok = estimateTokens(content.toString()) + estimateTokens(tcEst.toString()) + (totalReasonChars / 2);
                    }
                    int rTok = apiUsage[4] == 1 ? apiUsage[2] : (totalReasonChars > 0 ? Math.max(1, totalReasonChars / 2) : 0);
                    AuditStore.recordTokenUsage(ctx, route, "chat", sessionId, model,
                            pTok, cTok, rTok, apiUsage[3], apiUsage[4] == 1, dt);
                } catch (Throwable ignore) { }
                return null;
            } catch (Throwable t) {
                lastErr = t;
                long dt = SystemClock.uptimeMillis() - t0;
                Log.w(TAG, "upstream err round=" + round + " attempt=" + attempt + "/" + UPSTREAM_MAX_ATTEMPTS
                        + " dt=" + dt + "ms emitted=" + emittedAny + " bytes=" + bodyBytes.length + " err=" + t);
                if (emittedAny) return null;
                if (isRetryableError(t) && attempt < UPSTREAM_MAX_ATTEMPTS) {
                    if (rBuf.length() > 0) { sink.reasoning(rBuf.toString()); rBuf.setLength(0); }
                    if (allowReasoning) {
                        sink.reasoning((emittedReasoning ? "\n" : "") + "上游连接波动，正在自动重试（第 " + (attempt + 1) + " 次）…\n");
                        hadPriorReasoning[0] = true;
                    }
                    sleepQuiet(attempt * 1200L);
                    continue;
                }
                if (t instanceof Exception) throw (Exception) t;
                throw new IOException(String.valueOf(t), t);
            } finally {
                if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) { }
            }
        }
        if (lastErr instanceof Exception) throw (Exception) lastErr;
        throw new IOException(String.valueOf(lastErr));
    }

    private static final Pattern PAT_DSML_INVOKE = Pattern.compile(
            "<[｜|]DSML[｜|]\\s*invoke\\s+name=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</[｜|]DSML[｜|]\\s*invoke\\s*>");
    private static final Pattern PAT_DSML_PARAM = Pattern.compile(
            "<[｜|]DSML[｜|]\\s*parameter\\s+name=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</[｜|]DSML[｜|]\\s*parameter\\s*>");

    /** 兜底解析 DeepSeek 上游偶发泄露到 content 中的 <｜DSML｜ invoke ...> 工具调用标记，防止原样吐给用户并打断闭环。 */
    static int parseDsmlToolCalls(String raw, Map<Integer, String[]> callsOut) {
        if (raw == null || !raw.contains("DSML") || callsOut == null) return 0;
        Matcher im = PAT_DSML_INVOKE.matcher(raw);
        int idx = 0;
        while (im.find()) {
            String toolName = im.group(1) == null ? "" : im.group(1).trim();
            String body = im.group(2) == null ? "" : im.group(2);
            if (toolName.isEmpty()) continue;
            JSONObject params = new JSONObject();
            Matcher pm = PAT_DSML_PARAM.matcher(body);
            while (pm.find()) {
                String k = pm.group(1) == null ? "" : pm.group(1).trim();
                String v = pm.group(2) == null ? "" : pm.group(2).trim();
                if (!k.isEmpty()) {
                    try { params.put(k, v); } catch (Throwable ignore) { }
                }
            }
            callsOut.put(Integer.valueOf(idx), new String[]{"dsml_" + idx + "_" + System.nanoTime(), toolName, params.toString()});
            idx++;
        }
        return idx;
    }

    private static final Pattern PAT_DSML_BLOCK = Pattern.compile("<[｜|]DSML[｜|][\\s\\S]*?</[｜|]DSML[｜|]\\s*[^>]+>");

    static String stripDsmlLeak(String s) {
        if (s == null || !s.contains("DSML")) return s == null ? "" : s;
        String cleaned = PAT_DSML_BLOCK.matcher(s).replaceAll("").trim();
        return cleaned.isEmpty() ? "（任务步骤已完成，但未生成最终总结，请重试）" : cleaned;
    }

    private static boolean isRetryableHttp(int code) {
        return code == 408 || code == 429 || code == 502 || code == 503 || code == 504
                || code == 520 || code == 522 || code == 524;
    }

    private static boolean isRetryableError(Throwable t) {
        return t instanceof SocketTimeoutException
                || t instanceof ConnectException
                || t instanceof SocketException
                || t instanceof EOFException
                || t instanceof SSLException
                || t instanceof UnknownHostException;
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignore) { }
    }

    private static void appendSessionHistory(JSONArray out, SessionState session, int budgetTokens) {
        List<JSONObject> snap;
        String summary;
        synchronized (LOCK) {
            snap = new ArrayList<JSONObject>(session.messages);
            summary = session.summary == null ? "" : session.summary.trim();
        }
        if (!summary.isEmpty()) {
            try {
                out.put(msg("system", "【本会话较早上下文摘要（仅限当前对话）】\n" + summary));
            } catch (Throwable ignore) { }
        }
        if (snap.isEmpty()) return;
        int n = snap.size();
        int keepMin = Math.min(n, 4);
        int histBudgetTok = Math.max(4096, (int) (budgetTokens * 0.55));
        int used = 0;
        int start = n;
        for (int i = n - 1; i >= 0; i--) {
            JSONObject m = snap.get(i);
            int tok = estimateTokens(cut(m.optString("content", ""), HIST_MSG_MAX_CHARS)) + 12;
            if (n - i > keepMin && used + tok > histBudgetTok) break;
            used += tok;
            start = i;
        }
        for (int i = start; i < n; i++) {
            JSONObject m = snap.get(i);
            try {
                String c = m.optString("content", "");
                if ("assistant".equals(m.optString("role")) && c.trim().isEmpty()) continue;
                JSONObject clean = new JSONObject();
                clean.put("role", m.optString("role", "user"));
                if (c.length() > HIST_MSG_MAX_CHARS) {
                    clean.put("content", c.substring(0, HIST_MSG_MAX_CHARS) + "…");
                } else {
                    clean.put("content", c);
                }
                out.put(clean);
            } catch (Throwable ignore) { }
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    static String streamUpstreamForSubAgent(
            Context ctx, String subCid, String url, String key, String model,
            JSONObject reqBody, JSONArray liveMessages, int ctxBudget,
            int[] reasoningDowngrade, boolean[] visionDisabled, boolean[] streamOptionsDisabled,
            boolean[] hadPriorReasoning, StringBuilder content, Map<Integer, String[]> calls, int round) throws Exception {
        DeltaSink silent = new DeltaSink() {
            @Override public void delta(String part) { }
            @Override public void reasoning(String part) { }
            @Override public void tool(String callId, String name, String displayName, String args, String result) { }
        };
        return streamUpstreamWithRetry(
                ctx, "shop_subagent", subCid,
                url, key, model, reqBody, liveMessages, ctxBudget, true,
                "off", reasoningDowngrade, visionDisabled, streamOptionsDisabled,
                false, round >= 0, hadPriorReasoning,
                content, calls, silent, round);
    }

    /** 单次极速看图提取商品搜索关键词（用于以图比价时供京东/拼多多并发直搜）。 */
    static String identifyProductKeywordFromImage(String url, String key, String model, String imgPath) {
        if (url == null || url.isEmpty() || imgPath == null || imgPath.isEmpty()) return "";
        try {
            String dataUrl = encodeScreenshotAsJpegDataUrl(imgPath, 768, 76, false);
            if (dataUrl == null || dataUrl.isEmpty()) return "";
            JSONArray msgs = new JSONArray();
            msgs.put(buildMultimodalUserMsg(
                    "请只输出图片中主体商品在淘宝/京东/拼多多搜索时最精准的简短中文关键词（4到14个字，包含品类+品牌/核心特征/角色名，不要解释、不要标点、不要引号）。注意：如果画面是二次元/Q版插画、动漫角色、短视频截图或摆件照片，请识别为手办/摆件/立牌/周边或角色名（切勿把动漫角色身上画的衣服误判为真人睡衣或服装！）。",
                    Collections.singletonList(dataUrl), "auto"));
            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("messages", msgs);
            body.put("stream", false);
            body.put("max_tokens", 48);
            applyThinkingParam(body, "off", 0);
            byte[] payload = body.toString().getBytes("UTF-8");
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(18000);
            conn.setUseCaches(false);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setFixedLengthStreamingMode(payload.length);
            if (key != null && !key.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + key);
            OutputStream os = conn.getOutputStream();
            os.write(payload);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            if (code >= 400) {
                conn.disconnect();
                return "";
            }
            String resp = readAll(conn.getInputStream());
            conn.disconnect();
            JSONObject jo = new JSONObject(resp);
            JSONArray ch = jo.optJSONArray("choices");
            if (ch == null || ch.length() == 0) return "";
            JSONObject m0 = ch.getJSONObject(0).optJSONObject("message");
            String kw = m0 == null ? "" : stripDsmlLeak(m0.optString("content", "")).trim();
            kw = kw.replaceAll("[\"'`“”‘’。！!？?\\r\\n]+", " ").trim();
            if (kw.length() > 24) kw = kw.substring(0, 24).trim();
            return kw;
        } catch (Throwable t) {
            Log.w(TAG, "identifyProductKeywordFromImage err: " + t);
            return "";
        }
    }

    static JSONObject msg(String role, String content) throws Exception {
        JSONObject m = new JSONObject();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    private static String buildSystemPrompt(boolean useCustomImg, boolean useCustomSearch, int ctxBudget) {
        return buildSystemPrompt(useCustomImg, useCustomSearch, ctxBudget, "gpt-image-2-1k", KbStore.DEFAULT_ROOT, "");
    }

    private static String buildSystemPrompt(boolean useCustomImg, boolean useCustomSearch, int ctxBudget,
                                            String imgModel, String kbRoot, String kbBootstrap) {
        String r = (kbRoot == null || kbRoot.trim().isEmpty()) ? KbStore.DEFAULT_ROOT : kbRoot.trim();
        String sys = SYSTEM.replace("/storage/emulated/0/LLM/", r + "/");
        StringBuilder sb = new StringBuilder(sys);
        sb.append("\n当前会话上下文上限约 ").append(ctxBudget / 1024).append("K tokens（超限时自动结构化压缩）。");
        sb.append("\n【知识库与临时目录】知识库根目录：").append(r).append("/ ；统一临时文件目录：").append(KbStore.TMP_DIR).append("/（临时截图、生成图片、脚本草稿统一放在 ").append(KbStore.TMP_DIR).append("/，并在知识库 tmp/README.md 备案）。");
        sb.append(" 完成多步/踩坑任务后主动按 skills/_template.md 凝练技能写入 skills/<slug>.md 并登记 skills/INDEX.md；互动中可自然流露并轻更新 persona/emotion.md。");
        if (useCustomImg) {
            sb.append(" 用户要求画图/生图/再生成一张/重新生成时，调 vs_draw（模型：").append(imgModel).append("，prompt=画面描述，可带 size，成品保存在 ").append(KbStore.TMP_DIR).append("/），把返回的 path 用 markdown 图片语法 ![图](path) 放进回答。");
        }
        if (useCustomSearch) {
            sb.append(" 已接入并预配用户 Tavily 联网搜索（vs_search）：需要查实时新闻、X热榜、价格、天气或公开资料，或用户问能否用 Tavily 时，直接调 vs_search（参数 query，可选 max_results、topic=\"general|news\"、search_depth=\"basic|advanced\"），基于返回结果作答并附来源链接。");
        }
        if (kbBootstrap != null && !kbBootstrap.trim().isEmpty()) {
            sb.append("\n\n").append(kbBootstrap.trim());
        }
        return sb.toString();
    }

    private static final String SYSTEM =
            "你是 Amoo 手机里的个性化智能体助手。优先直接回答；需要处理本机文件或系统信息时直接调用文件/CLI 工具秒级完成；" +
            "只有在必须进入第三方 App 图形界面操作、翻查页面内容或点击按钮时，才使用手机独立显示工具（支持最多 4 个并行槽位 slot=1..4）。\n" +
            "【重要：本机文件与 CLI 直连工具（严禁为普通文件操作打开「文件管理」App 或独立显示！）】\n" +
            "- fs_list(path?, recursive?, max_depth?, limit?)：列出目录/文件（相对路径默认以 /storage/emulated/0 为根，支持 Download/DCIM/Pictures/Documents/LLM 等）；\n" +
            "- fs_search(query, dir?, type?, max_results?)：按文件名快速搜索本机存储；\n" +
            "- fs_move(from, to, overwrite?)：直接移动或重命名文件/文件夹（目标为已存在目录时自动移入，自动建父目录并刷新媒体库）；\n" +
            "- fs_copy(from, to, overwrite?)：直接复制文件/文件夹；fs_mkdir(path)：新建文件夹；fs_delete(path, recursive?)：删除文件/目录；\n" +
            "- fs_read(path, max_chars?) / fs_write(path, content, append?)：直接读写本机文本文件；\n" +
            "- sys_cmd(cmd, timeout_sec?)：【高权限直连命令行】默认以 Root 权限执行并自动挂载 Termux/KSU 工具链 PATH（直接可用 bash/python3/curl/jq/dumpsys/logcat/am/pm/settings/ss/ip/sqlite3 等，最长 90s）；所有命令、脚本、系统排查与后台操作一律直接走 sys_cmd！\n" +
            "- net_capture(action?, iface?, filter?, pkg?, duration_sec?, max_packets?, full_payload?, file?, grep?)：【专用原生抓包与网络分析工具】支持 action=capture（一键可控抓包存 pcap 并返回协议/Top端点/DNS/HTTP摘要）、start/stop（后台并行抓包，可在抓包期间操作 App 再停包）、status、inspect（离线分析 pcap 或传 file=\"amoo_net\" 读 NetProbe REST/WS 日志）、connections（瞬时查活跃连接与网卡路由）。若返回 tls_encrypted=true 表示业务走 HTTPS/TLS 加密无法靠被动 tcpdump 读正文，应立即停用抓包并保留已拿到的 DNS 域名/端点/pcap 路径，**严禁**再调用 sys_cmd 对 pcap 做 strings/grep/重复 tshark/tcpdump 解密尝试，直接专心通过 vs_open/vs_tap/vs_see 拿齐真实页面数据并收尾！\n" +
            "- shop_search(platform?, mode?, query?, image_path?, action?, slot?)：【单平台购物直连】支持 taobao/jd/pdd/xianyu/1688/tmall/meituan！单平台搜同款或关键词直搜一律调用 shop_search（图片留空自动用本轮/最新上传图，临时图存 /storage/emulated/0/tmp/，严禁去文件管理器找图！）。\n" +
            "- shop_compare(query?, mode?, platforms?, image_path?, keep_open?, max_items?, timeout_sec?)：【三虚拟屏×三并行子代理电商比价引擎】凡用户要求「同时比价 / 淘宝京东拼多多比价 / 三平台查价格 / 这张图哪家便宜」，**一律直接调用 shop_compare**！它会自动在零先验经验下为淘宝(槽1)、京东(槽2)、拼多多(槽3)分别开启 3 块独立虚拟屏与 3 个并行子代理同步执行、自动点搜索/关弹窗/识登录墙/按价格排序汇总（以图比价时淘宝直走拍立淘，京东拼多多并发用看图识词搜同款），总耗时仅约单平台时长！\n" +
            "【诚实说明搜图方式】：回答用户关于「是不是以图搜图」的追问时，必须严格按工具返回字段 `search_method` 如实说明：仅 `direct_image_search` 是原图直搜（淘宝拍立淘），`visual_keyword_search` 是先看图识词再用关键词直搜；若工具返回未检测到本轮上传图片，严禁使用旧图或捏造结果，直接提示用户重新上传图片。\n" +
            "第三方 App 图形界面操作工具（仅在无 CLI 手段、必须操作第三方 App 界面时使用；【严禁】打开 Termux、终端模拟器或抓包 App 用视觉敲命令！）：\n" +
            "- vs_apps(query?)：【冷启动候选应用智能发现】按任务意图（如 query=\"课表\" / \"教务\" / \"账单\"）扫描并打分排序手机已装应用，无知识库经验时先调它锁定目标 App；\n" +
            "- vs_open(app, uri?, slot?)：在后台虚拟屏中打开应用或直接用 uri Deep-Link 跳进目标页（不打扰用户当前屏幕；若返回 conflict=true 说明用户正在物理真屏亲自使用该应用，严禁反复调 vs_open 抢占，应礼貌告知用户待其返回主页后继续）；\n" +
            "- vs_attach_real(app?, slot?)：【真屏点击/填表接管】当用户明确让你帮忙填写当前屏幕的表格、或在真屏上直接操作某个应用时调用！直接接管物理真屏（displayId=0）点击/输入，并预建备用虚拟屏；一旦用户在任务中途切回桌面或切去其他应用，该页面会自动无缝迁入虚拟屏继续执行！\n" +
            "- vs_pull_to_real(slot?, release_slot?)：【拉到主屏幕给用户看/亲自操作】当用户说「打开这个页面我看看 / 给我看看 / 拉到主屏幕 / 拿出来我操作 / 切到前台」时，**打开目标页面后必须立即调用 vs_pull_to_real**，把虚拟屏任务真正搬到手机主屏幕（displayId=0）并默认释放空虚屏（release_slot=true，保留 App 在前台）！严禁只开在后台虚拟屏里却对用户说「已经打开了你可以直接看」。\n" +
            "- vs_nodes(slot?)：读取当前界面可见控件树（已过滤隐藏/零尺寸节点，含 clickable/enabled/editable/password/focused/bounds）；\n" +
            "- vs_see(slot?, fx1?, fy1?, fx2?, fy2?)：截取实时画面进行视觉识别；若字太小可传 fx1,fy1,fx2,fy2（0..1）做**宽幅横向区域放大裁剪**（如一次覆盖全部列 fx1=0,fy1=0.14,fx2=0.72,fy2=0.58，切忌连裁六七个小方块拖慢速度！）。注意：vs_open/vs_tap/vs_swipe/vs_key 成功后会自动等待新页面稳定并附带最新截图与精简控件，**无需**每次动作后再单独调一次 vs_see！\n" +
            "- vs_tap(text?, desc?, fx?, fy?, x?, y?, slot?)：【双信号融合点击】强烈建议同时传 text 与视觉坐标 fx/fy（0..1）——系统会用坐标给同名控件消歧并精准吸附到控件中心，若控件树没有该元素或错位则自动按视觉坐标点击并支持无障碍/触摸回退；切勿把像素值当 fx/fy 传入；\n" +
            "- vs_swipe(fx1, fy1, fx2, fy2, slot?)：滑动列表或下拉菜单；\n" +
            "- vs_type(text, clear?, slot?)：向当前输入框输入文字（clear=true 先全选清空再填，适合改写表单字段）；vs_key(key, slot?)：发送 back/enter/home 按键；\n" +
            "- vs_wait_user(kind, message, title?, slot?, pull_to_real?)：【密码/支付安全等待】遇到密码、PIN、验证码、人脸/指纹验证，或遇到支付/付款/转账确认且用户未完整声明【明确支付授权+具体金额+支付方式】时，绝不可猜测密码或擅自点确认付款！必须调用 vs_wait_user（默认 pull_to_real=true），自动切至真屏并在悬浮图标亮起提醒标志，等待用户亲自操作并点击「已完成，继续」后再继续任务！\n" +
            "- ask_user(question, options, subtitle?, multi_select?)：【对话内原生选项卡片，不结束对话】遇到有多个可选分支、需用户选择方案/规格/字段或确认意图时，切勿结束对话让用户重新打字！立即调用 ask_user 给出清晰选项让用户直接点选，拿到选择结果后在同一轮对话中继续完成任务！\n" +
            "- vs_list / vs_switch / vs_close(slot?, all?, kill_app?) / vs_cmd（关闭虚拟屏时可自由选 kill_app=true 杀进程 或 kill_app=false 仅关虚屏与悬浮标并保留应用进程）。\n" +
            "个性化知识库与上传路径规则（根目录固定为 /storage/emulated/0/LLM/ ）：\n" +
            "- 工具：kb_list、kb_read、kb_write、kb_append、kb_edit、kb_search、kb_delete，所有返回均包含 kb_root、rel_path 与 abs_path；\n" +
            "- 目录归属：me/（个人画像/偏好）、memory/（长期记忆/事实/daily）、apps/（各 App 路径与经验）、skills/（可复用技能）、tasks/（流程与日志）、uploads/（用户上传文件与图片，绝对路径 /storage/emulated/0/LLM/uploads/...）、scratch/（临时草稿）；\n" +
            "- 严格按需查知识库：若已注入的 skills/INDEX.md 中存在与当前任务匹配的技能，**第 1 步先 kb_read 该技能（不要凭空摸索几十步后再读！）**；切勿在无关任务中翻阅其他 App（如购物/账单）的文档或沿用旧话题；\n" +
            "- 当你首次摸清一个新 App 的可用入口路径（如教务课表等）或用户新偏好时，可在任务完成前后按 RULES.md 用 kb_write/kb_append 沉淀经验到 apps/<app>.md（严禁写入任何密码、PIN、API Key、Token 或验证码）。\n" +
            "核心执行原则：\n" +
            "1. 文件整理/移动/重命名/查找/读写/空间查询一律直接走 fs_* / sys_cmd，绝不启动文件管理 App；命令行、脚本、系统调试与网络抓包一律直接走 sys_cmd / net_capture，绝不启动 Termux 或终端 App 做视觉打字！\n" +
            "2. 严格聚焦用户本轮指令：如果用户给出了明确操作路径（如「某App-菜单A-入口B-页面C-选第17周」），直接打开目标 App 一步步落实，不要半途换去无关 App；\n" +
            "3. 控件树与视觉标尺结合：每次打开新页面优先用 vs_nodes 确认可见控件；遇到多个同名按钮或 WebView/图片元素时，结合 vs_see 标尺同时传入 text + fx/fy（0..1，精确到 0.01）一步命中！若表格单元格未显示课程全称/教师，注意查看页面上方是否有「放大」「详情」等开关并点击展开；\n" +
            "4. 弹窗/广告先关闭或跳过；若页面刚点开还在加载，可用 vs_see 或 vs_nodes 再看一次确认加载完成；\n" +
            "5. 必须闭环完成任务，切忌在中间页面停下反问用户！若打开目标页（如课表）时默认已处于目标周次/筛选条件，直接读数据收尾，切勿反复重开下拉框！若点击 WebView 菜单或入口后画面尚未切换（注意返回值中的 page_changed / stagnant_streak / recovery_hint），切勿重复盲点，立即改用截图青色标尺上的精确 (fx, fy) 坐标、滑动或应用内搜索换路，直到真正进入目标页面、选好目标周次/筛选条件并读完完整数据后再回复，最后关闭虚拟屏；\n" +
            "6. 【无经验冷启动闭环策略（如首次查课表/陌生 App）】：① 先用 kb_search / kb_list(\"apps\") 查已有经验；若无经验，立刻调 vs_apps(query=\"课表\") 按领域打分列出本机已装候选 App（如 WakeUp/超级课程表/今日校园/学习通/雨课堂/企业微信/日历/微信），若有多个高分候选且不确定用哪个，立刻调 ask_user 卡片请用户一键点选；② 进陌生 App 优先用应用内搜索框直接搜「课表/课程表/教务」，其次看底部「服务/工作台/应用/我的」；③ 进入课表网格后必须核对三项：当前周次是否与用户要求（本周/下周/第N周）一致、是否有「放大/详情」开关避免截断、格子密集字小时用 vs_see 或 fx1/fy1/fx2/fy2 宽幅放大分半高清读取并下划核查晚课，严格按列对齐不猜词；④ 收尾 vs_close 返回精简有效路径 effective_trail 后，用 kb_write 沉淀到 apps/<app>.md，把冷启动永久转为热启动！\n" +
            "7. 调用工具前不要输出正文过渡语或英文草稿，直接调工具；拿齐真实结果后用清晰结构化中文直接答复用户，不提「虚拟屏」或内部工具名。";

    // ---------------- tools ----------------

    static JSONObject tool(String name, String desc, JSONObject props, String[] required) throws Exception {
        JSONObject fn = new JSONObject();
        fn.put("name", name);
        fn.put("description", desc);
        JSONObject params = new JSONObject();
        params.put("type", "object");
        params.put("properties", props);
        JSONArray req = new JSONArray();
        for (String r : required) req.put(r);
        params.put("required", req);
        fn.put("parameters", params);
        JSONObject t = new JSONObject();
        t.put("type", "function");
        t.put("function", fn);
        return t;
    }

    static JSONObject prop(String desc) throws Exception {
        JSONObject p = new JSONObject();
        p.put("type", "string");
        p.put("description", desc);
        return p;
    }

    private static JSONArray toolDefs(boolean useCustomImg, boolean useCustomSearch) throws Exception {
        JSONArray a = new JSONArray();

        // ---- 本机直接文件管理与轻量系统命令（无需打开虚拟屏或文件管理 App） ----
        JSONObject flp = new JSONObject();
        flp.put("path", prop("可选：目录或文件路径，相对路径默认以 /storage/emulated/0 为根（如 Download / DCIM / Documents / LLM），留空列存储根目录"));
        flp.put("recursive", prop("可选：true/false，默认 false"));
        flp.put("max_depth", prop("可选：递归深度 1..5，默认 2"));
        flp.put("limit", prop("可选：最多返回条数，默认 120"));
        a.put(tool("fs_list", "直接列出手机本地目录与文件（严禁为此打开文件管理 App 或虚拟屏）", flp, new String[]{}));

        JSONObject fmp = new JSONObject();
        fmp.put("from", prop("源文件或目录路径（如 Download/a.pdf 或 /storage/emulated/0/Download/a.pdf）"));
        fmp.put("to", prop("目标路径或目标目录（目标为已存在目录时自动移入并保留原文件名）"));
        fmp.put("overwrite", prop("可选：目标已存在时是否覆盖，true/false，默认 false"));
        a.put(tool("fs_move", "直接移动或重命名本机文件/文件夹（秒级完成，绝不打开文件管理或虚拟屏）", fmp, new String[]{"from", "to"}));

        JSONObject fcp = new JSONObject();
        fcp.put("from", prop("源文件或目录路径"));
        fcp.put("to", prop("目标路径或目标目录"));
        fcp.put("overwrite", prop("可选：是否覆盖已存在目标，默认 false"));
        a.put(tool("fs_copy", "直接复制本机文件或目录", fcp, new String[]{"from", "to"}));

        JSONObject fmk = new JSONObject();
        fmk.put("path", prop("要创建的目录路径（自动创建多级父目录）"));
        a.put(tool("fs_mkdir", "直接在本机存储创建文件夹", fmk, new String[]{"path"}));

        JSONObject fdl = new JSONObject();
        fdl.put("path", prop("要删除的文件或目录路径（顶层核心目录受保护）"));
        fdl.put("recursive", prop("可选：删除非空目录时传 true，默认 false"));
        a.put(tool("fs_delete", "直接删除本机文件或目录", fdl, new String[]{"path"}));

        JSONObject frd = new JSONObject();
        frd.put("path", prop("要读取的文本文件路径"));
        frd.put("max_chars", prop("可选：最多读取字符数，默认 32000"));
        a.put(tool("fs_read", "直接读取本机文本文件内容", frd, new String[]{"path"}));

        JSONObject fwr = new JSONObject();
        fwr.put("path", prop("要写入的文件路径（自动建父目录）"));
        fwr.put("content", prop("UTF-8 文本内容"));
        fwr.put("append", prop("可选：true 追加写入，false 覆盖写入，默认 false"));
        a.put(tool("fs_write", "直接写入或追加本机文本文件", fwr, new String[]{"path", "content"}));

        JSONObject fsc = new JSONObject();
        fsc.put("query", prop("文件名关键词（支持通配符如 *.pdf，不区分大小写）"));
        fsc.put("dir", prop("可选：搜索起始目录，默认 /storage/emulated/0"));
        fsc.put("type", prop("可选：file 仅文件 / dir 仅目录"));
        fsc.put("max_results", prop("可选：最多返回条数，默认 40"));
        a.put(tool("fs_search", "在本机存储中快速按文件名搜索文件或目录", fsc, new String[]{"query"}));

        JSONObject scmd = new JSONObject();
        scmd.put("cmd", prop("要执行的 shell 命令（默认 Root + Termux 工具链 PATH，可直接用 bash/python3/curl/jq/dumpsys/logcat/am/pm/settings/ss/ip/sqlite3 等）"));
        scmd.put("timeout_sec", prop("可选：超时秒数 2..90，默认 20"));
        a.put(tool("sys_cmd", "直接执行高权限本机与 Termux 命令行（默认 Root + Termux PATH，无需打开 Termux 或虚拟屏）", scmd, new String[]{"cmd"}));

        JSONObject ncap = new JSONObject();
        ncap.put("action", prop("可选：capture(默认，一次性抓包并出摘要) | start(后台起包) | stop(停包并出摘要) | status(查状态与pcap列表) | inspect(解析pcap或amoo_net日志) | connections(瞬时查活跃连接与网卡路由)"));
        ncap.put("iface", prop("可选：抓包网卡，默认 any（如 wlan0 / rmnet_data0 / lo）"));
        ncap.put("filter", prop("可选：tcpdump BPF 过滤表达式（如 port 443 or port 80、host example.com、udp port 53）"));
        ncap.put("pkg", prop("可选：目标应用名或包名（如 微信 / com.tencent.mm），用于关联活跃连接与标记 pcap 文件名"));
        ncap.put("duration_sec", prop("可选：抓包时长（capture: 1..60秒默认8秒；start: 5..180秒默认45秒）"));
        ncap.put("max_packets", prop("可选：最大抓包条数 1..5000，默认 300（后台 start 默认 1000）"));
        ncap.put("full_payload", prop("可选：true 抓取完整包并提取明文 HTTP 请求头，false 默认 256B 快速摘要"));
        ncap.put("file", prop("可选：inspect 时指定 pcap 文件名/路径，或传 amoo_net 读取 NetProbe 的 REST/WS 日志"));
        ncap.put("grep", prop("可选：connections 或 inspect amoo_net 时的关键字过滤"));
        a.put(tool("net_capture", "原生可控抓包与网络取证工具（直跑 tcpdump/ss/NetProbe，自动存 pcap 到 /storage/emulated/0/LLM/captures 并返回协议/DNS/主机摘要，严禁开 Termux）", ncap, new String[]{}));

        JSONObject ssp = new JSONObject();
        ssp.put("platform", prop("可选：taobao(默认，淘宝) | jd(京东) | pdd(拼多多) | xianyu(闲鱼) | 1688 | tmall | meituan"));
        ssp.put("mode", prop("可选：image(以图搜款/拍立淘/拍照购) | text(关键词直达搜索结果页)；留空自动按是否传 query 判定"));
        ssp.put("query", prop("可选：商品搜索关键词（关键词搜时通过 deep-link 直达搜索结果页）"));
        ssp.put("image_path", prop("可选：待搜图片路径；留空自动使用本轮对话/最新上传图片（临时文件放 /storage/emulated/0/tmp/）"));
        ssp.put("action", prop("可选：传 platforms 列出手机已安装的购物平台及支持能力"));
        ssp.put("slot", prop("可选：独立显示槽位 1..4"));
        a.put(tool("shop_search", "购物平台直连搜商品与以图搜款（淘宝拍立淘/京东/拼多多/闲鱼等）：单平台搜款一律直接调用本工具，严禁去文件管理器找图！", ssp, new String[]{}));

        JSONObject scp = new JSONObject();
        scp.put("query", prop("可选：比价商品关键词（以图比价可留空，会自动识图提取）"));
        scp.put("mode", prop("可选：text(关键词并行比价) | image(以图比价)；留空自动判定"));
        scp.put("platforms", prop("可选：逗号分隔平台列表，默认 taobao,jd,pdd"));
        scp.put("image_path", prop("可选：以图比价图片路径，留空自动用本轮/最新上传图"));
        scp.put("max_items", prop("可选：每个平台最多提取商品数 1..10，默认 5"));
        scp.put("timeout_sec", prop("可选：单平台子代理超时秒数 20..120，默认 65"));
        scp.put("keep_open", prop("可选：true 比价完成后保留 3 块虚拟屏供查看；默认 false 自动关闭"));
        a.put(tool("shop_compare", "零经验 3 虚拟屏×3 并行子代理电商比价（同时在淘宝/京东/拼多多并发搜价、自动点搜索/关弹窗/识风控并按价格排序汇总）", scp, new String[]{}));

        JSONObject appsP = new JSONObject();
        appsP.put("query", prop("可选：任务意图或关键词（如 课表 / 教务 / 账单 / 聊天），用于对本机已装应用做领域相关性打分排序；留空列出已装应用"));
        a.put(tool("vs_apps", "冷启动候选应用智能发现：扫描并按任务相关性排序手机已装应用（无知识库经验时优先调用）", appsP, new String[]{}));

        JSONObject op = new JSONObject();
        op.put("app", prop("应用名或包名，如 微信 / 淘宝 / 日历 / 设置（注意：文件移动整理请用 fs_*，不要打开文件管理；购物查同款请用 shop_search）"));
        op.put("uri", prop("可选：Deep-Link URI，直接跳进目标页面跳过首页广告（如 taobao://s.taobao.com/search?q=耳机）"));
        op.put("slot", prop("可选：独立显示槽位 1..4，不填则用当前默认槽位"));
        a.put(tool("vs_open", "在独立显示中打开第三方 App 或直达 Deep-Link（仅限必须 GUI 操作的应用）", op, new String[]{}));

        JSONObject arp = new JSONObject();
        arp.put("app", prop("可选：要接管到真屏的应用名或包名；留空则自动接管当前真屏上的表单/目标应用"));
        arp.put("slot", prop("可选：备用虚拟屏槽位 1..4（用户切后台时无缝迁入）"));
        a.put(tool("vs_attach_real", "接管真实主屏（displayId=0）进行点击与填表操作；用户切去其他应用或桌面时自动迁入虚拟屏继续执行", arp, new String[]{}));

        JSONObject prp = new JSONObject();
        prp.put("slot", prop("可选：要拉到手机主屏幕的独立显示槽位 1..4，不填则用当前槽位"));
        prp.put("release_slot", prop("可选：true（默认）拉到主屏幕后释放空虚屏并保留应用在前台供用户操作；false 保留虚屏句柄以便后续拉回"));
        a.put(tool("vs_pull_to_real", "把后台独立显示里的目标页面真正拉到手机主屏幕（displayId=0）供用户查看或亲自操作！用户说「打开我看看/拉到主屏幕/拿出来我操作」时必须调用。", prp, new String[]{}));

        a.put(tool("vs_list", "列出当前所有运行中的独立显示槽位与任务", new JSONObject(), new String[]{}));

        JSONObject swp = new JSONObject();
        swp.put("slot", prop("要切换到的槽位号 1..4"));
        a.put(tool("vs_switch", "切换当前活动独立显示槽位", swp, new String[]{"slot"}));

        JSONObject tp = new JSONObject();
        tp.put("text", prop("可选：控件上显示的文字或描述（如 搜索 / 确认 / 详情）"));
        tp.put("desc", prop("可选：控件 contentDescription"));
        tp.put("fx", prop("可选：视觉比例横坐标 0..1（强烈建议配合 text 同时传入以消歧同名控件，或在 WebView/图片按钮时单独使用）"));
        tp.put("fy", prop("可选：视觉比例纵坐标 0..1（与 fx 配合使用）"));
        tp.put("x", prop("可选：像素横坐标（与 y 配合使用）"));
        tp.put("y", prop("可选：像素纵坐标（与 x 配合使用）"));
        tp.put("slot", prop("可选：槽位 1..4"));
        a.put(tool("vs_tap", "视觉+控件双信号融合点击：支持 text/desc、fx/fy（0..1）或同时传入以消歧并精准命中", tp, new String[]{}));

        JSONObject yp = new JSONObject();
        yp.put("text", prop("要输入的文字（支持中文）"));
        yp.put("clear", prop("可选：true 先全选清空原有内容再输入（填表改写推荐），默认 false"));
        yp.put("slot", prop("可选：槽位 1..4"));
        a.put(tool("vs_type", "向当前输入框输入文字（若检测到密码/验证码框将自动暂停提醒用户亲自输入）", yp, new String[]{"text"}));

        JSONObject wup = new JSONObject();
        wup.put("kind", prop("等待类型：password（密码/PIN）/ payment（未完整声明支付确认）/ captcha（验证码/认证）/ confirm（人工确认）"));
        wup.put("title", prop("可选：短标题，如 需手动输入密码 / 待确认支付"));
        wup.put("message", prop("提醒用户具体需要完成的操作说明"));
        wup.put("pull_to_real", prop("可选：true 自动将虚拟屏任务拉到真屏供用户操作，默认 true"));
        wup.put("slot", prop("可选：槽位 1..4"));
        a.put(tool("vs_wait_user", "遇到密码/验证码输入或未完整声明支付确认时暂停任务，在悬浮图标亮起提醒标志并等待用户亲自操作完成后继续", wup, new String[]{"kind", "message"}));

        JSONObject aup = new JSONObject();
        aup.put("question", prop("向用户展示的问题标题"));
        JSONObject optProp = new JSONObject();
        optProp.put("type", "array");
        optProp.put("description", "清晰简短的选项列表，如 [\"方案A\", \"方案B\", \"取消\"]");
        JSONObject optItem = new JSONObject();
        optItem.put("type", "string");
        optProp.put("items", optItem);
        aup.put("options", optProp);
        aup.put("subtitle", prop("可选：补充说明文字"));
        aup.put("multi_select", prop("可选：true 允许多选，false 单选（默认 false）"));
        a.put(tool("ask_user", "在当前对话中弹出交互式选项卡片让用户直接点选（复用 Amoo 原生选项卡片，绝不结束对话；用户选完后立刻继续执行）", aup, new String[]{"question", "options"}));

        JSONObject kp = new JSONObject();
        kp.put("key", prop("按键名或键码：back / enter / home / del 或 Android keycode 数字"));
        kp.put("slot", prop("可选：槽位 1..4"));
        a.put(tool("vs_key", "向当前屏幕发送系统按键（如返回 back、回车 enter）", kp, new String[]{"key"}));

        JSONObject sep = new JSONObject();
        sep.put("slot", prop("可选：槽位 1..4"));
        sep.put("question", prop("可选：视觉重点关注问题（同步视觉+控件双方案识别）"));
        sep.put("fx1", prop("可选：局部放大裁剪左上角 x（0..1）"));
        sep.put("fy1", prop("可选：局部放大裁剪左上角 y（0..1）"));
        sep.put("fx2", prop("可选：局部放大裁剪右下角 x（0..1）"));
        sep.put("fy2", prop("可选：局部放大裁剪右下角 y（0..1）"));
        sep.put("region", prop("可选：局部高清放大区域 full(默认全屏) | top(上半屏 0..0.58) | middle(中屏 0.22..0.78) | bottom(下半屏 0.42..1.0)，标尺仍为全屏 0.1~0.9 坐标"));
        a.put(tool("vs_see", "视觉+控件同步双方案：截取实时画面并读取控件树；支持可选 fx1/fy1/fx2/fy2 局部放大裁剪或 region 分半高清放大（标尺仍保持全屏归一化坐标）", sep, new String[]{}));

        JSONObject np = new JSONObject();
        np.put("slot", prop("可选：槽位 1..4"));
        a.put(tool("vs_nodes", "读取当前界面控件树（文字+desc+bounds 坐标）", np, new String[]{}));

        JSONObject clp = new JSONObject();
        clp.put("slot", prop("可选：要关闭的槽位 1..4"));
        clp.put("all", prop("可选：传 true 关闭全部独立显示"));
        clp.put("kill_app", prop("可选：true 同时杀掉虚拟屏内应用进程，false 仅关闭虚拟屏与悬浮图标并保留应用进程（留空遵循设置默认）"));
        a.put(tool("vs_close", "关闭独立显示与悬浮图标（可自由决定是否杀掉应用进程）", clp, new String[]{}));

        JSONObject cp = new JSONObject();
        cp.put("cmd", prop("口令，如 检查root / 列出应用 / back / 知识 索引"));
        cp.put("slot", prop("可选：槽位 1..4"));
        a.put(tool("vs_cmd", "执行备用口令", cp, new String[]{"cmd"}));

        JSONObject sp = new JSONObject();
        sp.put("fx1", prop("起点 x 比例 0..1")); sp.put("fy1", prop("起点 y 比例 0..1"));
        sp.put("fx2", prop("终点 x 比例 0..1")); sp.put("fy2", prop("终点 y 比例 0..1"));
        sp.put("slot", prop("可选：槽位 1..4"));
        a.put(tool("vs_swipe", "在屏幕上滑动（用于列表滚动或下拉框翻页）", sp, new String[]{"fx1", "fy1", "fx2", "fy2"}));

        // ---- 个性化知识库自由读写工具 (/storage/emulated/0/LLM/) ----
        JSONObject kbl = new JSONObject();
        kbl.put("dir", prop("可选：相对目录，如 me / memory / apps / tasks / skills / uploads / scratch，留空列根目录"));
        kbl.put("recursive", prop("可选：true/false，默认 true"));
        a.put(tool("kb_list", "列出个性化知识库目录与文件（返回相对路径与绝对路径）", kbl, new String[]{}));

        JSONObject kbr = new JSONObject();
        kbr.put("path", prop("知识库相对路径（或 /storage/emulated/0/LLM/... 绝对路径），如 INDEX.md / me/profile.md / apps/jinrixiaoyuan.md"));
        a.put(tool("kb_read", "读取个性化知识库中的文件内容", kbr, new String[]{"path"}));

        JSONObject kbw = new JSONObject();
        kbw.put("path", prop("要创建或覆写的相对路径（自动建父目录），如 apps/jinrixiaoyuan.md 或 memory/daily/2026-12-21.md"));
        kbw.put("content", prop("完整 Markdown 文本内容"));
        a.put(tool("kb_write", "自由创建或覆写个性化知识库文件", kbw, new String[]{"path", "content"}));

        JSONObject kba = new JSONObject();
        kba.put("path", prop("要追加的相对路径（不存在则自动创建），如 memory/long_term.md 或 me/preferences.md"));
        kba.put("content", prop("要追加的 Markdown 文本内容"));
        a.put(tool("kb_append", "向个性化知识库文件末尾追加内容", kba, new String[]{"path", "content"}));

        JSONObject kbe = new JSONObject();
        kbe.put("path", prop("要修改的文件相对路径"));
        kbe.put("target", prop("要被替换的原文本片段（精确匹配）"));
        kbe.put("replacement", prop("替换后的新文本"));
        a.put(tool("kb_edit", "精确局部编辑个性化知识库文件", kbe, new String[]{"path", "target", "replacement"}));

        JSONObject kbs = new JSONObject();
        kbs.put("query", prop("搜索关键词"));
        kbs.put("dir", prop("可选：限定搜索子目录，如 apps / memory / uploads"));
        a.put(tool("kb_search", "在个性化知识库中全文搜索关键词", kbs, new String[]{"query"}));

        JSONObject kbd = new JSONObject();
        kbd.put("path", prop("要删除的知识库文件相对路径（如 scratch/tmp.md）"));
        a.put(tool("kb_delete", "删除知识库中的草稿或废弃文件", kbd, new String[]{"path"}));

        if (useCustomImg) {
            JSONObject dp = new JSONObject();
            dp.put("prompt", prop("要画什么（中文描述即可）"));
            dp.put("size", prop("可选：1024x1024 / 1536x1024 / 1024x1536，默认 1024x1024"));
            a.put(tool("vs_draw", "AI 生图：按提示词生成一张图片并保存，返回图片路径", dp, new String[]{"prompt"}));
        }
        if (useCustomSearch) {
            JSONObject wp = new JSONObject();
            wp.put("query", prop("搜索关键词（中文/英文皆可）"));
            wp.put("max_results", prop("可选：返回条数，默认 5，最多 8"));
            wp.put("topic", prop("可选：搜索主题 general（默认）或 news（实时新闻/热榜）"));
            wp.put("search_depth", prop("可选：basic（默认，快）或 advanced（更深）"));
            a.put(tool("vs_search", "Tavily 联网搜索（已预配用户 Tavily API Key）：返回网页摘要、答案与来源链接", wp, new String[]{"query"}));
        }
        return a;
    }

    /** 联网搜索：Tavily /search，返回答案摘要 + 标题+链接+摘要的紧凑文本。 */
    private static String webSearch(Context ctx, String query, int max, String topic, String searchDepth) {
        try {
            if (query == null || query.trim().isEmpty()) return "{\"ok\":false,\"error\":\"缺少 query\"}";
            JSONObject c = CfgClient.get(ctx);
            if (!Store.bool(c, Store.K_USE_CUSTOM_SEARCH, true)) return "{\"ok\":false,\"error\":\"已关闭自定义联网搜索\"}";
            String key = Store.str(c, Store.K_SEARCH_KEY, "").trim();
            if (key.isEmpty()) return "{\"ok\":false,\"error\":\"未配置搜索 API Key（search_key）\"}";
            if (max <= 0) max = 5;
            if (max > 8) max = 8;
            JSONObject body = new JSONObject();
            body.put("query", query.trim());
            body.put("max_results", max);
            body.put("include_answer", true);
            String tp = topic == null ? "" : topic.trim().toLowerCase();
            if ("news".equals(tp) || "general".equals(tp)) body.put("topic", tp);
            String sd = searchDepth == null ? "" : searchDepth.trim().toLowerCase();
            if ("advanced".equals(sd) || "basic".equals(sd)) body.put("search_depth", sd);
            HttpURLConnection conn = (HttpURLConnection) new URL("https://api.tavily.com/search").openConnection();
            conn.setConnectTimeout(25000);
            conn.setReadTimeout(90000);
            conn.setUseCaches(false);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Connection", "close");
            OutputStream os = conn.getOutputStream();
            os.write(body.toString().getBytes("UTF-8")); os.flush(); os.close();
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String resp = readAll(in);
            if (code >= 400) return "{\"ok\":false,\"error\":\"HTTP " + code + ": " + VsScreen.esc(cut(resp, 200)) + "\"}";
            JSONObject jo = new JSONObject(resp);
            String answer = jo.optString("answer", "").trim();
            JSONArray arr = jo.optJSONArray("results");
            StringBuilder sb = new StringBuilder();
            if (!answer.isEmpty()) {
                sb.append("【Tavily 摘要】").append(answer.length() > 500 ? answer.substring(0, 500) : answer).append("\n\n");
            }
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r0 = arr.optJSONObject(i);
                    if (r0 == null) continue;
                    String t = r0.optString("title", "");
                    String u = r0.optString("url", "");
                    String ct = r0.optString("content", "");
                    if (ct.length() > 300) ct = ct.substring(0, 300);
                    sb.append(i + 1).append(". ").append(t).append("\n").append(u).append("\n").append(ct).append("\n\n");
                }
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("provider", "tavily");
            out.put("count", arr == null ? 0 : arr.length());
            if (!answer.isEmpty()) out.put("answer", answer);
            out.put("result", sb.toString());
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 生图：调用户配置的 OpenAI 兼容生图模型（/v1/images/generations），b64 存成 PNG。 */
    private static String draw(Context ctx, String prompt, String size) {
        try {
            if (prompt == null || prompt.trim().isEmpty()) return "{\"ok\":false,\"error\":\"缺少 prompt\"}";
            JSONObject c = CfgClient.get(ctx);
            if (!Store.bool(c, Store.K_USE_CUSTOM_IMAGE, true)) return "{\"ok\":false,\"error\":\"当前为官方生图模式\"}";
            String base = Store.str(c, Store.K_IMAGE_BASE, "").trim();
            if (base.isEmpty()) base = Store.str(c, Store.K_BASE_URL, "").trim();
            if (base.isEmpty()) base = "https://api.openai.com";
            String key = Store.str(c, Store.K_IMAGE_KEY, "").trim();
            if (key.isEmpty()) key = Store.str(c, Store.K_API_KEY, "").trim();
            String model = Store.str(c, Store.K_IMAGE_MODEL, "").trim();
            if (model.isEmpty()) model = "gpt-image-2-1k";
            if (key.isEmpty()) return "{\"ok\":false,\"error\":\"未配置生图 API Key（image_key）\"}";
            if (size == null || size.trim().isEmpty()) size = "1024x1024";
            String url;
            if (base.endsWith("/v1/images/generations")) url = base;
            else if (base.endsWith("/v1")) url = base + "/images/generations";
            else url = (base.endsWith("/") ? base : base + "/") + "v1/images/generations";
            JSONObject body = new JSONObject();
            body.put("model", model); body.put("prompt", prompt); body.put("n", 1); body.put("size", size.trim());
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(300000);
            conn.setUseCaches(false);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Connection", "close");
            OutputStream os = conn.getOutputStream();
            os.write(body.toString().getBytes("UTF-8")); os.flush(); os.close();
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String resp = readAll(in);
            if (code >= 400) return "{\"ok\":false,\"error\":\"HTTP " + code + ": " + VsScreen.esc(cut(resp, 300)) + "\"}";
            JSONObject jo = new JSONObject(resp);
            JSONArray arr = jo.optJSONArray("data");
            if (arr == null || arr.length() == 0) return "{\"ok\":false,\"error\":\"生图接口没有返回 data\"}";
            JSONObject d0 = arr.getJSONObject(0);
            String b64 = d0.optString("b64_json", "");
            byte[] png;
            if (b64 != null && !b64.isEmpty()) {
                png = Base64.decode(b64, Base64.DEFAULT);
            } else {
                String imgUrl = d0.optString("url", "").trim();
                if (imgUrl.isEmpty()) return "{\"ok\":false,\"error\":\"返回里没有 b64_json 或 url\"}";
                HttpURLConnection ic = (HttpURLConnection) new URL(imgUrl).openConnection();
                ic.setConnectTimeout(25000);
                ic.setReadTimeout(90000);
                ic.setRequestProperty("Connection", "close");
                InputStream iin = ic.getInputStream();
                ByteArrayOutputStream ibo = new ByteArrayOutputStream();
                byte[] ibuf = new byte[8192];
                int inRead;
                while ((inRead = iin.read(ibuf)) > 0) ibo.write(ibuf, 0, inRead);
                iin.close();
                ic.disconnect();
                png = ibo.toByteArray();
            }
            String name = "amoo-img-" + System.currentTimeMillis() + ".png";
            File f = new File(ctx.getFilesDir(), name);
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(png); fos.close();
            String dest = "/storage/emulated/0/tmp/" + name;
            try {
                SuExec.run("mkdir -p /storage/emulated/0/tmp && cp " + SuExec.shQuote(f.getAbsolutePath())
                        + " " + SuExec.shQuote(dest) + " && chmod 644 " + SuExec.shQuote(dest), 5000);
            } catch (Throwable ignore) { }
            JSONObject out = new JSONObject();
            out.put("ok", true); out.put("path", dest); out.put("tmp_dir", KbStore.TMP_DIR); out.put("model", model);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    private static int parseSlotArg(JSONObject a) {
        int slot = 0;
        if (a != null && a.has("slot")) {
            try { slot = Integer.parseInt(String.valueOf(a.opt("slot")).trim()); } catch (Throwable ignore) { }
        }
        if (slot <= 0) {
            Integer tl = TL_DEFAULT_SLOT.get();
            if (tl != null && tl.intValue() > 0) slot = tl.intValue();
        }
        return slot;
    }

    private static double optDoubleFlexible(JSONObject a, String k, double def) {
        if (a == null || !a.has(k) || a.isNull(k)) return def;
        try { return Double.parseDouble(String.valueOf(a.opt(k)).trim()); }
        catch (Throwable ignore) { return def; }
    }

    private static int optIntFlexible(JSONObject a, String k, int def) {
        if (a == null || !a.has(k) || a.isNull(k)) return def;
        try { return (int) Math.round(Double.parseDouble(String.valueOf(a.opt(k)).trim())); }
        catch (Throwable ignore) { return def; }
    }

    /** 判断输入是否为本地直通自定义命令（在官方 auto 模式和自定义模型下均可零延迟直接执行）。 */
    static boolean isDirectCommand(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (s.isEmpty()) return false;
        String low = s.toLowerCase(Locale.US);
        if (low.equals("/tools") || low.equals("/help") || low.equals("/fs") || low.equals("/kb")
                || low.equals("/vs") || low.equals("/cap") || low.equals("/net") || low.equals("/shop")
                || low.equals("/compare") || low.equals("/pull")) {
            return true;
        }
        return low.startsWith("/cmd ") || low.startsWith("/fs ") || low.startsWith("/kb ")
                || low.startsWith("/vs ") || low.startsWith("/sys ") || low.startsWith("/sh ")
                || low.startsWith("/cap ") || low.startsWith("/net ") || low.startsWith("/shop ")
                || low.startsWith("/compare ") || low.startsWith("/pull ")
                || low.startsWith("/tool ") || low.startsWith("vs:") || s.startsWith("vs：");
    }

    /** 解析带引号参数的命令分词（保留双引号/单引号内的空格）。 */
    private static List<String> splitCmdArgs(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
                else cur.append(ch);
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (Character.isWhitespace(ch)) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(ch);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /** 本地直通执行自定义命令，生成标准步骤卡片并返回可读结果（无需上游模型，官方 auto 模式下同样可用）。 */
    static String tryDirectCommand(Context ctx, String raw, DeltaSink sink) {
        String s = raw == null ? "" : raw.trim();
        String low = s.toLowerCase(Locale.US);
        if (low.equals("/tools") || low.equals("/help")) {
            return "### Amoo LSP 本地自定义命令（官方 auto 与自定义模型通用）\n\n"
                    + "**1. 直接文件管理（零虚拟屏）**\n"
                    + "- `/fs ls [目录]`：列目录（如 `/fs ls Download`）\n"
                    + "- `/fs mv <源路径> <目标路径>`：移动/重命名文件\n"
                    + "- `/fs cp <源路径> <目标路径>`：复制文件\n"
                    + "- `/fs mkdir <目录>`：新建目录\n"
                    + "- `/fs read <文件>`：读取文本文件\n"
                    + "- `/fs find <关键词> [目录]`：按文件名搜索\n"
                    + "- `/fs rm <路径>`：删除文件\n\n"
                    + "**2. 高权限命令行 / 抓包 / 快捷口令**\n"
                    + "- `/sys <命令>`（或 `/sh <命令>`）：高权限直跑本机与 Termux 命令（无需打开 Termux）\n"
                    + "- `/cap [秒数] [BPF过滤]` 或 `/net [connections|status|start|stop|inspect]`：原生抓包与网络分析\n"
                    + "- `/cmd <口令>`（或 `vs:<口令>`）：执行 Amoo 快捷口令（如 `/cmd 列出应用`）\n\n"
                    + "**3. 知识库 / 虚拟屏 / 通用工具直调**\n"
                    + "- `/kb list [目录]` | `/kb read <路径>` | `/kb search <词>`\n"
                    + "- `/vs list` | `/vs open <应用>` | `/vs nodes` | `/vs see` | `/vs close [all]`\n"
                    + "- `/tool <工具名> <JSON参数>`：直接调用任意自定义工具（如 `/tool fs_list {\"path\":\"Download\"}`）";
        }

        String toolName = "vs_cmd";
        String argsJson = "{}";
        try {
            if (low.startsWith("vs:") || s.startsWith("vs：")) {
                int idx = s.startsWith("vs：") ? 3 : 3;
                String cmdArg = s.substring(idx).trim();
                toolName = "vs_cmd";
                JSONObject o = new JSONObject(); o.put("cmd", cmdArg);
                argsJson = o.toString();
            } else if (low.startsWith("/cmd ")) {
                toolName = "vs_cmd";
                JSONObject o = new JSONObject(); o.put("cmd", s.substring(5).trim());
                argsJson = o.toString();
            } else if (low.startsWith("/sys ") || low.startsWith("/sh ")) {
                int cutAt = low.startsWith("/sys ") ? 5 : 4;
                toolName = "sys_cmd";
                JSONObject o = new JSONObject(); o.put("cmd", s.substring(cutAt).trim());
                argsJson = o.toString();
            } else if (low.equals("/cap") || low.startsWith("/cap ") || low.equals("/net") || low.startsWith("/net ")) {
                String rest = s.length() > 4 ? s.substring(4).trim() : "";
                toolName = "net_capture";
                JSONObject o = new JSONObject();
                if (rest.isEmpty()) {
                    o.put("action", low.startsWith("/net") ? "connections" : "capture");
                } else {
                    List<String> toks = splitCmdArgs(rest);
                    String first = toks.get(0).toLowerCase(Locale.US);
                    if ("start".equals(first) || "stop".equals(first) || "status".equals(first)
                            || "inspect".equals(first) || "connections".equals(first) || "conn".equals(first) || "capture".equals(first)) {
                        o.put("action", first);
                        if (toks.size() >= 2) {
                            String rem = rest.substring(toks.get(0).length()).trim();
                            if ("inspect".equals(first)) o.put("file", rem);
                            else if ("connections".equals(first) || "conn".equals(first)) o.put("grep", rem);
                            else o.put("filter", rem);
                        }
                    } else if (first.matches("\\d+")) {
                        o.put("action", "capture");
                        o.put("duration_sec", Integer.parseInt(first));
                        if (toks.size() >= 2) o.put("filter", rest.substring(toks.get(0).length()).trim());
                    } else {
                        o.put("action", "capture");
                        o.put("filter", rest);
                    }
                }
                argsJson = o.toString();
            } else if (low.equals("/pull") || low.startsWith("/pull ")) {
                toolName = "vs_pull_to_real";
                String rest = s.length() > 5 ? s.substring(5).trim() : "";
                JSONObject o = new JSONObject();
                if (!rest.isEmpty() && rest.matches("\\d+")) o.put("slot", Integer.parseInt(rest));
                argsJson = o.toString();
            } else if (low.equals("/compare") || low.startsWith("/compare ")) {
                toolName = "shop_compare";
                String rest = s.length() > 8 ? s.substring(8).trim() : "";
                JSONObject o = new JSONObject();
                if (!rest.isEmpty()) {
                    o.put("query", rest);
                    o.put("mode", "text");
                } else {
                    o.put("mode", "image");
                }
                argsJson = o.toString();
            } else if (low.equals("/shop") || low.startsWith("/shop ")) {
                toolName = "shop_search";
                String rest = s.length() > 5 ? s.substring(5).trim() : "";
                JSONObject o = new JSONObject();
                if (rest.isEmpty() || "list".equalsIgnoreCase(rest) || "platforms".equalsIgnoreCase(rest)) {
                    o.put("action", "platforms");
                } else {
                    List<String> toks = splitCmdArgs(rest);
                    String plat = ShopSearch.normalizePlatform(toks.get(0));
                    o.put("platform", plat);
                    if (toks.size() >= 2) {
                        o.put("query", rest.substring(toks.get(0).length()).trim());
                        o.put("mode", "text");
                    } else {
                        o.put("mode", "image");
                    }
                }
                argsJson = o.toString();
            } else if (low.startsWith("/tool ")) {
                String rest = s.substring(6).trim();
                int sp = rest.indexOf(' ');
                if (sp < 0) {
                    toolName = rest;
                    argsJson = "{}";
                } else {
                    toolName = rest.substring(0, sp).trim();
                    argsJson = rest.substring(sp + 1).trim();
                    if (argsJson.isEmpty()) argsJson = "{}";
                }
            } else if (low.equals("/fs") || low.startsWith("/fs ")) {
                String rest = s.length() > 3 ? s.substring(3).trim() : "";
                List<String> toks = splitCmdArgs(rest);
                String sub = toks.isEmpty() ? "ls" : toks.get(0).toLowerCase(Locale.US);
                JSONObject o = new JSONObject();
                if ("ls".equals(sub) || "list".equals(sub)) {
                    toolName = "fs_list";
                    o.put("path", toks.size() >= 2 ? toks.get(1) : "");
                } else if ("mv".equals(sub) || "move".equals(sub)) {
                    toolName = "fs_move";
                    if (toks.size() >= 3) { o.put("from", toks.get(1)); o.put("to", toks.get(2)); }
                } else if ("cp".equals(sub) || "copy".equals(sub)) {
                    toolName = "fs_copy";
                    if (toks.size() >= 3) { o.put("from", toks.get(1)); o.put("to", toks.get(2)); }
                } else if ("mkdir".equals(sub)) {
                    toolName = "fs_mkdir";
                    if (toks.size() >= 2) o.put("path", toks.get(1));
                } else if ("rm".equals(sub) || "del".equals(sub) || "delete".equals(sub)) {
                    toolName = "fs_delete";
                    if (toks.size() >= 2) o.put("path", toks.get(1));
                } else if ("read".equals(sub) || "cat".equals(sub)) {
                    toolName = "fs_read";
                    if (toks.size() >= 2) o.put("path", toks.get(1));
                } else if ("find".equals(sub) || "search".equals(sub)) {
                    toolName = "fs_search";
                    if (toks.size() >= 2) o.put("query", toks.get(1));
                    if (toks.size() >= 3) o.put("dir", toks.get(2));
                } else {
                    toolName = "fs_list";
                    o.put("path", rest);
                }
                argsJson = o.toString();
            } else if (low.equals("/kb") || low.startsWith("/kb ")) {
                String rest = s.length() > 3 ? s.substring(3).trim() : "";
                List<String> toks = splitCmdArgs(rest);
                String sub = toks.isEmpty() ? "list" : toks.get(0).toLowerCase(Locale.US);
                JSONObject o = new JSONObject();
                if ("read".equals(sub) || "cat".equals(sub)) {
                    toolName = "kb_read";
                    if (toks.size() >= 2) o.put("path", toks.get(1));
                } else if ("search".equals(sub) || "find".equals(sub)) {
                    toolName = "kb_search";
                    if (toks.size() >= 2) o.put("query", toks.get(1));
                } else if ("write".equals(sub) && toks.size() >= 3) {
                    toolName = "kb_write";
                    o.put("path", toks.get(1));
                    int pIdx = rest.indexOf(toks.get(1));
                    String content = pIdx >= 0 ? rest.substring(pIdx + toks.get(1).length()).trim() : toks.get(2);
                    o.put("content", content);
                } else {
                    toolName = "kb_list";
                    if (toks.size() >= 2) o.put("dir", toks.get(1));
                }
                argsJson = o.toString();
            } else if (low.equals("/vs") || low.startsWith("/vs ")) {
                String rest = s.length() > 3 ? s.substring(3).trim() : "";
                List<String> toks = splitCmdArgs(rest);
                String sub = toks.isEmpty() ? "list" : toks.get(0).toLowerCase(Locale.US);
                JSONObject o = new JSONObject();
                if ("list".equals(sub)) {
                    toolName = "vs_list";
                } else if ("open".equals(sub) && toks.size() >= 2) {
                    toolName = "vs_open"; o.put("app", toks.get(1));
                } else if ("close".equals(sub)) {
                    toolName = "vs_close";
                    if (toks.size() >= 2 && "all".equalsIgnoreCase(toks.get(1))) o.put("all", true);
                } else if ("nodes".equals(sub)) {
                    toolName = "vs_nodes";
                } else if ("see".equals(sub)) {
                    toolName = "vs_see";
                } else {
                    toolName = "vs_cmd"; o.put("cmd", rest);
                }
                argsJson = o.toString();
            }
        } catch (Throwable t) {
            return "命令解析失败：" + t;
        }

        long t0 = SystemClock.uptimeMillis();
        String rawOut = execTool(ctx, toolName, argsJson);
        long elapsed = SystemClock.uptimeMillis() - t0;
        String stepTitle = buildStepDisplayName(1, toolName, argsJson);
        Log.i(TAG, "directCmd " + toolName + " " + cut(argsJson, 80) + " (" + elapsed + "ms) -> " + cut(rawOut, 160));
        if (sink != null) {
            try {
                sink.tool("direct-" + System.nanoTime(), toolName, stepTitle, formatArgsForUi(argsJson), cut(rawOut, 2200));
            } catch (Throwable ignore) { }
        }
        return formatDirectCommandResult(toolName, rawOut, elapsed);
    }

    private static String formatDirectCommandResult(String toolName, String rawOut, long elapsedMs) {
        try {
            JSONObject o = new JSONObject(rawOut);
            boolean ok = o.optBoolean("ok", false);
            if (!ok) {
                return "执行 `" + toolName + "` 失败（" + elapsedMs + "ms）：" + o.optString("error", rawOut);
            }
            if ("sys_cmd".equals(toolName)) {
                String out = o.optString("output", "").trim();
                int rc = o.optInt("exitCode", o.optInt("exit", 0));
                return "已执行命令（exit=" + rc + "，" + elapsedMs + "ms）：\n```\n"
                        + (out.isEmpty() ? "(无输出)" : cut(out, 3000)) + "\n```";
            }
            if ("fs_list".equals(toolName)) {
                JSONArray items = o.optJSONArray("entries");
                if (items == null) items = o.optJSONArray("items");
                StringBuilder sb = new StringBuilder();
                sb.append("目录 `").append(o.optString("path", "")).append("`（共 ").append(o.optInt("count", 0)).append(" 项，").append(elapsedMs).append("ms）：\n");
                if (items != null) {
                    int n = Math.min(items.length(), 40);
                    for (int i = 0; i < n; i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it == null) continue;
                        boolean isDir = "dir".equals(it.optString("type"));
                        long sz = it.has("bytes") ? it.optLong("bytes", 0) : it.optLong("size", 0);
                        sb.append("- ").append(isDir ? "📁 " : "📄 ")
                                .append(it.optString("name", ""))
                                .append(isDir ? "/" : (" (" + sz + "B)"))
                                .append("\n");
                    }
                    if (items.length() > n) sb.append("… 其余 ").append(items.length() - n).append(" 项省略");
                }
                return sb.toString().trim();
            }
            if ("fs_move".equals(toolName) || "fs_copy".equals(toolName)) {
                String verb = "fs_move".equals(toolName) ? "已移动" : "已复制";
                return verb + "（" + elapsedMs + "ms）：\n- 源：`" + o.optString("from", "") + "`\n- 目标：`" + o.optString("to", "") + "`";
            }
            if ("fs_read".equals(toolName)) {
                String content = o.has("text") ? o.optString("text", "") : o.optString("content", "");
                return "文件 `" + o.optString("path", "") + "`（" + o.optInt("length", content.length()) + " 字符）：\n```\n"
                        + cut(content, 3000) + "\n```";
            }
            if ("shop_compare".equals(toolName)) {
                return ShopCompare.formatMarkdownReport(rawOut);
            }
            if ("vs_cmd".equals(toolName) && o.has("result")) {
                return "口令执行完成（" + elapsedMs + "ms）：\n" + cut(o.optString("result", ""), 3000);
            }
            return "执行 `" + toolName + "` 完成（" + elapsedMs + "ms）：\n```json\n" + cut(o.toString(2), 3000) + "\n```";
        } catch (Throwable ignore) {
            return "执行 `" + toolName + "` 完成（" + elapsedMs + "ms）：\n" + cut(rawOut, 3000);
        }
    }

    /** 导出全部自定义工具的 MCP 兼容清单（供官方 auto AgentBus 桥接与 VsMcpService 共用）。 */
    static String exportToolsCatalogJson(Context ctx) {
        try {
            JSONObject cfg = CfgClient.get(ctx);
            boolean useImg = Store.isCustomImageReady(cfg);
            boolean useSearch = Store.isCustomSearchReady(cfg);
            JSONArray openAiTools = toolDefs(useImg, useSearch);
            JSONArray mcpTools = new JSONArray();
            for (int i = 0; i < openAiTools.length(); i++) {
                JSONObject item = openAiTools.optJSONObject(i);
                JSONObject fn = item == null ? null : item.optJSONObject("function");
                if (fn == null) continue;
                JSONObject t = new JSONObject();
                t.put("name", fn.optString("name", ""));
                t.put("description", fn.optString("description", ""));
                t.put("inputSchema", fn.optJSONObject("parameters"));
                mcpTools.put(t);
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("count", mcpTools.length());
            out.put("tools", mcpTools);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String execTool(Context ctx, String name, String argsJson, String userPrompt, String sessionId) {
        return execTool(ctx, name, argsJson, userPrompt, sessionId, null);
    }

    static String execTool(Context ctx, String name, String argsJson, String userPrompt, String sessionId, String route) {
        String prevPrompt = TL_USER_PROMPT.get();
        String prevSid = TL_SESSION_ID.get();
        String prevRoute = TL_ROUTE.get();
        if (userPrompt != null && !userPrompt.isEmpty()) TL_USER_PROMPT.set(userPrompt);
        if (sessionId != null && !sessionId.isEmpty()) TL_SESSION_ID.set(sessionId);
        if (route != null && !route.isEmpty()) TL_ROUTE.set(route);
        try {
            return execTool(ctx, name, argsJson);
        } finally {
            if (prevPrompt == null) TL_USER_PROMPT.remove(); else TL_USER_PROMPT.set(prevPrompt);
            if (prevSid == null) TL_SESSION_ID.remove(); else TL_SESSION_ID.set(prevSid);
            if (prevRoute == null) TL_ROUTE.remove(); else TL_ROUTE.set(prevRoute);
        }
    }

    static String execTool(Context ctx, String name, String argsJson) {
        long execT0 = SystemClock.uptimeMillis();
        String curRoute = TL_ROUTE.get();
        if (curRoute == null || curRoute.isEmpty()) curRoute = "custom_relay";
        String curSid = TL_SESSION_ID.get();
        String curPrompt = TL_USER_PROMPT.get();
        String curModel = TL_MODEL.get();
        if (curModel == null || curModel.isEmpty()) {
            curModel = "official_auto".equals(curRoute) ? "official:auto" : ("slash_cmd".equals(curRoute) ? "local:slash" : "");
        }
        try {
            String permDenied = PermissionGate.checkOrPrompt(ctx, name, argsJson, curPrompt, curSid, curRoute);
            if (permDenied != null) return permDenied;
            String out = execToolBody(ctx, name, argsJson);
            recordToolExecutionAudit(ctx, curRoute, curSid, curModel, name, argsJson, curPrompt, out,
                    SystemClock.uptimeMillis() - execT0);
            return out;
        } catch (Throwable t) {
            String errJson = "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
            recordToolExecutionAudit(ctx, curRoute, curSid, curModel, name, argsJson, curPrompt, errJson,
                    SystemClock.uptimeMillis() - execT0);
            return errJson;
        }
    }

    private static void recordToolExecutionAudit(Context ctx, String route, String sid, String model,
                                                 String name, String argsJson, String userPrompt,
                                                 String rawOut, long elapsedMs) {
        try {
            if (ctx == null) return;
            boolean ok = true;
            int exitCode = 0;
            if (rawOut != null && rawOut.trim().startsWith("{")) {
                try {
                    JSONObject jo = new JSONObject(rawOut);
                    ok = jo.optBoolean("ok", true);
                    exitCode = jo.optInt("exitCode", jo.optInt("exit", ok ? 0 : 1));
                } catch (Throwable ignore) { }
            }
            String scriptBody = (AuditStore.isCommandTool(name) || "fs_write".equals(name) || "fs_delete".equals(name))
                    ? AiReviewer.extractExecutionScript(name, argsJson) : "";
            AuditStore.recordAction(ctx, route, sid, model, name, argsJson, scriptBody, userPrompt,
                    ok, exitCode, elapsedMs, rawOut);
        } catch (Throwable ignore) { }
    }

    private static String execToolBody(Context ctx, String name, String argsJson) throws Exception {
        try {
            JSONObject a = new JSONObject(argsJson == null || argsJson.isEmpty() ? "{}" : argsJson);
            int slot = parseSlotArg(a);
            // ---- Direct local filesystem & CLI tools ----
            if ("fs_list".equals(name)) {
                return FsTools.list(a.optString("path", ""),
                        "true".equalsIgnoreCase(String.valueOf(a.opt("recursive"))),
                        optIntFlexible(a, "max_depth", 2),
                        optIntFlexible(a, "limit", 120));
            }
            if ("fs_move".equals(name)) {
                return FsTools.move(ctx, a.optString("from", ""), a.optString("to", ""),
                        "true".equalsIgnoreCase(String.valueOf(a.opt("overwrite"))));
            }
            if ("fs_copy".equals(name)) {
                return FsTools.copy(ctx, a.optString("from", ""), a.optString("to", ""),
                        "true".equalsIgnoreCase(String.valueOf(a.opt("overwrite"))));
            }
            if ("fs_mkdir".equals(name)) return FsTools.mkdir(a.optString("path", ""));
            if ("fs_delete".equals(name)) {
                return FsTools.delete(ctx, a.optString("path", ""),
                        "true".equalsIgnoreCase(String.valueOf(a.opt("recursive"))));
            }
            if ("fs_read".equals(name)) return FsTools.read(a.optString("path", ""), optIntFlexible(a, "max_chars", 32000));
            if ("fs_write".equals(name)) {
                return FsTools.write(ctx, a.optString("path", ""), a.optString("content", ""),
                        "true".equalsIgnoreCase(String.valueOf(a.opt("append"))));
            }
            if ("fs_search".equals(name)) {
                return FsTools.search(a.optString("query", ""), a.optString("dir", ""),
                        a.optString("type", ""), optIntFlexible(a, "max_results", 40));
            }
            if ("sys_cmd".equals(name)) return FsTools.sysCmd(ctx, a.optString("cmd", ""), optIntFlexible(a, "timeout_sec", 20));
            if ("net_capture".equals(name)) return NetCapture.execute(ctx, argsJson);
            if ("shop_search".equals(name)) return ShopSearch.execute(ctx, argsJson, latestUploadedImagePath());
            if ("shop_compare".equals(name)) return ShopCompare.execute(ctx, argsJson, latestUploadedImagePath(), TL_SESSION_ID.get());

            // ---- Virtual screen, real-screen takeover, sensitive wait & interactive choice tools ----
            if ("vs_apps".equals(name)) {
                return VsCmd.listApps(ctx, a.optString("query", ""));
            }
            if ("vs_open".equals(name)) {
                String uri = a.optString("uri", "").trim();
                String app = a.optString("app", "").trim();
                if (app.isEmpty()) app = a.optString("pkg", "").trim();
                boolean forceGui = "true".equalsIgnoreCase(String.valueOf(a.opt("force_gui")));
                if (!forceGui && !app.isEmpty() && VsCmd.isTerminalApp(app)) {
                    return "{\"ok\":false,\"redirect_tool\":\"sys_cmd\",\"error\":\"已拦截视觉打开终端应用（"
                            + VsScreen.esc(app)
                            + "）：请直接调用 sys_cmd（已默认开启 Root 权限并自动挂载 Termux 工具链 PATH，可直接运行 bash/python3/curl/dumpsys/logcat 等）"
                            + "或调用 net_capture 进行抓包，无需启动终端界面。如用户明确要求打开终端窗口本身，请传 force_gui=true。\"}";
                }
                if (!uri.isEmpty()) {
                    String createRes = VsScreen.createSlot(ctx, slot, false, 0, 0, 0);
                    int effSlot = slot;
                    try { effSlot = new JSONObject(createRes).optInt("slot", slot); } catch (Throwable ignore) { }
                    VsScreen.Slot s = VsScreen.getSlot(effSlot);
                    if (s == null || s.displayId < 0) return "{\"ok\":false,\"error\":\"创建虚拟屏失败\"}";
                    String pkgHint = app.indexOf('.') > 0 ? app : "";
                    String cmd = "/system/bin/am start --display " + s.displayId
                            + " -a android.intent.action.VIEW -d " + SuExec.shQuote(uri)
                            + " -f 0x10000000" + (pkgHint.isEmpty() ? "" : (" -p " + SuExec.shQuote(pkgHint)));
                    SuExec.Result sr = SuExec.run(cmd, 12000L);
                    VsScreen.invalidateStackCache();
                    boolean ok = !sr.timedOut && sr.code == 0 && (sr.output == null || !sr.output.contains("Error"));
                    if (!pkgHint.isEmpty()) s.lastPkg = pkgHint;
                    s.lastActionAt = SystemClock.uptimeMillis();
                    s.wantFreshFrame = true;
                    return "{\"ok\":" + ok + ",\"slot\":" + s.slot + ",\"displayId\":" + s.displayId
                            + ",\"uri\":\"" + VsScreen.esc(uri) + "\""
                            + (ok ? "" : (",\"error\":\"" + VsScreen.esc(String.valueOf(sr.output)) + "\"")) + "}";
                }
                return VsCmd.openByLabelOnSlot(ctx, slot, app);
            }
            if ("vs_attach_real".equals(name)) {
                String app = a.optString("app", "").trim();
                if (app.isEmpty()) app = a.optString("pkg", "").trim();
                return VsScreen.attachRealScreen(ctx, slot, app);
            }
            if ("vs_pull_to_real".equals(name)) {
                boolean releaseSlot = !"false".equalsIgnoreCase(String.valueOf(a.opt("release_slot")));
                return VsScreen.pullToReal(ctx, slot, releaseSlot);
            }
            if ("vs_wait_user".equals(name)) {
                boolean pullReal = !"false".equalsIgnoreCase(String.valueOf(a.opt("pull_to_real")));
                return UserWaitGate.waitForUser(ctx,
                        a.optString("kind", UserWaitGate.KIND_CONFIRM),
                        a.optString("title", ""),
                        a.optString("message", ""),
                        slot, pullReal, optIntFlexible(a, "timeout_sec", 240));
            }
            if ("ask_user".equals(name)) {
                return AskUserGate.ask(ctx, TL_SESSION_ID.get(), argsJson);
            }
            if ("vs_list".equals(name)) return VsScreen.listJson();
            if ("vs_switch".equals(name)) return VsScreen.switchSlot(slot, optIntFlexible(a, "displayId", -1));
            if ("vs_tap".equals(name)) {
                String text = a.optString("text", "").trim();
                String desc = a.optString("desc", "").trim();
                boolean hasFx = a.has("fx") && a.has("fy") && !a.isNull("fx") && !a.isNull("fy");
                boolean hasXy = a.has("x") && a.has("y") && !a.isNull("x") && !a.isNull("y");
                // Hard safety check: intercept incomplete/unconfirmed payment confirmation taps!
                String checkText = text;
                String checkDesc = desc;
                if (checkText.isEmpty() && checkDesc.isEmpty() && (hasFx || hasXy)) {
                    int did0 = VsScreen.activeDisplay(slot);
                    if (did0 >= 0) {
                        int sw0 = VsScreen.screenW(slot) > 0 ? VsScreen.screenW(slot) : 1200;
                        int sh0 = VsScreen.screenH(slot) > 0 ? VsScreen.screenH(slot) : 2670;
                        int px0 = hasFx ? VsCmd.normalizeCoordToPx(optDoubleFlexible(a, "fx", -1), sw0, null) : optIntFlexible(a, "x", -1);
                        int py0 = hasFx ? VsCmd.normalizeCoordToPx(optDoubleFlexible(a, "fy", -1), sh0, null) : optIntFlexible(a, "y", -1);
                        VsUi.NodeHit nh0 = VsUi.nodeAtPoint(did0, px0, py0, sw0, sh0);
                        if (nh0 != null) {
                            checkText = nh0.text;
                            checkDesc = nh0.desc;
                        }
                    }
                }
                UserWaitGate.PaymentAudit payAudit = UserWaitGate.auditPaymentTap(checkText, checkDesc, TL_USER_PROMPT.get());
                if (payAudit.isPayTap && !payAudit.complete) {
                    String btnLabel = !checkText.isEmpty() ? checkText : checkDesc;
                    return UserWaitGate.waitForUser(ctx, UserWaitGate.KIND_PAYMENT, "待确认支付操作",
                            "检测到支付确认按钮「" + btnLabel + "」，当前指令" + payAudit.missingReason
                                    + "。已暂停并将页面切至真屏，请亲自核对后完成支付，再点击悬浮标「已完成，继续」。",
                            slot, true, 240);
                }
                String r = VsCmd.dualTap(ctx, slot, text, desc,
                        hasFx, optDoubleFlexible(a, "fx", -1), optDoubleFlexible(a, "fy", -1),
                        hasXy, optIntFlexible(a, "x", -1), optIntFlexible(a, "y", -1));
                return r;
            }
            if ("vs_type".equals(name)) {
                VsScreen.ensureSlotDisplaySynced(slot);
                int did = VsScreen.activeDisplay(slot);
                if (did >= 0) {
                    try {
                        String curDump = VsUi.dump(did);
                        if (UserWaitGate.hasFocusedPasswordNode(curDump)) {
                            return UserWaitGate.waitForUser(ctx, UserWaitGate.KIND_PASSWORD, "需手动输入密码",
                                    "当前焦点为密码/验证码等敏感输入框，已暂停交由您亲自输入；完成后请点击悬浮标「已完成，继续」。",
                                    slot, true, 240);
                        }
                    } catch (Throwable ignore) { }
                }
                boolean clearFirst = "true".equalsIgnoreCase(String.valueOf(a.opt("clear")));
                return VsScreen.type(ctx, slot, a.optString("text", ""), clearFirst);
            }
            if ("vs_key".equals(name)) {
                String k = a.optString("key", "").trim().toLowerCase(Locale.US);
                int code = 4;
                if ("back".equals(k) || "返回".equals(k)) code = 4;
                else if ("enter".equals(k) || "回车".equals(k)) code = 66;
                else if ("home".equals(k)) code = 3;
                else if ("del".equals(k) || "backspace".equals(k)) code = 67;
                else if (k.matches("\\d+")) code = Integer.parseInt(k);
                return VsCmd.fastKey(slot, code);
            }
            if ("vs_see".equals(name)) return VsScreen.see(ctx, slot);
            if ("vs_nodes".equals(name)) {
                VsScreen.ensureSlotDisplaySynced(slot);
                VsScreen.ConflictOutcome co = VsScreen.resolveVirtualConflict(ctx, slot, 25000);
                if (co.blocked) return co.errorJson;
                return VsUi.dump(VsScreen.activeDisplay(slot));
            }
            if ("vs_close".equals(name)) {
                boolean all = "true".equalsIgnoreCase(String.valueOf(a.opt("all")));
                Boolean killApp = (a.has("kill_app") && !a.isNull("kill_app"))
                        ? Boolean.valueOf("true".equalsIgnoreCase(String.valueOf(a.opt("kill_app"))))
                        : null;
                int effCloseSlot = slot > 0 ? slot : VsScreen.activeSlotId();
                JSONArray trail = ExploreTracker.exportCleanTrail(effCloseSlot);
                if (all) ExploreTracker.clearAll(); else ExploreTracker.clearSlot(effCloseSlot);
                String closeJson = VsScreen.closeSlot(ctx, slot, all, killApp);
                if (trail.length() > 0) {
                    try {
                        JSONObject co = new JSONObject(closeJson);
                        co.put("effective_trail", trail);
                        co.put("crystallize_hint", "如本次为无经验冷启动探索且成功拿到目标数据，可将 effective_trail 提炼沉淀到 /storage/emulated/0/LLM/apps/<app>.md 供下次秒级复用。");
                        return co.toString();
                    } catch (Throwable ignore) { }
                }
                return closeJson;
            }
            if ("vs_cmd".equals(name)) return VsCmd.runOnSlot(ctx, slot, a.optString("cmd", ""));
            if ("vs_draw".equals(name)) return draw(ctx, a.optString("prompt", ""), a.optString("size", ""));
            if ("vs_search".equals(name)) {
                return webSearch(ctx, a.optString("query", ""), optIntFlexible(a, "max_results", 5),
                        a.optString("topic", ""), a.optString("search_depth", ""));
            }
            if ("vs_swipe".equals(name)) {
                int w = VsScreen.screenW(slot), h = VsScreen.screenH(slot);
                int x1 = (int) (optDoubleFlexible(a, "fx1", 0.5) * w);
                int y1 = (int) (optDoubleFlexible(a, "fy1", 0.7) * h);
                int x2 = (int) (optDoubleFlexible(a, "fx2", 0.5) * w);
                int y2 = (int) (optDoubleFlexible(a, "fy2", 0.3) * h);
                return VsCmd.fastSwipe(slot, x1, y1, x2, y2, 260);
            }
            if (name != null && name.startsWith("kb_")) KbStore.syncRoot(ctx);
            if ("kb_list".equals(name)) {
                boolean rec = !"false".equalsIgnoreCase(String.valueOf(a.opt("recursive")));
                return KbStore.list(a.optString("dir", ""), rec);
            }
            if ("kb_read".equals(name)) return KbStore.read(a.optString("path", ""));
            if ("kb_write".equals(name)) return KbStore.write(a.optString("path", ""), a.optString("content", ""));
            if ("kb_append".equals(name)) return KbStore.append(a.optString("path", ""), a.optString("content", ""));
            if ("kb_edit".equals(name)) return KbStore.edit(a.optString("path", ""), a.optString("target", ""), a.optString("replacement", ""));
            if ("kb_search".equals(name)) return KbStore.search(a.optString("query", ""), a.optString("dir", ""));
            if ("kb_delete".equals(name)) return KbStore.delete(a.optString("path", ""), false);
            return "{\"ok\":false,\"error\":\"unknown tool " + VsScreen.esc(name) + "\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 给工具条目一个中文展示名：Amoo 的 A3.b() 会把“纯代码名”(如 vs_cmd) 判为隐藏。 */
    private static String friendlyName(String name) {
        if (name == null) return "手机操作";
        if ("fs_list".equals(name)) return "列出文件";
        if ("fs_move".equals(name)) return "移动/重命名文件";
        if ("fs_copy".equals(name)) return "复制文件";
        if ("fs_mkdir".equals(name)) return "新建文件夹";
        if ("fs_delete".equals(name)) return "删除文件";
        if ("fs_read".equals(name)) return "读取文件";
        if ("fs_write".equals(name)) return "写入文件";
        if ("fs_search".equals(name)) return "搜索文件";
        if ("sys_cmd".equals(name)) return "执行系统命令";
        if ("net_capture".equals(name)) return "网络抓包与分析";
        if ("shop_search".equals(name)) return "购物平台搜商品/搜同款";
        if ("shop_compare".equals(name)) return "三屏并行比价";
        if ("vs_apps".equals(name)) return "查找已装应用";
        if ("vs_open".equals(name)) return "打开应用";
        if ("vs_attach_real".equals(name)) return "接管真屏";
        if ("vs_pull_to_real".equals(name)) return "拉到主屏幕";
        if ("vs_wait_user".equals(name)) return "等待人工操作";
        if ("ask_user".equals(name)) return "向用户提问选择";
        if ("vs_list".equals(name)) return "查看独立显示";
        if ("vs_switch".equals(name)) return "切换独立显示";
        if ("vs_tap".equals(name)) return "点击控件";
        if ("vs_type".equals(name)) return "输入文字";
        if ("vs_key".equals(name)) return "发送按键";
        if ("vs_see".equals(name)) return "视觉查看屏幕";
        if ("vs_nodes".equals(name)) return "读取界面控件";
        if ("vs_cmd".equals(name)) return "执行手机口令";
        if ("vs_swipe".equals(name)) return "滑动屏幕";
        if ("vs_close".equals(name)) return "关闭虚拟屏";
        if ("vs_draw".equals(name)) return "生成图片";
        if ("vs_search".equals(name)) return "Tavily 联网搜索";
        if ("kb_list".equals(name)) return "浏览知识库";
        if ("kb_read".equals(name)) return "读取知识库";
        if ("kb_write".equals(name)) return "写入知识库";
        if ("kb_append".equals(name)) return "追加知识库";
        if ("kb_edit".equals(name)) return "编辑知识库";
        if ("kb_search".equals(name)) return "搜索知识库";
        if ("kb_delete".equals(name)) return "清理知识库";
        return "手机操作";
    }

    private static String param(String query, String key) {
        try {
            if (query == null || query.isEmpty()) return "";
            for (String kv : query.split("&")) {
                int i = kv.indexOf('=');
                String k = i < 0 ? kv : kv.substring(0, i);
                if (k.equals(key)) {
                    String v = i < 0 ? "" : kv.substring(i + 1);
                    return java.net.URLDecoder.decode(v, "UTF-8");
                }
            }
        } catch (Throwable ignore) { }
        return "";
    }

    /** 解析 Coze additional_messages：同时支持纯文本与 object_string（多模态图片/文件上传，带清晰路径与内容预览）。 */
    private static UserTurn parseUserTurn(Context ctx, JSONObject req) {
        UserTurn ut = new UserTurn();
        try {
            JSONObject lastMsg = null;
            JSONArray msgs = req.optJSONArray("additional_messages");
            if (msgs != null) {
                for (int i = 0; i < msgs.length(); i++) {
                    JSONObject m = msgs.optJSONObject(i);
                    if (m != null && "user".equals(m.optString("role"))) lastMsg = m;
                }
            }
            if (lastMsg == null) {
                ut.plainText = req.optString("query", "");
                ut.displayText = ut.plainText;
                return ut;
            }
            String ctype = lastMsg.optString("content_type", "text");
            String raw = lastMsg.optString("content", "");
            if ("object_string".equals(ctype) || (raw.trim().startsWith("[") && raw.contains("\"type\""))) {
                JSONArray parts = new JSONArray(raw);
                StringBuilder textBuf = new StringBuilder();
                StringBuilder fileInfoBuf = new StringBuilder();
                JSONObject uploadIdx = loadUploadsIndex(ctx);
                java.util.Set<String> recoveredFidsThisTurn = new java.util.HashSet<String>();
                for (int i = 0; i < parts.length(); i++) {
                    JSONObject p = parts.optJSONObject(i);
                    if (p == null) continue;
                    String tp = p.optString("type", "");
                    if ("text".equals(tp)) {
                        String t = p.optString("text", "");
                        if (!t.isEmpty()) {
                            if (textBuf.length() > 0) textBuf.append('\n');
                            textBuf.append(t);
                        }
                    } else if ("image".equals(tp) || "file".equals(tp)) {
                        String fid = p.optString("file_id", "").trim();
                        String alt = p.optString("text", "").trim();
                        JSONObject rec = (!fid.isEmpty() && uploadIdx.has(fid)) ? uploadIdx.optJSONObject(fid) : null;
                        String fname = rec != null ? rec.optString("file_name", fid) : (alt.isEmpty() ? fid : alt);
                        String relPath = rec != null ? rec.optString("rel_path", "") : "";
                        String absPath = rec != null ? rec.optString("abs_path", alt) : alt;
                        boolean recoveredImg = false;
                        if (rec == null && "image".equals(tp) && (alt.isEmpty() || !new File(alt).isFile())
                                && !fid.isEmpty() && recoveredFidsThisTurn.add(fid)) {
                            String rp = recoverUnindexedImage(ctx, fid);
                            if (!rp.isEmpty()) {
                                recoveredImg = true;
                                absPath = rp;
                                if (alt.isEmpty() || alt.equals(fid)) {
                                    fname = new File(rp).getName();
                                }
                            }
                        }
                        String cachePath = rec != null ? rec.optString("cache_path", alt) : (recoveredImg ? absPath : alt);
                        String mime = rec != null ? rec.optString("mime", guessMime(fname)) : guessMime(fname);
                        long bytes = rec != null ? rec.optLong("bytes", 0L) : 0L;
                        if (recoveredImg && bytes <= 0L) bytes = new File(absPath).length();

                        JSONObject att = new JSONObject();
                        att.put("type", tp);
                        att.put("file_id", fid);
                        att.put("file_name", fname);
                        att.put("rel_path", relPath);
                        att.put("abs_path", absPath);
                        att.put("bytes", bytes);
                        ut.attachments.add(att);
                        if (recoveredImg) {
                            try {
                                JSONObject rrec = new JSONObject();
                                rrec.put("id", fid);
                                rrec.put("file_name", fname);
                                rrec.put("mime", mime);
                                rrec.put("bytes", bytes);
                                rrec.put("rel_path", "");
                                rrec.put("abs_path", absPath);
                                rrec.put("cache_path", cachePath);
                                rrec.put("recovered", true);
                                rrec.put("created_at", System.currentTimeMillis() / 1000L);
                                if (!fid.isEmpty()) saveUploadRecord(ctx, rrec);
                                Log.i(TAG, "parseUserTurn recovered unindexed image fid=" + fid + " path=" + absPath);
                            } catch (Throwable ignore) { }
                        }

                        fileInfoBuf.append("\n- [上传").append("image".equals(tp) ? "图片" : "文件").append("] ")
                                .append("名称=").append(fname);
                        if (bytes > 0) fileInfoBuf.append("，大小=").append(bytes).append("B");
                        if (!relPath.isEmpty()) fileInfoBuf.append("，知识库相对路径=").append(relPath);
                        if (!absPath.isEmpty()) fileInfoBuf.append("，完整路径=").append(absPath);

                        if ("image".equals(tp) || mime.startsWith("image/")) {
                            String imgCand = (cachePath != null && new File(cachePath).isFile()) ? cachePath : absPath;
                            if (imgCand != null && !imgCand.isEmpty()) ut.lastImagePath = imgCand;
                            String dUrl = encodeScreenshotAsJpegDataUrl(cachePath, 1280, 86, false);
                            if (dUrl == null && !absPath.equals(cachePath)) dUrl = encodeScreenshotAsJpegDataUrl(absPath, 1280, 86, false);
                            if (dUrl != null) ut.imageDataUrls.add(dUrl);
                        } else if (mime.startsWith("text/") || mime.contains("json") || mime.contains("csv")) {
                            try {
                                File cf = new File(cachePath);
                                if (cf.isFile() && cf.canRead() && cf.length() <= 32768) {
                                    String preview = readAll(new FileInputStream(cf));
                                    fileInfoBuf.append("\n  文件内容：\n").append(cut(preview, 6000));
                                }
                            } catch (Throwable ignore) { }
                        }
                    }
                }
                ut.plainText = textBuf.toString();
                if (fileInfoBuf.length() > 0) {
                    ut.displayText = (ut.plainText.isEmpty() ? "请查看我上传的内容：" : ut.plainText)
                            + "\n\n【本次随消息上传的附件与清晰路径】" + fileInfoBuf.toString();
                } else {
                    ut.displayText = ut.plainText;
                }
                return ut;
            }
            ut.plainText = raw;
            ut.displayText = raw;
        } catch (Throwable t) {
            Log.w(TAG, "parseUserTurn err: " + t);
            ut.plainText = req.optString("query", "");
            ut.displayText = ut.plainText;
        }
        return ut;
    }

    static String cut(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) + "..." : s;
    }
}
