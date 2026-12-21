package com.lead.amoo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 熄屏后台任务推送与无头虚屏执行引擎：
 * - 物理屏幕熄灭（Dozing/Asleep）时也能通过 HTTP /vs/task/push 或广播触发任务；
 * - 持有 PowerManager.PARTIAL_WAKE_LOCK（仅唤醒 CPU/网络，绝不点亮物理屏）；
 * - 自动分配/复用解耦虚拟屏槽位、确保 vsui 在线、执行 App 启动 / 口令 / AI 智能体全流程；
 * - 结果自动归档至 /storage/emulated/0/LLM/tasks/logs/ 并推送系统通知（锁屏可见）。
 */
final class TaskPushEngine {
    private static final String TAG = "AmooTaskPush";
    private static final String CH_TASKS = "amoo_tasks";
    private static final int MAX_RECORDS = 30;
    private static final AtomicInteger SEQ = new AtomicInteger(0);
    private static final ExecutorService POOL = Executors.newFixedThreadPool(4);
    private static final LinkedHashMap<String, TaskRecord> RECORDS = new LinkedHashMap<String, TaskRecord>();

    static final class TaskRecord {
        final String id;
        final String title;
        final String task;
        final String app;
        final String mode;
        final boolean notify;
        final boolean autoClose;
        int slot;
        int displayId = -1;
        volatile String status = "queued";
        volatile boolean screenWasOff = false;
        volatile boolean screenStayedOff = false;
        volatile long startedAt = 0L;
        volatile long finishedAt = 0L;
        volatile String result = "";
        volatile String error = "";
        volatile String screenshotPath = "";
        volatile String logPath = "";
        volatile int nodeCount = 0;

