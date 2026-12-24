package com.lead.amoo;

import android.content.Context;

import org.json.JSONObject;

/** harness stub：ChatGate 只用 app()/cfg()/event()/log()。 */
final class Hook {

    static final JSONObject CFG = new JSONObject();

    /** 模拟 handleLoadPackage 时 App 尚未创建：此时读不到真实配置，只能取默认值。 */
    static boolean appReady = true;

    /** 模拟 Application Context；测试可置 null 以覆盖 K7 缓存回退。 */
    static Context APP = new Context();

    static Context app() {
        return APP;
    }

    static JSONObject cfg() {
        return appReady ? CFG : new JSONObject();
    }

    static void event(String msg) {
        System.out.println("[EVENT] " + msg);
    }

    static void log(String where, Throwable t) {
        System.out.println("[LOG] " + where + ": " + t);
    }
}
