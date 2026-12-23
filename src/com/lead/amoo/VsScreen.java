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
import java.nio.ByteBuffer;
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

    static final class ConflictOutcome {
        final boolean ok;
        final boolean recovered;
        final boolean blocked;
        final long waitedMs;
        final String note;
        final String errorJson;

        ConflictOutcome(boolean ok, boolean recovered, boolean blocked, long waitedMs, String note, String errorJson) {
            this.ok = ok;
            this.recovered = recovered;
            this.blocked = blocked;
            this.waitedMs = waitedMs;
            this.note = note == null ? "" : note;
            this.errorJson = errorJson == null ? "" : errorJson;
        }
    }

    private static final Object CLIPBOARD_LOCK = new Object();
    private static final Object STACK_CACHE_LOCK = new Object();
    private static final long STACK_CACHE_TTL_MS = 600L;
    private static volatile String sStackCacheOutput = null;
    private static volatile long sStackCacheAt = 0L;

    static void invalidateStackCache() {
        synchronized (STACK_CACHE_LOCK) {
            sStackCacheOutput = null;
            sStackCacheAt = 0L;
        }
    }

    private static String cachedStackList() {
        long now = SystemClock.uptimeMillis();
        synchronized (STACK_CACHE_LOCK) {
            if (sStackCacheOutput != null && (now - sStackCacheAt) < STACK_CACHE_TTL_MS) {
                return sStackCacheOutput;
            }
        }
        try {
            SuExec.Result sr = SuExec.run("/system/bin/am stack list", 5000L);
            if (!sr.timedOut && sr.output != null) {
                synchronized (STACK_CACHE_LOCK) {
                    sStackCacheOutput = sr.output;
                    sStackCacheAt = SystemClock.uptimeMillis();
                }
                return sr.output;
            }
        } catch (Throwable ignore) { }
        return null;
    }

    static void markAction(int slot) {
        Slot s = getSlot(slot);
        if (s != null) {
            s.lastActionAt = SystemClock.uptimeMillis();
            s.wantFreshFrame = true;
        }
    }

    static final class Slot {
        final int slot;
        final String name;
        final Object readerLock = new Object();
        volatile boolean closed = false;
        volatile boolean wantFreshFrame = false;
        VirtualDisplay vd;
        ImageReader reader;
        int displayId = -1;
        int width = 0, height = 0, dpi = 0;
        int flagsUsed = 0;
        volatile Bitmap latest;
        volatile long latestAt = 0L;
        volatile long lastActionAt = 0L;
        volatile String lastPkg = "";
        volatile long launchedAt = 0L;
        volatile boolean seenOnVirtual = false;
        volatile boolean pulled = false;
        volatile boolean realTakeover = false;
        volatile boolean migratedToVirtual = false;
        volatile boolean conflictRecovered = false;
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

    static boolean hasAnyRealTakeover() {
        synchronized (LOCK) {
            for (Slot s : SLOTS.values()) {
                if (s.realTakeover || s.pulled) return true;
            }
            return false;
        }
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
                + ",\"realTakeover\":" + s.realTakeover
                + ",\"migratedToVirtual\":" + s.migratedToVirtual
                + ",\"activeDisplay\":" + s.activeDisplay()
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
                o.put("realTakeover", s.realTakeover);
                o.put("migratedToVirtual", s.migratedToVirtual);
                o.put("activeDisplay", s.activeDisplay());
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
        return createSlot(ctx, reqSlot, forceNew, w, h, d, true);
    }

    static String createSlot(Context ctx, int reqSlot, boolean forceNew, int w, int h, int d, boolean updateActive) {
        String retJson = null;
        boolean notifyChanged = false;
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
                if (updateActive) {
                    activeSlot = slot;
                    syncLegacyPulled(existing);
                }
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
                        if (s.closed) return;
                        synchronized (s.readerLock) {
                            if (s.closed || s.reader != r) return;
                            Image img = null;
                            try {
                                img = r.acquireLatestImage();
                                if (img == null) return;
                                long now = SystemClock.uptimeMillis();
                                if (s.latest != null && !s.latest.isRecycled()
                                        && !s.wantFreshFrame && (now - s.latestAt) < 120L) {
                                    // Drain BufferQueue without burning 12.8MB/frame at 60fps
                                    return;
                                }
                                Image.Plane[] planes = img.getPlanes();
                                if (planes == null || planes.length == 0) return;
                                Image.Plane p = planes[0];
                                ByteBuffer buf = p.getBuffer();
                                if (buf == null) return;
                                int w2 = img.getWidth(), h2 = img.getHeight();
                                int pixelStride = p.getPixelStride();
                                int rowStride = p.getRowStride();
                                if (w2 <= 0 || h2 <= 0 || pixelStride <= 0 || rowStride < w2 * pixelStride) return;
                                int rowPadding = rowStride - pixelStride * w2;
                                int strideW = w2 + rowPadding / pixelStride;
                                long needBytes = (long) strideW * (long) h2 * 4L;
                                Bitmap cropped;
                                if (rowPadding == 0 && buf.remaining() >= (long) w2 * (long) h2 * 4L) {
                                    Bitmap bmp = Bitmap.createBitmap(w2, h2, Bitmap.Config.ARGB_8888);
                                    bmp.copyPixelsFromBuffer(buf);
                                    cropped = bmp;
                                } else if (rowPadding > 0 && (rowPadding % pixelStride == 0) && buf.remaining() >= needBytes) {
                                    Bitmap bmp = Bitmap.createBitmap(strideW, h2, Bitmap.Config.ARGB_8888);
                                    bmp.copyPixelsFromBuffer(buf);
                                    cropped = Bitmap.createBitmap(bmp, 0, 0, w2, h2);
                                    bmp.recycle();
                                } else {
                                    int rowBytes = w2 * 4;
                                    byte[] tight = new byte[rowBytes * h2];
                                    byte[] rowBuf = new byte[rowBytes];
                                    int limit = buf.limit();
                                    int basePos = buf.position();
                                    for (int row = 0; row < h2; row++) {
                                        int off = basePos + row * rowStride;
                                        if (off >= limit) break;
                                        int avail = Math.min(rowBytes, limit - off);
                                        buf.position(off);
                                        buf.get(rowBuf, 0, avail);
                                        System.arraycopy(rowBuf, 0, tight, row * rowBytes, avail);
                                    }
                                    Bitmap bmp = Bitmap.createBitmap(w2, h2, Bitmap.Config.ARGB_8888);
                                    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(tight));
                                    cropped = bmp;
                                }
                                // Do NOT recycle previous s.latest here: UI/see() may still hold a ref; let GC collect safely.
                                s.latest = cropped;
                                s.latestAt = now;
                                s.wantFreshFrame = false;
                            } catch (Throwable t) {
                                Log.w(TAG, "frame pump slot=" + s.slot + ": " + t);
                            } finally {
                                if (img != null) {
                                    try { img.close(); } catch (Throwable ignore) { }
                                }
                            }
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
                if (updateActive && (!forceNew || SLOTS.size() == 1 || SLOTS.get(activeSlot) == null)) {
                    activeSlot = slot;
                    syncLegacyPulled(s);
                } else if (SLOTS.size() == 1 || SLOTS.get(activeSlot) == null) {
                    activeSlot = slot;
                    syncLegacyPulled(s);
                }
                notifyChanged = true;
                Log.i(TAG, "created " + s.name + " displayId=" + s.displayId + " flags=0x" + Integer.toHexString(usedFlags));
                retJson = "{\"ok\":true,\"slot\":" + slot + ",\"name\":\"" + esc(s.name)
                        + "\",\"displayId\":" + s.displayId + ",\"width\":" + nw
                        + ",\"height\":" + nh + ",\"dpi\":" + ndpi
                        + ",\"flags\":" + usedFlags + "}";
            } catch (Throwable t) {
                closeSlotInternal(slot);
                return "{\"ok\":false,\"error\":\"建屏失败: " + esc(String.valueOf(t)) + "\"}";
            }
        }
        // IMPORTANT: never call VsService/FloatWin while holding VsScreen.LOCK (prevents AB-BA deadlock with ACTIVITY_LOCK)!
        if (notifyChanged) {
            try { FloatWin.notifySlotChanged(); } catch (Throwable ignore) { }
            try { VsService.ensureActiveForeground(ctx); } catch (Throwable ignore) { }
        }
        return retJson;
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

            // 1. 强防抢占前置检查：若用户当前正在真屏(display 0)使用该应用，严禁执行 am start 强抢！
            //    改为礼让等待用户操作完按主页键/切换应用；若持续占用超时则安全中断。
            ConflictOutcome pre = resolveVirtualConflictForPkg(ctx, s, cleanPkg, 25000);
            if (pre.blocked) {
                return pre.errorJson;
            }

            // 2. 若刚刚已由冲突礼让恢复迁入当前虚拟屏，或该应用原本就已在当前虚拟屏运行，直接复用，绝不重复 am start！
            String[] locAfterPre = findTaskDisplay(cleanPkg);
            if (locAfterPre != null && String.valueOf(s.displayId).equals(locAfterPre[1])) {
                s.lastPkg = cleanPkg;
                s.launchedAt = SystemClock.uptimeMillis();
                s.seenOnVirtual = true;
                return "{\"ok\":true,\"slot\":" + s.slot + ",\"package\":\"" + esc(cleanPkg)
                        + "\",\"component\":\"" + esc(comp) + "\",\"displayId\":" + s.displayId
                        + ",\"alreadyOnVirtual\":true"
                        + (pre.recovered ? (",\"conflictRecovered\":true,\"conflictWaitedMs\":" + pre.waitedMs
                        + ",\"conflictNote\":\"" + esc(pre.note) + "\"") : "") + "}";
            }

            // 3. 若任务仍在后台 display 0（visible=false），优先用 move-stack 无感迁入虚拟屏，不打扰主屏！
            if (locAfterPre != null && "0".equals(locAfterPre[1]) && !"1".equals(locAfterPre[2])) {
                SuExec.run("/system/bin/am display move-stack " + locAfterPre[0] + " " + s.displayId, 5000L);
                invalidateStackCache();
                try { Thread.sleep(350L); } catch (InterruptedException ignore) { }
                String[] verifyLoc = findTaskDisplay(cleanPkg);
                if (verifyLoc != null && String.valueOf(s.displayId).equals(verifyLoc[1])) {
                    s.lastPkg = cleanPkg;
                    s.launchedAt = SystemClock.uptimeMillis();
                    s.lastActionAt = s.launchedAt;
                    s.seenOnVirtual = true;
                    s.wantFreshFrame = true;
                    return "{\"ok\":true,\"slot\":" + s.slot + ",\"package\":\"" + esc(cleanPkg)
                            + "\",\"component\":\"" + esc(comp) + "\",\"displayId\":" + s.displayId
                            + ",\"movedFromBackground\":true"
                            + (pre.recovered ? (",\"conflictRecovered\":true,\"conflictWaitedMs\":" + pre.waitedMs
                            + ",\"conflictNote\":\"" + esc(pre.note) + "\"") : "") + "}";
                }
            }

            // 4. 冷启动到目标虚拟屏（此时已确认用户不在物理真屏使用该应用）
            String cmd = "/system/bin/am start --display " + s.displayId + " -n " + comp;
            SuExec.Result sr = SuExec.run(cmd, 12000L);
            invalidateStackCache();
            if (sr.timedOut || sr.code != 0 || sr.output.indexOf("Error") >= 0) {
                return "{\"ok\":false,\"error\":\"启动失败: " + esc(sr.timedOut ? "timeout" : sr.output.trim()) + "\"}";
            }
            s.lastPkg = cleanPkg;
            s.launchedAt = SystemClock.uptimeMillis();
            s.lastActionAt = s.launchedAt;
            s.seenOnVirtual = false;
            s.conflictRecovered = pre.recovered;

            // 短暂确认应用已落到目标虚拟屏；一旦确认立刻退出，若中途被用户在真屏打开则绝不强抢！
            for (int ei = 0; ei < 4; ei++) {
                try { Thread.sleep(250L); } catch (InterruptedException ignore) { }
                String[] locNow = findTaskDisplay(cleanPkg);
                if (locNow != null && String.valueOf(s.displayId).equals(locNow[1])) {
                    s.seenOnVirtual = true;
                    break;
                }
                if (locNow != null && "0".equals(locNow[1]) && "1".equals(locNow[2])) {
                    // 用户在启动瞬间于真屏打开了该应用，绝不强抢！
                    Log.i(TAG, "launch observed user foreground on display 0 for " + cleanPkg + ", aborting settle move");
                    break;
                }
            }
            return "{\"ok\":true,\"slot\":" + s.slot + ",\"package\":\"" + esc(cleanPkg)
                    + "\",\"component\":\"" + esc(comp) + "\",\"displayId\":" + s.displayId
                    + (pre.recovered ? (",\"conflictRecovered\":true,\"conflictWaitedMs\":" + pre.waitedMs
                    + ",\"conflictNote\":\"" + esc(pre.note) + "\"") : "") + "}";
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

    /** 查询指定包名的 RootTask 所在位置：[rootTaskId, displayIdStr, visible("1"/"0")]；未运行返回 null。 */
    static String[] findTaskDisplay(String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return null;
        String clean = pkg.trim();
        try {
            String stackOut = cachedStackList();
            if (stackOut == null) return null;
            String root = null, disp = null;
            String[] fallbackMatch = null;
            for (String line : stackOut.split("\n")) {
                if (line.startsWith("RootTask id=")) {
                    root = between(line, "RootTask id=", " ");
                    disp = between(line, "displayId=", " ");
                    continue;
                }
                if (root != null && line.contains("taskId=")
                        && (line.contains(" " + clean + "/") || line.contains("ComponentInfo{" + clean + "/"))) {
                    String vis = line.contains("visible=true") ? "1" : "0";
                    String[] hit = new String[]{root.trim(), disp == null ? "-1" : disp.trim(), vis};
                    // 优先返回 display 0 上可见任务（防多任务/分屏遗漏用户前台）
                    if ("0".equals(hit[1]) && "1".equals(vis)) return hit;
                    if (fallbackMatch == null) fallbackMatch = hit;
                }
            }
            return fallbackMatch;
        } catch (Throwable ignore) { }
        return null;
    }

    /**
     * 虚拟屏与物理真屏同名应用冲突自动调度器：
     * 1. 若用户在真屏(display 0)打开了同一应用并可见/在前台 -> 绝不强抢，挂起悬浮提示并礼让等待（最多 maxWaitMs）；
     * 2. 一旦用户按主页键或切去其他全屏应用（连续两次轮询确认稳定离开）-> 立刻无感迁回原虚拟屏并标记 conflictRecovered=true；
     * 3. 若超过 maxWaitMs 用户仍在真屏使用 -> 安全礼让中断本次操作，返回结构化 conflict JSON。
     */
    static ConflictOutcome resolveVirtualConflict(Context ctx, int slot, int maxWaitMs) {
        Slot s = getSlot(slot);
        if (s == null || s.displayId < 0 || s.pulled || s.realTakeover) {
            return new ConflictOutcome(true, false, false, 0L, "", "");
        }
        return resolveVirtualConflictForPkg(ctx, s, s.lastPkg, maxWaitMs);
    }

    static ConflictOutcome resolveVirtualConflictForPkg(Context ctx, Slot s, String targetPkg, int maxWaitMs) {
        if (s == null || s.displayId < 0 || s.pulled || s.realTakeover) {
            return new ConflictOutcome(true, false, false, 0L, "", "");
        }
        if (targetPkg == null || targetPkg.trim().isEmpty()) {
            return new ConflictOutcome(true, false, false, 0L, "", "");
        }
        String pkg = targetPkg.trim();
        String[] loc = findTaskDisplay(pkg);
        if (loc == null) {
            return new ConflictOutcome(true, false, false, 0L, "", "");
        }
        int taskDisp = -1;
        try { taskDisp = Integer.parseInt(loc[1]); } catch (Throwable ignore) { }
        boolean taskVis = "1".equals(loc[2]);
        String top0 = topResumedPkgOnDisplay0();
        int state = RealScreenPolicy.evaluateVirtualConflict(s.pulled, s.realTakeover, pkg, taskDisp, taskVis, top0);
        if (state == RealScreenPolicy.CONFLICT_NONE) {
            return new ConflictOutcome(true, false, false, 0L, "", "");
        }

        if (state == RealScreenPolicy.CONFLICT_USER_LEFT_RECLAIM) {
            try { SuExec.run("/system/bin/am display move-stack " + loc[0] + " " + s.displayId, 5000L); invalidateStackCache(); } catch (Throwable ignore) { }
            s.seenOnVirtual = true;
            s.conflictRecovered = true;
            s.lastActionAt = SystemClock.uptimeMillis();
            s.wantFreshFrame = true;
            try { Thread.sleep(450L); } catch (InterruptedException ignore) { }
            String note = "检测到 " + pkg + " 此前在真屏且用户已离开/回到主页，已自动迁回虚拟屏(slot=" + s.slot + ")继续；页面可能已变化，请先确认界面";
            Log.i(TAG, "conflict auto-reclaimed immediately slot=" + s.slot + " pkg=" + pkg + " -> displayId=" + s.displayId);
            try {
                AuditStore.recordAction(ctx, "virtual_conflict", "", "", "conflict_reclaim",
                        "{\"slot\":" + s.slot + ",\"pkg\":\"" + esc(pkg) + "\"}", "", "", true, 0, 0L, note);
            } catch (Throwable ignore) { }
            return new ConflictOutcome(true, true, false, 0L, note, "");
        }

        // CONFLICT_USER_ACTIVE: 礼让等待用户操作结束（例如给文件传输助手发完 123 后按主页键），绝不强抢用户前台！
        long t0 = SystemClock.uptimeMillis();
        int waitCap = Math.max(2000, Math.min(maxWaitMs > 0 ? maxWaitMs : 25000, 60000));
        int leftConfirmStreak = 0;
        Log.i(TAG, "conflict detected: user active on display 0 in " + pkg + " (vis=" + taskVis + " top0=" + top0 + "), yielding slot=" + s.slot + " up to " + waitCap + "ms");
        try {
            if (ctx != null) {
                FloatWin.setAttention(ctx, "conflict", "真屏占用暂停",
                        "您正在使用当前应用，返回主页后自动继续后台任务", false, null, null);
            }
        } catch (Throwable ignore) { }
        try {
            while (SystemClock.uptimeMillis() - t0 < waitCap) {
                if (s.closed) {
                    return new ConflictOutcome(false, false, true, SystemClock.uptimeMillis() - t0,
                            "虚拟屏已关闭", "{\"ok\":false,\"conflict\":true,\"error\":\"虚拟屏已关闭\"}");
                }
                try { Thread.sleep(450L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                String[] curLoc = findTaskDisplay(pkg);
                if (curLoc == null) {
                    return new ConflictOutcome(true, false, false, SystemClock.uptimeMillis() - t0, "", "");
                }
                int curDisp = -1;
                try { curDisp = Integer.parseInt(curLoc[1]); } catch (Throwable ignore) { }
                boolean curVis = "1".equals(curLoc[2]);
                String curTop0 = topResumedPkgOnDisplay0();
                int st = RealScreenPolicy.evaluateVirtualConflict(s.pulled, s.realTakeover, pkg, curDisp, curVis, curTop0);
                if (st == RealScreenPolicy.CONFLICT_NONE) {
                    return new ConflictOutcome(true, false, false, SystemClock.uptimeMillis() - t0, "", "");
                }
                if (st == RealScreenPolicy.CONFLICT_USER_LEFT_RECLAIM) {
                    leftConfirmStreak++;
                    if (leftConfirmStreak < 2) continue; // 连续 2 次确认（~900ms）防应用内切页瞬间误回收
                    long waited = SystemClock.uptimeMillis() - t0;
                    try { SuExec.run("/system/bin/am display move-stack " + curLoc[0] + " " + s.displayId, 5000L); invalidateStackCache(); } catch (Throwable ignore) { }
                    s.seenOnVirtual = true;
                    s.conflictRecovered = true;
                    s.lastActionAt = SystemClock.uptimeMillis();
                    s.wantFreshFrame = true;
                    try { Thread.sleep(450L); } catch (InterruptedException ignore) { }
                    String note = "检测到您此前在真屏使用了 " + pkg + "，礼让等待 " + String.format(java.util.Locale.US, "%.1fs", waited / 1000.0)
                            + " 待您返回主页后已自动迁回虚拟屏(slot=" + s.slot + ")继续；页面可能已变化，请重新查看屏幕后再操作";
                    Log.i(TAG, "conflict yielded " + waited + "ms then auto-reclaimed slot=" + s.slot + " pkg=" + pkg);
                    try {
                        AuditStore.recordAction(ctx, "virtual_conflict", "", "", "conflict_yield_recover",
                                "{\"slot\":" + s.slot + ",\"pkg\":\"" + esc(pkg) + "\"}", "", "", true, 0, waited, note);
                    } catch (Throwable ignore) { }
                    return new ConflictOutcome(true, true, false, waited, note, "");
                } else {
                    leftConfirmStreak = 0;
                }
            }
            long waited = SystemClock.uptimeMillis() - t0;
            String errMsg = "检测到您正在真屏持续使用 " + pkg + "，已礼让等待 " + (waited / 1000)
                    + "s 并安全中断本次后台操作以免打断您；请勿重复调用 vs_open 抢占，待用户按主页键离开后再继续";
            String errJson = "{\"ok\":false,\"conflict\":true,\"conflict_state\":\"user_active_on_real\""
                    + ",\"slot\":" + s.slot + ",\"package\":\"" + esc(pkg) + "\",\"waitedMs\":" + waited
                    + ",\"error\":\"" + esc(errMsg) + "\"}";
            Log.w(TAG, "conflict yield timeout slot=" + s.slot + " pkg=" + pkg + " waited=" + waited + "ms");
            try {
                AuditStore.recordAction(ctx, "virtual_conflict", "", "", "conflict_yield_interrupt",
                        "{\"slot\":" + s.slot + ",\"pkg\":\"" + esc(pkg) + "\"}", "", "", false, 1, waited, errMsg);
            } catch (Throwable ignore) { }
            return new ConflictOutcome(false, false, true, waited, errMsg, errJson);
        } finally {
            try { FloatWin.clearAttention(); } catch (Throwable ignore) { }
        }
    }

    static void ensureOnVirtual() { ensureOnVirtual(0); }

    /** 仅在目标应用处于 display 0 不可见后台且从未在虚拟屏出现时迁回；严禁任何时候强抢用户在真屏可见/使用的前台应用！ */
    static void ensureOnVirtual(int slot) {
        Slot s = getSlot(slot);
        if (s == null || s.displayId < 0 || s.pulled || s.realTakeover || s.lastPkg == null || s.lastPkg.isEmpty()) return;
        try {
            String[] loc = findTaskDisplay(s.lastPkg);
            if (loc == null || !"0".equals(loc[1])) return;
            boolean vis = "1".equals(loc[2]);
            String top0 = topResumedPkgOnDisplay0();
            if (RealScreenPolicy.shouldSuppressAutoYank(s.seenOnVirtual, vis, s.lastPkg, top0)) {
                return;
            }
            SuExec.run("/system/bin/am display move-stack " + loc[0] + " " + s.displayId, 4000L);
            invalidateStackCache();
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
        return RealScreenPolicy.isProtectedSystemPkg(lineOrPkg);
    }

    /** 将虚拟屏上的目标任务拉回物理主屏（displayId=0）交给用户亲自查看与操作；releaseSlot=true 时自动释放空虚屏并保留应用在前台。 */
    static String pullToReal(Context ctx, int reqSlot, boolean releaseSlot) {
        Slot s = getSlot(reqSlot);
        if (s == null || s.displayId < 0) {
            return "{\"ok\":false,\"error\":\"当前没有运行中的虚拟屏任务可拉到主屏幕\"}";
        }
        int fromDid = s.displayId;
        int slotNo = s.slot;
        String pkg = s.lastPkg == null ? "" : s.lastPkg;
        String mv = moveTask(fromDid, 0);
        boolean movedOk = mv != null && mv.contains("\"ok\":true");
        if (!movedOk) {
            return mv == null ? "{\"ok\":false,\"error\":\"拉到主屏幕失败\"}" : mv;
        }
        // Parse moved pkg if moveTask discovered a different top package on that display
        try {
            JSONObject mo = new JSONObject(mv);
            String mp = mo.optString("pkg", "").trim();
            if (!mp.isEmpty()) pkg = mp;
        } catch (Throwable ignore) { }
        // Briefly verify task landed on display 0 before releasing the virtual display
        boolean onReal = false;
        for (int i = 0; i < 4; i++) {
            try { Thread.sleep(160L); } catch (InterruptedException ignore) { }
            invalidateStackCache();
            if (!pkg.isEmpty()) {
                String[] loc = findTaskDisplay(pkg);
                if (loc != null && "0".equals(loc[1])) { onReal = true; break; }
            } else {
                onReal = true;
                break;
            }
        }
        if (releaseSlot && onReal) {
            // Release empty virtual display WITHOUT force-stopping the app so it stays open for the user on display 0
            try { closeSlot(ctx, slotNo, false, Boolean.FALSE); } catch (Throwable ignore) { }
        }
        try {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("slot", slotNo);
            out.put("fromDisplayId", fromDid);
            out.put("displayId", 0);
            out.put("package", pkg);
            out.put("onRealScreen", onReal);
            out.put("slotReleased", releaseSlot && onReal);
            out.put("note", "已将该页面拉到手机主屏幕（displayId=0），用户现在可直接查看与操作");
            return out.toString();
        } catch (Throwable t) {
            return mv;
        }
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
            String stackOut = cachedStackList();
            String root = null, disp = null;
            String chosenRoot = null, chosenLine = null;
            if (stackOut != null) {
                for (String line : stackOut.split("\n")) {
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
            }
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
            String stackOut = cachedStackList();
            if (stackOut == null) return out;
            int disp = -1;
            for (String line : stackOut.split("\n")) {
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
        } catch (Throwable ignore) { }
        return out;
    }

    static List<String> tasksOnDisplay(int targetDisp) {
        List<String> out = new ArrayList<String>();
        if (targetDisp < 0) return out;
        try {
            String stackOut = cachedStackList();
            if (stackOut == null) return out;
            String disp = null;
            for (String line : stackOut.split("\n")) {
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
        } catch (Throwable ignore) { }
        return out;
    }

    static String moveTaskByPkg(String pkg, int toDisp) {
        if (pkg == null || pkg.isEmpty()) return "{\"ok\":false,\"error\":\"缺少 pkg\"}";
        try {
            String stackOut = cachedStackList();
            String root = null, disp = null, chosen = null; int fromDisp = -1;
            if (stackOut != null) {
                for (String line : stackOut.split("\n")) {
                    if (line.startsWith("RootTask id=")) {
                        root = between(line, "RootTask id=", " "); disp = between(line, "displayId=", " ");
                    } else if (root != null && line.contains("taskId=") && line.contains(" " + pkg + "/")) {
                        chosen = root;
                        try { fromDisp = Integer.parseInt(disp.trim()); } catch (Throwable ignore) { }
                        break;
                    }
                }
            }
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
        SuExec.run("/system/bin/am display move-stack " + chosenRoot + " " + toDisp, 6000L);
        invalidateStackCache();

        Slot sFrom = getSlotByDisplayId(fromDisp);
        Slot sTo = getSlotByDisplayId(toDisp);
        if (toDisp == 0 && sFrom != null) {
            sFrom.pulled = true; sFrom.pulledAt = SystemClock.uptimeMillis(); sFrom.pulledRoot = chosenRoot; sFrom.pulledPkg = pkg;
            if (sFrom.slot == activeSlot) syncLegacyPulled(sFrom);
        } else if (sTo != null) {
            sTo.pulled = false; sTo.pulledAt = 0L; sTo.pulledRoot = null; sTo.pulledPkg = null;
            if (sTo.realTakeover) sTo.migratedToVirtual = true;
            if (sTo.slot == activeSlot) syncLegacyPulled(sTo);
        }
        return "{\"ok\":true,\"root\":" + chosenRoot + ",\"pkg\":\"" + esc(pkg)
                + "\",\"from\":" + fromDisp + ",\"to\":" + toDisp + "}";
    }

    static boolean isTransientOverlayOrIme(String pkg) {
        return RealScreenPolicy.isTransientOverlayOrIme(pkg);
    }

    static boolean shouldMigrateRealSlotToVirtual(boolean isPulled, boolean isRealTakeover,
                                                  String targetPkg, String topDisplay0Pkg,
                                                  long elapsedSinceAttachMs) {
        return RealScreenPolicy.shouldMigrateToVirtual(isPulled, isRealTakeover, targetPkg, topDisplay0Pkg, elapsedSinceAttachMs);
    }

    /** 解析 displayId=0 当前最顶层的可见 resumed 包名（优先 visible=true，避免误把后台不可见任务当成前台）。 */
    static String topResumedPkgOnDisplay0() {
        try {
            String stackOut = cachedStackList();
            if (stackOut == null) return null;
            String disp = null;
            String firstAny = null;
            for (String line : stackOut.split("\n")) {
                if (line.startsWith("RootTask id=")) { disp = between(line, "displayId=", " "); continue; }
                if ("0".equals(disp) && line.contains("topActivity=")) {
                    String pkg = extractTopPkg(line);
                    if (pkg == null || pkg.isEmpty()) continue;
                    if (line.contains("visible=true")) return pkg;
                    if (firstAny == null) firstAny = pkg;
                }
            }
            return firstAny;
        } catch (Throwable ignore) { }
        return null;
    }

    private static String extractTopPkg(String line) {
        int k = line.indexOf("topActivity=ComponentInfo{");
        if (k >= 0) {
            String t = line.substring(k + "topActivity=ComponentInfo{".length());
            int j = t.indexOf('/');
            if (j > 0) return t.substring(0, j).trim();
        }
        int i = line.indexOf(": ");
        if (i > 0) {
            String tail = line.substring(i + 2);
            int j = tail.indexOf('/');
            if (j > 0) return tail.substring(0, j).trim();
        }
        return null;
    }

    /** 在 displayId=0 上查找指定包（或最顶层非系统用户应用）的 [rootTaskId, pkg]。 */
    static String[] findDisplay0Task(String preferPkg) {
        try {
            String stackOut = cachedStackList();
            if (stackOut == null) return null;
            String root = null, disp = null;
            String firstUserRoot = null, firstUserPkg = null;
            for (String line : stackOut.split("\n")) {
                if (line.startsWith("RootTask id=")) {
                    root = between(line, "RootTask id=", " ");
                    disp = between(line, "displayId=", " ");
                    continue;
                }
                if (root != null && "0".equals(disp) && line.contains("taskId=")) {
                    String pkg = extractTopPkg(line);
                    if (pkg == null || pkg.isEmpty()) continue;
                    if (preferPkg != null && !preferPkg.isEmpty() && pkg.equals(preferPkg)) {
                        return new String[]{root, pkg};
                    }
                    if (firstUserRoot == null && !isProtectedSystemPkg(pkg) && !isTransientOverlayOrIme(pkg)) {
                        firstUserRoot = root;
                        firstUserPkg = pkg;
                    }
                }
            }
            if (firstUserRoot != null) return new String[]{firstUserRoot, firstUserPkg};
        } catch (Throwable ignore) { }
        return null;
    }

    /**
     * 接管真实主屏（displayId=0）进行点击/填表操作，同时在后台预建一个备用虚拟屏槽位。
     * 一旦用户在任务中途切回桌面或打开其他应用，该目标应用将自动无缝迁入备用虚拟屏继续执行！
     */
    static String attachRealScreen(Context ctx, int reqSlot, String appOrPkg) {
        try {
            String resolvedPkg = null;
            if (appOrPkg != null && !appOrPkg.trim().isEmpty()) {
                resolvedPkg = resolvePackageByLabelOrName(ctx, appOrPkg.trim());
                if (resolvedPkg == null) {
                    return "{\"ok\":false,\"error\":\"找不到目标应用: " + esc(appOrPkg) + "\"}";
                }
                Intent it = ctx.getPackageManager().getLaunchIntentForPackage(resolvedPkg);
                if (it != null && it.getComponent() != null) {
                    String comp = it.getComponent().flattenToShortString();
                    SuExec.run("/system/bin/am start --display 0 -a android.intent.action.MAIN "
                            + "-c android.intent.category.LAUNCHER -n " + comp, 10000L);
                    invalidateStackCache();
                    try { Thread.sleep(650L); } catch (InterruptedException ignore) { }
                }
            }

            String[] found = findDisplay0Task(resolvedPkg);
            if (found == null) {
                return "{\"ok\":false,\"error\":\"真屏未找到可接管的应用窗口，请先打开目标页面或传入 app 参数\"}";
            }
            String rootId = found[0];
            String targetPkg = found[1];

            // If Amoo chat/launcher is currently sitting on top of the user's form app, bring the target app forward on display 0!
            String topNow = topResumedPkgOnDisplay0();
            if (topNow != null && !topNow.equals(targetPkg) && isProtectedSystemPkg(topNow)) {
                Intent it = ctx.getPackageManager().getLaunchIntentForPackage(targetPkg);
                if (it != null && it.getComponent() != null) {
                    SuExec.run("/system/bin/am start --display 0 -a android.intent.action.MAIN "
                            + "-c android.intent.category.LAUNCHER -n " + it.getComponent().flattenToShortString(), 8000L);
                    try { Thread.sleep(550L); } catch (InterruptedException ignore) { }
                    String[] refreshed = findDisplay0Task(targetPkg);
                    if (refreshed != null) rootId = refreshed[0];
                }
            }

            // Pre-create standby virtual display slot so background-to-virtual migration is instant & flicker-free
            String created = createSlot(ctx, reqSlot, false, 0, 0, 0);
            int effSlot = reqSlot;
            try { effSlot = new JSONObject(created).optInt("slot", activeSlotId()); } catch (Throwable ignore) { }
            Slot s = getSlot(effSlot);
            if (s == null || s.displayId < 0) {
                return "{\"ok\":false,\"error\":\"预建备用虚拟屏失败: " + esc(created) + "\"}";
            }
            synchronized (LOCK) {
                s.pulled = true;
                s.realTakeover = true;
                s.migratedToVirtual = false;
                s.pulledAt = SystemClock.uptimeMillis();
                s.pulledRoot = rootId;
                s.pulledPkg = targetPkg;
                s.lastPkg = targetPkg;
                activeSlot = s.slot;
                syncLegacyPulled(s);
            }
            try {
                FloatWin.show(ctx);
                FloatWin.notifySlotChanged();
            } catch (Throwable ignore) { }

            Log.i(TAG, "attachRealScreen slot=" + s.slot + " pkg=" + targetPkg + " root=" + rootId + " standbyVd=" + s.displayId);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("mode", "real_screen");
            out.put("slot", s.slot);
            out.put("displayId", 0);
            out.put("standbyVirtualDisplayId", s.displayId);
            out.put("package", targetPkg);
            out.put("rootTaskId", rootId);
            out.put("note", "已接管真实屏幕（displayId=0）操作；若任务途中您切去其他应用或桌面，目标应用将自动转入虚拟屏继续执行");
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"真屏接管失败: " + esc(String.valueOf(t)) + "\"}";
        }
    }

    private static String resolvePackageByLabelOrName(Context ctx, String labelOrPkg) {
        if (labelOrPkg == null || labelOrPkg.isEmpty()) return null;
        if (labelOrPkg.indexOf('.') > 0 && ctx.getPackageManager().getLaunchIntentForPackage(labelOrPkg) != null) {
            return labelOrPkg;
        }
        String want = labelOrPkg.toLowerCase(java.util.Locale.US);
        List<android.content.pm.ResolveInfo> ris = ctx.getPackageManager().queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        if (ris != null) {
            for (int pass = 0; pass < 3; pass++) {
                for (android.content.pm.ResolveInfo ri : ris) {
                    if (ri.activityInfo == null) continue;
                    CharSequence n = ri.loadLabel(ctx.getPackageManager());
                    String lab = n == null ? "" : n.toString();
                    String pn = ri.activityInfo.packageName.toLowerCase(java.util.Locale.US);
                    boolean hit = (pass == 0) ? lab.equals(labelOrPkg)
                            : (pass == 1 ? lab.contains(labelOrPkg)
                            : (pn.endsWith("." + want) || pn.contains("." + want + ".")));
                    if (hit) return ri.activityInfo.packageName;
                }
            }
        }
        return null;
    }

    /**
     * 在执行真屏动作前即时检查目标应用是否已被用户切到后台；若是则立刻搬入备用虚拟屏，
     * 绝不误操作用户新切出的前台应用！
     */
    static boolean ensureSlotDisplaySynced(int slot) {
        Slot s = getSlot(slot);
        if (s == null || !s.pulled || s.displayId < 0 || s.pulledPkg == null) return false;
        String top = topResumedPkgOnDisplay0();
        long elapsed = SystemClock.uptimeMillis() - s.pulledAt;
        if (!shouldMigrateRealSlotToVirtual(s.pulled, s.realTakeover, s.pulledPkg, top, elapsed)) {
            return false;
        }
        return migratePulledSlotToVirtual(s, top);
    }

    private static boolean migratePulledSlotToVirtual(Slot s, String newTopPkg) {
        try {
            String targetPkg = s.pulledPkg;
            String rootToMove = s.pulledRoot;
            String[] refreshed = findDisplay0Task(targetPkg);
            if (refreshed != null && refreshed[0] != null && !refreshed[0].isEmpty()) {
                rootToMove = refreshed[0];
            }
            if (rootToMove == null || rootToMove.isEmpty()) return false;
            SuExec.run("/system/bin/am display move-stack " + rootToMove + " " + s.displayId, 5000L);
            invalidateStackCache();
            synchronized (LOCK) {
                s.pulled = false;
                s.migratedToVirtual = true;
                s.pulledAt = 0L;
                s.pulledRoot = null;
                s.pulledPkg = null;
                if (s.slot == activeSlot) syncLegacyPulled(s);
            }
            try { FloatWin.notifySlotChanged(); } catch (Throwable ignore) { }
            Log.i(TAG, "auto-migrated background app " + targetPkg + " (root=" + rootToMove
                    + ") -> virtual displayId=" + s.displayId + " (foreground switched to " + newTopPkg + ")");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "migratePulledSlotToVirtual err: " + t);
            return false;
        }
    }

    /** 看门狗：拉真屏或真屏接管后，一旦用户切去其他应用/桌面，立刻把原目标应用搬入备用虚拟屏继续运行。 */
    static boolean watchdog() {
        List<Slot> pulledSlots = new ArrayList<Slot>();
        synchronized (LOCK) {
            for (Slot s : SLOTS.values()) {
                if (s.pulled && s.displayId >= 0) pulledSlots.add(s);
            }
        }
        if (pulledSlots.isEmpty()) return false;
        try {
            String top = topResumedPkgOnDisplay0();
            boolean moved = false;
            long now = SystemClock.uptimeMillis();
            for (Slot s : pulledSlots) {
                if (shouldMigrateRealSlotToVirtual(s.pulled, s.realTakeover, s.pulledPkg, top, now - s.pulledAt)) {
                    if (migratePulledSlotToVirtual(s, top)) moved = true;
                }
            }
            return moved;
        } catch (Throwable ignore) { }
        return false;
    }

    static String see(Context ctx) { return see(ctx, 0); }

    private static File ensureVscreenTmpDir(Context ctx) {
        // Prefer app-private cache (never world-readable / media-scanned); fallback to /tmp/vscreen only if cache unusable.
        try {
            File fallback = new File(ctx.getCacheDir(), "vscreen");
            if ((fallback.isDirectory() || fallback.mkdirs()) && fallback.canWrite()) return fallback;
        } catch (Throwable ignore) { }
        try {
            File ext = new File(KbStore.TMP_DIR, "vscreen");
            if ((ext.isDirectory() || ext.mkdirs()) && ext.canWrite()) {
                try { new File(ext, ".nomedia").createNewFile(); } catch (Throwable ignore) { }
                return ext;
            }
        } catch (Throwable ignore) { }
        File fallback = new File(ctx.getCacheDir(), "vscreen");
        if (!fallback.exists()) fallback.mkdirs();
        return fallback;
    }

    static String see(Context ctx, int slot) {
        Slot s = getSlot(slot);
        if (s == null || s.displayId < 0) return "{\"ok\":false,\"error\":\"虚拟屏未创建，请先 /create 或 vs_attach_real\"}";
        boolean migratedNow = ensureSlotDisplaySynced(s.slot);
        ConflictOutcome co = resolveVirtualConflict(ctx, s.slot, 25000);
        if (co.blocked) return co.errorJson;
        if (s.pulled) {
            try {
                File dir = ensureVscreenTmpDir(ctx);
                pruneVscreenCache(dir, 20);
                File f = new File(dir, "main-" + SystemClock.uptimeMillis() + ".png");
                SuExec.run("/system/bin/screencap -p " + SuExec.shQuote(f.getAbsolutePath())
                        + " && chmod 600 " + SuExec.shQuote(f.getAbsolutePath()), 8000L);
                return "{\"ok\":true,\"slot\":" + s.slot + ",\"path\":\"" + esc(f.getAbsolutePath()) + "\",\"displayId\":0"
                        + ",\"mode\":\"real_screen\""
                        + ",\"screenW\":" + (s.width > 0 ? s.width : 1200) + ",\"screenH\":" + (s.height > 0 ? s.height : 2670)
                        + ",\"imageW\":" + (s.width > 0 ? s.width : 1200) + ",\"imageH\":" + (s.height > 0 ? s.height : 2670)
                        + ",\"scaleX\":1,\"scaleY\":1}";
            } catch (Throwable ignore) { }
        }
        if (migratedNow || co.recovered) {
            try { Thread.sleep(250L); } catch (InterruptedException ignore) { }
        }
        // True event-driven fresh-frame wait: if an action just ran, wait briefly for a frame newer than lastActionAt
        s.wantFreshFrame = true;
        long actionTs = s.lastActionAt;
        long startWait = SystemClock.uptimeMillis();
        long nullDeadline = startWait + 3000L;
        while ((s.latest == null || s.latest.isRecycled()) && SystemClock.uptimeMillis() < nullDeadline) {
            try { Thread.sleep(40L); } catch (InterruptedException ignored) { }
        }
        if (actionTs > 0L && s.latestAt <= actionTs && (startWait - actionTs) < 1200L) {
            long freshDeadline = Math.min(actionTs + 1100L, startWait + 900L);
            while (s.latestAt <= actionTs && SystemClock.uptimeMillis() < freshDeadline) {
                try { Thread.sleep(35L); } catch (InterruptedException ignored) { }
            }
        }
        Bitmap bmp = s.latest;
        if (bmp == null || bmp.isRecycled()) return "{\"ok\":false,\"error\":\"暂无画面\",\"slot\":" + s.slot + ",\"displayId\":" + s.displayId + "}";
        try {
            File dir = ensureVscreenTmpDir(ctx);
            pruneVscreenCache(dir, 48);
            // Write JPEG q82 directly (~40-60ms vs ~250-350ms for lossless full-res PNG)
            File f = new File(dir, "vs-s" + s.slot + "-" + SystemClock.uptimeMillis() + ".jpg");
            FileOutputStream fos = new FileOutputStream(f);
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, fos);
            fos.close();
            boolean blank = isLikelyBlankFrame(bmp);
            return "{\"ok\":true,\"slot\":" + s.slot + ",\"path\":\"" + esc(f.getAbsolutePath())
                    + "\",\"displayId\":" + s.displayId
                    + (co.recovered ? (",\"conflictRecovered\":true,\"conflictWaitedMs\":" + co.waitedMs
                    + ",\"conflictNote\":\"" + esc(co.note) + "\"") : "")
                    + ",\"blankFrame\":" + blank
                    + ",\"screenW\":" + bmp.getWidth() + ",\"screenH\":" + bmp.getHeight()
                    + ",\"imageW\":" + bmp.getWidth() + ",\"imageH\":" + bmp.getHeight()
                    + ",\"scaleX\":1,\"scaleY\":1}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"截图失败: " + esc(String.valueOf(t)) + "\"}";
        }
    }

    private static void pruneVscreenCache(File dir, int keepMax) {
        try {
            File[] files = dir.listFiles();
            if (files == null || files.length <= keepMax) return;
            java.util.Arrays.sort(files, new java.util.Comparator<File>() {
                @Override public int compare(File a, File b) {
                    return Long.compare(b.lastModified(), a.lastModified());
                }
            });
            for (int i = keepMax; i < files.length; i++) {
                try { files[i].delete(); } catch (Throwable ignore) { }
            }
        } catch (Throwable ignore) { }
    }

    static boolean isLikelyBlankGrid(int[] samples, int refColor) {
        return RealScreenPolicy.isLikelyBlankGrid(samples, refColor);
    }

    private static boolean isLikelyBlankFrame(Bitmap bmp) {
        try {
            if (bmp == null || bmp.isRecycled()) return true;
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w < 16 || h < 16) return true;
            // Sample dense 12x18 grid (focusing on real UI density including upper WebView bars)
            int cols = 12, rows = 18;
            int[] samples = new int[cols * rows];
            int idx = 0;
            int first = bmp.getPixel(w / 2, h / 2);
            for (int yi = 1; yi <= rows; yi++) {
                int y = (h * yi) / (rows + 1);
                for (int xi = 1; xi <= cols; xi++) {
                    int x = (w * xi) / (cols + 1);
                    samples[idx++] = bmp.getPixel(x, y);
                }
            }
            return isLikelyBlankGrid(samples, first);
        } catch (Throwable ignore) {
            return false;
        }
    }

    static String input(String action, String... args) { return inputSlot(0, action, args); }

    static String inputSlot(int slot, String action, String... args) {
        return inputSlot(slot, false, action, args);
    }

    static String inputSlot(int slot, boolean skipChecks, String action, String... args) {
        Slot s = getSlot(slot);
        if (s == null || s.displayId < 0) return "{\"ok\":false,\"error\":\"虚拟屏未创建，请先 /create 或 vs_attach_real\"}";
        boolean migratedNow = false;
        ConflictOutcome co = null;
        if (!skipChecks) {
            migratedNow = ensureSlotDisplaySynced(s.slot);
            co = resolveVirtualConflict(null, s.slot, 25000);
            if (co.blocked) return co.errorJson;
            if (migratedNow || co.recovered) {
                try { Thread.sleep(250L); } catch (InterruptedException ignore) { }
            }
        }
        int targetDisp = s.activeDisplay();
        StringBuilder sb = new StringBuilder("/system/bin/input -d ").append(targetDisp).append(' ').append(action);
        for (String a : args) sb.append(' ').append(a);
        String cmd = sb.toString();
        try {
            SuExec.Result sr = SuExec.run(cmd, 8000L);
            if (sr.timedOut || sr.code != 0) {
                return "{\"ok\":false,\"error\":\"注入失败: " + (sr.timedOut ? "timeout" : ("exit=" + sr.code + " " + esc(sr.output.trim()))) + "\"}";
            }
            s.lastActionAt = SystemClock.uptimeMillis();
            s.wantFreshFrame = true;
            return "{\"ok\":true,\"slot\":" + s.slot + ",\"displayId\":" + targetDisp
                    + (migratedNow ? ",\"migratedToVirtual\":true" : "")
                    + (co != null && co.recovered ? (",\"conflictRecovered\":true,\"conflictWaitedMs\":" + co.waitedMs
                    + ",\"conflictNote\":\"" + esc(co.note) + "\"") : "") + "}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"注入异常: " + esc(String.valueOf(t)) + "\"}";
        }
    }

    static String type(Context ctx, String text) { return type(ctx, 0, text, false); }

    static String type(Context ctx, int slot, String text) { return type(ctx, slot, text, false); }

    static String type(Context ctx, int slot, String text, boolean clearFirst) {
        if (text == null || text.isEmpty()) return "{\"ok\":false,\"error\":\"text 不能为空\"}";
        ConflictOutcome co = resolveVirtualConflict(ctx, slot, 25000);
        if (co.blocked) return co.errorJson;
        boolean ascii = true;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7e) { ascii = false; break; }
        }
        // 表单覆写(clear=true)或含中文/非ASCII时，优先走 vsui 无障碍 ACTION_SET_TEXT（原子替换且零剪贴板并发冲突！）
        if (clearFirst || !ascii) {
            try {
                Slot s0 = getSlot(slot);
                if (s0 != null && s0.displayId >= 0) {
                    boolean mig = ensureSlotDisplaySynced(s0.slot);
                    String stRes = VsUi.setText(s0.activeDisplay(), text);
                    if (stRes != null && stRes.contains("\"ok\":true")) {
                        return "{\"ok\":true,\"via\":\"a11y_set_text\",\"displayId\":" + s0.activeDisplay()
                                + (mig ? ",\"migratedToVirtual\":true" : "")
                                + (co.recovered ? ",\"conflictRecovered\":true" : "") + "}";
                    }
                }
            } catch (Throwable ignore) { }
        }
        if (clearFirst) {
            try {
                inputSlot(slot, "keycombination", "113", "29");
                Thread.sleep(80L);
                inputSlot(slot, "keyevent", "67");
                Thread.sleep(80L);
            } catch (Throwable ignore) { }
        }
        if (ascii) return inputSlot(slot, "text", quote(text.replace(" ", "%s")));
        synchronized (CLIPBOARD_LOCK) {
            try {
                final String clipText = text;
                final Throwable[] clipErr = new Throwable[1];
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override public void run() {
                        try {
                            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("amoo-vs", clipText));
                        } catch (Throwable t) {
                            clipErr[0] = t;
                        } finally {
                            latch.countDown();
                        }
                    }
                });
                latch.await(2000L, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (clipErr[0] != null) throw clipErr[0];
            } catch (Throwable t) {
                return "{\"ok\":false,\"error\":\"写剪贴板失败: " + esc(String.valueOf(t)) + "\"}";
            }
            String r = inputSlot(slot, "keyevent", "279");
            try { Thread.sleep(100L); } catch (InterruptedException ignore) { }
            if (r.indexOf("\"ok\":true") < 0) return r;
            return "{\"ok\":true,\"via\":\"clipboard+paste\"}";
        }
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

    /** 关闭当前槽位（向后兼容旧 /vs/close；无论是否杀掉应用进程，均释放虚拟屏并关闭悬浮图标）。 */
    static String close() { return closeSlot(null, 0, false, null); }

    static String closeAll() { return closeSlot(null, 0, true, null); }

    static String closeAll(Context ctx, Boolean killAppOverride) { return closeSlot(ctx, 0, true, killAppOverride); }

    static String closeSlot(int reqSlot, boolean all) { return closeSlot(null, reqSlot, all, null); }

    static String closeSlot(Context ctx, int reqSlot, boolean all, Boolean killAppOverride) {
        boolean defaultKill = false;
        if (killAppOverride == null && ctx != null) {
            try { defaultKill = Store.bool(CfgClient.get(ctx), Store.K_CLOSE_KILL_APP, false); } catch (Throwable ignore) { }
        }
        boolean killApp = RealScreenPolicy.resolveKillAppOnClose(killAppOverride, defaultKill);
        List<String> killedPkgs = new ArrayList<String>();
        List<String> keptPkgs = new ArrayList<String>();
        String resultJson;
        boolean hideFloat = false;
        boolean notifySlot = false;
        synchronized (LOCK) {
            if (all) {
                List<Integer> keys = new ArrayList<Integer>(SLOTS.keySet());
                for (Integer k : keys) {
                    closeSlotInternal(k.intValue(), killApp, killedPkgs, keptPkgs);
                }
                syncLegacyPulled(null);
                hideFloat = true;
                resultJson = buildCloseJson(-1, true, killApp, killedPkgs, keptPkgs, 0, activeSlotId());
            } else {
                Slot target = getSlot(reqSlot);
                if (target == null) {
                    hideFloat = SLOTS.isEmpty();
                    resultJson = buildCloseJson(-1, false, killApp, killedPkgs, keptPkgs, SLOTS.size(), activeSlotId());
                } else {
                    int closedId = target.slot;
                    closeSlotInternal(closedId, killApp, killedPkgs, keptPkgs);
                    Slot next = currentSlot();
                    syncLegacyPulled(next);
                    if (next == null) hideFloat = true;
                    else notifySlot = true;
                    resultJson = buildCloseJson(closedId, false, killApp, killedPkgs, keptPkgs, SLOTS.size(), activeSlotId());
                }
            }
        }
        // IMPORTANT: notify FloatWin / VsService outside VsScreen.LOCK to avoid lock inversion!
        if (hideFloat) {
            try {
                if (!FloatWin.hasAttention()) {
                    FloatWin.force(false);
                    FloatWin.hide();
                }
            } catch (Throwable ignore) { }
        } else if (notifySlot) {
            try { FloatWin.notifySlotChanged(); } catch (Throwable ignore) { }
        }
        try { VsService.notifyActivity(); } catch (Throwable ignore) { }
        return resultJson;
    }

    private static String buildCloseJson(int closedSlot, boolean closedAll, boolean killApp,
                                         List<String> killed, List<String> kept, int remaining, int activeSlotId) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            if (closedAll) o.put("closedAll", true);
            if (closedSlot > 0) o.put("closedSlot", closedSlot);
            o.put("killApp", killApp);
            o.put("remaining", remaining);
            o.put("activeSlot", activeSlotId);
            o.put("floatHidden", remaining == 0 && !FloatWin.hasAttention());
            JSONArray ka = new JSONArray();
            for (String p : killed) ka.put(p);
            o.put("killedPackages", ka);
            JSONArray kpa = new JSONArray();
            for (String p : kept) kpa.put(p);
            o.put("keptPackages", kpa);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":true,\"killApp\":" + killApp + ",\"remaining\":" + remaining + "}";
        }
    }

    private static void closeSlotInternal(int slot) {
        closeSlotInternal(slot, false, null, null);
    }

    private static void closeSlotInternal(int slot, boolean killApp, List<String> killedOut, List<String> keptOut) {
        Slot s = SLOTS.remove(slot);
        if (s == null) return;
        s.closed = true;
        invalidateStackCache();

        // Collect candidate app packages before releasing the virtual display
        java.util.LinkedHashSet<String> pkgs = new java.util.LinkedHashSet<String>();
        if (s.displayId >= 0) {
            try { pkgs.addAll(tasksOnDisplay(s.displayId)); } catch (Throwable ignore) { }
        }
        if (s.lastPkg != null && !s.lastPkg.trim().isEmpty()) pkgs.add(s.lastPkg.trim());
        if (s.pulledPkg != null && !s.pulledPkg.trim().isEmpty()) pkgs.add(s.pulledPkg.trim());

        for (String p : pkgs) {
            if (!RealScreenPolicy.canForceStopPackage(p)) continue;
            if (killApp) {
                try {
                    SuExec.run("/system/bin/am force-stop " + SuExec.shQuote(p), 5000L);
                    if (killedOut != null && !killedOut.contains(p)) killedOut.add(p);
                    Log.i(TAG, "closeSlot(" + slot + ") force-stopped " + p);
                } catch (Throwable t) {
                    Log.w(TAG, "closeSlot force-stop " + p + " err: " + t);
                }
            } else {
                if (keptOut != null && !keptOut.contains(p)) keptOut.add(p);
            }
        }

        // Synchronize with onImageAvailable so ImageReader.close() can never munmap a GraphicBuffer mid-copy (SIGSEGV fix)
        synchronized (s.readerLock) {
            try { if (s.reader != null) s.reader.setOnImageAvailableListener(null, null); } catch (Throwable ignore) { }
            // Release VirtualDisplay cleanly; FLAG_DESTROY_CONTENT_ON_REMOVAL ensures zero reparent flash on display 0
            try { if (s.vd != null) s.vd.release(); } catch (Throwable ignore) { }
            try { if (s.reader != null) s.reader.close(); } catch (Throwable ignore) { }
            s.vd = null;
            s.reader = null;
        }
        s.displayId = -1;
        s.latest = null;
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }
}
