package com.lead.amoo;

import android.content.Context;

/** Harness stub for the Amoo-process native virtual session (real class needs Android/Xposed runtime). */
final class BotNativeSession {
    static volatile String lastOpenChatId = null;
    static volatile int openCount = 0;

    static void open(Context ctx, String chatId) {
        lastOpenChatId = chatId == null ? "" : chatId;
        openCount++;
    }

    static void install(ClassLoader cl) { }
}
