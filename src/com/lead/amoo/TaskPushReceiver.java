package com.lead.amoo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.util.Log;

/**
 * 熄屏任务推送广播入口：支持通过
 *   am broadcast -a com.lead.amoo.ACTION_PUSH_TASK -n com.lead.amoo/.TaskPushReceiver \
 *     --es task "..." --es app "com.android.settings" --es mode "app|cmd|agent" --ei slot 1 --ez notify true
 * 在物理屏幕熄屏状态下直接拉起 VsService 并启动无头虚屏任务。
 */
public class TaskPushReceiver extends BroadcastReceiver {
    static final String ACTION = "com.lead.amoo.ACTION_PUSH_TASK";
    private static final String TAG = "AmooTaskPush";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) return;
        // Gate: allow root/shell/system or matching local token
        int uid = Binder.getCallingUid();
        String tk = intent.getStringExtra("token");
        String expected = VsServer.tokenValue();
        boolean trustedCaller = (uid == 0 || uid == 1000 || uid == 2000 || uid == android.os.Process.myUid());
        if (!trustedCaller && (expected == null || expected.isEmpty() || !expected.equals(tk))) {
            Log.w(TAG, "rejected broadcast from uid=" + uid);
            return;
        }
        try {
            Intent svc = new Intent(context, VsService.class);
            svc.setAction(ACTION);
            svc.putExtras(intent);
            context.startForegroundService(svc);
        } catch (Throwable t) {
            Log.w(TAG, "startForegroundService failed, running inline: " + t);
            TaskPushEngine.handleIntent(context.getApplicationContext(), intent);
        }
    }
}
