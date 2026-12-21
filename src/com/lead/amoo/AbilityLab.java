package com.lead.amoo;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.view.Surface;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * 在 Amoo 进程内驱动系统 Ability 服务（com.stepos.ability）。
 *
 * 事实来源（见 docs/AMOO-方案-虚拟屏_安装_API.md F20–F31）：
 *  - 服务：com.stepos.ability/com.stepos.ability.service.AgentService，action BIND_AGENT_SERVICE
 *  - 需要权限 com.stepos.ability.permission.ACCESS_AGENT_SERVICE（Amoo 已持有）
 *  - GUI 任务：GuiTaskConfig -> GuiTaskConfigKt.toTaskConfig(cfg, ctx) -> IAgentServiceManager.submitTask
 *  - GuiTaskConfig 带 Surface（画面投送）与 modelName（模型覆盖）
 *
 * 本类默认不启用；只由 UI 上的实验入口触发，且需配置开关 vd_lab=true。
 */
final class AbilityLab {

    static final String PKG = "com.stepos.ability";
    static final String ACTION = "com.stepos.ability.BIND_AGENT_SERVICE";
    static final String SERVICE = "com.stepos.ability.service.AgentService";

    private static volatile Object sManager;
    private static volatile boolean sBound;

    private AbilityLab() { }

    private static Class<?> cls(Context ctx, String name) throws Throwable {
        return Class.forName(name, false, ctx.getClassLoader());
    }

    static synchronized void bind(final Context ctx) {
        if (sBound || ctx == null) return;
        try {
            Intent i = new Intent(ACTION).setComponent(new ComponentName(PKG, SERVICE));
            boolean ok = ctx.bindService(i, new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                    try {
                        Object mgr = cls(ctx, "com.stepos.ability.IAgentServiceManager$Stub")
                                .getMethod("asInterface", IBinder.class)
                                .invoke(null, binder);
                        sManager = mgr;
                        sBound = true;
                        HookBridge.log("ability bind ok manager=" + (mgr == null ? "null" : mgr.getClass().getName()), null);
                    } catch (Throwable t) {
                        HookBridge.log("ability asInterface", t);
                    }
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    sBound = false;
                    sManager = null;
                }
            }, Context.BIND_AUTO_CREATE);
            HookBridge.log("ability bind attempt=" + ok, null);
        } catch (Throwable t) {
            HookBridge.log("ability bindService", t);
        }
    }

    static boolean isBound() {
        return sBound && sManager != null;
    }

    /**
     * 提交一个 GUI 任务：画面投到 surface，模型名走 modelName。
     *
     * @param params   任务参数（JSON 字符串，原样透传；含义由服务端/服务决定，实机验证前不要假定格式）
     * @param guiTaskType / startMode 合法取值未取证（见方案文档 §6-6），默认 1/0
     * @return 任务 id 或错误描述
     */
    static String submitGui(Context ctx, Surface surface, String params, String modelName,
                            int guiTaskType, int startMode) {
        if (ctx == null) return "no-context";
        bind(ctx);
        if (!isBound()) return "not-bound(等 onServiceConnected 后再试)";
        try {
            Class<?> common = cls(ctx, "com.stepos.ability.sdk.client.CommonConfig");
            Class<?> uiInfo = cls(ctx, "com.stepos.ability.bean.TaskUiInfo");
            // CommonConfig(String taskId, TaskUiInfo taskUiInfo, int priority, String parentTaskId, String condition, Bundle extra)
            Object commonConfig = common.getConstructor(String.class, uiInfo, int.class,
                    String.class, String.class, android.os.Bundle.class)
                    .newInstance(UUID.randomUUID().toString(), null, Integer.valueOf(2), null, null, null);

            Class<?> guiCls = cls(ctx, "com.stepos.ability.sdk.client.GuiTaskConfig");
            // GuiTaskConfig(String toolCallId, Surface surface, String conversionId, int guiTaskType,
            //               int startMode, String params, String modelName, CommonConfig commonConfig)
            Object guiConfig = guiCls.getConstructor(String.class, Surface.class, String.class,
                    int.class, int.class, String.class, String.class, common)
                    .newInstance(UUID.randomUUID().toString(), surface, "", Integer.valueOf(guiTaskType),
                            Integer.valueOf(startMode), params == null ? "" : params,
                            modelName == null ? "" : modelName, commonConfig);

            Class<?> kt = cls(ctx, "com.stepos.ability.sdk.client.GuiTaskConfigKt");
            Class<?> taskCfgCls = cls(ctx, "com.stepos.ability.bean.TaskConfig");
            Method toTaskConfig = kt.getMethod("toTaskConfig", guiCls, Context.class);
            Object taskConfig = toTaskConfig.invoke(null, guiConfig, ctx);

            Object mgr = sManager;
            Method submit = mgr.getClass().getMethod("submitTask", taskCfgCls);
            Object id = submit.invoke(mgr, taskConfig);
            HookBridge.log("ability submitGui taskId=" + id, null);
            return String.valueOf(id);
        } catch (Throwable t) {
            HookBridge.log("ability submitGui", t);
            return "error:" + t;
        }
    }

    /** 取消任务（TaskStatus.CANCELLED = 6，见方案文档 F41）。 */
    static String cancel(String taskId) {
        Object mgr = sManager;
        if (mgr == null) return "not-bound";
        try {
            Method m = mgr.getClass().getMethod("updateTaskStatusAndControl", String.class, int.class);
            m.invoke(mgr, taskId, Integer.valueOf(6));
            return "cancelled:" + taskId;
        } catch (Throwable t) {
            HookBridge.log("ability cancel", t);
            return "error:" + t;
        }
    }

    /** 当前活跃任务快照（字符串化，仅用于排查；字段含义未取证）。 */
    static String listActive() {
        Object mgr = sManager;
        if (mgr == null) return "not-bound";
        try {
            Object r = mgr.getClass().getMethod("listActiveTasks").invoke(mgr);
            return String.valueOf(r);
        } catch (Throwable t) {
            HookBridge.log("ability listActiveTasks", t);
            return "error:" + t;
        }
    }
}
