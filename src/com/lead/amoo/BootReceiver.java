package com.lead.amoo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 开机 / 覆盖安装后静默预热本地控制面（127.0.0.1:9100）并同步 StepClaw 桥接脚本：
 * - 不拉起常驻前台服务通知；
 * - 不拉起 VsUiDaemon（按需启动 + 空闲自动退出）；
 * - 不启动任何定时轮询线程（静默阻塞在 ServerSocket.accept，零唤醒近零耗电）。
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "AmooBoot";

    @Override
    public void onReceive(final Context context, final Intent intent) {
        if (context == null || intent == null) return;
        final String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        final PendingResult pr = goAsync();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    boolean ok = VsServer.ensureRunning(context.getApplicationContext(), 2500L);
                    Log.i(TAG, "onReceive action=" + action + " serverReady=" + ok + " port=" + VsServer.portNo());
                    // Resume third-party bot long-polling if the user enabled it (default off)
                    try { BotConnector.startIfEnabled(context.getApplicationContext()); } catch (Throwable ignore) { }
                } catch (Throwable e) {
                    Log.w(TAG, "boot warm-up failed: " + e);
                } finally {
                    try { pr.finish(); } catch (Throwable ignore) { }
                }
            }
        }, "amoo-boot-warm");
        t.setDaemon(true);
        t.start();
    }
}
