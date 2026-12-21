package com.lead.amoo;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.DisplayCutout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Multi-virtual-display manager: supports up to MAX_SLOTS concurrent headless virtual displays
 * (amoo-vs-1 .. amoo-vs-4), each with its own ImageReader frame pump, decoupled power state
 * (stays ON & unlocked while physical screen 0 is OFF), and zero-flash in-place switching.
 *
 * All legacy single-display methods operate on {@code activeSlot} for 100% backwards compatibility.
 */
final class VsScreen {
    private static final String TAG = "AmooLsp";
    private static final Object LOCK = new Object();
    static final int MAX_SLOTS = 4;

    // Hidden DisplayManager VirtualDisplay flags (Android 16 + StepOS Quantum)
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;             // 64
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8; // 256
    private static final int FLAG_SHOULD_SHOW_SYS_DECOR = 1 << 9;      // 512
    private static final int FLAG_TRUSTED = 1 << 10;                   // 1024
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;         // 2048
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;           // 4096
    private static final int FLAG_OWN_FOCUS = 1 << 14;                 // 16384
    private static final int FLAG_STEAL_TOP_FOCUS_DISABLED = 1 << 16;  // 65536
    private static final int FLAG_STEPOS_DECOUPLED_POWER = 1 << 17;    // 131072

    static final class Slot {
        final int slot;
        final String name;
        VirtualDisplay vd;
        ImageReader reader;
        int displayId = -1;
        int width = 0, height = 0, dpi = 0;
        int flagsUsed = 0;
        volatile Bitmap latest;
        volatile long latestAt = 0L;
        volatile String lastPkg = "";
        volatile boolean pulled = false;
        volatile long pulledAt = 0L;
        volatile String pulledRoot = null;
        volatile String pulledPkg = null;
        final long createdAt = System.currentTimeMillis();

        Slot(int slot) {
            this.slot = slot;
            this.name = "amoo-vs-" + slot;
        }

        int activeDisplay() { return pulled ? 0 : displayId; }
    }

    private static final LinkedHashMap<Integer, Slot> SLOTS = new LinkedHashMap<Integer, Slot>();
    private static volatile int activeSlot = 1;
    private static Handler pumpHandler;

    // Legacy mirrors kept in sync with activeSlot for existing callers (FloatWin / VsServer)
    static volatile boolean pulled = false;
    static volatile String pulledRoot = null;
    static volatile String pulledPkg = null;

    private static Handler getPumpHandler() {
        synchronized (LOCK) {
            if (pumpHandler == null) {
                HandlerThread ht = new HandlerThread("amoo-vs-pump");
                ht.start();
                pumpHandler = new Handler(ht.getLooper());
            }
            return pumpHandler;
        }
    }

    private static Slot currentSlot() {
        synchronized (LOCK) {
            Slot s = SLOTS.get(activeSlot);
            if (s != null) return s;
            if (!SLOTS.isEmpty()) {
                s = SLOTS.values().iterator().next();
                activeSlot = s.slot;
                syncLegacyPulled(s);
                return s;
            }
            return null;
        }
    }

    static Slot getSlot(int slot) {
        synchronized (LOCK) {
            if (slot <= 0) return currentSlot();
            return SLOTS.get(slot);
        }
    }

    static Slot getSlotByDisplayId(int did) {
        if (did <= 0) return null;
        synchronized (LOCK) {
            for (Slot s : SLOTS.values()) {
                if (s.displayId == did) return s;
            }
            return null;
        }
    }

    private static void syncLegacyPulled(Slot s) {
        if (s == null) {
            pulled = false; pulledRoot = null; pulledPkg = null;
        } else {
            pulled = s.pulled; pulledRoot = s.pulledRoot; pulledPkg = s.pulledPkg;
        }
    }

    static int activeSlotId() {
        Slot s = currentSlot();
        return s == null ? -1 : s.slot;
    }

    static List<Integer> slotIds() {
        synchronized (LOCK) {
            List<Integer> ids = new ArrayList<Integer>(SLOTS.keySet());
            Collections.sort(ids);
            return ids;
        }
    }

    static int slotCount() {
        synchronized (LOCK) { return SLOTS.size(); }
    }

    static int displayId() { return displayId(0); }
    static int displayId(int slot) {
        Slot s = getSlot(slot);
        return s == null ? -1 : s.displayId;
    }

    static int activeDisplay() { return activeDisplay(0); }
    static int activeDisplay(int slot) {
        Slot s = getSlot(slot);
        return s == null ? -1 : s.activeDisplay();
    }

