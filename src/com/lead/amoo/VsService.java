package com.lead.amoo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 按需型多虚屏与熄屏任务前景托管服务（零空闲轮询 / 超低功耗架构）：
 * - 空闲态（0 个虚拟屏槽位、无悬浮提醒、无熄屏推送任务）下：
 *   1. 不启动 12s vsui 轮询（VsUiDaemon 按需拉起且空闲 45s 自动释放无障碍并退出）；
 *   2. 监听线程阻塞在 ACTIVITY_LOCK.wait()（每日 0 次空闲唤醒）；
 *   3. 空闲满 15s 自动撤销前台通知并 stopSelf()，彻底消除状态栏常驻通知与后台保活耗电；
 *   4. 127.0.0.1:9100 控制面由 VsServer 静默阻塞在 ServerSocket.accept()，打开 Amoo / 发消息 / 开机时自动就绪。
 * - 活跃态（新建虚拟屏、真屏接管、悬浮待人工确认、熄屏推送任务）：
 *   立刻提升为 Android 14+ specialUse 前台服务，防止系统杀进程，任务结束即自动退回零功耗待机。
 */
public class VsService extends Service {
    private static final String TAG = "AmooVsService";
    private static final String CH = "amoo_vs";
    private static final int NOTIF_ID = 0x9100;
    private static final long IDLE_DEMOTE_MS = 15000L;

    private static final Object ACTIVITY_LOCK = new Object();
    private static final java.util.concurrent.atomic.AtomicLong ACTIVITY_SEQ = new java.util.concurrent.atomic.AtomicLong(0L);
    private static final AtomicBoolean WORKER_STARTED = new AtomicBoolean(false);
    private static final AtomicInteger ACTIVE_TASKS = new AtomicInteger(0);
    private static volatile VsService sInstance;
    private static volatile Context sAppCtx;
    private static volatile int sLastNotifSlots = -1;
    private volatile boolean inForeground = false;

    static boolean isActiveWork() {
        return VsScreen.slotCount() > 0
                || FloatWin.hasAttention()
                || FloatWin.isForced()
                || ACTIVE_TASKS.get() > 0;
    }

    static void notifyActivity() {
        ACTIVITY_SEQ.incrementAndGet();
        synchronized (ACTIVITY_LOCK) {
            ACTIVITY_LOCK.notifyAll();
        }
    }

    static void beginTask(Context ctx) {
        ACTIVE_TASKS.incrementAndGet();
        ensureActiveForeground(ctx);
    }

    static void endTask() {
        int left = ACTIVE_TASKS.decrementAndGet();
        if (left < 0) ACTIVE_TASKS.set(0);
        notifyActivity();
    }

    /** 有虚拟屏 / 提醒 / 熄屏任务时按需拉起前台服务；空闲时不常驻。 */
    static void ensureActiveForeground(Context ctx) {
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            sAppCtx = app != null ? app : ctx;
        }
        ensureWorkerStarted();
        notifyActivity();
        VsService inst = sInstance;
        if (inst != null) {
            inst.refreshNotificationIfNeeded();
            return;
        }
        Context target = sAppCtx;
        if (target == null) return;
        try {
            Intent it = new Intent(target, VsService.class);
            if (Build.VERSION.SDK_INT >= 26 && (ACTIVE_TASKS.get() > 0 || FloatWin.isShown())) {
                target.startForegroundService(it);
            } else {
                target.startService(it);
            }
        } catch (Throwable t) {
            try { target.startService(new Intent(target, VsService.class)); }
            catch (Throwable ignore) { Log.w(TAG, "ensureActiveForeground err: " + t); }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        sAppCtx = getApplicationContext();
        sLastNotifSlots = -1;
        promoteSelfForeground();
    }

