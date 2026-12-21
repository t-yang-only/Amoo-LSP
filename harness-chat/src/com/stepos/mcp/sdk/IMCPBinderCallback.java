package com.stepos.mcp.sdk;

import android.os.IBinder;

/** harness 替身：真实 AIDL 回调接口（onSuccess/onFailure，transact code 1/2）。 */
public interface IMCPBinderCallback {
    IBinder asBinder();

    void onSuccess(String payload);

    void onFailure(String message);
}