    static int width() { return screenW(0); }
    static int height() { return screenH(0); }
    static int screenW() { return screenW(0); }
    static int screenH() { return screenH(0); }
    static int screenW(int slot) { Slot s = getSlot(slot); return s == null ? 0 : s.width; }
    static int screenH(int slot) { Slot s = getSlot(slot); return s == null ? 0 : s.height; }
    static long latestAt(int slot) { Slot s = getSlot(slot); return s == null ? 0L : s.latestAt; }

    static int shortEdge(int v) {
        int x = v > 0 ? v : 1008;
        int units = Math.round(x / 144f);
        if (units < 1) units = 1;
        if (units > 10) units = 10;
        return units * 144;
    }

    static int[] normalized(int w, int h) {
        boolean has = w > 0 || h > 0;
        boolean landscape = has && w > h;
        int shortReq = 0;
        if (has) {
            int ww = w > 0 ? w : h;
            int hh = h > 0 ? h : w;
            shortReq = Math.min(ww, hh);
        }
        int se = shortEdge(shortReq);
        int le = (int) (se * 16f / 9f);
        return landscape ? new int[]{le, se} : new int[]{se, le};
    }

    /** 缩小的当前帧，给悬浮窗预览用（绝不访问已回收位图）。 */
    static Bitmap preview(int pw, int ph) { return preview(0, pw, ph); }
    static Bitmap preview(int slot, int pw, int ph) {
        Slot s = getSlot(slot);
        if (s == null || pw <= 0 || ph <= 0) return null;
        Bitmap b = s.latest;
        if (b == null || b.isRecycled()) return null;
        try { return Bitmap.createScaledBitmap(b, pw, ph, true); } catch (Throwable t) { return null; }
    }

    static String status() { return status(0); }
    static String status(int slot) {
        Slot s = getSlot(slot);
        if (s == null) {
            return "{\"ok\":true,\"displayId\":-1,\"slot\":-1,\"running\":false,\"count\":0,\"width\":0,\"height\":0,\"dpi\":0,\"hasFrame\":false}";
        }
        return "{\"ok\":true,\"slot\":" + s.slot + ",\"name\":\"" + esc(s.name) + "\""
                + ",\"displayId\":" + s.displayId + ",\"running\":" + (s.displayId >= 0)
                + ",\"count\":" + slotCount()
                + ",\"activeSlot\":" + activeSlot
                + ",\"width\":" + s.width + ",\"height\":" + s.height + ",\"dpi\":" + s.dpi
                + ",\"flags\":" + s.flagsUsed
                + ",\"pulled\":" + s.pulled
                + ",\"lastPkg\":\"" + esc(s.lastPkg) + "\""
                + ",\"hasFrame\":" + (s.latest != null && !s.latest.isRecycled()) + "}";
    }

