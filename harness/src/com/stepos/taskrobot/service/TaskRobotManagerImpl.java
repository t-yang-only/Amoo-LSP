package com.stepos.taskrobot.service;

import com.stepos.taskrobot.common.ITaskProgressCallback;

import de.robv.android.xposed.XposedBridge;

import java.lang.reflect.Method;
import java.util.function.Supplier;

/**
 * 离线装置用替身：与真机 TaskRobotManagerImpl 的可观测契约一致 ——
 * 方法私有、签名 (String, ITaskProgressCallback)Z、无任何条件分支、
 * 打一行 "feature switch OFF"、回调 onTaskAction(..., "error", ..., "GUI 自动化功能暂未开放")、
 * 返回 true。唯一改动：方法体经 XposedBridge 分派，模拟 ART 的 hook 入口。
 */
public class TaskRobotManagerImpl {

    public static final String LABEL = "amoo";
    public static int originalRuns = 0;

    private boolean rejectIfDisabled(String taskId, ITaskProgressCallback cb) {
        Method m;
        try {
            m = TaskRobotManagerImpl.class.getDeclaredMethod("rejectIfDisabled", String.class, ITaskProgressCallback.class);
            m.setAccessible(true);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
        Supplier<Object> orig = new Supplier<Object>() {
            public Object get() { return original(taskId, cb); }
        };
        try {
            Object r = XposedBridge.runHooked(m, this, new Object[] { taskId, cb }, orig);
            return ((Boolean) r).booleanValue();
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    /** 原厂常量语义：无条件拒绝（真机 dex 里只有一个 if-eqz 判 callback 是否空）。 */
    private Boolean original(String taskId, ITaskProgressCallback cb) {
        originalRuns++;
        System.out.println("[TGT] feature switch OFF, reject startTask taskId=" + taskId);
        if (cb != null) {
            try {
                cb.onTaskAction(taskId, LABEL, "error", null, null, "GUI 自动化功能暂未开放");
            } catch (Throwable t) {
                System.out.println("[TGT] callback threw " + t);
            }
        }
        return Boolean.TRUE;
    }

    /** 驱动入口：像 ART 一样用反射跨越 private（不绕过 hook 分派）。 */
    public boolean callGate(String taskId, ITaskProgressCallback cb) {
        try {
            Method m = TaskRobotManagerImpl.class.getDeclaredMethod("rejectIfDisabled", String.class, ITaskProgressCallback.class);
            m.setAccessible(true);
            return ((Boolean) m.invoke(this, taskId, cb)).booleanValue();
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }
}
