package com.lead.amoo;

import android.graphics.Bitmap;
import android.os.SystemProperties;

import com.stepos.taskrobot.common.ITaskProgressCallback;
import com.stepos.taskrobot.service.TaskRobotManagerImpl;

import de.robv.android.xposed.XposedBridge;

import java.lang.reflect.Method;

/**
 * AbilityGate 离线判据：
 *   1) hook 能绑到真实方法名/签名（而不是静默装不上）；
 *   2) 只在 persist.stepx.guiagent == "1" 时短路成 false，且原实现与回调都不再执行；
 *   3) 属性为 0 / 未设 / 非 1 时行为与原厂逐项一致（拒绝 + 回调 + 原实现执行）。
 * 任何一条不成立，都会让对应的 ASSERT 变红。
 */
public final class GateHarness {

    static final String PROP = "persist.stepx.guiagent";
    static final String MSG = "GUI 自动化功能暂未开放";
    static final String TASK = "task-harness-1";

    static int pass = 0;
    static int fail = 0;

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("ASSERT " + name + " PASS");
        } else {
            fail++;
            System.out.println("ASSERT " + name + " FAIL");
        }
    }

    static final class Recorder implements ITaskProgressCallback {
        int calls = 0;
        String taskId = null;
        String action = null;
        String msg = null;

        public void onTaskAction(String t, String label, String act, String extra, Bitmap b, String message) {
            calls++;
            taskId = t;
            action = act;
            msg = message;
        }
    }

    public static void main(String[] a) throws Throwable {
        System.out.println("=== harness: ability gate ===");

        Method target = TaskRobotManagerImpl.class.getDeclaredMethod("rejectIfDisabled", String.class, ITaskProgressCallback.class);
        check("target_private", java.lang.reflect.Modifier.isPrivate(target.getModifiers()));
        check("target_returns_boolean", target.getReturnType() == boolean.class);
        check("target_two_params", target.getParameterTypes().length == 2);

        SystemProperties.set(PROP, "0");
        AbilityGate.install(GateHarness.class.getClassLoader());
        check("install_hooked", XposedBridge.hasHook(target));
        check("install_log", XposedBridge.lastLog().contains("#rejectIfDisabled"));

        caseProp("0", true);
        caseProp(null, true);
        caseProp("2", true);
        caseProp("true", true);
        caseProp("1", false);

        // 同一实例上属性来回切换：证明每次调用都重新读属性，不是装 hook 时读一次。
        TaskRobotManagerImpl impl = new TaskRobotManagerImpl();
        Recorder r = new Recorder();
        SystemProperties.set(PROP, "1");
        check("toggle:open_rejected", impl.callGate(TASK, r) == false);
        SystemProperties.set(PROP, "0");
        check("toggle:close_rejected", impl.callGate(TASK, r) == true);
        SystemProperties.set(PROP, "1");
        check("toggle:reopen_rejected", impl.callGate(TASK, r) == false);

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) {
            System.exit(1);
        }
    }

    static void caseProp(String propValue, boolean expectReject) throws Throwable {
        SystemProperties.set(PROP, propValue);
        TaskRobotManagerImpl impl = new TaskRobotManagerImpl();
        Recorder r = new Recorder();
        int before = TaskRobotManagerImpl.originalRuns;
        boolean rejected = impl.callGate(TASK, r);

        String tag = "prop=" + (propValue == null ? "<unset>" : propValue) + ":";
        check(tag + "rejected", rejected == expectReject);
        check(tag + "callback_calls", r.calls == (expectReject ? 1 : 0));
        check(tag + "original_runs", (TaskRobotManagerImpl.originalRuns - before) == (expectReject ? 1 : 0));
        if (expectReject) {
            check(tag + "callback_msg", MSG.equals(r.msg));
            check(tag + "callback_taskId", TASK.equals(r.taskId));
            check(tag + "callback_action", "error".equals(r.action));
        }
    }
}