        TaskRecord(String id, String title, String task, String app, String mode, int slot, boolean notify, boolean autoClose) {
            this.id = id;
            this.title = title;
            this.task = task;
            this.app = app;
            this.mode = mode;
            this.slot = slot;
            this.notify = notify;
            this.autoClose = autoClose;
        }

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("title", title);
            o.put("task", task);
            o.put("app", app);
            o.put("mode", mode);
            o.put("slot", slot);
            o.put("displayId", displayId);
            o.put("status", status);
            o.put("screenWasOff", screenWasOff);
            o.put("screenStayedOff", screenStayedOff);
            o.put("startedAt", startedAt);
            o.put("finishedAt", finishedAt);
            o.put("result", result);
            o.put("error", error);
            o.put("screenshotPath", screenshotPath);
            o.put("logPath", logPath);
            o.put("nodeCount", nodeCount);
            return o;
        }
    }

    private TaskPushEngine() { }

    static void handleIntent(Context ctx, Intent intent) {
        try {
            String task = intent.getStringExtra("task");
            String app = intent.getStringExtra("app");
            String title = intent.getStringExtra("title");
            String mode = intent.getStringExtra("mode");
            int slot = intent.getIntExtra("slot", 0);
            boolean notify = intent.getBooleanExtra("notify", true);
            boolean autoClose = intent.getBooleanExtra("auto_close", false);
            push(ctx, title, task, app, mode, slot, notify, autoClose, false);
        } catch (Throwable t) {
            Log.w(TAG, "handleIntent err: " + t);
        }
    }

    static String push(
            final Context ctx, String title, String task, String app, String mode,
            int reqSlot, boolean notify, boolean autoClose, boolean syncWait) {
        try {
            String cleanTask = task == null ? "" : task.trim();
            String cleanApp = app == null ? "" : app.trim();
            if (cleanTask.isEmpty() && cleanApp.isEmpty()) {
                return "{\"ok\":false,\"error\":\"缺少 task 或 app 参数\"}";
            }
            String effMode = (mode == null || mode.trim().isEmpty())
                    ? (!cleanTask.isEmpty() ? "agent" : "app")
                    : mode.trim().toLowerCase();
            String effTitle = (title != null && !title.trim().isEmpty())
                    ? title.trim()
                    : (!cleanTask.isEmpty() ? cut(cleanTask, 28) : ("启动 " + cleanApp));
            String id = "task-" + System.currentTimeMillis() + "-" + SEQ.incrementAndGet();
            final TaskRecord rec = new TaskRecord(id, effTitle, cleanTask, cleanApp, effMode, reqSlot, notify, autoClose);
            synchronized (RECORDS) {
                RECORDS.put(id, rec);
                while (RECORDS.size() > MAX_RECORDS) {
                    String firstKey = RECORDS.keySet().iterator().next();
                    RECORDS.remove(firstKey);
                }
            }

            Runnable job = new Runnable() {
                @Override public void run() { execute(ctx.getApplicationContext(), rec); }
            };
            if (syncWait) {
                job.run();
            } else {
                POOL.execute(job);
            }

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("task", rec.toJson());
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String statusJson(String id) {
        try {
            TaskRecord rec;
            synchronized (RECORDS) { rec = RECORDS.get(id); }
            if (rec == null) return "{\"ok\":false,\"error\":\"未找到任务: " + VsScreen.esc(id) + "\"}";
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("task", rec.toJson());
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String listJson() {
        try {
            List<TaskRecord> snap;
            synchronized (RECORDS) { snap = new ArrayList<TaskRecord>(RECORDS.values()); }
            JSONArray arr = new JSONArray();
            for (int i = snap.size() - 1; i >= 0; i--) {
                arr.put(snap.get(i).toJson());
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("count", arr.length());
            out.put("tasks", arr);
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    private static void execute(Context ctx, TaskRecord rec) {
        PowerManager.WakeLock wl = null;
        VsService.beginTask(ctx);
        rec.startedAt = System.currentTimeMillis();
        rec.status = "running";
        rec.screenWasOff = !VsUi.screenAwake();
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "amoo:task_push_" + rec.id);
                wl.setReferenceCounted(false);
                wl.acquire(10 * 60 * 1000L);
            }
            Log.i(TAG, "start " + rec.id + " mode=" + rec.mode + " screenWasOff=" + rec.screenWasOff + " slot=" + rec.slot);

            // 1. Ensure vsui (9300) is alive without waking physical screen
            VsUi.ensureWatcherRunning();

            // 2. Atomically allocate a free headless decoupled virtual display (zero parallel slot race!)
            boolean forceNew = (rec.slot <= 0);
            String cr = VsScreen.createSlot(ctx, rec.slot, forceNew, 0, 0, 0);
            JSONObject cj = new JSONObject(cr);
            if (!cj.optBoolean("ok", false)) {
                // If all MAX_SLOTS are occupied, fall back to activeSlot gracefully
                cr = VsScreen.createSlot(ctx, Math.max(1, VsScreen.activeSlotId()), false, 0, 0, 0);
                cj = new JSONObject(cr);
            }
            if (!cj.optBoolean("ok", false)) {
                throw new IllegalStateException("建虚屏失败: " + cj.optString("error", cr));
            }
            rec.slot = cj.optInt("slot", Math.max(1, rec.slot));
            rec.displayId = cj.optInt("displayId", VsScreen.displayId(rec.slot));

            // 3. Optional pre-launch app on this headless virtual display
            if (!rec.app.isEmpty()) {
                String lr = VsCmd.openByLabelOnSlot(ctx, rec.slot, rec.app);
                JSONObject lj = new JSONObject(lr);
                if (!lj.optBoolean("ok", false)) {
                    // Fallback: maybe rec.app is already a package name
                    String lr2 = VsScreen.launch(ctx, rec.slot, rec.app);
                    JSONObject lj2 = new JSONObject(lr2);
                    if (!lj2.optBoolean("ok", false)) {
                        throw new IllegalStateException("启动应用失败: " + lj2.optString("error", lr2));
                    }
                }
                Thread.sleep(1500L);
            }

            // 4. Execute mode payload
            if ("app".equals(rec.mode)) {
                String seeJson = VsScreen.see(ctx, rec.slot);
                JSONObject sj = new JSONObject(seeJson);
                rec.screenshotPath = sj.optString("path", "");
                String nodesJson = VsUi.dump(rec.displayId);
                JSONObject nj = new JSONObject(nodesJson);
                JSONArray ns = nj.optJSONArray("nodes");
                rec.nodeCount = ns == null ? 0 : ns.length();
                StringBuilder previewTexts = new StringBuilder();
                if (ns != null) {
                    int lim = Math.min(12, ns.length());
                    for (int i = 0; i < lim; i++) {
                        JSONObject item = ns.optJSONObject(i);
                        if (item == null) continue;
                        String t = item.optString("text", "").trim();
                        if (t.isEmpty()) t = item.optString("desc", "").trim();
                        if (!t.isEmpty()) {
                            if (previewTexts.length() > 0) previewTexts.append(" / ");
                            previewTexts.append(t);
                        }
                    }
                }
                rec.result = "无头虚屏(" + rec.slot + ", displayId=" + rec.displayId + ") 已启动 "
                        + rec.app + "，采集画面=" + (!rec.screenshotPath.isEmpty())
                        + "，节点数=" + rec.nodeCount
                        + (previewTexts.length() > 0 ? ("；界面摘录：" + cut(previewTexts.toString(), 180)) : "");
            } else if ("cmd".equals(rec.mode)) {
                rec.result = VsCmd.runOnSlot(ctx, rec.slot, rec.task);
                String seeJson = VsScreen.see(ctx, rec.slot);
                rec.screenshotPath = new JSONObject(seeJson).optString("path", "");
            } else {
                // Full AI agent execution inside ChatRelay targeting rec.slot
                String prompt = rec.task;
                if (!rec.app.isEmpty()) {
                    prompt = "已在虚屏槽位 " + rec.slot + " 打开了 " + rec.app + "。任务：" + rec.task;
                }
                rec.result = ChatRelay.runHeadlessTask(ctx, rec.id, rec.slot, prompt);
                try {
                    String seeJson = VsScreen.see(ctx, rec.slot);
                    rec.screenshotPath = new JSONObject(seeJson).optString("path", "");
                } catch (Throwable ignore) { }
            }

            rec.screenStayedOff = rec.screenWasOff && !VsUi.screenAwake();
            rec.status = "done";
            rec.finishedAt = System.currentTimeMillis();
            writeTaskLog(rec);
            if (rec.notify) postNotification(ctx, rec);
        } catch (Throwable t) {
            rec.status = "error";
            rec.error = String.valueOf(t);
            rec.finishedAt = System.currentTimeMillis();
            rec.screenStayedOff = rec.screenWasOff && !VsUi.screenAwake();
            Log.w(TAG, "task failed " + rec.id + ": " + t, t);
            try { writeTaskLog(rec); } catch (Throwable ignore) { }
            if (rec.notify) postNotification(ctx, rec);
        } finally {
            if (rec.autoClose && rec.slot > 0) {
                try { VsScreen.closeSlot(rec.slot, false); } catch (Throwable ignore) { }
            }
            if (wl != null && wl.isHeld()) {
                try { wl.release(); } catch (Throwable ignore) { }
            }
            VsService.endTask();
        }
    }

    private static void writeTaskLog(TaskRecord rec) {
        try {
            SimpleDateFormat dfDay = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            SimpleDateFormat dfTs = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            String rel = "tasks/logs/" + dfDay.format(new Date(rec.startedAt)) + "_" + rec.id + ".md";
            StringBuilder md = new StringBuilder();
            md.append("# 后台任务记录：").append(rec.title).append("\n\n");
            md.append("- **任务 ID**：`").append(rec.id).append("`\n");
            md.append("- **状态**：`").append(rec.status).append("`\n");
            md.append("- **模式**：`").append(rec.mode).append("`\n");
            md.append("- **虚屏**：slot=").append(rec.slot).append(" / displayId=").append(rec.displayId).append("\n");
            md.append("- **熄屏状态**：触发时熄屏=").append(rec.screenWasOff)
              .append("，全程保持熄屏=").append(rec.screenStayedOff).append("\n");
            md.append("- **时间**：").append(dfTs.format(new Date(rec.startedAt)))
              .append(" → ").append(dfTs.format(new Date(rec.finishedAt)))
              .append("（").append(Math.max(0, rec.finishedAt - rec.startedAt)).append(" ms）\n");
            if (!rec.app.isEmpty()) md.append("- **目标应用**：`").append(rec.app).append("`\n");
            if (!rec.screenshotPath.isEmpty()) md.append("- **截图**：`").append(rec.screenshotPath).append("`\n");
            if (rec.nodeCount > 0) md.append("- **节点数**：").append(rec.nodeCount).append("\n");
            md.append("\n## 任务内容\n\n").append(rec.task.isEmpty() ? "(直接启动应用)" : rec.task).append("\n");
            md.append("\n## 执行结果\n\n");
            if (!rec.result.isEmpty()) md.append(rec.result).append("\n");
            if (!rec.error.isEmpty()) md.append("\n**错误**：`").append(rec.error).append("`\n");
            KbStore.writeRaw(rel, md.toString(), false);
            rec.logPath = KbStore.absPath(rel);
        } catch (Throwable t) {
            Log.w(TAG, "writeTaskLog err: " + t);
        }
    }

    private static void postNotification(Context ctx, TaskRecord rec) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CH_TASKS, "Amoo 熄屏任务推送", NotificationManager.IMPORTANCE_HIGH);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);

            String head = ("done".equals(rec.status) ? "✓ " : "✗ ") + rec.title;
            String body = "done".equals(rec.status) ? cut(rec.result, 240) : cut(rec.error, 240);
            Notification n = new Notification.Builder(ctx, CH_TASKS)
                    .setSmallIcon(android.R.drawable.ic_menu_send)
                    .setContentTitle(head)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .build();
            nm.notify(0x9200 + (Math.abs(rec.id.hashCode()) % 500), n);
        } catch (Throwable t) {
            Log.w(TAG, "postNotification err: " + t);
        }
    }

    private static String cut(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) + "…" : s;
    }
}
