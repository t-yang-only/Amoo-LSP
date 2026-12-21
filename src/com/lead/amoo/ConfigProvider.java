package com.lead.amoo;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Process;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

public class ConfigProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        try {
            // 只放行模块自身、Amoo 家族与 adb shell；其它本机应用一律拒绝。
            // 之前 exported 且无 readPermission 时任何应用都能读到 api_key。
            int uid = Binder.getCallingUid();
            boolean allowed = uid == Process.myUid() || uid == 2000 || uid == 0;   // 2000=shell, 0=root（本机 adb 就是 root）
            if (!allowed) {
                String[] pkgs = getContext().getPackageManager().getPackagesForUid(uid);
                if (pkgs != null) {
                    for (String p : pkgs) {
                        if ("com.stepos.ailauncher".equals(p) || "com.stepos.ability".equals(p)) { allowed = true; break; }
                    }
                }
            }
            if (!allowed) {
                out.putBoolean("ok", false);
                out.putString("error", "caller not allowed: uid=" + uid);
                return out;
            }
            SharedPreferences sp = Store.prefs(getContext());
            if ("flag".equals(method)) {
                out.putString("value", Store.prefs(getContext()).getString(arg == null ? "" : arg, ""));
                return out;
            }
            if ("vs".equals(method)) {
                boolean up = VsServer.isListening();
                if (!up && getContext() != null) {
                    // 打开 Amoo 或重启手机后首次请求时，本机自动静默拉起 127.0.0.1:9100（无需电脑、不挂常驻通知）
                    up = VsServer.ensureRunning(getContext().getApplicationContext(), 1200L);
                }
                int port = VsServer.isListening() ? VsServer.portNo() : 9100;
                if (!up) {
                    try {
                        java.net.Socket so = new java.net.Socket();
                        so.connect(new java.net.InetSocketAddress("127.0.0.1", port), 200);
                        so.close();
                        up = true;
                    } catch (Throwable ignore) { }
                }
                String tok = VsServer.tokenValue();
                if (tok == null || tok.isEmpty()) {
                    tok = getContext().getSharedPreferences("amoo_vs", android.content.Context.MODE_PRIVATE).getString("token", "");
                }
                out.putInt("port", port);
                out.putString("token", tok);
                out.putBoolean("running", up);
                return out;
            }
            if ("get".equals(method)) {
                out.putString("json", Store.toJson(sp).toString());
                return out;
            }
            if ("set".equals(method) && extras != null) {
                String key = extras.getString("key");
                String value = extras.getString("value", "");
                if (key != null) {
                    sp.edit().putString(key, value).apply();
                    out.putBoolean("ok", true);
                }
                return out;
            }
        } catch (Throwable t) {
            out.putBoolean("ok", false);
        }
        return out;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