    private Notification buildNotification(int slots, boolean hasTask) {
        String text;
        if (slots > 0) {
            text = "正在运行 " + slots + " 个独立虚拟屏窗口（任务结束自动退出）";
        } else if (hasTask) {
            text = "正在执行后台任务（完成后自动退出）";
        } else if (FloatWin.hasAttention()) {
            text = "等待你确认或接管当前操作";
        } else {
            text = "虚拟屏任务准备中（空闲自动退出）";
        }
        return new Notification.Builder(this, CH)
                .setContentTitle("Amoo 虚拟屏")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build();
    }

    private void promoteSelfForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(CH, "Amoo 虚拟屏", NotificationManager.IMPORTANCE_MIN));
            }
            int slots = VsScreen.slotCount();
            sLastNotifSlots = slots;
            Notification n = buildNotification(slots, ACTIVE_TASKS.get() > 0);
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                    inForeground = true;
                } catch (Throwable t) {
                    if (t.getClass().getSimpleName().contains("ForegroundServiceStartNotAllowed")) {
                        inForeground = false;
                        Log.i(TAG, "background start without FGS window; running as lightweight service");
                    } else {
                        Log.w(TAG, "specialUse FGS fallback: " + t);
                        startForeground(NOTIF_ID, n);
                        inForeground = true;
                    }
                }
            } else {
                startForeground(NOTIF_ID, n);
                inForeground = true;
            }
        } catch (Throwable t) {
            inForeground = false;
            Log.w(TAG, "startForeground err: " + t);
        }
    }

    private void refreshNotificationIfNeeded() {
        try {
            if (!isActiveWork()) return;
            int slots = VsScreen.slotCount();
            if (slots == sLastNotifSlots) return;
            sLastNotifSlots = slots;
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(slots, ACTIVE_TASKS.get() > 0));
            }
        } catch (Throwable ignore) { }
    }

    private void cancelStatusNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable ignore) { }
    }

    private void demoteAndStop() {
        try {
            if (inForeground) {
                if (Build.VERSION.SDK_INT >= 24) {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                } else {
                    stopForeground(true);
                }
                inForeground = false;
            }
        } catch (Throwable ignore) { }
        cancelStatusNotification();
        try {
            stopSelf();
        } catch (Throwable ignore) { }
        Log.i(TAG, "idle demoted & stopped foreground service (zero-poll standby)");
    }

    /** Android 15/16 FGS timeout safety net: never allow RemoteServiceException crash. */
    public void onTimeout(int startId, int fgsType) {
        Log.w(TAG, "FGS onTimeout startId=" + startId + " type=" + fgsType + ", stopping gracefully");
        demoteAndStop();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        sInstance = this;
        sAppCtx = getApplicationContext();
        VsServer.install(sAppCtx);
        ensureWorkerStarted();
        // Support direct task push dispatched from TaskPushReceiver even while screen is OFF
        if (intent != null && TaskPushReceiver.ACTION.equals(intent.getAction())) {
            TaskPushEngine.handleIntent(sAppCtx, intent);
        }
        refreshNotificationIfNeeded();
        notifyActivity();
        // START_NOT_STICKY: idle service should not be respawned with persistent notification after OS kill;
        // opening Amoo or sending any message auto-starts VsServer via ConfigProvider on demand.
        return START_NOT_STICKY;
    }

    private static void ensureWorkerStarted() {
        if (!WORKER_STARTED.compareAndSet(false, true)) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                long idleSinceMs = 0L;
                boolean daemonShutdownSent = false;
                while (true) {
                    try {
                        if (isActiveWork()) {
                            idleSinceMs = 0L;
                            daemonShutdownSent = false;
                            VsService inst = sInstance;
                            if (inst != null) inst.refreshNotificationIfNeeded();

                            // Only run real-screen migration watchdog when a pulled/takeover slot exists
                            boolean hasPulled = VsScreen.hasAnyRealTakeover();
                            if (hasPulled) {
                                VsScreen.watchdog();
                            }

                            // Maintain floating window only when active work exists
                            Context ctx = sAppCtx;
                            if (ctx != null) {
                                boolean hasFloatNeed = FloatWin.hasAttention()
                                        || FloatWin.isForced()
                                        || (VsScreen.slotCount() > 0 && (hasPulled || !VsScreen.tasksOnAllVirtuals().isEmpty()));
                                if (hasFloatNeed) {
                                    boolean awake = FloatWin.isShown() || FloatWin.isForced() || FloatWin.hasAttention() || VsUi.screenAwake();
                                    boolean stillHas = FloatWin.isForced() || FloatWin.hasAttention() || VsScreen.slotCount() > 0;
                                    if (awake && stillHas) {
                                        FloatWin.show(ctx);
                                    } else if (!stillHas && FloatWin.isShown()) {
                                        FloatWin.hide();
                                    }
                                } else if (FloatWin.isShown()) {
                                    FloatWin.hide();
                                }
                            }

                            long waitMs = hasPulled ? 2000L : 5000L;
                            long seenSeq = ACTIVITY_SEQ.get();
                            if (isActiveWork()) {
                                synchronized (ACTIVITY_LOCK) {
                                    if (ACTIVITY_SEQ.get() == seenSeq) {
                                        try { ACTIVITY_LOCK.wait(waitMs); } catch (InterruptedException ie) { break; }
                                    }
                                }
                            }
                            continue;
                        }

                        // Idle state: hide float immediately and release VsUiDaemon (UiAutomation)
                        if (FloatWin.isShown()) {
                            try { FloatWin.hide(); } catch (Throwable ignore) { }
                        }
                        if (!daemonShutdownSent) {
                            daemonShutdownSent = true;
                            VsUi.shutdownDaemonAsync();
                        }

                        VsService inst = sInstance;
                        if (inst != null) {
                            long now = SystemClock.uptimeMillis();
                            if (idleSinceMs == 0L) idleSinceMs = now;
                            long elapsed = now - idleSinceMs;
                            if (elapsed >= IDLE_DEMOTE_MS) {
                                inst.demoteAndStop();
                                idleSinceMs = 0L;
                                // Brief wait for onDestroy to clear sInstance
                                synchronized (ACTIVITY_LOCK) {
                                    try { ACTIVITY_LOCK.wait(500L); } catch (InterruptedException ie) { break; }
                                }
                            } else {
                                long rem = IDLE_DEMOTE_MS - elapsed;
                                long seenSeq = ACTIVITY_SEQ.get();
                                if (!isActiveWork() && sInstance != null) {
                                    synchronized (ACTIVITY_LOCK) {
                                        if (ACTIVITY_SEQ.get() == seenSeq && sInstance != null) {
                                            try { ACTIVITY_LOCK.wait(rem); } catch (InterruptedException ie) { break; }
                                        }
                                    }
                                }
                            }
                        } else {
                            // Completely idle & demoted: park indefinitely -> 0 wakeups/day!
                            idleSinceMs = 0L;
                            while (!isActiveWork() && sInstance == null) {
                                long seenSeq = ACTIVITY_SEQ.get();
                                if (isActiveWork() || sInstance != null) break;
                                synchronized (ACTIVITY_LOCK) {
                                    if (ACTIVITY_SEQ.get() == seenSeq && sInstance == null) {
                                        try { ACTIVITY_LOCK.wait(); } catch (InterruptedException ie) { return; }
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignore) {
                        synchronized (ACTIVITY_LOCK) {
                            try { ACTIVITY_LOCK.wait(5000L); } catch (InterruptedException ie) { break; }
                        }
                    }
                }
            }
        }, "amoo-vs-wd");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void onDestroy() {
        if (sInstance == this) sInstance = null;
        sLastNotifSlots = -1;
        inForeground = false;
        cancelStatusNotification();
        if (VsScreen.slotCount() > 0) {
            try { VsScreen.closeAll(); } catch (Throwable ignore) { }
        }
        notifyActivity();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
