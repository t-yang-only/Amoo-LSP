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
     * 虚拟屏与应用前台冲突判定（典型场景：虚拟屏正在操作微信，用户此时在真屏打开微信给文件传输助手发消息，再按主页键回到桌面）：
     * - CONFLICT_NONE              ：任务仍在虚拟屏或未在真屏，无冲突；
     * - CONFLICT_USER_ACTIVE       ：任务被用户切到真屏(display 0)且用户正在前台使用该应用 -> 必须礼让等待/暂停，绝不强抢；
     * - CONFLICT_USER_LEFT_RECLAIM ：任务在真屏(display 0)，但用户已按主页键或切去其他应用 -> 可安全自动迁回虚拟屏恢复任务。
     */
    static int evaluateVirtualConflict(boolean isPulled, boolean isRealTakeover,
                                       String targetPkg, int taskDisplayId, String topDisplay0Pkg) {
        if (isPulled || isRealTakeover) return CONFLICT_NONE;
        if (targetPkg == null || targetPkg.trim().isEmpty()) return CONFLICT_NONE;
        if (taskDisplayId != 0) return CONFLICT_NONE;
        String pkg = targetPkg.trim();
        if (topDisplay0Pkg != null && topDisplay0Pkg.trim().equals(pkg)) {
            return CONFLICT_USER_ACTIVE;
        }
        return CONFLICT_USER_LEFT_RECLAIM;
    }

    /** 避免 ensureOnVirtual 在应用启动稳定期（2.5s）之后强抢用户已在真屏主动打开的同名应用。 */
    static boolean shouldSuppressAutoYank(long elapsedSinceLaunchMs, String targetPkg, String topDisplay0Pkg) {
        if (elapsedSinceLaunchMs <= LAUNCH_SETTLE_MS) return false;
        if (targetPkg == null || targetPkg.trim().isEmpty()) return false;
        return topDisplay0Pkg != null && topDisplay0Pkg.trim().equals(targetPkg.trim());
    }
}
