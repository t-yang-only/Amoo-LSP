package com.lead.amoo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

/**
 * External entry for anything inside Amoo: ACTION com.lead.amoo.VS.
 * Requires "--es key <token>" (token comes from the provider's "vs" method).
 * All work goes through VsApi so business code never builds paths itself.
 */
public final class VsEntry {
    public static final String ACTION = "com.lead.amoo.VS";
    private static final String TAG = "AmooVsEntry";
    private static volatile boolean installed = false;

    private VsEntry() { }

    public static void install(final Context ctx) {
        if (installed) return;
        installed = true;
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(final Context c, final Intent it) {
                final PendingResult pr = goAsync();
                new Thread(new Runnable() { @Override public void run() {
                    try {
                        String cmd = it.getStringExtra("cmd");
                        VsBridge.Endpoint ep = VsBridge.endpoint(ctx);
                        String key = it.getStringExtra("key");
                        if (ep.token == null || ep.token.isEmpty() || !ep.token.equals(key)) {
                            Log.w(TAG, "refused: missing/wrong key (cmd=" + cmd + ")");
                            return;
                        }
                        String pkg = it.getStringExtra("pkg");
                        Bundle b = it.getExtras();
                        String out;
                        if ("open".equals(cmd)) out = VsApi.open(c, pkg);
                        else if ("create".equals(cmd) || "launch".equals(cmd)) out = VsApi.open(c, pkg);
                        else if ("see".equals(cmd)) out = VsApi.see(c);
                        else if ("tap".equals(cmd)) out = VsApi.tap(c, b.getFloat("fx", 0.5f), b.getFloat("fy", 0.5f));
                        else if ("type".equals(cmd)) out = VsApi.type(c, it.getStringExtra("text"));
                        else if ("close".equals(cmd)) out = VsApi.close(c);
                        else if ("status".equals(cmd)) out = VsApi.status(c);
                        else if ("start".equals(cmd)) {
                            try { c.startForegroundService(new Intent(c, VsService.class)); out = "{\"ok\":true}"; }
                            catch (Throwable t) { out = "{\"ok\":false,\"error\":\"" + t + "\"}"; }
                        } else out = VsBridge.get(c, "/vs/ping");
                        Log.i(TAG, "cmd=" + cmd + " -> " + out);
                    } catch (Throwable t) {
                        Log.e(TAG, "cmd failed: " + t);
                    } finally { pr.finish(); }
                } }).start();
            }
        };
        IntentFilter f = new IntentFilter(ACTION);
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
        else ctx.registerReceiver(r, f);
        Log.i(TAG, "registered " + ACTION);
    }
}
