package com.lead.amoo;

import android.content.Context;

/**
 * harness 替身：ChatGate 用 VsBridge.endpoint(ctx).token 做回环中继 token 化。
 * 真实实现通过 ContentProvider 询问模块进程；这里由测试直接设置 token。
 */
final class VsBridge {

    static final class Endpoint {
        int port;
        String token;
        boolean running;
    }

    static String token = "";

    static Endpoint endpoint(Context ctx) {
        Endpoint e = new Endpoint();
        e.port = 9100;
        e.token = token;
        e.running = true;
        return e;
    }
}
