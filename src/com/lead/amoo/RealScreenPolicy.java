package com.lead.amoo;

import java.util.Locale;

/**
 * 真屏接管与后台自动迁入虚拟屏的纯静态策略判定（零 Android UI 依赖，供 VsScreen 与离线单测共用）。
 */
final class RealScreenPolicy {
    static final long TAKEOVER_GRACE_MS = 1500L;
    static final long PULLED_GRACE_MS = 4000L;
    static final long LAUNCH_SETTLE_MS = 2500L;

    static final int CONFLICT_NONE = 0;
    static final int CONFLICT_USER_ACTIVE = 1;
    static final int CONFLICT_USER_LEFT_RECLAIM = 2;

    private RealScreenPolicy() { }

    static boolean isProtectedSystemPkg(String lineOrPkg) {
        if (lineOrPkg == null) return false;
        return lineOrPkg.contains("com.android.launcher3")
                || lineOrPkg.contains("com.stepos.ailauncher")
                || lineOrPkg.contains("com.android.systemui")
                || lineOrPkg.contains("com.lead.amoo");
    }

    /** 判断某包名是否为不应触发后台迁屏的瞬态系统覆层或输入法。 */
    static boolean isTransientOverlayOrIme(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        String low = pkg.toLowerCase(Locale.US);
        return "com.android.systemui".equals(low)
                || "com.lead.amoo".equals(low)
                || "com.android.permissioncontroller".equals(low)
                || "com.google.android.permissioncontroller".equals(low)
                || low.contains("inputmethod")
                || low.contains("gboard")
                || low.contains("sogou.input")
                || low.contains("baidu.input")
                || low.contains("iflytek.input")
                || low.contains("latinime");
    }

    /**
     * - 真屏接管任务（realTakeover=true）：用户切去任何其他应用或按 Home 回桌面，超过保护期（1.5s）后
     *   立即顺势把原目标应用搬入备用虚拟屏继续执行；
     * - 普通手动拉真屏（pulled=true, realTakeover=false）：保护期 4s，切到其他非系统应用时迁回虚拟屏。
     */
    static boolean shouldMigrateToVirtual(boolean isPulled, boolean isRealTakeover,
                                          String targetPkg, String topDisplay0Pkg,
                                          long elapsedSinceAttachMs) {
        if (!isPulled || targetPkg == null || targetPkg.isEmpty()) return false;
        long grace = isRealTakeover ? TAKEOVER_GRACE_MS : PULLED_GRACE_MS;
        if (elapsedSinceAttachMs < grace) return false;
        if (topDisplay0Pkg == null || topDisplay0Pkg.isEmpty()) return false;
        if (topDisplay0Pkg.equals(targetPkg)) return false;
        if (isTransientOverlayOrIme(topDisplay0Pkg)) return false;
        if (isRealTakeover) return true;
        return !isProtectedSystemPkg(topDisplay0Pkg);
    }

    /** 决定关闭虚拟屏时是否杀掉应用进程：显式传参优先，否则回退用户配置默认值。 */
    static boolean resolveKillAppOnClose(Boolean explicitOverride, boolean configuredDefault) {
        return explicitOverride != null ? explicitOverride.booleanValue() : configuredDefault;
    }

    /** 安全防护：任何情况下都禁止 force-stop 系统核心进程、桌面或 Amoo LSP 自身。 */
    static boolean canForceStopPackage(String pkg) {
        if (pkg == null) return false;
        String p = pkg.trim();
        if (p.isEmpty() || p.indexOf('.') <= 0) return false;
        if (isProtectedSystemPkg(p)) return false;
        String low = p.toLowerCase(Locale.US);
        if ("android".equals(low) || "com.android.phone".equals(low) || "com.lead.vsui".equals(low)) return false;
        return !isTransientOverlayOrIme(p);
    }

    /**
     * 虚拟屏与应用前台冲突判定（典型场景：用户已在真屏打开微信，或虚拟屏操作微信中途用户打开微信给文件传输助手发消息，再按主页键回到桌面）：
     * - CONFLICT_NONE              ：任务仍在虚拟屏或未在真屏，无冲突；
     * - CONFLICT_USER_ACTIVE       ：任务在真屏(display 0)且可见或为前台顶层 -> 必须礼让等待/暂停，绝不强抢；
     * - CONFLICT_USER_LEFT_RECLAIM ：任务在真屏(display 0)但已不可见且非前台顶层（用户已按主页键或切去其他全屏应用）-> 可安全无感迁回虚拟屏。
     */
    static int evaluateVirtualConflict(boolean isPulled, boolean isRealTakeover,
                                       String targetPkg, int taskDisplayId, String topDisplay0Pkg) {
        return evaluateVirtualConflict(isPulled, isRealTakeover, targetPkg, taskDisplayId, false, topDisplay0Pkg);
    }

    static int evaluateVirtualConflict(boolean isPulled, boolean isRealTakeover,
                                       String targetPkg, int taskDisplayId,
                                       boolean taskVisibleOnDisp0, String topDisplay0Pkg) {
        if (isPulled || isRealTakeover) return CONFLICT_NONE;
        if (targetPkg == null || targetPkg.trim().isEmpty()) return CONFLICT_NONE;
        if (taskDisplayId != 0) return CONFLICT_NONE;
        if (taskVisibleOnDisp0) return CONFLICT_USER_ACTIVE;
        String pkg = targetPkg.trim();
        if (topDisplay0Pkg != null && topDisplay0Pkg.trim().equals(pkg)) {
            return CONFLICT_USER_ACTIVE;
        }
        return CONFLICT_USER_LEFT_RECLAIM;
    }

    /**
     * 绝对防强抢底线：只要目标应用当前在物理真屏(display 0)可见或处于前台顶层，
     * 或此前已成功运行在虚拟屏上（后续只能由用户主动切到真屏），任何时间都严禁自动强抢！
     */
    static boolean shouldSuppressAutoYank(boolean seenOnVirtual, boolean taskVisibleOnDisp0,
                                          String targetPkg, String topDisplay0Pkg) {
        if (seenOnVirtual || taskVisibleOnDisp0) return true;
        if (targetPkg == null || targetPkg.trim().isEmpty()) return false;
        return topDisplay0Pkg != null && topDisplay0Pkg.trim().equals(targetPkg.trim());
    }

    static boolean shouldSuppressAutoYank(long elapsedSinceLaunchMs, String targetPkg, String topDisplay0Pkg) {
        return shouldSuppressAutoYank(false, false, targetPkg, topDisplay0Pkg);
    }

    /** Pure static blank-frame classifier: distinguishes truly blank screens from white-bg WebViews with content at top/left. */
    static boolean isLikelyBlankGrid(int[] samples, int refColor) {
        if (samples == null || samples.length == 0) return true;
        int rr = (refColor >> 16) & 0xFF;
        int rg = (refColor >> 8) & 0xFF;
        int rb = refColor & 0xFF;
        int diff = 0;
        for (int i = 0; i < samples.length; i++) {
            int px = samples[i];
            int dr = Math.abs(((px >> 16) & 0xFF) - rr);
            int dg = Math.abs(((px >> 8) & 0xFF) - rg);
            int db = Math.abs((px & 0xFF) - rb);
            if (dr + dg + db > 18) {
                diff++;
                if (diff >= 5) return false;
            }
        }
        return true;
    }
}
