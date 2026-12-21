package com.lead.amoo;

final class HookBridge {
    private HookBridge() { }
    static void log(String where, Throwable t) { Hook.log(where, t); }
    static void event(String msg) { Hook.event(msg); }
    static void invalidate() { }
}