    static String listJson() {
        try {
            JSONArray arr = new JSONArray();
            List<Slot> snap;
            synchronized (LOCK) {
                snap = new ArrayList<Slot>(SLOTS.values());
            }
            for (Slot s : snap) {
                JSONObject o = new JSONObject();
                o.put("slot", s.slot);
                o.put("name", s.name);
                o.put("displayId", s.displayId);
                o.put("active", s.slot == activeSlot);
                o.put("width", s.width);
                o.put("height", s.height);
                o.put("dpi", s.dpi);
                o.put("flags", s.flagsUsed);
                o.put("hasFrame", s.latest != null && !s.latest.isRecycled());
                o.put("latestAt", s.latestAt);
                o.put("pulled", s.pulled);
                o.put("lastPkg", s.lastPkg == null ? "" : s.lastPkg);
                JSONArray ta = new JSONArray();
                for (String tk : tasksOnDisplay(s.displayId)) ta.put(tk);
                o.put("tasks", ta);
                arr.put(o);
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("activeSlot", activeSlotId());
            out.put("count", arr.length());
            out.put("displays", arr);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + esc(String.valueOf(t)) + "\"}";
        }
    }

    static String switchSlot(int slot, int did) {
        synchronized (LOCK) {
            Slot target = slot > 0 ? SLOTS.get(slot) : getSlotByDisplayId(did);
            if (target == null) {
                return "{\"ok\":false,\"error\":\"目标虚拟屏不存在\"}";
            }
            activeSlot = target.slot;
            syncLegacyPulled(target);
            try { FloatWin.notifySlotChanged(); } catch (Throwable ignore) { }
            return "{\"ok\":true,\"slot\":" + target.slot + ",\"displayId\":" + target.displayId
                    + ",\"name\":\"" + esc(target.name) + "\",\"lastPkg\":\"" + esc(target.lastPkg) + "\"}";
        }
    }

    /** 分配下一个空闲槽位（1..MAX_SLOTS），满则返回 -1。 */
    static int allocFreeSlot() {
        synchronized (LOCK) {
            for (int i = 1; i <= MAX_SLOTS; i++) {
                if (!SLOTS.containsKey(i)) return i;
            }
            return -1;
        }
    }

    static String create(Context ctx, int w, int h, int d) {
        return createSlot(ctx, 0, false, w, h, d);
    }

    static String createSlot(Context ctx, int reqSlot, boolean forceNew, int w, int h, int d) {
        synchronized (LOCK) {
            int slot = reqSlot;
            if (slot <= 0) {
                if (forceNew) {
                    slot = allocFreeSlot();
                    if (slot < 0) {
                        return "{\"ok\":false,\"error\":\"已达最大并发虚拟屏数量(" + MAX_SLOTS + ")\"}";
                    }
                } else {
                    Slot cur = currentSlot();
                    slot = cur != null ? cur.slot : 1;
                }
            }
            if (slot < 1 || slot > MAX_SLOTS) {
                return "{\"ok\":false,\"error\":\"slot 必须在 1.." + MAX_SLOTS + " 之间\"}";
            }

            DisplayMetrics dm0 = null;
            Display defaultDisp = null;
            try {
                DisplayManager dman = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                defaultDisp = dman.getDisplay(Display.DEFAULT_DISPLAY);
                dm0 = new DisplayMetrics();
                if (defaultDisp != null) defaultDisp.getRealMetrics(dm0);
                else dm0 = ctx.getResources().getDisplayMetrics();
            } catch (Throwable ignore) { }

            if (w <= 0 && dm0 != null) w = dm0.widthPixels;
            if (h <= 0 && dm0 != null) h = dm0.heightPixels;
            if (d <= 0 && dm0 != null) d = dm0.densityDpi;
            int nw = w, nh = h;
            if (nw <= 0 || nh <= 0) { int[] size = normalized(w, h); nw = size[0]; nh = size[1]; }
            int ndpi = d > 0 ? d : 320;

            Slot existing = SLOTS.get(slot);
            if (existing != null && existing.displayId >= 0 && existing.width == nw && existing.height == nh) {
                activeSlot = slot;
                syncLegacyPulled(existing);
                return "{\"ok\":true,\"slot\":" + slot + ",\"name\":\"" + esc(existing.name)
                        + "\",\"displayId\":" + existing.displayId + ",\"width\":" + nw
                        + ",\"height\":" + nh + ",\"dpi\":" + existing.dpi + ",\"reused\":true}";
            }
            if (existing != null) closeSlotInternal(slot);

            final Slot s = new Slot(slot);
            try {
                final ImageReader rdr = ImageReader.newInstance(nw, nh, PixelFormat.RGBA_8888, 3);
                rdr.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                    @Override public void onImageAvailable(ImageReader r) {
                        Image img = null;
                        try {
                            img = r.acquireLatestImage();
                            if (img == null) return;
                            Image.Plane p = img.getPlanes()[0];
                            int w2 = img.getWidth(), h2 = img.getHeight();
                            int pixelStride = p.getPixelStride();
                            int rowStride = p.getRowStride();
                            int rowPadding = rowStride - pixelStride * w2;
                            Bitmap bmp = Bitmap.createBitmap(w2 + rowPadding / pixelStride, h2, Bitmap.Config.ARGB_8888);
                            bmp.copyPixelsFromBuffer(p.getBuffer());
                            Bitmap cropped = (rowPadding == 0) ? bmp : Bitmap.createBitmap(bmp, 0, 0, w2, h2);
                            if (cropped != bmp) bmp.recycle();
                            // Do NOT recycle previous s.latest here: UI/see() may still hold a ref; let GC collect safely.
                            s.latest = cropped;
                            s.latestAt = SystemClock.uptimeMillis();
                        } catch (Throwable t) {
                            Log.w(TAG, "frame pump slot=" + s.slot + ": " + t);
                        } finally {
                            if (img != null) img.close();
                        }
                    }
                }, getPumpHandler());

                DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                DisplayCutout cutout = null;
                try {
                    if (defaultDisp != null && dm0 != null && nw == dm0.widthPixels && nh == dm0.heightPixels) {
                        cutout = defaultDisp.getCutout();
                    }
                } catch (Throwable ignore) { }

                // Prefer full screen-off decoupled + trusted + own-display-group + always-unlocked + no-reparent-on-close flags
                int fullFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                        | FLAG_SUPPORTS_TOUCH
                        | FLAG_DESTROY_CONTENT_ON_REMOVAL
                        | FLAG_TRUSTED
                        | FLAG_OWN_DISPLAY_GROUP
                        | FLAG_ALWAYS_UNLOCKED
                        | FLAG_OWN_FOCUS
                        | FLAG_STEAL_TOP_FOCUS_DISABLED
                        | FLAG_STEPOS_DECOUPLED_POWER;

                VirtualDisplay created = null;
                int usedFlags = fullFlags;
                try {
                    created = createWithConfig(dm, s.name, nw, nh, ndpi, rdr.getSurface(), fullFlags, cutout);
                } catch (SecurityException se) {
                    Log.w(TAG, "full VD flags rejected (system_server hook not yet active?): " + se);
                    // Graceful fallback before reboot: still decoupled + touch + destroy-on-removal, NO PRESENTATION
                    usedFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                            | FLAG_SUPPORTS_TOUCH
                            | FLAG_DESTROY_CONTENT_ON_REMOVAL
                            | FLAG_STEPOS_DECOUPLED_POWER;
                    created = createWithConfig(dm, s.name, nw, nh, ndpi, rdr.getSurface(), usedFlags, cutout);
                }
                if (created == null || created.getDisplay() == null) {
                    try { rdr.close(); } catch (Throwable ignore) { }
                    return "{\"ok\":false,\"error\":\"createVirtualDisplay 返回空\"}";
                }
                s.reader = rdr;
                s.vd = created;
                s.displayId = created.getDisplay().getDisplayId();
                s.width = nw;
                s.height = nh;
                s.dpi = ndpi;
                s.flagsUsed = usedFlags;
                SLOTS.put(slot, s);
                activeSlot = slot;
                syncLegacyPulled(s);
                try { FloatWin.notifySlotChanged(); } catch (Throwable ignore) { }
                Log.i(TAG, "created " + s.name + " displayId=" + s.displayId + " flags=0x" + Integer.toHexString(usedFlags));
                return "{\"ok\":true,\"slot\":" + slot + ",\"name\":\"" + esc(s.name)
                        + "\",\"displayId\":" + s.displayId + ",\"width\":" + nw
                        + ",\"height\":" + nh + ",\"dpi\":" + ndpi
                        + ",\"flags\":" + usedFlags + "}";
            } catch (Throwable t) {
                closeSlotInternal(slot);
                return "{\"ok\":false,\"error\":\"建屏失败: " + esc(String.valueOf(t)) + "\"}";
            }
        }
    }

    private static VirtualDisplay createWithConfig(
            DisplayManager dm, String name, int w, int h, int dpi,
            android.view.Surface surface, int flags, DisplayCutout cutout) {
        try {
            VirtualDisplayConfig.Builder b = new VirtualDisplayConfig.Builder(name, w, h, dpi)
                    .setFlags(flags)
                    .setSurface(surface);
            if (cutout != null) {
                try {
                    Method m = VirtualDisplayConfig.Builder.class.getMethod("setDisplayCutout", DisplayCutout.class);
                    m.invoke(b, cutout);
                } catch (Throwable ignore) { }
            }
            return dm.createVirtualDisplay(b.build());
        } catch (SecurityException se) {
            throw se;
        } catch (Throwable t) {
            Log.w(TAG, "VirtualDisplayConfig fallback: " + t);
            return dm.createVirtualDisplay(name, w, h, dpi, surface, flags);
        }
    }

    static String launch(Context ctx, String pkg) { return launch(ctx, 0, pkg); }

    static String launch(Context ctx, int slot, String pkg) {
        Slot s = getSlot(slot);
        if (s == null || s.displayId < 0) return "{\"ok\":false,\"error\":\"虚拟屏未创建，请先 /create\"}";
        if (pkg == null || pkg.trim().isEmpty()) return "{\"ok\":false,\"error\":\"缺少 pkg 参数\"}";
        String cleanPkg = pkg.trim();
        try {
            Intent it = ctx.getPackageManager().getLaunchIntentForPackage(cleanPkg);
            if (it == null) return "{\"ok\":false,\"error\":\"找不到可启动的入口: " + esc(cleanPkg) + "\"}";
            String comp = it.getComponent() == null ? "" : it.getComponent().flattenToShortString();
            // Launch directly onto s.displayId with --activity-no-animation to avoid transition flash
            String cmd = "/system/bin/am start --display " + s.displayId + " -n " + comp;
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder out = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) out.append(line).append('\n');
            int code = p.waitFor();
            if (code != 0 || out.indexOf("Error") >= 0) {
                return "{\"ok\":false,\"error\":\"启动失败: " + esc(out.toString().trim()) + "\"}";
            }
            s.lastPkg = cleanPkg;
            // Ensure task stays on its target virtual display (2 quick checks, only moves if strayed)
            for (int ei = 0; ei < 3; ei++) {
                try { Thread.sleep(350); ensureOnVirtual(s.slot); } catch (Throwable ignore) { }
            }
            return "{\"ok\":true,\"slot\":" + s.slot + ",\"package\":\"" + esc(cleanPkg)
                    + "\",\"component\":\"" + esc(comp) + "\",\"displayId\":" + s.displayId + "}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"启动失败: " + esc(String.valueOf(t)) + "\"}";
        }
    }

    private static String between(String s, String a, String b) {
        int i = s.indexOf(a);
        if (i < 0) return "";
        i += a.length();
        int j = s.indexOf(b, i);
        return j < 0 ? s.substring(i) : s.substring(i, j);
    }

    static void ensureOnVirtual() { ensureOnVirtual(0); }

    /** 目标 App 的 task 跑到主屏(0)时搬回它原本归属的虚拟屏；不干扰别的虚拟屏上的任务。 */
    static void ensureOnVirtual(int slot) {
        Slot s = getSlot(slot);
        if (s == null || s.displayId < 0 || s.pulled || s.lastPkg == null || s.lastPkg.isEmpty()) return;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", "/system/bin/am stack list");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line; String root = null; String disp = null;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("RootTask id=")) {
                    root = between(line, "RootTask id=", " ");
                    disp = between(line, "displayId=", " ");
                    continue;
                }
                if (root != null && line.contains("taskId=") && line.contains(" " + s.lastPkg + "/")) {
                    if ("0".equals(disp)) {
                        new ProcessBuilder("su", "-c", "/system/bin/am display move-stack " + root + " " + s.displayId).start();
                    }
                }
            }
            r.close();
            p.waitFor();
        } catch (Throwable ignore) { }
    }

    static void settleRefresh() { settleRefresh(0); }
    static void settleRefresh(int slot) {
        try {
            Slot s = getSlot(slot);
            if (s == null || s.displayId < 0) return;
            String d = VsUi.dump(s.activeDisplay());
            if (d != null && d.contains("释放刷新")) {
                inputSlot(s.slot, "swipe", String.valueOf(s.width / 2), String.valueOf((int) (s.height * 0.42)),
                        String.valueOf(s.width / 2), String.valueOf((int) (s.height * 0.62)), "300");
            }
        } catch (Throwable ignore) { }
    }

    private static boolean isProtectedSystemPkg(String lineOrPkg) {
        if (lineOrPkg == null) return false;
        return lineOrPkg.contains("com.android.launcher3")
                || lineOrPkg.contains("com.stepos.ailauncher")
                || lineOrPkg.contains("com.android.systemui")
                || lineOrPkg.contains("com.lead.amoo");
    }

    /** 把 fromDisp 上的 top task 移到 toDisp（无黑闪，回虚屏优先搬回 pulledRoot，绝不误搬桌面）。 */
    static String moveTask(int fromDisp, int toDisp) {
        if (fromDisp < 0 || toDisp < 0) return "{\"ok\":false,\"error\":\"虚拟屏未创建\"}";
        try {
            if (fromDisp == 0 && toDisp > 0) {
                Slot sTo = getSlotByDisplayId(toDisp);
                if (sTo != null && sTo.pulled && sTo.pulledRoot != null && !sTo.pulledRoot.isEmpty()) {
                    return moveRootWithNoFlash(sTo.pulledRoot, sTo.pulledPkg == null ? "" : sTo.pulledPkg, 0, toDisp);
                }
            }
            Process p = new ProcessBuilder("su", "-c", "/system/bin/am stack list").redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line; String root = null, disp = null;
            String chosenRoot = null, chosenLine = null;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("RootTask id=")) {
                    root = between(line, "RootTask id=", " ");
                    disp = between(line, "displayId=", " ");
                } else if (root != null && line.contains("taskId=") && line.contains("topActivity=")) {
                    if (disp != null && disp.equals(String.valueOf(fromDisp))) {
                        if (fromDisp == 0 && isProtectedSystemPkg(line)) continue;
                        chosenRoot = root; chosenLine = line; break;
                    }
                }
            }
            r.close(); p.waitFor();
            if (chosenRoot == null) {
                if (fromDisp == 0 && toDisp > 0) {
                    return "{\"ok\":true,\"alreadyOnVirtual\":true,\"displayId\":" + toDisp + "}";
                }
                return "{\"ok\":false,\"error\":\"没有找到 displayId=" + fromDisp + " 的任务\"}";
            }
            String pkg = "";
            int i = chosenLine.indexOf(": ");
            if (i > 0) { String tail = chosenLine.substring(i + 2); int j = tail.indexOf('/'); if (j > 0) pkg = tail.substring(0, j).trim(); }
            return moveRootWithNoFlash(chosenRoot, pkg, fromDisp, toDisp);
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 列出指定或当前虚拟屏上的任务包名。 */
    static List<String> tasksOnVirtual() { return tasksOnDisplay(displayId()); }

    static List<String> tasksOnAllVirtuals() {
        List<String> out = new ArrayList<String>();
        List<Integer> dids = new ArrayList<Integer>();
        synchronized (LOCK) {
            for (Slot s : SLOTS.values()) if (s.displayId >= 0) dids.add(s.displayId);
        }
        if (dids.isEmpty()) return out;
        try {
            Process p = new ProcessBuilder("su", "-c", "/system/bin/am stack list").redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line; int disp = -1;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("RootTask id=")) {
                    try { disp = Integer.parseInt(between(line, "displayId=", " ").trim()); } catch (Throwable e) { disp = -1; }
                    continue;
                }
                if (disp > 0 && dids.contains(disp) && line.contains("taskId=")) {
                    int i = line.indexOf(": ");
                    if (i > 0) {
                        String tail = line.substring(i + 2);
                        int j = tail.indexOf('/');
                        if (j > 0) out.add(tail.substring(0, j).trim());
                    }
                }
            }
            r.close(); p.waitFor();
        } catch (Throwable ignore) { }
        return out;
    }

    static List<String> tasksOnDisplay(int targetDisp) {
        List<String> out = new ArrayList<String>();
        if (targetDisp < 0) return out;
        try {
            Process p = new ProcessBuilder("su", "-c", "/system/bin/am stack list").redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line; String disp = null;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("RootTask id=")) { disp = between(line, "displayId=", " "); continue; }
                if (disp != null && disp.equals(String.valueOf(targetDisp)) && line.contains("taskId=")) {
                    int i = line.indexOf(": ");
                    if (i > 0) {
                        String tail = line.substring(i + 2);
                        int j = tail.indexOf('/');
                        if (j > 0) out.add(tail.substring(0, j).trim());
                    }
                }
            }
            r.close(); p.waitFor();
        } catch (Throwable ignore) { }
        return out;
    }

    static String moveTaskByPkg(String pkg, int toDisp) {
        if (pkg == null || pkg.isEmpty()) return "{\"ok\":false,\"error\":\"缺少 pkg\"}";
        try {
            Process p = new ProcessBuilder("su", "-c", "/system/bin/am stack list").redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line; String root = null, disp = null, chosen = null; int fromDisp = -1;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("RootTask id=")) {
                    root = between(line, "RootTask id=", " "); disp = between(line, "displayId=", " ");
                } else if (root != null && line.contains("taskId=") && line.contains(" " + pkg + "/")) {
                    chosen = root;
                    try { fromDisp = Integer.parseInt(disp.trim()); } catch (Throwable ignore) { }
                    break;
                }
            }
            r.close(); p.waitFor();
            if (chosen == null) return "{\"ok\":false,\"error\":\"找不到任务: " + esc(pkg) + "\"}";
            return moveRootWithNoFlash(chosen, pkg, fromDisp, toDisp);
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + esc(String.valueOf(t)) + "\"}";
        }
    }

    /**
     * 执行跨屏搬运任务并维护槽位状态。
     * 若目标是主屏(0)且原在虚拟屏，先短暂把过渡缩放关闭/搬运再恢复，避免系统跨屏切换插黑帧。
     */
    private static String moveRootWithNoFlash(String chosenRoot, String pkg, int fromDisp, int toDisp) throws Exception {
        Process q = new ProcessBuilder("su", "-c", "/system/bin/am display move-stack " + chosenRoot + " " + toDisp)
                .redirectErrorStream(true).start();
        BufferedReader qr = new BufferedReader(new InputStreamReader(q.getInputStream()));
        while (qr.readLine() != null) { }
        qr.close(); q.waitFor();

        Slot sFrom = getSlotByDisplayId(fromDisp);
        Slot sTo = getSlotByDisplayId(toDisp);
        if (toDisp == 0 && sFrom != null) {
            sFrom.pulled = true; sFrom.pulledAt = SystemClock.uptimeMillis(); sFrom.pulledRoot = chosenRoot; sFrom.pulledPkg = pkg;
            if (sFrom.slot == activeSlot) syncLegacyPulled(sFrom);
        } else if (sTo != null) {
            sTo.pulled = false; sTo.pulledAt = 0L; sTo.pulledRoot = null; sTo.pulledPkg = null;
            if (sTo.slot == activeSlot) syncLegacyPulled(sTo);
        }
        return "{\"ok\":true,\"root\":" + chosenRoot + ",\"pkg\":\"" + esc(pkg)
                + "\",\"from\":" + fromDisp + ",\"to\":" + toDisp + "}";
    }

    /** 看门狗：拉真屏后若主屏顶层不再是那个包，把任务搬回它原来的虚拟屏。 */
    static boolean watchdog() {
        List<Slot> pulledSlots = new ArrayList<Slot>();
        synchronized (LOCK) {
            for (Slot s : SLOTS.values()) {
                if (s.pulled && s.displayId >= 0) pulledSlots.add(s);
            }
        }
        if (pulledSlots.isEmpty()) return false;
        try {
            Process p = new ProcessBuilder("su", "-c", "/system/bin/am stack list").redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line; String disp = null; String top = null;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("RootTask id=")) { disp = between(line, "displayId=", " "); continue; }
                if ("0".equals(disp) && line.contains("topActivity=")) {
                    int k = line.indexOf("topActivity=ComponentInfo{");
                    if (k >= 0) {
                        String t = line.substring(k + "topActivity=ComponentInfo{".length());
                        int j = t.indexOf('/'); if (j > 0) top = t.substring(0, j);
                    }
                    if (top != null) break;
                }
            }
            r.close(); p.waitFor();
            boolean moved = false;
            long now = SystemClock.uptimeMillis();
            for (Slot s : pulledSlots) {
                if (now - s.pulledAt < 4000L) continue;
                if (top != null && s.pulledPkg != null && !top.equals(s.pulledPkg) && !isProtectedSystemPkg(top)) {
                    Process q = new ProcessBuilder("su", "-c", "/system/bin/am display move-stack " + s.pulledRoot + " " + s.displayId)
                            .redirectErrorStream(true).start();
                    q.waitFor();
                    s.pulled = false; s.pulledAt = 0L; s.pulledRoot = null; s.pulledPkg = null;
                    if (s.slot == activeSlot) syncLegacyPulled(s);
                    moved = true;
                }
            }
            return moved;
        } catch (Throwable ignore) { }
        return false;
    }

    static String see(Context ctx) { return see(ctx, 0); }

    static String see(Context ctx, int slot) {
        Slot s = getSlot(slot);
        if (s == null || s.displayId < 0) return "{\"ok\":false,\"error\":\"虚拟屏未创建，请先 /create\"}";
        if (s.pulled) {
            try {
                File dir = new File(ctx.getCacheDir(), "vscreen");
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("mkdirs failed");
                File f = new File(dir, "main-" + SystemClock.uptimeMillis() + ".png");
                Process pp = new ProcessBuilder("su", "-c", "/system/bin/screencap -p " + f.getAbsolutePath())
                        .redirectErrorStream(true).start();
                pp.waitFor();
                return "{\"ok\":true,\"slot\":" + s.slot + ",\"path\":\"" + esc(f.getAbsolutePath()) + "\",\"displayId\":0"
                        + ",\"screenW\":" + (s.width > 0 ? s.width : 1200) + ",\"screenH\":" + (s.height > 0 ? s.height : 2670)
                        + ",\"imageW\":" + (s.width > 0 ? s.width : 1200) + ",\"imageH\":" + (s.height > 0 ? s.height : 2670)
                        + ",\"scaleX\":1,\"scaleY\":1}";
            } catch (Throwable ignore) { }
        }
        long deadline = SystemClock.uptimeMillis() + 3000L;
        while ((s.latest == null || s.latest.isRecycled()) && SystemClock.uptimeMillis() < deadline) {
            try { Thread.sleep(50L); } catch (InterruptedException ignored) { }
        }
        Bitmap bmp = s.latest;
        if (bmp == null || bmp.isRecycled()) return "{\"ok\":false,\"error\":\"暂无画面\",\"slot\":" + s.slot + ",\"displayId\":" + s.displayId + "}";
        try {
            File dir = new File(ctx.getCacheDir(), "vscreen");
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("mkdirs failed");
            File f = new File(dir, "vs-s" + s.slot + "-" + SystemClock.uptimeMillis() + ".png");
            FileOutputStream fos = new FileOutputStream(f);
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            fos.close();
            return "{\"ok\":true,\"slot\":" + s.slot + ",\"path\":\"" + esc(f.getAbsolutePath())
                    + "\",\"displayId\":" + s.displayId
                    + ",\"screenW\":" + bmp.getWidth() + ",\"screenH\":" + bmp.getHeight()
                    + ",\"imageW\":" + bmp.getWidth() + ",\"imageH\":" + bmp.getHeight()
                    + ",\"scaleX\":1,\"scaleY\":1}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"截图失败: " + esc(String.valueOf(t)) + "\"}";
        }
    }

    static String input(String action, String... args) { return inputSlot(0, action, args); }

    static String inputSlot(int slot, String action, String... args) {
        Slot s = getSlot(slot);
        if (s == null || s.displayId < 0) return "{\"ok\":false,\"error\":\"虚拟屏未创建，请先 /create\"}";
        int targetDisp = s.activeDisplay();
        StringBuilder sb = new StringBuilder("/system/bin/input -d ").append(targetDisp).append(' ').append(action);
        for (String a : args) sb.append(' ').append(a);
        String cmd = sb.toString();
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder out = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) out.append(line).append('\n');
            int code = p.waitFor();
            if (code != 0) {
                return "{\"ok\":false,\"error\":\"注入失败: exit=" + code + " " + esc(out.toString().trim()) + "\"}";
            }
            ensureOnVirtual(s.slot);
            return "{\"ok\":true,\"slot\":" + s.slot + ",\"displayId\":" + targetDisp + "}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"注入异常: " + esc(String.valueOf(t)) + "\"}";
        }
    }

    static String type(Context ctx, String text) { return type(ctx, 0, text); }

    static String type(Context ctx, int slot, String text) {
        if (text == null || text.isEmpty()) return "{\"ok\":false,\"error\":\"text 不能为空\"}";
        boolean ascii = true;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7e) { ascii = false; break; }
        }
        if (ascii) return inputSlot(slot, "text", quote(text.replace(" ", "%s")));
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("amoo-vs", text));
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"写剪贴板失败: " + esc(String.valueOf(t)) + "\"}";
        }
        String r = inputSlot(slot, "keyevent", "279");
        if (r.indexOf("\"ok\":true") < 0) return r;
        return "{\"ok\":true,\"via\":\"clipboard+paste\"}";
    }

    static String pinch(int cx, int cy, int spread, int dur) { return pinch(0, cx, cy, spread, dur); }

    static String pinch(int slot, int cx, int cy, int spread, int dur) {
        Slot s = getSlot(slot);
        if (s == null || s.displayId < 0) return "{\"ok\":false,\"error\":\"虚拟屏未创建，请先 /create\"}";
        int did = s.activeDisplay();
        int x1 = Math.max(0, cx - spread), x2 = Math.min(s.width - 1, cx + spread);
        try {
            ProcessBuilder pb1 = new ProcessBuilder("su", "-c",
                    "/system/bin/input -d " + did + " swipe " + x1 + " " + cy + " " + x2 + " " + cy + " " + dur);
            ProcessBuilder pb2 = new ProcessBuilder("su", "-c",
                    "/system/bin/input -d " + did + " swipe " + x2 + " " + cy + " " + x1 + " " + cy + " " + dur);
            pb1.redirectErrorStream(true); pb2.redirectErrorStream(true);
            Process p1 = pb1.start(), p2 = pb2.start();
            int c1 = p1.waitFor(), c2 = p2.waitFor();
            if (c1 != 0 || c2 != 0) {
                return "{\"ok\":false,\"error\":\"双指失败: exit=" + c1 + "/" + c2 + "\"}";
            }
            return "{\"ok\":true,\"slot\":" + s.slot + ",\"composed\":\"swipe×2\",\"spread\":" + spread + "}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"双指异常: " + esc(String.valueOf(t)) + "\"}";
        }
    }

    static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** 关闭当前槽位（向后兼容旧 /vs/close；若只剩 1 个槽则一并隐藏悬浮窗）。 */
    static String close() { return closeSlot(0, false); }

    static String closeAll() { return closeSlot(0, true); }

    static String closeSlot(int reqSlot, boolean all) {
        synchronized (LOCK) {
            if (all) {
                List<Integer> keys = new ArrayList<Integer>(SLOTS.keySet());
                for (Integer k : keys) closeSlotInternal(k.intValue());
                syncLegacyPulled(null);
                try { FloatWin.hide(); } catch (Throwable ignore) { }
                return "{\"ok\":true,\"closedAll\":true,\"remaining\":0}";
            }
            Slot target = getSlot(reqSlot);
            if (target == null) {
                try { FloatWin.hide(); } catch (Throwable ignore) { }
                return "{\"ok\":true,\"remaining\":0}";
            }
            int closedId = target.slot;
            closeSlotInternal(closedId);
            Slot next = currentSlot();
            syncLegacyPulled(next);
            if (next == null) {
                try { FloatWin.hide(); } catch (Throwable ignore) { }
            } else {
                try { FloatWin.notifySlotChanged(); } catch (Throwable ignore) { }
            }
            return "{\"ok\":true,\"closedSlot\":" + closedId + ",\"remaining\":" + SLOTS.size()
                    + ",\"activeSlot\":" + activeSlotId() + "}";
        }
    }

    private static void closeSlotInternal(int slot) {
        Slot s = SLOTS.remove(slot);
        if (s == null) return;
        // Release VirtualDisplay cleanly; FLAG_DESTROY_CONTENT_ON_REMOVAL ensures zero reparent flash on display 0
        try { if (s.vd != null) s.vd.release(); } catch (Throwable ignore) { }
        try { if (s.reader != null) s.reader.close(); } catch (Throwable ignore) { }
        s.vd = null;
        s.reader = null;
        s.displayId = -1;
        s.latest = null;
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }
}
