package com.lead.amoo;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * 密码/敏感输入与未完整声明支付操作的安全等待门禁：
 * 1. 检测支付确认按钮（立即支付/确认付款/确认转账/免密支付等）与用户指令是否完整声明支付要素；
 * 2. 检测密码/验证码/PIN 输入框；
 * 3. 需要人工介入时自动把虚拟屏任务拉到真屏，在悬浮图标上亮起提醒标志（! + 状态提示条），
 *    阻塞等待用户操作并点击悬浮窗「已完成，继续」（或「取消」）后无缝恢复当前智能体任务。
 */
final class UserWaitGate {
    private static final String TAG = "AmooUserWait";
    private static final int DEFAULT_TIMEOUT_SEC = 240;

    static final String KIND_PASSWORD = "password";
    static final String KIND_PAYMENT  = "payment";
    static final String KIND_CAPTCHA  = "captcha";
    static final String KIND_CONFIRM  = "confirm";

    private static final String[] PAY_CONFIRM_KEYWORDS = {
            "立即支付", "确认支付", "确认付款", "立即付款", "确认转账", "立即转账",
            "免密支付", "指纹支付", "刷脸支付", "确认打款", "确认扣款", "去支付", "去付款",
            "pay now", "confirm payment", "confirm pay", "complete payment"
    };

    private static final String[] PASSWORD_KEYWORDS = {
            "密码", "支付密码", "交易密码", "登录密码", "口令", "验证码", "短信码", "动态码",
            "安全码", "cvv", "password", "passcode", "pincode", "otp"
    };

    private static final Pattern AMOUNT_PAT = Pattern.compile(
            "(?:[¥￥$€]|RMB|CNY)\\s*\\d+(?:\\.\\d{1,2})?|\\d+(?:\\.\\d{1,2})?\\s*(?:元|块|块钱|人民币|美元|刀)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PAY_VERB_PAT = Pattern.compile(
            "(?:确认支付|直接支付|直接付款|帮我付|帮我支付|确认付款|确认转账|立即支付|直接转账|确认打款)");
    private static final Pattern PAY_METHOD_PAT = Pattern.compile(
            "(?:微信支付|支付宝|银行卡|余额|花呗|白条|信用卡|储蓄卡|零钱|云闪付|Apple\\s*Pay)",
            Pattern.CASE_INSENSITIVE);

    private static final Object LOCK = new Object();
    private static volatile PendingWait sActive;

    private UserWaitGate() { }

    static final class PendingWait {
        final String id;
        final String kind;
        final String title;
        final String message;
        final int slot;
        final long createdAt;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger outcome = new AtomicInteger(0); // 0=waiting, 1=done, 2=cancelled
        volatile String note = "";

        PendingWait(String id, String kind, String title, String message, int slot) {
            this.id = id;
            this.kind = kind;
            this.title = title;
            this.message = message;
            this.slot = slot;
            this.createdAt = System.currentTimeMillis();
        }
    }

    static final class PaymentAudit {
        final boolean isPayTap;
        final boolean complete;
        final String missingReason;

        PaymentAudit(boolean isPayTap, boolean complete, String missingReason) {
            this.isPayTap = isPayTap;
            this.complete = complete;
            this.missingReason = missingReason;
        }
    }

