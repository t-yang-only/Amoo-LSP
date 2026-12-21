package com.lead.amoo;

/** 离线装置用：只替 AbilityGate 用到的两个包内方法。 */
final class Hook {

    static void event(String msg) {
        System.out.println("[EVENT] " + msg);
    }

    static void log(String where, Throwable t) {
        System.out.println("[LOG] " + where + ": " + t);
    }
}
