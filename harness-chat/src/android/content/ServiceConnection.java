package android.content;

import android.os.IBinder;

/** harness stub：ServiceConnection 类型占位。 */
public interface ServiceConnection {
    void onServiceConnected(ComponentName name, IBinder binder);

    void onServiceDisconnected(ComponentName name);
}