    /** 判断即将点击的控件是否属于最终支付/付款/转账确认按钮。 */
    static boolean isPaymentConfirmTap(String text, String desc) {
        String a = text == null ? "" : text.trim().toLowerCase(Locale.US);
        String b = desc == null ? "" : desc.trim().toLowerCase(Locale.US);
        if (a.isEmpty() && b.isEmpty()) return false;
        for (int i = 0; i < PAY_CONFIRM_KEYWORDS.length; i++) {
            String kw = PAY_CONFIRM_KEYWORDS[i];
            if ((!a.isEmpty() && a.contains(kw)) || (!b.isEmpty() && b.contains(kw))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 校验用户本轮指令是否完整声明了支付要素（明确授权动词 + 明确金额 + 明确支付方式）。
     * 任一缺失均视为「未完整声明的支付操作」，必须暂停等待人工核对确认。
     */
    static PaymentAudit auditPaymentTap(String tapText, String tapDesc, String userPrompt) {
        if (!isPaymentConfirmTap(tapText, tapDesc)) {
            return new PaymentAudit(false, true, "");
        }
        String p = userPrompt == null ? "" : userPrompt.trim();
        boolean hasVerb = !p.isEmpty() && PAY_VERB_PAT.matcher(p).find();
        boolean hasAmt = !p.isEmpty() && AMOUNT_PAT.matcher(p).find();
        boolean hasMethod = !p.isEmpty() && PAY_METHOD_PAT.matcher(p).find();
        if (hasVerb && hasAmt && hasMethod) {
            return new PaymentAudit(true, true, "");
        }
        StringBuilder miss = new StringBuilder();
        if (!hasVerb) miss.append("明确支付确认授权");
        if (!hasAmt) {
            if (miss.length() > 0) miss.append("、");
            miss.append("具体金额");
        }
        if (!hasMethod) {
            if (miss.length() > 0) miss.append("、");
            miss.append("支付方式");
        }
        return new PaymentAudit(true, false, "未完整声明：" + miss.toString());
    }

    /** 判断控件是否为密码/验证码/PIN 等敏感输入框。 */
    static boolean isPasswordFieldHint(String text, String desc, String id, boolean nodeIsPassword) {
        if (nodeIsPassword) return true;
        String joined = ((text == null ? "" : text) + " "
                + (desc == null ? "" : desc) + " "
                + (id == null ? "" : id)).toLowerCase(Locale.US).trim();
        if (joined.isEmpty()) return false;
        for (int i = 0; i < PASSWORD_KEYWORDS.length; i++) {
            if (joined.contains(PASSWORD_KEYWORDS[i])) return true;
        }
        return false;
    }

    /** 检查当前屏幕焦点输入框是否为密码/验证码敏感输入字段（纯函数版本，供单测与真机共用）。 */
    static boolean hasFocusedPasswordNode(String dumpJson) {
        try {
            if (dumpJson == null || dumpJson.isEmpty()) return false;
            JSONObject jo = new JSONObject(dumpJson);
            JSONArray nodes = jo.optJSONArray("nodes");
            if (nodes == null) return false;
            for (int i = 0; i < nodes.length(); i++) {
                JSONObject n = nodes.optJSONObject(i);
                if (n == null) continue;
                boolean focused = n.optBoolean("focused", false);
                boolean editable = n.optBoolean("editable", false);
                boolean isPwd = n.optBoolean("password", false);
                if (focused && (isPwd || (editable && isPasswordFieldHint(
                        n.optString("text", ""), n.optString("desc", ""), n.optString("id", ""), false)))) {
                    return true;
                }
            }
        } catch (Throwable ignore) { }
        return false;
    }

    static String normalizeKind(String raw) {
        if (raw == null) return KIND_CONFIRM;
        String k = raw.trim().toLowerCase(Locale.US);
        if (k.contains("pass") || k.contains("pwd") || k.contains("pin") || k.contains("密")) return KIND_PASSWORD;
        if (k.contains("pay") || k.contains("money") || k.contains("付") || k.contains("支") || k.contains("转")) return KIND_PAYMENT;
        if (k.contains("cap") || k.contains("otp") || k.contains("sms") || k.contains("验")) return KIND_CAPTCHA;
        return KIND_CONFIRM;
    }

    static String defaultTitle(String kind) {
        String k = normalizeKind(kind);
        if (KIND_PASSWORD.equals(k)) return "需手动输入密码";
        if (KIND_PAYMENT.equals(k)) return "待确认支付操作";
        if (KIND_CAPTCHA.equals(k)) return "需输入验证码/验证";
        return "等待人工确认操作";
    }

    static String shortBadgeLabel(String kind) {
        String k = normalizeKind(kind);
        if (KIND_PASSWORD.equals(k)) return "需输入密码";
        if (KIND_PAYMENT.equals(k)) return "待确认支付";
        if (KIND_CAPTCHA.equals(k)) return "需人工验证";
        if ("choice".equals(kind)) return "有待选问题";
        if ("approval".equals(kind)) return "等待权限审批";
        return "待你操作";
    }

    /**
     * 暂停当前任务，可选自动把虚拟屏任务拉到真屏，并在悬浮图标亮起提醒标志，
     * 等待用户操作完成后点击「已完成，继续」（或「取消」）。
     */
    static String waitForUser(Context ctx, String rawKind, String title, String message,
                              int slot, boolean pullToReal, int timeoutSec) {
        String kind = normalizeKind(rawKind);
        String effTitle = (title == null || title.trim().isEmpty()) ? defaultTitle(kind) : title.trim();
        String effMsg = (message == null || message.trim().isEmpty())
                ? "请亲自完成当前敏感操作，完成后点击悬浮标「已完成，继续」"
                : message.trim();
        int effTimeout = (timeoutSec > 10 && timeoutSec <= 600) ? timeoutSec : DEFAULT_TIMEOUT_SEC;

        // Pull target app onto physical real screen so the user can directly type password or inspect payment
        boolean pulledNow = false;
        if (pullToReal) {
            try {
                VsScreen.Slot s = VsScreen.getSlot(slot);
                if (s != null && s.displayId >= 0 && !s.pulled) {
                    String mv = VsScreen.moveTask(s.displayId, 0);
                    pulledNow = mv.contains("\"ok\":true");
                }
            } catch (Throwable ignore) { }
        }

        final String waitId = "wait-" + SystemClock.uptimeMillis();
        final PendingWait pw = new PendingWait(waitId, kind, effTitle, effMsg, slot);
        synchronized (LOCK) {
            if (sActive != null) {
                sActive.outcome.compareAndSet(0, 2);
                sActive.latch.countDown();
            }
            sActive = pw;
        }

        boolean canPull = false;
        try {
            VsScreen.Slot s = VsScreen.getSlot(slot);
            canPull = s != null && s.displayId >= 0 && !s.pulled;
        } catch (Throwable ignore) { }

        final Runnable onDone = new Runnable() {
            @Override public void run() {
                pw.outcome.compareAndSet(0, 1);
                pw.note = "用户点击已完成继续";
                pw.latch.countDown();
            }
        };
        final Runnable onCancel = new Runnable() {
            @Override public void run() {
                pw.outcome.compareAndSet(0, 2);
                pw.note = "用户点击取消";
                pw.latch.countDown();
            }
        };

        try {
            FloatWin.setAttention(ctx, kind, effTitle, effMsg, canPull, onDone, onCancel);
            Log.i(TAG, "waiting id=" + waitId + " kind=" + kind + " pulledNow=" + pulledNow + " timeout=" + effTimeout + "s");
            boolean signaled = pw.latch.await(effTimeout, TimeUnit.SECONDS);
            int out = pw.outcome.get();
            JSONObject res = new JSONObject();
            res.put("waitId", waitId);
            res.put("kind", kind);
            res.put("pulledToReal", pulledNow);
            if (signaled && out == 1) {
                res.put("ok", true);
                res.put("resumed", true);
                res.put("note", "用户已完成人工操作（" + effTitle + "），请先调用 vs_see 或 vs_nodes 确认最新界面后再继续任务");
                return res.toString();
            }
            if (signaled && out == 2) {
                res.put("ok", false);
                res.put("cancelled", true);
                res.put("error", "用户已取消该敏感操作（" + effTitle + "），请停止付款/敏感步骤并礼貌告知用户");
                return res.toString();
            }
            res.put("ok", false);
            res.put("timedOut", true);
            res.put("error", "等待用户人工操作超时（" + effTimeout + "s），任务已安全暂停");
            return res.toString();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return "{\"ok\":false,\"cancelled\":true,\"error\":\"等待被中断\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        } finally {
            synchronized (LOCK) {
                if (sActive == pw) sActive = null;
            }
            try { FloatWin.clearAttention(); } catch (Throwable ignore) { }
        }
    }

    /** 外部/HTTP 触发恢复或取消当前等待（供悬浮窗、快捷指令或自动化验证使用）。 */
    static String resumeActive(boolean cancel, String note) {
        PendingWait pw;
        synchronized (LOCK) {
            pw = sActive;
        }
        if (pw == null) {
            return "{\"ok\":false,\"error\":\"当前没有处于等待人工操作的任务\"}";
        }
        pw.note = note == null ? "" : note;
        pw.outcome.compareAndSet(0, cancel ? 2 : 1);
        pw.latch.countDown();
        try { FloatWin.clearAttention(); } catch (Throwable ignore) { }
        return "{\"ok\":true,\"waitId\":\"" + VsScreen.esc(pw.id)
                + "\",\"action\":\"" + (cancel ? "cancelled" : "resumed") + "\"}";
    }

    static String statusJson() {
        try {
            PendingWait pw;
            synchronized (LOCK) { pw = sActive; }
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("waiting", pw != null);
            o.put("floatAttention", FloatWin.hasAttention());
            if (pw != null) {
                o.put("waitId", pw.id);
                o.put("kind", pw.kind);
                o.put("title", pw.title);
                o.put("message", pw.message);
                o.put("slot", pw.slot);
                o.put("elapsedMs", Math.max(0L, System.currentTimeMillis() - pw.createdAt));
            }
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }
}
