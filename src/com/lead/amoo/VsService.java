package com.lead.amoo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hosts multi-virtual-display control plane, vsui watchdog, and headless task push inside com.lead.amoo.
 * Uses FOREGROUND_SERVICE_TYPE_SPECIAL_USE on API 34+ to avoid Android 15/16's 6-hour dataSync FGS crash.
 * FreezeHook (system_server) keeps com.lead.amoo & com.lead.vsui unfrozen and decouples amoo-vs* displays
 * from physical screen 0 power/sleep state.
 */
public class VsService extends Service {
    private static final String TAG = "AmooVsService";
    private static final String CH = "amoo_vs";
    private static final AtomicBoolean LOOPS_STARTED = new AtomicBoolean(false);

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CH, "Amoo 虚拟屏", NotificationManager.IMPORTANCE_MIN));
            Notification n = new Notification.Builder(this, CH)
                    .setContentTitle("Amoo 虚拟屏")
                    .setContentText("多虚屏与熄屏任务引擎运行中")
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .build();
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    startForeground(0x9100, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } catch (Throwable t) {
                    Log.w(TAG, "specialUse FGS fallback: " + t);
                    startForeground(0x9100, n);
                }
            } else {
                startForeground(0x9100, n);
            }
        } catch (Throwable t) {
            Log.w(TAG, "startForeground err: " + t);
        }
    }

    /** Android 15/16 FGS timeout safety net: never allow RemoteServiceException crash. */
    public void onTimeout(int startId, int fgsType) {
        Log.w(TAG, "FGS onTimeout startId=" + startId + " type=" + fgsType + ", stopping gracefully");
        try { stopSelf(startId); } catch (Throwable ignore) { }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        VsServer.install(getApplicationContext());
        if (LOOPS_STARTED.compareAndSet(false, true)) {
            startWatcherLoop();
            startPullWatchdog();
            startFloatWatchdog();
        }
        // Support direct task push dispatched from TaskPushReceiver even while screen is OFF
        if (intent != null && TaskPushReceiver.ACTION.equals(intent.getAction())) {
            TaskPushEngine.handleIntent(getApplicationContext(), intent);
        }
        return START_STICKY;
    }

    /** 有虚屏任务、真屏接管、人工等待提醒或手动强制时保持悬浮窗显示；否则自动隐藏。 */
    private void startFloatWatchdog() {
        Thread t = new Thread(new Runnable() { @Override public void run() {
            while (true) {
                try {
                    Thread.sleep(5000);
                    boolean has = FloatWin.hasAttention()
                            || (VsScreen.slotCount() > 0 && (!VsScreen.tasksOnAllVirtuals().isEmpty() || VsScreen.hasAnyRealTakeover()));
                    if (has || FloatWin.isForced()) {
                        boolean awake = FloatWin.isForced() || FloatWin.hasAttention() || VsUi.screenAwake();
                        // Re-verify live state after su/screenAwake call so a concurrent vs_close can never be raced!
                        boolean stillHas = FloatWin.isForced() || FloatWin.hasAttention() || VsScreen.slotCount() > 0;
                        if (awake && stillHas) {
                            FloatWin.show(getApplicationContext());
                        } else if (!stillHas && FloatWin.isShown()) {
                            FloatWin.hide();
                        }
                    } else if (FloatWin.isShown()) {
                        FloatWin.hide();
                    }
                } catch (Throwable ignore) { }
            }
        } }, "amoo-float-wd");
        t.setDaemon(true);
        t.start();
    }

    private void startPullWatchdog() {
        Thread t = new Thread(new Runnable() { @Override public void run() {
            while (true) {
                try {
                    Thread.sleep(2000);
                    VsScreen.watchdog();
                } catch (Throwable ignore) { }
            }
        } }, "amoo-pull-wd");
        t.setDaemon(true);
        t.start();
    }

    /** 守护 com.lead.vsui (9300)：首次拉起并每 12s 巡检，崩溃自动重启。 */
    private void startWatcherLoop() {
        Thread t = new Thread(new Runnable() { @Override public void run() {
            while (true) {
                try {
                    VsUi.ensureWatcherRunning();
                } catch (Throwable ignore) { }
                try { Thread.sleep(12000); } catch (InterruptedException ie) { break; }
            }
        } }, "amoo-vsui-wd");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void onDestroy() {
        try { VsScreen.closeAll(); } catch (Throwable ignore) { }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
