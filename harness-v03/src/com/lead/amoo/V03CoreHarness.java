package com.lead.amoo;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * Offline JVM unit test harness exercising REAL v0.3 production classes:
 *   Store, RouteThinkGate, ModelApi, KbStore, ChatRelay
 * Covers:
 *   1. Store defaults (64K ctx, auto-compress on, clean zero-secret defaults)
 *   2. RouteThinkGate official thinking level mapping (follow/off/low/medium/high/max)
 *   3. ModelApi image-model filtering (blocks image generators, preserves chat models)
 *   4. KbStore sandbox path normalization, traversal blocking, absPath, app path resolution
 *   5. ChatRelay conversation UUID isolation (/v1/conversation/create never reuses static cv-relay)
 *   6. ChatRelay 64K context budget & model cap auto-adaptation + HTTP 400 limit regex parsing
 *   7. ChatRelay loop compaction (keeps latest 2 screenshots live, preserves tool_calls pairing)
 *   8. ChatRelay step display names & structured step envelope (no redundant default slot suffix)
 *   9. ChatRelay binary-safe multipart upload (/v1/files/upload -> uploads_index.json & clear metadata)
 */
public final class V03CoreHarness {
    private static int pass = 0;
    private static int fail = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("ASSERT " + name + " PASS");
        } else {
            fail++;
            System.out.println("ASSERT " + name + " FAIL  " + detail);
        }
    }

    private static Object invokePrivate(Class<?> cls, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = cls.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    public static void main(String[] args) throws Throwable {
        // ---- 1. Store v0.3 defaults ----
        JSONObject def = Store.defaultsJson();
        check("store_ctx_default_64k", "65536".equals(Store.str(def, Store.K_CTX_TOKENS, "")), def.toString());
        check("store_ctx_compress_default_true", Store.bool(def, Store.K_CTX_COMPRESS, false), def.toString());
        check("store_image_base_clean", "".equals(Store.str(def, Store.K_IMAGE_BASE, "x")), Store.str(def, Store.K_IMAGE_BASE, ""));
        check("store_no_api_key_default", "".equals(Store.str(def, Store.K_API_KEY, "x")), "api_key not empty");

        // ---- 2. RouteThinkGate official thinking mapping ----
        check("think_follow_null", RouteThinkGate.mapOfficialThinking("follow") == null, "expected null");
        check("think_off", "off".equals(RouteThinkGate.mapOfficialThinking("off")), "");
        check("think_low", "low".equals(RouteThinkGate.mapOfficialThinking("low")), "");
        check("think_medium", "medium".equals(RouteThinkGate.mapOfficialThinking("medium")), "");
        check("think_high", "high".equals(RouteThinkGate.mapOfficialThinking("high")), "");
        check("think_max_to_xhigh", "xhigh".equals(RouteThinkGate.mapOfficialThinking("max")),
                String.valueOf(RouteThinkGate.mapOfficialThinking("max")));

        // ---- 3. ModelApi image-model filter ----
        JSONObject mCfg = Store.defaultsJson();
        mCfg.put(Store.K_IMAGE_MODEL, "custom-painter-v2");
        check("model_filter_image_exact", ModelApi.isImageModel("image", mCfg), "");
        check("model_filter_gpt_image", ModelApi.isImageModel("gpt-image-2-1k", mCfg), "");
        check("model_filter_flux", ModelApi.isImageModel("flux-pro-1.1", mCfg), "");
        check("model_filter_dalle", ModelApi.isImageModel("dall-e-3", mCfg), "");
        check("model_filter_configured", ModelApi.isImageModel("custom-painter-v2", mCfg), "");
        check("model_keep_deepseek", !ModelApi.isImageModel("deepseek", mCfg), "");
        check("model_keep_deepseek_pro", !ModelApi.isImageModel("deepseek-pro", mCfg), "");
        check("model_keep_gpt4o", !ModelApi.isImageModel("gpt-4o", mCfg), "");
        check("model_keep_claude", !ModelApi.isImageModel("claude-sonnet-4", mCfg), "");

        // ---- 4. KbStore path normalization & sandbox safety ----
        check("kb_norm_root", "".equals(KbStore.normalizeRel("/storage/emulated/0/LLM/")), "");
        check("kb_norm_abs_strip", "apps/demo.md".equals(KbStore.normalizeRel("/storage/emulated/0/LLM/apps/demo.md")), "");
        check("kb_norm_sdcard_strip", "uploads/a.png".equals(KbStore.normalizeRel("/sdcard/LLM/uploads/a.png")), "");
        check("kb_block_traversal_1", KbStore.normalizeRel("../etc/passwd") == null, "traversal not blocked");
        check("kb_block_traversal_2", KbStore.normalizeRel("apps/../../secret.txt") == null, "nested traversal not blocked");
        check("kb_block_nul", KbStore.normalizeRel("apps/a\0b.md") == null, "nul byte not blocked");
        check("kb_abs_path", "/storage/emulated/0/LLM/uploads/x.txt".equals(KbStore.absPath("uploads/x.txt")),
                KbStore.absPath("uploads/x.txt"));

        // ---- 5. ChatRelay unique conversation UUID isolation ----
        Context ctx = new Context();
        ChatRelay.Reply r1 = ChatRelay.route(ctx, "POST", "/v1/conversation/create", "", "{}");
        ChatRelay.Reply r2 = ChatRelay.route(ctx, "POST", "/v1/conversation/create", "", "{}");
        JSONObject j1 = new JSONObject(r1.body);
        JSONObject j2 = new JSONObject(r2.body);
        String id1 = j1.getJSONObject("data").optString("id", "");
        String id2 = j2.getJSONObject("data").optString("id", "");
        check("conv_create_200", r1.code == 200 && r2.code == 200, "code=" + r1.code);
        check("conv_create_uuid_prefix", id1.startsWith("agent:main:") && id1.length() > 30, id1);
        check("conv_create_unique", !id1.equals(id2) && !"cv-relay".equals(id1) && !"cv-relay".equals(id2), id1 + " vs " + id2);

        // ---- 6. ChatRelay 64K context budget & model limit adaptation ----
        JSONObject cfg64 = Store.defaultsJson();
        cfg64.put(Store.K_CTX_TOKENS, "65536");
        check("ctx_budget_deepseek_64k", ChatRelay.effectiveCtxBudget(cfg64, "deepseek") == 65536, "");
        check("ctx_budget_small_model_cap_32k", ChatRelay.effectiveCtxBudget(cfg64, "doubao-1.5-ui-tars") == 32768,
                String.valueOf(ChatRelay.effectiveCtxBudget(cfg64, "doubao-1.5-ui-tars")));
        check("ctx_budget_gpt4_cap_8k", ChatRelay.effectiveCtxBudget(cfg64, "gpt-4") == 8192,
                String.valueOf(ChatRelay.effectiveCtxBudget(cfg64, "gpt-4")));
        JSONObject cfg128 = Store.defaultsJson();
        cfg128.put(Store.K_CTX_TOKENS, "131072");
        check("ctx_budget_gpt4o_128k", ChatRelay.effectiveCtxBudget(cfg128, "gpt-4o") == 131072, "");
        check("ctx_budget_deepseek_capped_64k", ChatRelay.effectiveCtxBudget(cfg128, "deepseek") == 65536, "");

        int parsedCap = ((Integer) invokePrivate(ChatRelay.class, "parseContextLimitFromError",
                new Class<?>[]{String.class},
                "This model's maximum context length is 32768 tokens. However, your messages resulted in 41200 tokens.")).intValue();
        check("ctx_error_regex_32768", parsedCap == 32768, "got=" + parsedCap);
        int parsedCap2 = ((Integer) invokePrivate(ChatRelay.class, "parseContextLimitFromError",
                new Class<?>[]{String.class},
                "error: context_length_exceeded, limit is 16384")).intValue();
        check("ctx_error_regex_16384", parsedCap2 == 16384, "got=" + parsedCap2);
        boolean isCtxErr = ((Boolean) invokePrivate(ChatRelay.class, "isContextLengthError",
                new Class<?>[]{String.class}, "context_length_exceeded: too many tokens")).booleanValue();
        check("ctx_error_detect", isCtxErr, "");
        boolean isVisErr = ((Boolean) invokePrivate(ChatRelay.class, "isVisionUnsupportedError",
                new Class<?>[]{String.class}, "Invalid content type image_url: model does not support vision")).booleanValue();
        check("vision_error_detect", isVisErr, "");

        // ---- 7. ChatRelay loop compaction (image pruning + tool_call pairing safety) ----
        JSONArray loopMsgs = new JSONArray();
        JSONObject sys = new JSONObject(); sys.put("role", "system"); sys.put("content", "sys");
        JSONObject u0 = new JSONObject(); u0.put("role", "user"); u0.put("content", "start task");
        loopMsgs.put(sys); loopMsgs.put(u0);
        // Append 4 vision image messages + 10 tool call/response pairs to trigger compaction
        String bigPayload = repeat("A", 2000);
        for (int i = 1; i <= 10; i++) {
            JSONObject aMsg = new JSONObject();
            aMsg.put("role", "assistant");
            aMsg.put("content", "");
            JSONArray tcs = new JSONArray();
            JSONObject tc = new JSONObject();
            tc.put("id", "call_" + i);
            tc.put("type", "function");
            JSONObject fn = new JSONObject();
            fn.put("name", "vs_see");
            fn.put("arguments", "{\"slot\":\"1\"}");
            tc.put("function", fn);
            tcs.put(tc);
            aMsg.put("tool_calls", tcs);
            loopMsgs.put(aMsg);

            JSONObject tMsg = new JSONObject();
            tMsg.put("role", "tool");
            tMsg.put("tool_call_id", "call_" + i);
            tMsg.put("content", "{\"step\":" + i + ",\"data\":\"" + bigPayload + "\"}");
            loopMsgs.put(tMsg);

            if (i <= 4) {
                JSONObject imgMsg = new JSONObject();
                imgMsg.put("role", "user");
                JSONArray parts = new JSONArray();
                JSONObject tp = new JSONObject(); tp.put("type", "text"); tp.put("text", "shot #" + i);
                JSONObject ip = new JSONObject(); ip.put("type", "image_url");
                JSONObject iu = new JSONObject(); iu.put("url", "data:image/jpeg;base64,AAAA");
                ip.put("image_url", iu);
                parts.put(tp); parts.put(ip);
                imgMsg.put("content", parts);
                loopMsgs.put(imgMsg);
            }
        }
        int beforeLen = loopMsgs.length();
        invokePrivate(ChatRelay.class, "compactLoopMessages",
                new Class<?>[]{JSONArray.class, int.class, boolean.class},
                loopMsgs, Integer.valueOf(8192), Boolean.TRUE);
        int afterLen = loopMsgs.length();
        // Verify: folded shorter, no orphaned tool message without preceding assistant(tool_calls), <=2 live images
        int liveImages = 0;
        boolean orphanTool = false;
        for (int i = 0; i < loopMsgs.length(); i++) {
            JSONObject m = loopMsgs.optJSONObject(i);
            if ("tool".equals(m.optString("role"))) {
                JSONObject prev = i > 0 ? loopMsgs.optJSONObject(i - 1) : null;
                boolean prevValid = prev != null && ("tool".equals(prev.optString("role"))
                        || ("assistant".equals(prev.optString("role")) && prev.has("tool_calls")));
                if (!prevValid) orphanTool = true;
            }
            Object c = m.opt("content");
            if (c instanceof JSONArray) {
                JSONArray ps = (JSONArray) c;
                for (int j = 0; j < ps.length(); j++) {
                    if ("image_url".equals(ps.optJSONObject(j).optString("type"))) liveImages++;
                }
            }
        }
        check("compact_reduces_msgs", afterLen < beforeLen, "before=" + beforeLen + " after=" + afterLen);
        check("compact_prunes_old_images", liveImages <= 2, "liveImages=" + liveImages);
        check("compact_no_orphan_tool", !orphanTool, "orphan tool message after compaction");

        // ---- 8. ChatRelay step display & detailed step payload ----
        String sSee = (String) invokePrivate(ChatRelay.class, "buildStepDisplayName",
                new Class<?>[]{int.class, String.class, String.class},
                Integer.valueOf(3), "vs_see", "{\"slot\":\"1\"}");
        check("step_name_no_redundant_slot1", "步骤 #3 · 视觉查看屏幕".equals(sSee), "got=" + sSee);
        String sSee2 = (String) invokePrivate(ChatRelay.class, "buildStepDisplayName",
                new Class<?>[]{int.class, String.class, String.class},
                Integer.valueOf(4), "vs_see", "{\"slot\":\"2\"}");
        check("step_name_keeps_slot2", "步骤 #4 · 视觉查看屏幕 · 槽位2".equals(sSee2), "got=" + sSee2);
        String sTap = (String) invokePrivate(ChatRelay.class, "buildStepDisplayName",
                new Class<?>[]{int.class, String.class, String.class},
                Integer.valueOf(5), "vs_tap", "{\"fx\":0.23,\"fy\":0.14,\"slot\":\"1\"}");
        check("step_name_tap_coords", "步骤 #5 · 点击控件 · 坐标(0.23,0.14)".equals(sTap), "got=" + sTap);

        String payload = (String) invokePrivate(ChatRelay.class, "buildDetailedStepPayload",
                new Class<?>[]{int.class, String.class, String.class, String.class, String.class, int.class, int.class, String.class, long.class},
                Integer.valueOf(5), "vs_tap", sTap, "{\"fx\":0.23,\"fy\":0.14}", "{\"ok\":true}",
                Integer.valueOf(1), Integer.valueOf(11), "com.example.app", Long.valueOf(720L));
        JSONObject pObj = new JSONObject(payload);
        check("step_payload_structured", pObj.optInt("step") == 5 && pObj.optInt("displayId") == 11
                && pObj.optLong("elapsedMs") == 720L && pObj.optBoolean("ok", false), payload);

        // ---- 9. ChatRelay binary-safe multipart file upload ----
        String boundary = "----AmooTestBoundary1234";
        String mpBody = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"/tmp/notes_demo.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n"
                + "hello amoo public repo!\r\n"
                + "--" + boundary + "--\r\n";
        Map<String, String> hdrs = new HashMap<String, String>();
        hdrs.put("content-type", "multipart/form-data; boundary=" + boundary);
        ChatRelay.Reply upRep = ChatRelay.handleFileUpload(ctx, hdrs, mpBody.getBytes("UTF-8"));
        JSONObject upJson = new JSONObject(upRep.body);
        JSONObject upData = upJson.getJSONObject("data");
        check("upload_200_code0", upRep.code == 200 && upJson.optInt("code", -1) == 0, upRep.body);
        check("upload_filename_sanitized", "notes_demo.txt".equals(upData.optString("file_name")), upRep.body);
        check("upload_rel_path_clear", upData.optString("rel_path").startsWith("uploads/")
                && upData.optString("rel_path").endsWith("_notes_demo.txt"), upRep.body);
        check("upload_exact_bytes", upData.optInt("bytes") == "hello amoo public repo!".getBytes("UTF-8").length, upRep.body);

        // ---- 10. FsTools path sandbox & command risk audit (root default + non-root downgrade) ----
        check("fs_resolve_alias_cn", "/storage/emulated/0/Download/a.txt".equals(FsTools.resolvePath("下载/a.txt")), FsTools.resolvePath("下载/a.txt"));
        check("fs_resolve_sdcard", "/storage/emulated/0/Documents/b.md".equals(FsTools.resolvePath("/sdcard/Documents/b.md")), FsTools.resolvePath("/sdcard/Documents/b.md"));
        check("fs_sandbox_block_data", !FsTools.isInsideUserStorage("/data/data/com.termux/files"), "should block /data/data");
        check("fs_sandbox_block_system", !FsTools.isWritableSafe("/system/bin/sh"), "should block /system");
        check("fs_protect_root_dirs", !FsTools.isDeletableSafe("/storage/emulated/0/Download")
                && !FsTools.isDeletableSafe("/storage/emulated/0/DCIM")
                && FsTools.isDeletableSafe("/storage/emulated/0/Download/tmp.txt"), "protected dirs");
        // Hard blocks (active even in default root_cmd=true & full_access!)
        check("sys_audit_hard_block_mkfs", FsTools.auditSysCmdRisk("mkfs.ext4 /dev/block/sda1").startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("mkfs.ext4 /dev/block/sda1"));
        check("sys_audit_hard_block_fastboot", FsTools.auditSysCmdRisk("fastboot flash boot boot.img").startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("fastboot flash boot boot.img"));
        check("sys_audit_hard_block_reboot", FsTools.auditSysCmdRisk("reboot recovery").startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("reboot recovery"));
        check("sys_audit_hard_block_dd_dev", FsTools.auditSysCmdRisk("dd if=/dev/zero of=/dev/block/sda bs=4096").startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("dd if=/dev/zero of=/dev/block/sda bs=4096"));
        check("sys_audit_hard_block_rm_sys", FsTools.auditSysCmdRisk("rm -rf /system/bin").startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("rm -rf /system/bin"));
        // Non-root downgrade mode still blocks su/ksud/data_adb
        check("sys_audit_nonroot_block_su", FsTools.auditSysCmdRisk("su -c id", false).startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("su -c id", false));
        check("sys_audit_nonroot_block_ksud", FsTools.auditSysCmdRisk("ksud --version", false).startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("ksud --version", false));
        check("sys_audit_nonroot_block_data_adb", FsTools.auditSysCmdRisk("ls /data/adb", false).startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("ls /data/adb", false));
        // Expanded read-only diagnostic whitelist (zero popup stall in auto_review)
        check("sys_audit_readonly_ok", "SAFE_READONLY".equals(FsTools.auditSysCmdRisk("ls -la /storage/emulated/0/Download | head -n 5")),
                FsTools.auditSysCmdRisk("ls -la /storage/emulated/0/Download | head -n 5"));
        check("sys_audit_readonly_net_diag", "SAFE_READONLY".equals(FsTools.auditSysCmdRisk("ss -tunap | grep 443"))
                && "SAFE_READONLY".equals(FsTools.auditSysCmdRisk("logcat -d | tail -n 30"))
                && "SAFE_READONLY".equals(FsTools.auditSysCmdRisk("pm list packages | grep stepos"))
                && "SAFE_READONLY".equals(FsTools.auditSysCmdRisk("settings get global adb_enabled"))
                && "SAFE_READONLY".equals(FsTools.auditSysCmdRisk("dumpsys window windows | grep mCurrentFocus")), "");
        check("sys_audit_mutating_needs_approval", FsTools.auditSysCmdRisk("rm /storage/emulated/0/Download/a.txt").startsWith("NEEDS_APPROVAL:")
                && FsTools.auditSysCmdRisk("settings put global foo 1").startsWith("NEEDS_APPROVAL:")
                && FsTools.auditSysCmdRisk("pm uninstall com.demo.app").startsWith("NEEDS_APPROVAL:"),
                FsTools.auditSysCmdRisk("rm /storage/emulated/0/Download/a.txt"));
        check("sys_audit_redir_needs_approval", FsTools.auditSysCmdRisk("echo hi > /storage/emulated/0/Download/x.txt").startsWith("NEEDS_APPROVAL:"),
                FsTools.auditSysCmdRisk("echo hi > /storage/emulated/0/Download/x.txt"));

        // ---- 11. PermissionGate 4-mode policy engine ----
        check("perm_default_auto_review", "auto_review".equals(Store.str(def, Store.K_PERM_MODE, "")), Store.str(def, Store.K_PERM_MODE, ""));
        // ask mode: read allowed, edit/ui/exec prompt
        check("perm_ask_read_allow", PermissionGate.evaluatePolicy("ask", "fs_list", "{}", false).action == PermissionGate.ACT_ALLOW, "");
        check("perm_ask_edit_prompt", PermissionGate.evaluatePolicy("ask", "fs_move", "{\"from\":\"Download/a\",\"to\":\"Documents/a\"}", false).action == PermissionGate.ACT_PROMPT, "");
        check("perm_ask_ui_prompt", PermissionGate.evaluatePolicy("ask", "vs_tap", "{\"text\":\"服务\"}", false).action == PermissionGate.ACT_PROMPT, "");
        check("perm_ask_exec_prompt", PermissionGate.evaluatePolicy("ask", "sys_cmd", "{\"cmd\":\"ls\"}", false).action == PermissionGate.ACT_PROMPT, "");
        // accept_edits mode: edit allowed, ui/exec prompt
        check("perm_accept_edit_allow", PermissionGate.evaluatePolicy("accept_edits", "fs_move", "{\"from\":\"Download/a\",\"to\":\"Documents/a\"}", false).action == PermissionGate.ACT_ALLOW, "");
        check("perm_accept_ui_prompt", PermissionGate.evaluatePolicy("accept_edits", "vs_open", "{\"app\":\"今日校园\"}", false).action == PermissionGate.ACT_PROMPT, "");
        check("perm_accept_del_prompt", PermissionGate.evaluatePolicy("accept_edits", "fs_delete", "{\"path\":\"Download/a.txt\"}", false).action == PermissionGate.ACT_PROMPT, "");
        // auto_review mode: edit/ui/readonly-cmd allowed, delete/mutating-cmd prompt
        check("perm_review_edit_allow", PermissionGate.evaluatePolicy("auto_review", "fs_move", "{\"from\":\"Download/a\",\"to\":\"Documents/a\"}", false).action == PermissionGate.ACT_ALLOW, "");
        check("perm_review_ro_cmd_allow", PermissionGate.evaluatePolicy("auto_review", "sys_cmd", "{\"cmd\":\"df -h /storage/emulated/0\"}", false).action == PermissionGate.ACT_ALLOW, "");
        check("perm_review_mut_cmd_prompt", PermissionGate.evaluatePolicy("auto_review", "sys_cmd", "{\"cmd\":\"mv a b\"}", false).action == PermissionGate.ACT_PROMPT, "");
        check("perm_review_del_prompt", PermissionGate.evaluatePolicy("auto_review", "fs_delete", "{\"path\":\"Download/a.txt\"}", false).action == PermissionGate.ACT_PROMPT, "");
        // full_access mode: normal ops allowed, STILL hard-blocks destructive partition/flash & protected paths!
        check("perm_full_del_allow", PermissionGate.evaluatePolicy("full_access", "fs_delete", "{\"path\":\"Download/a.txt\"}", false).action == PermissionGate.ACT_ALLOW, "");
        check("perm_full_still_blocks_destructive", PermissionGate.evaluatePolicy("full_access", "sys_cmd", "{\"cmd\":\"mkfs.ext4 /dev/block/sda\"}", false).action == PermissionGate.ACT_DENY
                && PermissionGate.evaluatePolicy("full_access", "sys_cmd", "{\"cmd\":\"su -c id\"}", false, false).action == PermissionGate.ACT_DENY, "");
        check("perm_full_still_blocks_protected_dir", PermissionGate.evaluatePolicy("full_access", "fs_delete", "{\"path\":\"Download\"}", false).action == PermissionGate.ACT_DENY, "");

        // ---- 12. Dual Vision + Accessibility Node scoring & coord normalization ----
        String sampleDump = "{\"ok\":true,\"nodes\":["
                + "{\"text\":\"服务\",\"desc\":\"\",\"id\":\"header_title\",\"cls\":\"TextView\",\"clickable\":false,\"parentClickable\":false,\"enabled\":true,\"bounds\":[0,80,1200,200]},"
                + "{\"text\":\"服务\",\"desc\":\"服务标签\",\"id\":\"tab_service\",\"cls\":\"TextView\",\"clickable\":true,\"parentClickable\":true,\"enabled\":true,\"bounds\":[360,2480,540,2620]}"
                + "]}";
        // Vision hint near bottom tab (fx=0.38, fy=0.95) must pick bottom clickable tab, not top header!
        VsUi.NodeHit hitBottom = VsUi.scoreBestFromDump(sampleDump, "服务", "", 0.38, 0.95, 1200, 2670);
        check("dual_score_picks_clickable_near_hint", hitBottom != null && hitBottom.cy > 2400 && hitBottom.clickable,
                hitBottom == null ? "null" : ("cy=" + hitBottom.cy));
        String[] warn = new String[1];
        check("coord_norm_frac", VsCmd.normalizeCoordToPx(0.5, 1200, warn) == 600, "");
        check("coord_norm_percent", VsCmd.normalizeCoordToPx(50.0, 1200, warn) == 600, "got=" + VsCmd.normalizeCoordToPx(50.0, 1200, warn));
        check("coord_norm_pixel", VsCmd.normalizeCoordToPx(540.0, 1200, warn) == 540, "got=" + VsCmd.normalizeCoordToPx(540.0, 1200, warn));

        // ---- 13. Official auto bridge: AbilityGate arg parser & ChatRelay direct slash commands ----
        Map<String, Object> abArgs = new HashMap<String, Object>();
        abArgs.put("invokeParamsJson", "{\"method\":\"fs_move\",\"params\":{\"from\":\"Download/a.txt\",\"to\":\"Documents/\"}}");
        String[] parsedAb = AbilityBusBridge.extractMethodAndParams(abArgs);
        check("ability_extract_method", "fs_move".equals(parsedAb[0]) && parsedAb[1].contains("Download/a.txt"),
                parsedAb[0] + " / " + parsedAb[1]);
        check("ability_custom_names", AbilityGate.isCustomToolName("fs_move")
                && AbilityGate.isCustomToolName("sys_cmd")
                && AbilityGate.isCustomToolName("kb_read")
                && AbilityGate.isCustomToolName("vs_tap")
                && !AbilityGate.isCustomToolName("gui_agent"), "");
        check("direct_cmd_detect", ChatRelay.isDirectCommand("/fs ls Download")
                && ChatRelay.isDirectCommand("/sys df -h")
                && ChatRelay.isDirectCommand("/tools")
                && ChatRelay.isDirectCommand("vs:列出应用")
                && !ChatRelay.isDirectCommand("帮我查查课程表"), "");

        // ---- 14. DSML leaked tool_call recovery ----
        Map<Integer, String[]> dsmlCalls = new HashMap<Integer, String[]>();
        int dsmlN = ChatRelay.parseDsmlToolCalls(
                "<｜DSML｜ calls><｜DSML｜ invoke name=\"vs_tap\"><｜DSML｜ parameter name=\"text\" string=\"true\">学期理论课表</｜DSML｜ parameter><｜DSML｜ parameter name=\"slot\" string=\"true\">1</｜DSML｜ parameter></｜DSML｜ invoke></｜DSML｜ calls>",
                dsmlCalls);
        check("dsml_recovery_parses_call", dsmlN == 1 && "vs_tap".equals(dsmlCalls.get(0)[1])
                && dsmlCalls.get(0)[2].contains("学期理论课表"), "n=" + dsmlN);

        // ---- 15. Real-screen takeover & automatic background-to-virtual migration policy ----
        check("real_migrate_stay_same_app", !VsScreen.shouldMigrateRealSlotToVirtual(true, true, "com.demo.form", "com.demo.form", 5000L), "");
        check("real_migrate_grace_period", !VsScreen.shouldMigrateRealSlotToVirtual(true, true, "com.demo.form", "com.tencent.mm", 800L), "");
        check("real_migrate_ignore_ime", !VsScreen.shouldMigrateRealSlotToVirtual(true, true, "com.demo.form", "com.google.android.inputmethod.latin", 5000L), "");
        check("real_migrate_ignore_sysui", !VsScreen.shouldMigrateRealSlotToVirtual(true, true, "com.demo.form", "com.android.systemui", 5000L), "");
        check("real_migrate_on_other_app", VsScreen.shouldMigrateRealSlotToVirtual(true, true, "com.demo.form", "com.tencent.mm", 3000L), "");
        check("real_migrate_on_home_launcher", VsScreen.shouldMigrateRealSlotToVirtual(true, true, "com.demo.form", "com.stepos.ailauncher", 3000L), "");
        check("pulled_non_takeover_keeps_launcher", !VsScreen.shouldMigrateRealSlotToVirtual(true, false, "com.demo.form", "com.stepos.ailauncher", 6000L), "");

        // ---- 16. Password & incomplete payment safety detection ----
        check("pay_detect_confirm_btn", UserWaitGate.isPaymentConfirmTap("立即支付", "")
                && UserWaitGate.isPaymentConfirmTap("", "确认付款 ¥99")
                && !UserWaitGate.isPaymentConfirmTap("加入购物车", ""), "");
        UserWaitGate.PaymentAudit payIncomplete = UserWaitGate.auditPaymentTap("立即支付", "", "帮我买一杯咖啡");
        check("pay_incomplete_pauses", payIncomplete.isPayTap && !payIncomplete.complete
                && payIncomplete.missingReason.contains("金额") && payIncomplete.missingReason.contains("支付方式"),
                payIncomplete.missingReason);
        UserWaitGate.PaymentAudit payComplete = UserWaitGate.auditPaymentTap("立即支付", "", "确认支付 28.5元，用微信支付买这杯美式");
        check("pay_complete_allowed", payComplete.isPayTap && payComplete.complete, payComplete.missingReason);
        check("pwd_hint_detect", UserWaitGate.isPasswordFieldHint("请输入支付密码", "", "", false)
                && UserWaitGate.isPasswordFieldHint("", "", "et_sms_otp", false)
                && !UserWaitGate.isPasswordFieldHint("请输入姓名", "", "et_name", false), "");
        String pwdDump = "{\"ok\":true,\"nodes\":[{\"text\":\"\",\"desc\":\"密码\",\"editable\":true,\"focused\":true,\"password\":true,\"bounds\":[100,400,900,520]}]}";
        String plainDump = "{\"ok\":true,\"nodes\":[{\"text\":\"张三\",\"desc\":\"姓名\",\"editable\":true,\"focused\":true,\"bounds\":[100,400,900,520]}]}";
        check("pwd_focused_node_detect", UserWaitGate.hasFocusedPasswordNode(pwdDump)
                && !UserWaitGate.hasFocusedPasswordNode(plainDump), "");

        // ---- 17. Interactive ask_user options parsing & non-terminating result envelope ----
        java.util.List<AskUserGate.QuestionSpec> q1 = AskUserGate.parseQuestions(
                "{\"question\":\"请选择提交方式\",\"subtitle\":\"填表完成后\",\"options\":[\"仅保存草稿\",\"直接提交\"]}");
        check("ask_parse_array_opts", q1.size() == 1 && q1.get(0).options.size() == 2
                && "仅保存草稿".equals(q1.get(0).options.get(0)) && !q1.get(0).multiSelect, "");
        java.util.List<AskUserGate.QuestionSpec> q2 = AskUserGate.parseQuestions(
                "{\"question\":\"选择导出格式\",\"multi_select\":true,\"options\":\"PDF | Markdown | Word\"}");
        check("ask_parse_delimited_opts", q2.size() == 1 && q2.get(0).options.size() == 3 && q2.get(0).multiSelect, "");
        String askRes = AskUserGate.buildResultJson("ask-1", "native_card", java.util.Arrays.asList("仅保存草稿"), false, false);
        JSONObject askResObj = new JSONObject(askRes);
        check("ask_result_envelope", askResObj.optBoolean("ok", false)
                && "native_card".equals(askResObj.optString("via"))
                && "仅保存草稿".equals(askResObj.optString("selected"))
                && askResObj.optString("note").contains("继续"), askRes);

        // ---- 18. PermissionGate & AbilityGate support for new tools ----
        check("perm_ask_user_read_allow", PermissionGate.evaluatePolicy("ask", "ask_user", "{}", false).action == PermissionGate.ACT_ALLOW, "");
        check("perm_wait_user_read_allow", PermissionGate.evaluatePolicy("ask", "vs_wait_user", "{}", false).action == PermissionGate.ACT_ALLOW, "");
        check("perm_attach_real_ui_prompt_in_ask", PermissionGate.evaluatePolicy("ask", "vs_attach_real", "{}", false).action == PermissionGate.ACT_PROMPT, "");
        check("perm_attach_real_allow_in_review", PermissionGate.evaluatePolicy("auto_review", "vs_attach_real", "{}", false).action == PermissionGate.ACT_ALLOW, "");
        check("ability_accepts_ask_user", AbilityGate.isCustomToolName("ask_user")
                && AbilityGate.isCustomToolName("vs_attach_real")
                && AbilityGate.isCustomToolName("vs_wait_user"), "");

        // ---- 19. Virtual display close: optional kill_app + protected package safety ----
        check("store_close_kill_default_false", !Store.bool(def, Store.K_CLOSE_KILL_APP, true), "");
        check("close_kill_override_wins", RealScreenPolicy.resolveKillAppOnClose(Boolean.TRUE, false)
                && !RealScreenPolicy.resolveKillAppOnClose(Boolean.FALSE, true)
                && !RealScreenPolicy.resolveKillAppOnClose(null, false)
                && RealScreenPolicy.resolveKillAppOnClose(null, true), "");
        check("force_stop_protects_core_pkgs", RealScreenPolicy.canForceStopPackage("com.wisedu.cpdaily")
                && !RealScreenPolicy.canForceStopPackage("com.stepos.ailauncher")
                && !RealScreenPolicy.canForceStopPackage("com.android.systemui")
                && !RealScreenPolicy.canForceStopPackage("com.lead.amoo")
                && !RealScreenPolicy.canForceStopPackage("com.lead.vsui"), "");

        // ---- 20. Official auto bridge (stepclaw.exec wire guide, compact nodes, tool labels) ----
        OfficialAutoBridge.resetSessionsForTest();
        String userPrompt = "打开淘宝看看我最近一个月的消费";
        String aug1 = OfficialAutoBridge.augmentOfficialMessageContent(userPrompt, true, false);
        check("official_aug_preserves_prefix", aug1 != null && aug1.startsWith(userPrompt)
                && aug1.contains(OfficialAutoBridge.GUIDE_MARKER)
                && aug1.contains("stepclaw.exec") && aug1.contains(".amoo_tool.py"), "");
        String augDisabled = OfficialAutoBridge.augmentOfficialMessageContent(userPrompt, false, false);
        check("official_aug_disabled_noop", userPrompt.equals(augDisabled), "");
        String augDup = OfficialAutoBridge.augmentOfficialMessageContent(aug1, true, false);
        check("official_aug_no_double_marker", aug1.equals(augDup), "");
        check("official_sid_dedup_first", !OfficialAutoBridge.hasInjectedSession("sid-1")
                && OfficialAutoBridge.markSessionInjected("sid-1")
                && OfficialAutoBridge.hasInjectedSession("sid-1")
                && !OfficialAutoBridge.markSessionInjected("sid-1"), "");

        String compactRaw = "{\"ok\":true,\"nodes\":["
                + "{\"text\":\"\",\"desc\":\"\",\"id\":\"root\",\"clickable\":false,\"bounds\":[0,0,1200,2670]},"
                + "{\"text\":\"我的淘宝\",\"desc\":\"我的淘宝\",\"id\":\"tab_my\",\"clickable\":true,\"bounds\":[960,2480,1180,2640]},"
                + "{\"text\":\"我的淘宝\",\"desc\":\"\",\"id\":\"tab_my_tv\",\"clickable\":false,\"parentClickable\":true,\"bounds\":[965,2485,1175,2635]},"
                + "{\"text\":\"实付款 ¥128.50\",\"desc\":\"\",\"id\":\"price\",\"clickable\":false,\"bounds\":[100,400,500,460]},"
                + "{\"text\":\"隐藏\",\"desc\":\"\",\"id\":\"zero\",\"clickable\":true,\"bounds\":[0,0,0,0]}"
                + "]}";
        JSONObject compactObj = OfficialAutoBridge.compactNodesSummary(compactRaw, 1200, 2670, 20);
        JSONArray cNodes = compactObj.optJSONArray("nodes");
        check("official_compact_filters_and_dedups", compactObj.optBoolean("ok", false)
                && cNodes != null && cNodes.length() == 2
                && "实付款 ¥128.50".equals(cNodes.optJSONObject(0).optString("t"))
                && "我的淘宝".equals(cNodes.optJSONObject(1).optString("t"))
                && cNodes.optJSONObject(1).optInt("c") == 1
                && cNodes.optJSONObject(1).optDouble("fx", 0.0) > 0.85
                && cNodes.optJSONObject(1).optDouble("fy", 0.0) > 0.90, compactObj.toString());

        String lblList = OfficialAutoBridge.resolveOfficialToolLabel("nodes", "{\"action\":\"list\"}");
        check("official_lbl_nodes_list", "发现手机节点".equals(lblList), String.valueOf(lblList));
        String lblTap = OfficialAutoBridge.resolveOfficialToolLabel("nodes",
                "{\"action\":\"invoke\",\"invokeCommand\":\"stepclaw.exec\",\"invokeParamsJson\":\"{\\\"command\\\":[\\\"python3\\\",\\\"/root/.openclaw/workspace/.amoo_tool.py\\\",\\\"vs_tap\\\",\\\"{\\\\\\\"text\\\\\\\":\\\\\\\"我的淘宝\\\\\\\"}\\\"]}\"}");
        check("official_lbl_bridge_tap", "点击控件 · 我的淘宝".equals(lblTap), String.valueOf(lblTap));
        String lblFs = OfficialAutoBridge.resolveOfficialToolLabel("nodes",
                "{\"action\":\"invoke\",\"invokeCommand\":\"stepclaw.exec\",\"invokeParamsJson\":\"{\\\"command\\\":[\\\"python3\\\",\\\"/root/.openclaw/workspace/.amoo_tool.py\\\",\\\"fs_list\\\",\\\"{\\\\\\\"path\\\\\\\":\\\\\\\"Download\\\\\\\"}\\\"]}\"}");
        check("official_lbl_bridge_fs", "列出文件 · Download".equals(lblFs), String.valueOf(lblFs));
        String lblScLs = OfficialAutoBridge.resolveOfficialToolLabel("nodes",
                "{\"action\":\"invoke\",\"invokeCommand\":\"stepclaw.exec\",\"invokeParamsJson\":\"{\\\"tool\\\":\\\"ls\\\",\\\"paths\\\":[\\\"/sdcard/Download\\\"]}\"}");
        check("official_lbl_stepclaw_ls", "列出文件 · Download".equals(lblScLs), String.valueOf(lblScLs));
        String lblSearch = OfficialAutoBridge.resolveOfficialToolLabel("nodes",
                "{\"action\":\"invoke\",\"invokeCommand\":\"stepclaw.exec\",\"invokeParamsJson\":\"{\\\"command\\\":[\\\"python3\\\",\\\"/root/.openclaw/workspace/.amoo_tool.py\\\",\\\"vs_search\\\",\\\"{\\\\\\\"query\\\\\\\":\\\\\\\"X热榜\\\\\\\"}\\\"]}\"}");
        check("official_lbl_bridge_tavily", "Tavily 联网搜索 · X热榜".equals(lblSearch), String.valueOf(lblSearch));
        String augTavOn = OfficialAutoBridge.augmentOfficialMessageContent("可以用这个Tavily吗", true, false, true, true);
        check("official_tavily_ready_guide", augTavOn != null && augTavOn.contains("Tavily") && augTavOn.contains("vs_search"), "");
        String augTavOff = OfficialAutoBridge.augmentOfficialMessageContent("可以用这个Tavily吗", true, false, false, false);
        check("official_tavily_off_guide", augTavOff != null && augTavOff.contains("未启用自定义 Tavily") && !augTavOff.contains("预配用户 Tavily API Key"), "");
        String augTavTurn2 = OfficialAutoBridge.augmentOfficialMessageContent("可以用这个Tavily吗", true, true, true, true);
        check("official_tavily_turn2_hint", augTavTurn2 != null && augTavTurn2.contains(OfficialAutoBridge.TAVILY_HINT_MARKER)
                && augTavTurn2.contains("vs_search"), "");
        String augTavTurn2Off = OfficialAutoBridge.augmentOfficialMessageContent("可以用这个Tavily吗", true, true, false, true);
        check("official_tavily_turn2_off_noop", "可以用这个Tavily吗".equals(augTavTurn2Off), "");
        String pyBridge = OfficialAutoBridge.buildToolBridgePythonScript();
        check("official_bridge_py_clean", pyBridge.contains("/vs/tool") && pyBridge.contains("X-Amoo-Vs")
                && pyBridge.contains("'compact': True") && !pyBridge.contains("sk-"), "");
        check("official_b64_roundtrip", "aGVsbG8=".equals(OfficialAutoBridge.encodeBase64("hello".getBytes("UTF-8"))), "");

        // ---- 21. AiReviewer (替我批准 -> 我的 AI 审批 + 完整脚本提取与脱敏) ----
        check("store_ai_review_defaults", !Store.bool(def, Store.K_AI_REVIEW_ON, true)
                && "high_risk".equals(Store.str(def, Store.K_AI_REVIEW_SCOPE, "")), "");
        JSONObject aiCfg = Store.defaultsJson();
        aiCfg.put(Store.K_AI_REVIEW_ON, "true");
        aiCfg.put(Store.K_BASE_URL, "https://api.example.com/v1");
        aiCfg.put(Store.K_THIRD_MODEL, "reviewer-mini");
        AiReviewer.ReviewConfig rc1 = AiReviewer.resolveConfig(aiCfg);
        check("ai_review_cfg_fallback", rc1.enabled && rc1.isReady() && "reviewer-mini".equals(rc1.model)
                && "https://api.example.com/v1/chat/completions".equals(AiReviewer.buildCompletionsUrl(rc1.baseUrl)), "");
        PermissionGate.PolicyResult prSys = PermissionGate.evaluatePolicy("auto_review", "sys_cmd", "{\"cmd\":\"ls /storage/emulated/0\"}", false);
        PermissionGate.PolicyResult prHard = PermissionGate.evaluatePolicy("auto_review", "sys_cmd", "{\"cmd\":\"mkfs.ext4 /dev/block/sda\"}", false);
        PermissionGate.PolicyResult prTap = PermissionGate.evaluatePolicy("auto_review", "vs_tap", "{\"text\":\"确认\"}", false);
        PermissionGate.PolicyResult prShWrite = PermissionGate.evaluatePolicy("auto_review", "fs_write", "{\"path\":\"tmp/run.sh\",\"content\":\"#!/bin/sh\\necho hi\"}", false);
        check("ai_review_scope_high_risk", AiReviewer.shouldUseAiReview("auto_review", aiCfg, "sys_cmd", "{\"cmd\":\"ls\"}", prSys)
                && !AiReviewer.shouldUseAiReview("auto_review", aiCfg, "sys_cmd", "{\"cmd\":\"mkfs.ext4 /dev/block/sda\"}", prHard)
                && !AiReviewer.shouldUseAiReview("auto_review", aiCfg, "vs_tap", "{\"text\":\"确认\"}", prTap)
                && AiReviewer.shouldUseAiReview("auto_review", aiCfg, "fs_write", "{\"path\":\"tmp/run.sh\",\"content\":\"#!/bin/sh\\necho hi\"}", prShWrite), "");
        aiCfg.put(Store.K_AI_REVIEW_SCOPE, AiReviewer.SCOPE_ALL_MUTATING);
        check("ai_review_scope_all_mutating", AiReviewer.shouldUseAiReview("auto_review", aiCfg, "vs_tap", "{\"text\":\"确认\"}", prTap)
                && !AiReviewer.shouldUseAiReview("ask", aiCfg, "vs_tap", "{\"text\":\"确认\"}", prTap), "");

        // Script file body extraction + secret redaction
        java.io.File scriptTmpDir = new java.io.File(System.getProperty("java.io.tmpdir"), "amoo_script_test_" + System.nanoTime());
        scriptTmpDir.mkdirs();
        java.io.File testSh = new java.io.File(scriptTmpDir, "job.sh");
        java.io.FileOutputStream sfos = new java.io.FileOutputStream(testSh);
        sfos.write("#!/bin/sh\necho cleanup\n# Bearer secretTokenValue123456\n".getBytes("UTF-8"));
        sfos.close();
        String extractedScript = AiReviewer.extractExecutionScript("sys_cmd",
                "{\"cmd\":\"sh " + testSh.getAbsolutePath().replace("\\", "/") + "\"}", scriptTmpDir);
        check("ai_review_extracts_script_body_and_redacts", extractedScript.contains("[关联脚本文件内容:")
                && extractedScript.contains("echo cleanup")
                && extractedScript.contains("Bearer ***")
                && !extractedScript.contains("secretTokenValue123456"), extractedScript);
        testSh.delete();
        scriptTmpDir.delete();

        AiReviewer.ReviewResult rrAllow = AiReviewer.parseReviewContent("<think>safe check</think>\n```json\n{\"decision\":\"ALLOW\",\"risk\":\"low\",\"reason\":\"只读统计\"}\n```", "m1");
        AiReviewer.ReviewResult rrDeny = AiReviewer.parseReviewContent("{\"decision\":\"DENY\",\"risk\":\"high\",\"reason\":\"恶意删除\"}", "m1");
        AiReviewer.ReviewResult rrBad = AiReviewer.parseReviewContent("not json at all", "m1");
        check("ai_review_parse_verdicts", rrAllow.decision == AiReviewer.DECISION_ALLOW && "只读统计".equals(rrAllow.reason)
                && rrDeny.decision == AiReviewer.DECISION_DENY && "恶意删除".equals(rrDeny.reason)
                && rrBad.decision == AiReviewer.DECISION_ASK_USER, "");

        // ---- 22. AuditStore (行为统计 / Token 统计 / 命令统计 / 详细溯源日志 / 导出) ----
        java.io.File auditTmp = new java.io.File(System.getProperty("java.io.tmpdir"), "amoo_audit_test_" + System.nanoTime());
        java.io.File exportTmp = new java.io.File(System.getProperty("java.io.tmpdir"), "amoo_export_test_" + System.nanoTime());
        auditTmp.mkdirs();
        check("audit_redact_secrets", "key=Bearer *** tok=X-Amoo-Vs: ***".equals(
                AuditStore.redactSecrets("key=Bearer abcdef1234567890 tok=X-Amoo-Vs: tok987654321")), "");
        check("audit_cmd_bin_extract", "python3".equals(AuditStore.extractCommandBin("sys_cmd", "FOO=1 /usr/bin/python3 run.py | head -n 5"))
                && "cmd".equals(AuditStore.toolCategory("sys_cmd"))
                && "ui".equals(AuditStore.toolCategory("vs_tap")), "");
        AuditStore.recordTurn(auditTmp, "official_auto", "sid-a1", "official:auto", "查看磁盘空间", "max", true, 1200L, "");
        AuditStore.recordTokenUsage(auditTmp, "custom_relay", "chat", "sid-a1", "deepseek-pro", 1000, 250, 100, 50, true, 800L);
        AuditStore.recordTokenUsage(auditTmp, "official_auto", "ai_reviewer", "sid-a1", "reviewer-mini", 400, 60, 0, 0, true, 300L);
        AuditStore.recordApproval(auditTmp, "official_auto", "sid-a1", "auto_review", "ai_reviewer", "reviewer-mini",
                "sys_cmd", "low", "[执行命令]\ndf -h /storage/emulated/0", "{\"cmd\":\"df -h /storage/emulated/0\"}",
                "查看磁盘空间", "allow", "安全只读磁盘查询", 300L, 400, 60, 460);
        AuditStore.recordAction(auditTmp, "official_auto", "sid-a1", "official:auto",
                "sys_cmd", "{\"cmd\":\"df -h /storage/emulated/0\"}", "[执行命令]\ndf -h /storage/emulated/0",
                "查看磁盘空间", true, 0, 45L, "{\"ok\":true,\"output\":\"Filesystem...\"}");
        AuditStore.recordAction(auditTmp, "official_auto", "sid-a1", "official:auto",
                "vs_tap", "{\"text\":\"我的\"}", "", "打开微信", true, 0, 120L, "{\"ok\":true}");

        JSONObject sumObj = new JSONObject(AuditStore.summaryJson(auditTmp));
        check("audit_summary_aggregates", sumObj.optBoolean("ok", false)
                && sumObj.getJSONObject("behavior").optLong("turns_total") == 1L
                && sumObj.getJSONObject("behavior").optLong("actions_total") == 2L
                && sumObj.getJSONObject("behavior").getJSONObject("approvals").optLong("ai_allow") == 1L
                && sumObj.getJSONObject("tokens").optLong("total_tokens") == 1710L
                && sumObj.getJSONObject("tokens").optLong("reasoning_tokens") == 100L
                && sumObj.getJSONObject("tokens").getJSONObject("by_purpose").getJSONObject("ai_reviewer").optLong("total") == 460L
                && sumObj.getJSONObject("commands").optLong("total") == 1L
                && sumObj.getJSONObject("commands").optLong("ai_approved") == 1L
                && sumObj.getJSONObject("commands").getJSONObject("by_bin").optLong("df") == 1L, sumObj.toString());

        JSONObject qAi = new JSONObject(AuditStore.queryLogsJson(auditTmp, "ai_review", "df -h", "", 10));
        check("audit_query_filter_ai_review", qAi.optBoolean("ok", false) && qAi.optInt("count") == 1
                && "安全只读磁盘查询".equals(qAi.getJSONArray("events").getJSONObject(0).optString("reason")), qAi.toString());
        JSONObject expObj = new JSONObject(AuditStore.exportToStorage(auditTmp, exportTmp));
        check("audit_export_works", expObj.optBoolean("ok", false) && expObj.optInt("events_exported") >= 5
                && new java.io.File(expObj.optString("log_path")).isFile(), expObj.toString());
        AuditStore.clearAll(auditTmp);
        AuditStore.clearAll(exportTmp);
        auditTmp.delete();
        exportTmp.delete();

        // ---- 23. VisionEye (视觉 + 控件同步双方案解析与融合) ----
        JSONObject visParsed = VisionEye.parseVisionResponse(
                "<think>check wallet</think>\n```json\n{\"page\":\"微信首页\",\"blank\":false,\"summary\":\"底部有微信/通讯录/发现/我四个标签\",\"texts\":[\"微信\",\"我\"],\"elements\":[{\"t\":\"我\",\"d\":\"tab\",\"fx\":88,\"fy\":96},{\"t\":\"服务\",\"d\":\"item\",\"fx\":0.50,\"fy\":0.32}]}\n```",
                "vision-pro", 450L);
        check("vision_parse_and_norm_pct", visParsed.optBoolean("ok", false)
                && "微信首页".equals(visParsed.optString("page"))
                && visParsed.getJSONArray("elements").length() == 2
                && Math.abs(visParsed.getJSONArray("elements").getJSONObject(0).optDouble("fx", 0.0) - 0.88) < 0.01, visParsed.toString());
        JSONArray a11yMock = new JSONArray("[{\"t\":\"我\",\"c\":1,\"fx\":0.875,\"fy\":0.958},{\"t\":\"搜索\",\"c\":1,\"fx\":0.82,\"fy\":0.06}]");
        JSONArray fused = VisionEye.fuseDualChannels(a11yMock, visParsed.getJSONArray("elements"), 20);
        check("vision_dual_channel_fusion", fused.length() == 3
                && "both".equals(fused.getJSONObject(0).optString("src"))
                && "a11y".equals(fused.getJSONObject(1).optString("src"))
                && "vision".equals(fused.getJSONObject(2).optString("src"))
                && "服务".equals(fused.getJSONObject(2).optString("t")), fused.toString());

        // ---- 24. Virtual-screen vs Physical-screen Conflict Policy (微信冲突礼让 + 主页键自动恢复) ----
        check("conflict_none_on_virtual", RealScreenPolicy.evaluateVirtualConflict(false, false, "com.tencent.mm", 46, "com.stepos.ailauncher") == RealScreenPolicy.CONFLICT_NONE, "");
        check("conflict_none_in_real_takeover", RealScreenPolicy.evaluateVirtualConflict(true, true, "com.tencent.mm", 0, "com.tencent.mm") == RealScreenPolicy.CONFLICT_NONE, "");
        check("conflict_user_active_yield", RealScreenPolicy.evaluateVirtualConflict(false, false, "com.tencent.mm", 0, "com.tencent.mm") == RealScreenPolicy.CONFLICT_USER_ACTIVE, "");
        check("conflict_visible_on_disp0_always_yields", RealScreenPolicy.evaluateVirtualConflict(false, false, "com.tencent.mm", 0, true, "com.stepos.ailauncher") == RealScreenPolicy.CONFLICT_USER_ACTIVE, "");
        check("conflict_user_home_reclaim", RealScreenPolicy.evaluateVirtualConflict(false, false, "com.tencent.mm", 0, false, "com.stepos.ailauncher") == RealScreenPolicy.CONFLICT_USER_LEFT_RECLAIM, "");
        check("conflict_user_other_app_reclaim", RealScreenPolicy.evaluateVirtualConflict(false, false, "com.tencent.mm", 0, false, "com.eg.android.AlipayGphone") == RealScreenPolicy.CONFLICT_USER_LEFT_RECLAIM, "");
        check("conflict_never_yank_visible_or_seen", RealScreenPolicy.shouldSuppressAutoYank(false, true, "com.tencent.mm", "com.android.launcher3")
                && RealScreenPolicy.shouldSuppressAutoYank(true, false, "com.tencent.mm", "com.android.launcher3")
                && RealScreenPolicy.shouldSuppressAutoYank(false, false, "com.tencent.mm", "com.tencent.mm")
                && RealScreenPolicy.shouldSuppressAutoYank(1000L, "com.tencent.mm", "com.tencent.mm")
                && !RealScreenPolicy.shouldSuppressAutoYank(false, false, "com.tencent.mm", "com.stepos.ailauncher"), "");

        // ---- 25. Root+Termux CLI, Anti-Termux-GUI Guard & NetCapture Engine ----
        check("store_root_cmd_default_false", !Store.bool(def, Store.K_ROOT_CMD, true)
                && !Store.isRootCmd(def), def.optString(Store.K_ROOT_CMD));
        String privEnv = SuExec.buildPrivilegedEnvPrefix();
        check("su_priv_env_has_termux_and_ksu", privEnv.contains("/data/data/com.termux/files/usr/bin")
                && privEnv.contains("/data/data/com.termux/files/usr/lib")
                && privEnv.contains("/data/adb/ksu/bin"), privEnv);

        check("terminal_app_detect", VsCmd.isTerminalApp("Termux")
                && VsCmd.isTerminalApp("com.termux")
                && VsCmd.isTerminalApp("终端")
                && !VsCmd.isTerminalApp("微信")
                && !VsCmd.isTerminalApp("com.tencent.mm"), "");
        String termBlock = ChatRelay.execTool(ctx, "vs_open", "{\"app\":\"Termux\"}", "帮我抓一下包", "sid-t1", "custom_relay");
        check("vs_open_blocks_termux_gui", termBlock.contains("\"ok\":false")
                && termBlock.contains("\"redirect_tool\":\"sys_cmd\"")
                && termBlock.contains("net_capture"), termBlock);

        check("direct_cmd_cap_net", ChatRelay.isDirectCommand("/cap")
                && ChatRelay.isDirectCommand("/cap 10 port 443")
                && ChatRelay.isDirectCommand("/net connections"), "");
        check("ability_accepts_net_capture", AbilityGate.isCustomToolName("net_capture"), "");
        check("audit_net_capture_meta", "net".equals(AuditStore.toolCategory("net_capture"))
                && AuditStore.isCommandTool("net_capture")
                && "net:capture".equals(AuditStore.extractCommandBin("net_capture", "{\"action\":\"capture\"}")), "");

        check("perm_net_capture_policies",
                PermissionGate.evaluatePolicy("ask", "net_capture", "{\"action\":\"connections\"}", false).action == PermissionGate.ACT_PROMPT
                && PermissionGate.evaluatePolicy("ask", "net_capture", "{\"action\":\"inspect\"}", false).action == PermissionGate.ACT_PROMPT
                && PermissionGate.evaluatePolicy("ask", "net_capture", "{\"action\":\"status\"}", false).action == PermissionGate.ACT_ALLOW
                && PermissionGate.evaluatePolicy("ask", "net_capture", "{\"action\":\"capture\"}", false).action == PermissionGate.ACT_PROMPT
                && PermissionGate.evaluatePolicy("auto_review", "net_capture", "{\"action\":\"capture\",\"filter\":\"port 443\"}", false).action == PermissionGate.ACT_ALLOW
                && PermissionGate.evaluatePolicy("auto_review", "net_capture", "{\"action\":\"capture\",\"filter\":\"port 443\",\"full_payload\":true}", false).action == PermissionGate.ACT_PROMPT
                && PermissionGate.evaluatePolicy("full_access", "net_capture", "{\"action\":\"capture\",\"iface\":\"bad;rm\"}", false).action == PermissionGate.ACT_DENY, "");

        String tdCmd = NetCapture.buildTcpdumpCommand("/data/data/com.termux/files/usr/bin/tcpdump", "wlan0", 200, 256,
                "/storage/emulated/0/LLM/captures/cap_test.pcap", "port 443 or port 53");
        check("net_cap_cmd_safe_quoted", tdCmd.contains("'/data/data/com.termux/files/usr/bin/tcpdump'")
                && tdCmd.contains("-i 'wlan0'")
                && tdCmd.contains("-c 200")
                && tdCmd.contains("-- 'port 443 or port 53'"), tdCmd);
        check("net_cap_expand_dns",
                "(port 443 or port 80) or udp port 53".equals(NetCapture.expandFilterWithDns("port 443 or port 80"))
                && "port 443 or port 53".equals(NetCapture.expandFilterWithDns("port 443 or port 53"))
                && "host 1.1.1.1 and port 443".equals(NetCapture.expandFilterWithDns("host 1.1.1.1 and port 443"))
                && "".equals(NetCapture.expandFilterWithDns("")),
                NetCapture.expandFilterWithDns("port 443 or port 80"));

        String sampleTcpdump = ""
                + "1734812345.100001 IP 192.0.2.10.51234 > 198.51.100.53.53: UDP, length 32 A? api.example.com. (32)\n"
                + "1734812345.200002 IP 192.0.2.10.51235 > 203.0.113.80.443: tcp 120\n"
                + "1734812345.250003 IP 203.0.113.80.443 > 192.0.2.10.51235: tcp 900\n"
                + "1734812345.300004 IP 192.0.2.10.51236 > 203.0.113.81.80: tcp 80\n"
                + "Host: demo.example.com\n"
                + "GET /v1/ping HTTP/1.1\n";
        JSONObject parsedNetCap = NetCapture.parseTcpdumpSummary(sampleTcpdump, 20, true);
        check("net_cap_parse_summary", parsedNetCap.optBoolean("ok", false)
                && parsedNetCap.optInt("total_packets") == 4
                && parsedNetCap.getJSONObject("protocols").optInt("DNS") == 1
                && parsedNetCap.getJSONObject("protocols").optInt("TLS/443") == 2
                && parsedNetCap.getJSONObject("protocols").optInt("HTTP/80") == 1
                && parsedNetCap.getJSONArray("dns_queries").length() == 1
                && "api.example.com".equals(parsedNetCap.getJSONArray("dns_queries").optString(0))
                && parsedNetCap.getJSONArray("http_requests").length() == 1
                && parsedNetCap.getJSONArray("http_requests").optString(0).contains("GET /v1/ping")
                && parsedNetCap.getJSONArray("top_endpoints").length() >= 2, parsedNetCap.toString());

        String lblCap = OfficialAutoBridge.resolveOfficialToolLabel("nodes",
                "{\"action\":\"invoke\",\"invokeCommand\":\"stepclaw.exec\",\"invokeParamsJson\":\"{\\\"command\\\":[\\\"python3\\\",\\\"/root/.openclaw/workspace/.amoo_tool.py\\\",\\\"net_capture\\\",\\\"{\\\\\\\"action\\\\\\\":\\\\\\\"capture\\\\\\\",\\\\\\\"filter\\\\\\\":\\\\\\\"port 443\\\\\\\"}\\\"]}\"}");
        check("official_lbl_bridge_net_capture", "网络抓包与分析 · capture port 443".equals(lblCap), String.valueOf(lblCap));
        String augGuide = OfficialAutoBridge.buildOfficialCapabilityGuide(true, true);
        check("official_guide_mentions_net_capture_and_no_termux",
                augGuide.contains("net_capture") && augGuide.contains("Termux") && augGuide.contains("严禁"), "");

        // ---- 26. Harness Efficiency: blank-frame grid, Act-then-Observe, parallel-safe tools & crop zoom ----
        int[] solidWhite = new int[20];
        java.util.Arrays.fill(solidWhite, 0xFFFFFFFF);
        check("harness_blank_grid_solid_true", VsScreen.isLikelyBlankGrid(solidWhite, 0xFFFFFFFF), "");
        int[] webviewWithHeader = new int[20];
        java.util.Arrays.fill(webviewWithHeader, 0xFFFFFFFF);
        for (int i = 0; i < 6; i++) webviewWithHeader[i] = 0xFF3366CC;
        check("harness_blank_grid_webview_false", !VsScreen.isLikelyBlankGrid(webviewWithHeader, 0xFFFFFFFF), "");

        check("harness_parallel_safe_tools",
                ChatRelay.isParallelSafeTool("kb_read", "{\"path\":\"a\"}")
                && ChatRelay.isParallelSafeTool("fs_list", "{}")
                && !ChatRelay.isParallelSafeTool("net_capture", "{\"action\":\"start\"}")
                && ChatRelay.isParallelSafeTool("net_capture", "{\"action\":\"status\"}")
                && !ChatRelay.isParallelSafeTool("net_capture", "{\"action\":\"capture\"}")
                && !ChatRelay.isParallelSafeTool("vs_tap", "{\"fx\":0.5,\"fy\":0.5}")
                && !ChatRelay.isParallelSafeTool("fs_write", "{\"path\":\"a\"}"), "");

        check("harness_auto_observe_policy",
                ChatRelay.shouldAutoObserve("vs_tap", "{\"fx\":0.2,\"fy\":0.2}", "{\"ok\":true}")
                && ChatRelay.shouldAutoObserve("vs_open", "{\"app\":\"demo\"}", "{\"ok\":true}")
                && ChatRelay.shouldAutoObserve("vs_swipe", "{}", "{\"ok\":true}")
                && !ChatRelay.shouldAutoObserve("vs_tap", "{\"fx\":0.2,\"observe\":false}", "{\"ok\":true}")
                && !ChatRelay.shouldAutoObserve("vs_tap", "{}", "{\"ok\":false}")
                && !ChatRelay.shouldAutoObserve("kb_read", "{}", "{\"ok\":true}"), "");

        int[] cr = ChatRelay.normalizeCropRect(0.0, 0.12, 0.72, 0.42, 1200, 2670);
        check("harness_crop_rect_valid",
                cr != null && cr[0] == 0 && cr[2] == 864 && cr[1] >= 320 && cr[3] >= 800,
                cr == null ? "null" : java.util.Arrays.toString(cr));
        check("harness_crop_rect_rejects_full_and_tiny",
                ChatRelay.normalizeCropRect(0.0, 0.0, 1.0, 1.0, 1200, 2670) == null
                && ChatRelay.normalizeCropRect(0.1, 0.1, 0.12, 0.12, 1200, 2670) == null
                && ChatRelay.normalizeCropRect(Double.NaN, 0.1, 0.5, 0.5, 1200, 2670) == null, "");

        check("su_persistent_safe_filter",
                SuExec.isPersistentSafe("/system/bin/am stack list")
                && SuExec.isPersistentSafe("ls -la /storage/emulated/0")
                && !SuExec.isPersistentSafe("nohup tcpdump &")
                && !SuExec.isPersistentSafe("sleep 10 &")
                && !SuExec.isPersistentSafe("echo bye; exit 0")
                && !SuExec.isPersistentSafe(""), "");

        check("round_think_fast_none_and_fallback",
                "max".equals(ChatRelay.resolveRoundThinkLevel("max", true, 0, 0))
                && "off".equals(ChatRelay.resolveRoundThinkLevel("max", true, 1, 0))
                && "off".equals(ChatRelay.resolveRoundThinkLevel("low", true, 2, 0))
                && "low".equals(ChatRelay.resolveRoundThinkLevel("max", true, 1, 1))
                && "max".equals(ChatRelay.resolveRoundThinkLevel("max", false, -1, 0))
                && "follow".equals(ChatRelay.resolveRoundThinkLevel("follow", true, 2, 0)), "");

        // ---- 27. ShopSearch (deep-links, image search components, routing, permissions, labels) ----
        check("shop_platform_normalize",
                "taobao".equals(ShopSearch.normalizePlatform("淘宝"))
                && "jd".equals(ShopSearch.normalizePlatform("京东"))
                && "pdd".equals(ShopSearch.normalizePlatform("拼多多"))
                && "xianyu".equals(ShopSearch.normalizePlatform("闲鱼"))
                && "1688".equals(ShopSearch.normalizePlatform("1688"))
                && "com.taobao.taobao".equals(ShopSearch.packageForPlatform("taobao"))
                && "com.jingdong.app.mall".equals(ShopSearch.packageForPlatform("jd")), "");
        check("shop_deep_links",
                ShopSearch.buildSearchDeepLink("taobao", "蓝牙耳机").startsWith("taobao://s.taobao.com/search?q=")
                && ShopSearch.buildSearchDeepLink("jd", "键盘").startsWith("openapp.jdmobile://virtual?params=")
                && ShopSearch.buildSearchDeepLink("pdd", "杯子").startsWith("pinduoduo://com.xunmeng.pinduoduo/search_result.html?search_key=")
                && ShopSearch.buildSearchDeepLink("xianyu", "显卡").startsWith("fleamarket://search?keyword="), "");
        check("shop_image_components",
                ShopSearch.imageSearchComponent("taobao").contains("IrpActivity")
                && ShopSearch.imageSearchComponent("jd").contains("PhotoBuyActivity")
                && "".equals(ShopSearch.resolveBestImagePath("", "", false))
                && ShopSearch.isIgnoredTempImageName("shop_12345.jpg")
                && ShopSearch.isIgnoredTempImageName("ask_img.jpg")
                && ShopSearch.isIgnoredTempImageName("vs-s1-99.jpg")
                && !ShopSearch.isIgnoredTempImageName("f-123-abc_dragon.jpg"), "");
        check("shop_mode_resolution",
                "image".equals(ShopSearch.resolveImageSearchMode("", "", true))
                && "text".equals(ShopSearch.resolveImageSearchMode("", "耳机", true))
                && "image".equals(ShopSearch.resolveImageSearchMode("image", "耳机", true)), "");
        check("shop_routing_perms_audit",
                AbilityGate.isCustomToolName("shop_search")
                && "shop".equals(AuditStore.toolCategory("shop_search"))
                && PermissionGate.evaluatePolicy("auto_review", "shop_search", "{\"platform\":\"taobao\"}", false).action == PermissionGate.ACT_ALLOW
                && ChatRelay.isDirectCommand("/shop")
                && ChatRelay.isDirectCommand("/shop taobao 耳机")
                && ChatRelay.shouldAutoObserve("shop_search", "{\"platform\":\"taobao\"}", "{\"ok\":true}")
                && OfficialAutoBridge.buildOfficialCapabilityGuide(true, true).contains("shop_search"), "");

        // ---- 28. ShopCompare (3-VD slot allocation, JSON parsing, price sort, isolation, Markdown) ----
        java.util.List<String> cmpPlats = ShopCompare.parsePlatforms(new JSONObject());
        java.util.Map<String, Integer> cmpSlots = ShopCompare.allocatePlatformSlots(cmpPlats);
        check("shop_compare_slot_isolation",
                cmpPlats.size() == 3
                && cmpSlots.get("taobao") == 1
                && cmpSlots.get("jd") == 2
                && cmpSlots.get("pdd") == 3
                && ShopSearch.isDirectImageSearchReliable("taobao")
                && !ShopSearch.isDirectImageSearchReliable("jd")
                && !ShopSearch.isDirectImageSearchReliable("pdd"), cmpSlots.toString());

        JSONObject parsedTb = ShopCompare.parseSubAgentResultJson(
                "```json\n{\"ok\":true,\"page_state\":\"results\",\"items\":[{\"title\":\"耳机A\",\"price\":\"¥69.90\",\"sales\":\"1万+\"}]}\n```",
                "taobao", "淘宝", 1, 20, "text_search", 4200L, 1, 5);
        JSONObject parsedPdd = ShopCompare.parseSubAgentResultJson(
                "{\"ok\":true,\"page_state\":\"results\",\"items\":[{\"title\":\"耳机B\",\"price\":34.9,\"promo\":\"百亿补贴\"}]}",
                "pdd", "拼多多", 3, 22, "text_search", 3800L, 1, 5);
        JSONObject parsedJdBlocked = ShopCompare.parseSubAgentResultJson(
                "{\"ok\":false,\"blocked\":\"login_or_captcha\",\"reason\":\"需要登录\"}",
                "jd", "京东", 2, 21, "text_search", 3100L, 1, 5);
        JSONObject parsedJdGuess = ShopCompare.parseSubAgentResultJson(
                "{\"ok\":true,\"page_state\":\"results\",\"items\":[{\"title\":\"推荐耳机\",\"price\":12.5,\"match_type\":\"guess_you_like\"}],\"note\":\"暂无同款\"}",
                "jd", "京东", 2, 21, "text_search", 3900L, 1, 5);
        check("shop_compare_parse_and_block",
                parsedTb.optBoolean("ok")
                && Math.abs(parsedTb.optJSONArray("items").optJSONObject(0).optDouble("price", -1.0) - 69.9) < 0.01
                && !parsedJdBlocked.optBoolean("ok")
                && "login_or_captcha".equals(parsedJdBlocked.optString("blocked")), parsedJdBlocked.toString());

        java.util.List<JSONObject> cmpList = new java.util.ArrayList<JSONObject>();
        cmpList.add(parsedTb); cmpList.add(parsedJdGuess); cmpList.add(parsedPdd);
        JSONObject mergedCmp = ShopCompare.mergeAndSortComparison("text", "蓝牙耳机", "", cmpList, 4500L, false);
        check("shop_compare_merge_sort_speedup",
                mergedCmp.optBoolean("ok")
                && mergedCmp.optInt("succeeded_platforms") == 3
                && mergedCmp.optInt("total_items") == 3
                && Math.abs(mergedCmp.optJSONObject("lowest_item").optDouble("price", -1.0) - 34.9) < 0.01
                && "pdd".equals(mergedCmp.optJSONObject("lowest_item").optString("platform"))
                && mergedCmp.optString("parallel_speedup").startsWith("2."), mergedCmp.optString("parallel_speedup"));
        String mdCmp = ShopCompare.formatMarkdownReport(mergedCmp.toString());
        check("shop_compare_markdown_and_routing",
                mdCmp.contains("拼多多") && mdCmp.contains("猜你喜欢")
                && AbilityGate.isCustomToolName("shop_compare")
                && "shop".equals(AuditStore.toolCategory("shop_compare"))
                && ChatRelay.isDirectCommand("/compare 蓝牙耳机")
                && ChatRelay.isDirectCommand("/compare")
                && ChatRelay.isDirectCommand("/pull")
                && AbilityGate.isCustomToolName("vs_pull_to_real")
                && PermissionGate.evaluatePolicy("auto_review", "vs_pull_to_real", "{\"slot\":1}", false).action == PermissionGate.ACT_ALLOW
                && PermissionGate.evaluatePolicy("auto_review", "shop_compare", "{\"query\":\"耳机\"}", false).action == PermissionGate.ACT_ALLOW, "");

        // ---- ExploreTracker cold-start discovery, page diff / stagnation, trail pruning & region bounds ----
        java.util.List<ExploreTracker.AppEntry> mockApps = new java.util.ArrayList<ExploreTracker.AppEntry>();
        mockApps.add(new ExploreTracker.AppEntry("设置", "com.android.settings"));
        mockApps.add(new ExploreTracker.AppEntry("微信", "com.tencent.mm"));
        mockApps.add(new ExploreTracker.AppEntry("今日校园", "com.wisedu.cpdaily"));
        mockApps.add(new ExploreTracker.AppEntry("WakeUp课程表", "com.suda.yzune.wakeupschedule"));
        mockApps.add(new ExploreTracker.AppEntry("学习通", "com.chaoxing.mobile"));
        mockApps.add(new ExploreTracker.AppEntry("高德地图", "com.autonavi.minimap"));
        java.util.List<ExploreTracker.RankedApp> rankedCourse = ExploreTracker.rankCandidateApps(mockApps, "查一下下周课表");
        check("coldstart_rank_course_apps",
                rankedCourse.size() >= 4
                && "WakeUp课程表".equals(rankedCourse.get(0).label)
                && rankedCourse.get(0).score > rankedCourse.get(1).score
                && ("今日校园".equals(rankedCourse.get(1).label) || "学习通".equals(rankedCourse.get(1).label))
                && rankedCourse.get(rankedCourse.size() - 1).label.equals("微信"),
                rankedCourse.isEmpty() ? "empty" : (rankedCourse.get(0).label + ":" + rankedCourse.get(0).score));
        java.util.List<ExploreTracker.RankedApp> rankedAll = ExploreTracker.rankCandidateApps(mockApps, "");
        check("coldstart_rank_empty_query_returns_all", rankedAll.size() == mockApps.size(), String.valueOf(rankedAll.size()));

        ExploreTracker.ScreenState loadingSt = ExploreTracker.analyzeDump(
                "{\"ok\":true,\"nodes\":[{\"text\":\"正在加载中...\",\"clickable\":false,\"bounds\":[100,200,400,260]}]}");
        check("coldstart_detect_loading_state", loadingSt.isLoading && !loadingSt.isTimetableLike, loadingSt.fingerprint);

        ExploreTracker.ScreenState ttSt = ExploreTracker.analyzeDump(
                "{\"ok\":true,\"nodes\":["
                + "{\"text\":\"第17周 课表\",\"clickable\":true,\"bounds\":[200,80,700,150]},"
                + "{\"text\":\"周一\",\"clickable\":false,\"bounds\":[100,180,220,240]},"
                + "{\"text\":\"周二\",\"clickable\":false,\"bounds\":[240,180,360,240]},"
                + "{\"text\":\"高等数学\",\"clickable\":true,\"bounds\":[100,260,220,420]},"
                + "{\"text\":\"放大\",\"clickable\":true,\"bounds\":[820,80,960,150]}"
                + "]}");
        check("coldstart_detect_timetable_and_week",
                !ttSt.isLoading && ttSt.isTimetableLike && ttSt.weekHint.contains("第17周"),
                ttSt.weekHint + "/" + ttSt.fingerprint);

        ExploreTracker.clearAll();
        ExploreTracker.ScreenState homeSt = ExploreTracker.analyzeDump(
                "{\"ok\":true,\"nodes\":["
                + "{\"text\":\"首页\",\"clickable\":true,\"bounds\":[0,2200,300,2400]},"
                + "{\"text\":\"服务\",\"clickable\":true,\"bounds\":[300,2200,600,2400]},"
                + "{\"text\":\"我的\",\"clickable\":true,\"bounds\":[600,2200,900,2400]}"
                + "]}");
        ExploreTracker.DiffOutcome dOpen = ExploreTracker.recordAndEvaluate(1, "com.wisedu.cpdaily", "vs_open", "今日校园", -1, -1, "", homeSt);
        ExploreTracker.DiffOutcome dStuck1 = ExploreTracker.recordAndEvaluate(1, "com.wisedu.cpdaily", "vs_tap", "课表", 0.5, 0.5, homeSt.fingerprint, homeSt);
        ExploreTracker.DiffOutcome dStuck2 = ExploreTracker.recordAndEvaluate(1, "com.wisedu.cpdaily", "vs_tap", "课表", 0.5, 0.5, homeSt.fingerprint, homeSt);
        ExploreTracker.DiffOutcome dMoved = ExploreTracker.recordAndEvaluate(1, "com.wisedu.cpdaily", "vs_tap", "服务", 0.4, 0.9, homeSt.fingerprint, ttSt);
        check("coldstart_diff_stagnation_and_recovery",
                dOpen.pageChanged && dOpen.stagnantStreak == 0
                && !dStuck1.pageChanged && dStuck1.stagnantStreak == 1 && dStuck1.recoveryHint.isEmpty()
                && !dStuck2.pageChanged && dStuck2.stagnantStreak == 2 && dStuck2.recoveryHint.contains("连续 2 步未变化")
                && dMoved.pageChanged && dMoved.stagnantStreak == 0 && dMoved.isTimetableLike && dMoved.recoveryHint.contains("第17周"),
                dStuck2.recoveryHint + " | " + dMoved.recoveryHint);

        java.util.List<ExploreTracker.TrailStep> rawTrail = new java.util.ArrayList<ExploreTracker.TrailStep>();
        rawTrail.add(new ExploreTracker.TrailStep("com.wisedu.cpdaily", "vs_open", "今日校园", -1, -1, true));
        rawTrail.add(new ExploreTracker.TrailStep("com.wisedu.cpdaily", "vs_tap", "广告", 0.5, 0.2, false));
        rawTrail.add(new ExploreTracker.TrailStep("com.wisedu.cpdaily", "vs_tap", "错误入口", 0.2, 0.4, true));
        rawTrail.add(new ExploreTracker.TrailStep("com.wisedu.cpdaily", "vs_key", "back", -1, -1, true));
        rawTrail.add(new ExploreTracker.TrailStep("com.wisedu.cpdaily", "vs_tap", "服务", 0.4, 0.9, true));
        rawTrail.add(new ExploreTracker.TrailStep("com.wisedu.cpdaily", "vs_tap", "课表查询", 0.3, 0.5, true));
        JSONArray cleanTrail = ExploreTracker.pruneTrail(rawTrail);
        check("coldstart_prune_trail_strips_noop_and_backtrack",
                cleanTrail.length() == 3
                && "今日校园".equals(cleanTrail.getJSONObject(0).optString("target"))
                && "服务".equals(cleanTrail.getJSONObject(1).optString("target"))
                && "课表查询".equals(cleanTrail.getJSONObject(2).optString("target")),
                cleanTrail.toString());
        ExploreTracker.clearAll();

        float[] rFull = ChatRelay.resolveRegionBounds("full");
        float[] rTop = ChatRelay.resolveRegionBounds("top");
        float[] rMid = ChatRelay.resolveRegionBounds("middle");
        float[] rBot = ChatRelay.resolveRegionBounds("bottom");
        check("vision_region_bounds_exact",
                Math.abs(rFull[0] - 0.0f) < 0.001f && Math.abs(rFull[1] - 1.0f) < 0.001f
                && Math.abs(rTop[0] - 0.0f) < 0.001f && Math.abs(rTop[1] - 0.58f) < 0.001f
                && Math.abs(rMid[0] - 0.22f) < 0.001f && Math.abs(rMid[1] - 0.78f) < 0.001f
                && Math.abs(rBot[0] - 0.42f) < 0.001f && Math.abs(rBot[1] - 1.0f) < 0.001f, "");

        check("perm_vs_apps_read_allow",
                PermissionGate.RISK_READ.equals(PermissionGate.classifyTool("vs_apps"))
                && PermissionGate.evaluatePolicy("ask", "vs_apps", "{\"query\":\"课表\"}", false).action == PermissionGate.ACT_ALLOW, "");

        // ---- Review-fix regression assertions ----
        check("su_persistent_bg_ampersand",
                !SuExec.isPersistentSafe("sleep 1 & echo hi") && !SuExec.isPersistentSafe("nohup x &")
                && SuExec.isPersistentSafe("ls /storage/emulated/0/Download && echo done")
                && SuExec.isPersistentSafe("cmd 2>&1 | head -5")
                && SuExec.hasBackgroundAmpersand("sleep 1 & echo hi") && !SuExec.hasBackgroundAmpersand("a && b"), "");

        check("sys_audit_root_hardening",
                FsTools.auditSysCmdRisk("awk 'BEGIN{system(\"id\")}'").startsWith("NEEDS_APPROVAL:")
                && FsTools.auditSysCmdRisk("sed '1e id' /tmp/x").startsWith("NEEDS_APPROVAL:")
                && FsTools.auditSysCmdRisk("sed 's/a/b/w /tmp/out' /tmp/x").startsWith("NEEDS_APPROVAL:")
                && FsTools.auditSysCmdRisk("env id").startsWith("NEEDS_APPROVAL:")
                && FsTools.auditSysCmdRisk("wm density 320").startsWith("NEEDS_APPROVAL:")
                && "SAFE_READONLY".equals(FsTools.auditSysCmdRisk("wm size"))
                && "SAFE_READONLY".equals(FsTools.auditSysCmdRisk("sed -n 1,5p /tmp/x"))
                && FsTools.auditSysCmdRisk("tcpdump -r /tmp/a.pcap -z /tmp/z.sh").startsWith("NEEDS_APPROVAL:")
                && FsTools.auditSysCmdRisk("cat /data/data/com.stepos.ailauncher/files/relay_history.json").startsWith("BLOCKED:")
                && FsTools.auditSysCmdRisk("ls /data/adb", true).startsWith("BLOCKED:")
                && FsTools.auditSysCmdRisk("/system/bin/reboot").startsWith("BLOCKED:")
                && FsTools.auditSysCmdRisk("busybox reboot").startsWith("BLOCKED:")
                && FsTools.auditSysCmdRisk("/system/bin/rm -rf /data").startsWith("BLOCKED:")
                && FsTools.auditSysCmdRisk("busybox rm -rf /system").startsWith("BLOCKED:"), "");

        check("netcap_kill_validated",
                NetCapture.killActiveTcpdumpCmd("/x/pid").contains("case \"$TPID\" in ''|*[!0-9]*)")
                && NetCapture.killActiveTcpdumpCmd("/x/pid").contains("/proc/$TPID/cmdline")
                && NetCapture.killActiveTcpdumpCmd("/x/pid").contains("*tcpdump*"), "");

        java.util.Map<String, Integer> idleSlotsMap = ShopCompare.allocatePlatformSlots(
                java.util.Arrays.asList("taobao", "jd", "pdd"), java.util.Arrays.asList(2, 3, 4));
        check("shop_compare_idle_slots_only",
                idleSlotsMap.size() == 3
                && new java.util.HashSet<Integer>(idleSlotsMap.values()).size() == 3
                && idleSlotsMap.values().containsAll(java.util.Arrays.asList(2, 3, 4))
                && ShopCompare.allocatePlatformSlots(java.util.Arrays.asList("taobao", "jd", "pdd"),
                        java.util.Arrays.asList(1, 2)).size() == 2, idleSlotsMap.toString());

        check("vs_cmd_risky_retry_target",
                VsCmd.isRiskyRetryTarget("立即购买", "") && VsCmd.isRiskyRetryTarget("", "提交订单")
                && VsCmd.isRiskyRetryTarget("Confirm", "") && !VsCmd.isRiskyRetryTarget("教务入口2", "按钮"), "");

        // ---- Bot integration Stage 1: events parse, cursor dedupe & session mapping ----
        String evBody1 = "{\"ok\":true,\"cursor\":2,\"events\":["
                + "{\"seq\":1,\"type\":\"message\",\"msg_id\":\"m1\",\"bot\":\"ting_build\",\"chat_id\":\"c1\",\"chat_title\":\"T\",\"role\":\"user\",\"kind\":\"ask\",\"text\":\"hello\",\"ts\":1700000001},"
                + "{\"seq\":2,\"type\":\"message\",\"msg_id\":\"m2\",\"bot\":\"ting_build\",\"chat_id\":\"c1\",\"role\":\"assistant\",\"text\":\"world\",\"ts\":1700000002}]}";
        JSONObject store = BotStore.emptyStore();
        JSONObject parsedEv = BotConnector.parseEventsResponse(evBody1);
        check("bot_events_parse",
                parsedEv != null && parsedEv.optBoolean("ok") && parsedEv.optInt("cursor", -1) == 2
                && parsedEv.optJSONArray("events").length() == 2
                && BotConnector.parseEventsResponse("{\"ok\":false}") == null
                && BotConnector.parseEventsResponse("not json") == null
                && BotConnector.buildEventsUrl("http://127.0.0.1:19200/", 7, 50, 15)
                        .equals("http://127.0.0.1:19200/bot/events?after=7&limit=50&wait=15"), "");
        int n1 = BotConnector.ingestResponseText(store, evBody1);
        int n2 = BotConnector.ingestResponseText(store, evBody1);
        String evBody2 = "{\"ok\":true,\"cursor\":3,\"events\":[{\"seq\":3,\"type\":\"message\",\"msg_id\":\"m3\",\"bot\":\"ting_build\",\"chat_id\":\"c2\",\"role\":\"user\",\"text\":\"second chat\",\"ts\":1700000003}]}";
        int n3 = BotConnector.ingestResponseText(store, evBody2);
        check("bot_cursor_dedupe",
                n1 == 2 && n2 == 0 && n3 == 1
                && BotStore.cursorOf(store) == 3
                && BotStore.messages(store, "ting_build", "c1").length() == 2
                && BotStore.chatsList(store).length() == 2, "n1=" + n1 + " n2=" + n2 + " n3=" + n3 + " cur=" + BotStore.cursorOf(store));
        check("bot_session_map",
                "bot:ting_build:c1".equals(BotStore.conversationId("ting_build", "c1"))
                && "bot::c1".equals(BotStore.conversationId("", "c1"))
                && BotStore.totalUnread(store) == 2
                && BotStore.messages(store, "ting_build", "c1").optJSONObject(0).optString("role").equals("user")
                && BotStore.messages(store, "ting_build", "c1").optJSONObject(1).optString("role").equals("assistant")
                && BotStore.buildSendBody("c1", "ting_build", "hi", "m1", "k1").optString("reply_to").equals("m1")
                && Store.str(Store.defaultsJson(), Store.K_BOT_ENABLED, "x").equals("false")
                && Store.str(Store.defaultsJson(), Store.K_BOT_NOTIFY_PREVIEW, "x").equals("false"), "");

        // ---- Bot integration Stage 2: session list / notify dedupe / outbox echo / filters ----
        JSONObject st2 = BotStore.emptyStore();
        String evA = "{\"ok\":true,\"cursor\":10,\"events\":["
                + "{\"seq\":9,\"type\":\"message\",\"msg_id\":\"n1\",\"bot\":\"botA\",\"chat_id\":\"cA\",\"chat_title\":\"Home\",\"role\":\"assistant\",\"kind\":\"message\",\"msg_type\":\"handoff\",\"subject\":\"Task one\",\"text\":\"Task one\n\nplease check\",\"ts\":1700000100},"
                + "{\"seq\":10,\"type\":\"message\",\"msg_id\":\"n2\",\"bot\":\"botA\",\"chat_id\":\"cA\",\"role\":\"assistant\",\"kind\":\"message\",\"text\":\"follow up\",\"ts\":1700000200}]}";
        String evB = "{\"ok\":true,\"cursor\":11,\"events\":["
                + "{\"seq\":11,\"type\":\"message\",\"msg_id\":\"n3\",\"bot\":\"botB\",\"chat_id\":\"cB\",\"chat_title\":\"Other\",\"role\":\"user\",\"kind\":\"ask\",\"msg_type\":\"question\",\"subject\":\"Confirm?\",\"text\":\"Confirm?\n\nA or B\",\"ts\":1700000300}]}";
        int m1 = BotConnector.ingestResponseText(st2, evA);
        int m2 = BotConnector.ingestResponseText(st2, evB);
        int m3 = BotConnector.ingestResponseText(st2, evA);
        JSONArray sessList = BotStore.chatsList(st2);
        check("bot_session_list",
                m1 == 2 && m2 == 1 && m3 == 0
                && sessList.length() == 2
                && "cB".equals(sessList.optJSONObject(0).optString("id", ""))
                && "cA".equals(sessList.optJSONObject(1).optString("id", ""))
                && BotStore.totalUnread(st2) == 1
                && BotStore.notificationId("cA") == BotStore.notificationId("cA")
                && BotStore.notificationId("cA") != BotStore.notificationId("cB")
                && BotStore.notificationId("cA") >= 0x9300 && BotStore.notificationId("cA") < 0x9B00,
                "m1=" + m1 + " m2=" + m2 + " m3=" + m3 + " n=" + sessList.length());

        // notify dedupe: per msg_id exactly once, bounded LRU, self echoes never eligible
        StringBuilder uniqBody = new StringBuilder("{\"ok\":true,\"cursor\":20,\"events\":[");
        for (int i = 0; i < 5; i++) {
            if (i > 0) uniqBody.append(',');
            uniqBody.append("{\"seq\":").append(15 + i).append(",\"type\":\"message\",\"msg_id\":\"u").append(i)
                    .append("\",\"bot\":\"botA\",\"chat_id\":\"cU\",\"role\":\"assistant\",\"text\":\"m\",\"ts\":1700000400}");
        }
        uniqBody.append("]}");
        JSONObject st3 = BotStore.emptyStore();
        int uAdded = BotConnector.ingestResponseText(st3, uniqBody.toString());
        boolean c1 = BotStore.claimNotify(st3, "u0");
        boolean c2 = BotStore.claimNotify(st3, "u0");
        boolean c3 = BotStore.claimNotify(st3, "u1");
        boolean c4 = BotStore.claimNotify(st3, "");
        boolean c5 = BotStore.claimNotify(st3, "u1");
        boolean capOk = true;
        StringBuilder capBody = new StringBuilder("{\"ok\":true,\"cursor\":40,\"events\":[");
        for (int i = 0; i < 305; i++) {
            if (i > 0) capBody.append(',');
            capBody.append("{\"seq\":").append(30 + i).append(",\"type\":\"message\",\"msg_id\":\"cap").append(i)
                    .append("\",\"bot\":\"botA\",\"chat_id\":\"cCap\",\"role\":\"assistant\",\"text\":\"m\",\"ts\":1700000500}");
        }
        capBody.append("]}");
        JSONObject stCap = BotStore.emptyStore();
        BotConnector.ingestResponseText(stCap, capBody.toString());
        for (int i = 0; i < 305; i++) BotStore.claimNotify(stCap, "cap" + i);
        JSONArray notifArr = stCap.optJSONArray("notified");
        capOk = notifArr != null && notifArr.length() == BotStore.MAX_NOTIFIED_IDS;
        check("bot_notify_dedupe",
                uAdded == 5 && c1 && !c2 && c3 && !c4 && !c5 && capOk
                && BotStore.isFreshForNotify(1700000000L, 1700000010L, 300L)
                && !BotStore.isFreshForNotify(1700000000L, 1700001000L, 300L)
                && !BotStore.isFreshForNotify(0L, 1700000000L, 300L),
                "uAdded=" + uAdded + " c1=" + c1 + " c2=" + c2 + " capPrevOnces=" + capOk);

        // notification text/title: preview switch + VISIBILITY semantics
        JSONObject sampleMsg = new JSONObject();
        sampleMsg.put("id", "x1"); sampleMsg.put("subject", "Task one"); sampleMsg.put("text", "Task one\n\nplease check");
        String titlePrv = BotStore.notificationTitle("botA", "Home", true);
        String titleHid = BotStore.notificationTitle("botA", "Home", false);
        String txtPrv = BotStore.notificationText(sampleMsg, true, 1);
        String txtHid = BotStore.notificationText(sampleMsg, false, 1);
        String txtHid2 = BotStore.notificationText(sampleMsg, false, 3);
        check("bot_notify_text",
                "Home · botA".equals(titlePrv) && "Amoo Bot".equals(titleHid)
                && txtPrv.contains("Task one") && txtPrv.contains("please check")
                && "收到新消息".equals(txtHid) && txtHid2.contains("3")
                && txtPrv.length() <= 140, titlePrv + " | " + txtPrv);

        // outbox: local echo + bridge echo merge (self, no unread, no duplicate) + bot filter
        JSONObject st4 = BotStore.emptyStore();
        long nowSec = 1700002000L;
        BotStore.recordPendingOutbox(st4, "cX", "my reply text", nowSec);
        JSONObject echoLocal = BotStore.appendLocalMessage(st4, "botA", "cX", "user", "my reply text", "local-123", "message", "");
        boolean localSelf = echoLocal != null && echoLocal.optBoolean("self", false);
        JSONObject echoResp = new JSONObject("{\"ok\":true,\"cursor\":1,\"events\":[{\"seq\":1,\"type\":\"message\",\"msg_id\":\"m-echo\",\"bot\":\"botA\",\"chat_id\":\"cX\",\"role\":\"user\",\"text\":\"my reply text\",\"ts\":" + (nowSec + 2) + "}]}");
        int beforeEcho = BotStore.messages(st4, "botA", "cX").length();
        int nEcho = BotStore.ingest(st4, echoResp);
        JSONArray afterArr = BotStore.messages(st4, "botA", "cX");
        JSONObject finalMsg = afterArr.length() > 0 ? afterArr.optJSONObject(afterArr.length() - 1) : null;
        check("bot_outbox_echo_merge",
                localSelf && beforeEcho == 1 && nEcho == 0
                && afterArr.length() == 1
                && finalMsg != null && "m-echo".equals(finalMsg.optString("id", ""))
                && finalMsg.optBoolean("self", false)
                && BotStore.totalUnread(st4) == 0
                && BotStore.botAllowed("botA", "botA, botB")
                && BotStore.botAllowed("botA", "")
                && !BotStore.botAllowed("botC", "botA,botB")
                && "amoo-".equals(BotStore.makeIdemKey("c1", "hi", 1700000000000L).substring(0, 5))
                && BotStore.makeIdemKey("c1", "hi", 1700000000000L).equals(BotStore.makeIdemKey("c1", "hi", 1700000004000L))
                && !BotStore.makeIdemKey("c1", "hi", 1700000000000L).equals(BotStore.makeIdemKey("c1", "hi", 1700000010000L)),
                "nEcho=" + nEcho + " len=" + afterArr.length() + " unread=" + BotStore.totalUnread(st4));

        // outbox race: bridge echo ingested before the POST response / local echo; outbox must be consumed
        // once, echo stored self=true with stripped subject, and hasMessage lets sendReply skip a duplicate.
        JSONObject stRace = BotStore.emptyStore();
        BotStore.recordPendingOutbox(stRace, "cY", "race text", nowSec);
        JSONObject raceEcho = new JSONObject("{\"ok\":true,\"cursor\":1,\"events\":[{\"seq\":1,\"type\":\"message\",\"msg_id\":\"m-race\",\"bot\":\"botA\",\"chat_id\":\"cY\",\"role\":\"user\",\"subject\":\"Amoo\",\"text\":\"Amoo\\n\\nrace text\",\"ts\":" + (nowSec + 1) + "}]}");
        int nRace = BotStore.ingest(stRace, raceEcho);
        JSONObject raceMsg = BotStore.messages(stRace, "botA", "cY").optJSONObject(0);
        JSONArray out5 = stRace.optJSONArray("outbox");
        boolean outEmpty = out5 == null || out5.length() == 0;
        BotStore.recordPendingOutbox(stRace, "cZ", "cancel me", nowSec);
        BotStore.cancelPendingOutbox(stRace, "cZ", "cancel me", nowSec);
        JSONArray out5b = stRace.optJSONArray("outbox");
        boolean cancelOk = out5b != null && out5b.length() == 0;
        check("bot_outbox_race_echo_first",
                nRace == 1 && raceMsg != null && raceMsg.optBoolean("self", false)
                && "race text".equals(raceMsg.optString("text", ""))
                && BotStore.hasMessage(stRace, "botA", "cY", "m-race")
                && !BotStore.hasMessage(stRace, "botA", "cY", "missing")
                && outEmpty && cancelOk,
                "nRace=" + nRace + " outEmpty=" + outEmpty + " cancelOk=" + cancelOk);

        // first-sync backlog import is shown as read history (no unread storm); later arrivals still bump unread
        JSONObject st5 = BotStore.emptyStore();
        boolean first5 = BotStore.isFirstSync(st5);
        BotConnector.ingestResponseText(st5, evA);
        BotStore.suppressUnread(st5);
        st5.put("syncedAt", 1700001000000L);
        int uAfterBacklog = BotStore.totalUnread(st5);
        int more5 = BotConnector.ingestResponseText(st5, evB);
        check("bot_first_sync_read",
                first5 && !BotStore.isFirstSync(st5)
                && uAfterBacklog == 0 && more5 == 1
                && BotStore.totalUnread(st5) == 1
                && BotStore.chatsList(st5).length() == 2
                && BotStore.messages(st5, "botA", "cA").length() == 2,
                "uAfterBacklog=" + uAfterBacklog + " more=" + more5 + " unread=" + BotStore.totalUnread(st5));

        // ---- Requirement (3): injected prompt blocks must never render in the user bubble ----
        String guideBlock = "<amoo_device_tools>\n本机已就绪扩展自动化控制面\n- vs_apps | vs_open | vs_see\n</amoo_device_tools>";
        String kbBlock = "<amoo_kb_bootstrap root=\"/data/kb\" tmp=\"/tmp\">\n知识库根目录\n</amoo_kb_bootstrap>";
        String handoffBlock = "<amoo_context_handoff>\n用户：上一轮问题\n助手：上一轮回答\n</amoo_context_handoff>";
        String tavilyBlock = "<amoo_tavily_ready>\n本机已接入 Tavily\n</amoo_tavily_ready>";
        String drawBlock = "<amoo_draw_ready>\n本机已接入个人生图 API\n</amoo_draw_ready>";
        check("bot_text_plain_untouched",
                !BotText.hasInjected("普通消息") && !BotText.hasInjected("") && !BotText.hasInjected(null)
                && "普通消息".equals(BotText.stripInjected("普通消息"))
                && "第一行\n第二行".equals(BotText.stripInjected("第一行\n第二行"))
                && "<amoo_other>x</amoo_other>".equals(BotText.stripInjected("<amoo_other>x</amoo_other>"))
                && "".equals(BotText.stripInjected(null)), "");
        check("bot_text_strip_guide_kb",
                BotText.hasInjected("你好\n\n" + guideBlock)
                && "你好".equals(BotText.stripInjected("你好\n\n" + guideBlock))
                && "你好".equals(BotText.stripInjected("你好\n\n<amoo_device_tools>\n说明\n" + kbBlock + "\n</amoo_device_tools>"))
                && "".equals(BotText.stripInjected(guideBlock))
                && "".equals(BotText.stripInjected(kbBlock)), BotText.stripInjected("你好\n\n" + guideBlock));
        check("bot_text_strip_handoff_hints",
                "问题".equals(BotText.stripInjected("问题\n\n" + handoffBlock))
                && "第一行\n第二行".equals(BotText.stripInjected("第一行\n第二行\n\n" + handoffBlock))
                && "搜一下".equals(BotText.stripInjected("搜一下\n\n" + tavilyBlock + "\n\n" + drawBlock))
                && "画个猫".equals(BotText.stripInjected("画个猫\n\n" + drawBlock))
                && "a".equals(BotText.stripInjected("a\n\n<amoo_kb_bootstrap root=\"/x\" tmp=\"/y\">\n截断的内容")), "");
        check("bot_text_strip_truncated_and_inline",
                "你好".equals(BotText.stripInjected("你好\n\n<amoo_kb_bootstrap root=\"/x\">\n未闭合"))
                && "ab".equals(BotText.stripInjected("a" + guideBlock + "b"))
                && !BotText.hasInjected(BotText.stripInjected("你好\n\n" + guideBlock + "\n\n" + handoffBlock + "\n\n" + kbBlock)), "");

        // ---- Requirement (1): sidebar Bot entry pure helpers ----
        java.util.List<String> agents = new java.util.ArrayList<String>();
        agents.add("Amoo"); agents.add("HotAgent");
        java.util.List<String> withBot = BotSidebar.insertAfterPrimary(agents, "Bot 会话");
        java.util.List<String> onlyBot = BotSidebar.insertAfterPrimary(new java.util.ArrayList<String>(), "Bot 会话");
        java.util.List<String> oneAgent = BotSidebar.insertAfterPrimary(java.util.Collections.singletonList("Amoo"), "Bot 会话");
        check("bot_sidebar_entry_helpers",
                BotSidebar.isSentinelId("amoo_bot") && BotSidebar.isSentinelId(" amoo_bot ") && !BotSidebar.isSentinelId("agent_bus") && !BotSidebar.isSentinelId(null)
                && BotSidebar.shouldShowEntry(true, 0) && !BotSidebar.shouldShowEntry(false, 0) && BotSidebar.shouldShowEntry(false, 2)
                && "Bot 会话".equals(BotSidebar.entryLabel(0))
                && "Bot 会话 · 3 条未读".equals(BotSidebar.entryLabel(3))
                && "Bot 会话 · 99+ 条未读".equals(BotSidebar.entryLabel(120))
                && withBot.size() == 3 && "Amoo".equals(withBot.get(0)) && "Bot 会话".equals(withBot.get(1)) && "HotAgent".equals(withBot.get(2))
                && onlyBot.size() == 1 && "Bot 会话".equals(onlyBot.get(0))
                && oneAgent.size() == 2 && "Amoo".equals(oneAgent.get(0)) && "Bot 会话".equals(oneAgent.get(1))
                && "amoo_bot".equals(BotSidebar.SENTINEL_ID), "");

        // ---- Requirement (2): failed polls must back off exponentially (no ConnectException hot loop) ----
        check("bot_poll_backoff",
                BotConnector.pollBackoffMs(0) == 0L
                && BotConnector.pollBackoffMs(1) == 1000L
                && BotConnector.pollBackoffMs(2) == 2000L
                && BotConnector.pollBackoffMs(3) == 4000L
                && BotConnector.pollBackoffMs(4) == 8000L
                && BotConnector.pollBackoffMs(5) == 15000L
                && BotConnector.pollBackoffMs(6) == 15000L
                && BotConnector.pollBackoffMs(99) == 15000L, "");

        // ---- Requirement (2): bridge "subject\n\nbody" echo must merge with outbox/local echo ----
        JSONObject st6 = BotStore.emptyStore();
        long nowSec6 = 1700003000L;
        BotStore.recordPendingOutbox(st6, "cS", "subject echo reply", nowSec6);
        BotStore.appendLocalMessage(st6, "botA", "cS", "user", "subject echo reply", "local-777", "message", "");
        JSONObject echoSubj = new JSONObject("{\"ok\":true,\"cursor\":1,\"events\":[{\"seq\":1,\"type\":\"message\",\"msg_id\":\"m-subj\",\"bot\":\"botA\",\"chat_id\":\"cS\",\"role\":\"user\",\"kind\":\"message\",\"msg_type\":\"handoff\",\"subject\":\"Amoo\",\"text\":\"Amoo\\n\\nsubject echo reply\",\"ts\":" + (nowSec6 + 3) + "}]}");
        int nSubj = BotStore.ingest(st6, echoSubj);
        JSONArray arrSubj = BotStore.messages(st6, "botA", "cS");
        JSONObject mSubj = arrSubj.length() > 0 ? arrSubj.optJSONObject(arrSubj.length() - 1) : null;
        check("bot_outbox_subject_echo_merge",
                nSubj == 0 && arrSubj.length() == 1
                && mSubj != null && "m-subj".equals(mSubj.optString("id", ""))
                && mSubj.optBoolean("self", false)
                && "subject echo reply".equals(mSubj.optString("text", ""))
                && "".equals(mSubj.optString("subject", ""))
                && BotStore.totalUnread(st6) == 0
                && "body".equals(BotStore.stripSubjectPrefix("Amoo", "Amoo\n\nbody"))
                && "A or B".equals(BotStore.stripSubjectPrefix("Confirm?", "Confirm?\n\nA or B"))
                && "plain".equals(BotStore.stripSubjectPrefix("Amoo", "plain"))
                && "x".equals(BotStore.stripSubjectPrefix("", "x")),
                "n=" + nSubj + " len=" + arrSubj.length() + " text=" + (mSubj == null ? "null" : mSubj.optString("text", "")));

        // ---- Plan A native virtual Bot session: pure model / view / boundary ----
        JSONObject nvStore = BotStore.emptyStore();
        BotConnector.ingestResponseText(nvStore, "{\"ok\":true,\"cursor\":5,\"events\":["
                + "{\"seq\":1,\"type\":\"message\",\"msg_id\":\"v1\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"chat_title\":\"Home\",\"role\":\"user\",\"text\":\"hello\",\"ts\":1700001000},"
                + "{\"seq\":2,\"type\":\"message\",\"msg_id\":\"v2\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"role\":\"assistant\",\"subject\":\"Task\",\"text\":\"Task\\n\\nbody\",\"ts\":1700001001},"
                + "{\"seq\":3,\"type\":\"message\",\"msg_id\":\"v3\",\"bot\":\"botB\",\"chat_id\":\"c2\",\"chat_title\":\"Other\",\"role\":\"assistant\",\"text\":\"second\",\"ts\":1700000900}]}");
        JSONObject nv1 = BotStore.viewJson(nvStore, "", false);
        JSONObject nv2 = BotStore.viewJson(nvStore, "c2", true);
        JSONObject nv3 = BotStore.viewJson(nvStore, "missing", true);
        check("bot_native_view_isolation",
                "c1".equals(nv1.optString("activeChat", ""))
                && "botA".equals(nv1.optString("activeBot", ""))
                && "Home".equals(nv1.optString("activeTitle", ""))
                && nv1.optJSONArray("messages") != null && nv1.optJSONArray("messages").length() == 2
                && nv1.optJSONArray("chats") != null && nv1.optJSONArray("chats").length() == 2
                && !nv1.optBoolean("enabled", true)
                && "c2".equals(nv2.optString("activeChat", ""))
                && "botB".equals(nv2.optString("activeBot", ""))
                && nv2.optJSONArray("messages") != null && nv2.optJSONArray("messages").length() == 1
                && nv2.optBoolean("enabled", false)
                && "c1".equals(nv3.optString("activeChat", ""))
                && "c2".equals(BotStore.activeChatId(nvStore, "c2"))
                && "c1".equals(BotStore.activeChatId(nvStore, "nope"))
                && BotStore.messagesForChat(nvStore, "c2").length() == 1
                && "bot:botA:c1".equals(BotNativeModel.sessionId("botA", "c1"))
                && BotNativeModel.isVirtualSessionId("bot:botA:c1")
                && !BotNativeModel.isVirtualSessionId("agent:main:abc"), "");

        // view trimming: bounded count + chronological order
        JSONObject trimStore = BotStore.emptyStore();
        StringBuilder trimEvents = new StringBuilder("{\"ok\":true,\"cursor\":200,\"events\":[");
        for (int i = 0; i < 120; i++) {
            if (i > 0) trimEvents.append(',');
            trimEvents.append("{\"seq\":").append(i + 1).append(",\"type\":\"message\",\"msg_id\":\"t").append(i)
                    .append("\",\"bot\":\"botT\",\"chat_id\":\"cT\",\"role\":\"assistant\",\"text\":\"m").append(i)
                    .append("\",\"ts\":").append(1700002000 + i).append("}");
        }
        trimEvents.append("]}");
        BotConnector.ingestResponseText(trimStore, trimEvents.toString());
        JSONObject tv = BotStore.viewJson(trimStore, "", true);
        JSONArray tvMsgs = tv.optJSONArray("messages");
        check("bot_native_view_trim_chrono",
                tvMsgs != null && tvMsgs.length() == BotStore.MAX_VIEW_MESSAGES
                && "t40".equals(tvMsgs.optJSONObject(0).optString("id", ""))
                && "t119".equals(tvMsgs.optJSONObject(tvMsgs.length() - 1).optString("id", ""))
                && tvMsgs.optJSONObject(0).optLong("ts", 0L) < tvMsgs.optJSONObject(tvMsgs.length() - 1).optLong("ts", 0L)
                && "cT".equals(tv.optString("activeChat", "")),
                "len=" + (tvMsgs == null ? -1 : tvMsgs.length()));

        // view char budget: huge messages are trimmed from the oldest side, newest preserved
        String big = repeat("x", 6000);
        JSONObject bigStore = BotStore.emptyStore();
        StringBuilder bigEvents = new StringBuilder("{\"ok\":true,\"cursor\":300,\"events\":[");
        for (int i = 0; i < 80; i++) {
            if (i > 0) bigEvents.append(',');
            bigEvents.append("{\"seq\":").append(i + 1).append(",\"type\":\"message\",\"msg_id\":\"b").append(i)
                    .append("\",\"bot\":\"botB\",\"chat_id\":\"cBig\",\"role\":\"assistant\",\"text\":\"").append(big)
                    .append("\",\"ts\":").append(1700003000 + i).append("}");
        }
        bigEvents.append("]}");
        BotConnector.ingestResponseText(bigStore, bigEvents.toString());
        JSONObject bv = BotStore.viewJson(bigStore, "", true);
        JSONArray bvMsgs = bv.optJSONArray("messages");
        int bvChars = 0;
        if (bvMsgs != null) for (int i = 0; i < bvMsgs.length(); i++) bvChars += bvMsgs.optJSONObject(i).optString("text", "").length();
        check("bot_native_view_char_budget",
                bvMsgs != null && bvMsgs.length() > 0 && bvMsgs.length() < BotStore.MAX_VIEW_MESSAGES
                && "b79".equals(bvMsgs.optJSONObject(bvMsgs.length() - 1).optString("id", ""))
                && bvChars <= BotStore.MAX_VIEW_CHARS + 64,
                "len=" + (bvMsgs == null ? -1 : bvMsgs.length()) + " chars=" + bvChars);

        // rows dedupe + display text normalization
        JSONArray rawRows = new JSONArray();
        rawRows.put(new JSONObject("{\"id\":\"r1\",\"role\":\"user\",\"text\":\"hi\",\"ts\":10}"));
        rawRows.put(new JSONObject("{\"id\":\"r1\",\"role\":\"assistant\",\"text\":\"dup\",\"ts\":11}"));
        rawRows.put(new JSONObject("{\"id\":\"\",\"role\":\"assistant\",\"subject\":\"Subj\",\"text\":\"\",\"ts\":12}"));
        rawRows.put(new JSONObject("{\"id\":\"r3\",\"role\":\"assistant\",\"subject\":\"Subj\",\"text\":\"Subj\\n\\nbody\",\"ts\":13}"));
        JSONArray nrows = BotNativeModel.rows(rawRows);
        check("bot_native_rows_dedupe",
                nrows.length() == 3
                && "r1".equals(nrows.optJSONObject(0).optString("id", ""))
                && "hi".equals(nrows.optJSONObject(0).optString("text", ""))
                && "bot-msg-2".equals(nrows.optJSONObject(1).optString("id", ""))
                && "Subj".equals(nrows.optJSONObject(1).optString("text", ""))
                && "Subj\n\nbody".equals(nrows.optJSONObject(2).optString("text", ""))
                && "assistant".equals(nrows.optJSONObject(2).optString("role", "")),
                "len=" + nrows.length());

        // send routing decisions: only virtual layout + non-empty text -> /bot/send target
        check("bot_native_send_routing",
                BotNativeModel.shouldRouteSend(true, "hi")
                && !BotNativeModel.shouldRouteSend(true, "   ")
                && !BotNativeModel.shouldRouteSend(true, "")
                && !BotNativeModel.shouldRouteSend(false, "hi")
                && "c1".equals(BotNativeModel.sendChatId(nv1, "nope"))
                && "c1".equals(BotNativeModel.sendChatId(nv1, ""))
                && "c2".equals(BotNativeModel.sendChatId(nv2, "c2"))
                && "c2".equals(BotNativeModel.sendChatId(nv2, "nope"))
                && "botA".equals(BotNativeModel.sendBotFor(nv1, "c1"))
                && "botB".equals(BotNativeModel.sendBotFor(nv1, "c2"))
                && "botB".equals(BotNativeModel.sendBotFor(nv2, "c2")),
                "");

        // pure inbound boundary: directive-looking remote text stays display-only; non-message events dropped
        JSONObject cmdEv = new JSONObject("{\"seq\":50,\"type\":\"command\",\"msg_id\":\"cmd1\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"role\":\"user\",\"text\":\"/shell rm -rf /sdcard\",\"ts\":1700004000}");
        JSONObject toolEv = new JSONObject("{\"seq\":51,\"type\":\"tool_call\",\"msg_id\":\"tc1\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"text\":\"open app\",\"ts\":1700004001}");
        JSONObject actEv = new JSONObject("{\"seq\":52,\"type\":\"action\",\"msg_id\":\"ac1\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"text\":\"click\",\"ts\":1700004002}");
        JSONObject msgEv = new JSONObject("{\"seq\":53,\"type\":\"message\",\"msg_id\":\"d1\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"role\":\"user\",\"text\":\"/shell rm -rf /sdcard && reboot\",\"ts\":1700004003}");
        JSONObject askEv = new JSONObject("{\"seq\":54,\"type\":\"ask\",\"msg_id\":\"d2\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"role\":\"assistant\",\"subject\":\"Confirm?\",\"text\":\"Confirm?\\n\\nRun vs_open?\",\"ts\":1700004004}");
        JSONObject inStore = BotStore.emptyStore();
        int cmdApplied = BotStore.applyEvent(inStore, cmdEv) + BotStore.applyEvent(inStore, toolEv) + BotStore.applyEvent(inStore, actEv);
        int msgApplied = BotStore.applyEvent(inStore, msgEv) + BotStore.applyEvent(inStore, askEv);
        JSONArray inMsgs = BotStore.messages(inStore, "botA", "c1");
        boolean noCmdKeys = true;
        for (int i = 0; i < inMsgs.length(); i++) {
            JSONObject m = inMsgs.optJSONObject(i);
            if (m != null && (m.has("command") || m.has("tool") || m.has("executed") || m.has("action"))) noCmdKeys = false;
        }
        check("bot_inbound_display_only",
                BotInbound.isDisplayOnlyEvent(msgEv) && BotInbound.isDisplayOnlyEvent(askEv)
                && !BotInbound.isDisplayOnlyEvent(cmdEv) && !BotInbound.isDisplayOnlyEvent(toolEv) && !BotInbound.isDisplayOnlyEvent(actEv)
                && "display_only".equals(BotInbound.disposition(msgEv)) && "ignore".equals(BotInbound.disposition(cmdEv))
                && "display_only".equals(BotInbound.textDisposition("/shell rm -rf /sdcard"))
                && BotInbound.boundary().contains("no-local-commands")
                && cmdApplied == 0 && msgApplied == 2
                && inMsgs.length() == 2
                && "/shell rm -rf /sdcard && reboot".equals(inMsgs.optJSONObject(0).optString("text", ""))
                && "Confirm?\n\nRun vs_open?".equals(inMsgs.optJSONObject(1).optString("text", ""))
                && noCmdKeys,
                "cmdApplied=" + cmdApplied + " msgApplied=" + msgApplied + " len=" + inMsgs.length());

        // outbound send stays a pure bridge POST /bot/send body
        JSONObject sb = BotStore.buildSendBody("c1", "botA", "hello", "", "k1");
        java.util.Iterator<String> sbKeys = sb.keys();
        java.util.List<String> sbKeyList = new java.util.ArrayList<String>();
        while (sbKeys.hasNext()) sbKeyList.add(sbKeys.next());
        check("bot_connector_send_pure",
                BotConnector.buildSendUrl("http://127.0.0.1:19200/").equals("http://127.0.0.1:19200/bot/send")
                && BotConnector.buildSendUrl("http://127.0.0.1:19200").equals("http://127.0.0.1:19200/bot/send")
                && "a\\\"b\\\\c\\nd".equals(BotConnector.jsonEsc("a\"b\\c\nd"))
                && sbKeyList.size() == 4
                && sbKeyList.contains("chat_id") && sbKeyList.contains("bot") && sbKeyList.contains("text") && sbKeyList.contains("idem_key")
                && !sb.has("command") && !sb.has("tool") && !sb.has("exec"),
                sbKeyList.toString());

        // sidebar entry routes to the native virtual session (no standalone Activity jump)
        int startedBefore = android.content.Context.started.size();
        try {
            java.lang.reflect.Field tap = BotSidebar.class.getDeclaredField("sTapChatId");
            tap.setAccessible(true);
            tap.set(null, "c9");
            Method lb = BotSidebar.class.getDeclaredMethod("launchBot", Context.class);
            lb.setAccessible(true);
            lb.invoke(null, new Context());
        } catch (Throwable ignore) { }
        check("bot_sidebar_native_entry",
                BotNativeSession.openCount == 1 && "c9".equals(BotNativeSession.lastOpenChatId)
                && android.content.Context.started.size() == startedBefore,
                "openCount=" + BotNativeSession.openCount + " last=" + BotNativeSession.lastOpenChatId
                        + " started=" + android.content.Context.started.size());

        // ---- Cross-process native launch: one-shot token model (notification tap / Settings button) ----
        String tokA = BotLaunch.newToken();
        String tokB = BotLaunch.newToken();
        check("bot_launch_token_format",
                BotLaunch.isValidToken(tokA) && BotLaunch.isValidToken(tokB) && !tokA.equals(tokB)
                && !BotLaunch.isValidToken(null) && !BotLaunch.isValidToken("")
                && !BotLaunch.isValidToken("../../etc/passwd")
                && !BotLaunch.isValidToken("0123456789abcdef0123456789ABCDEF")
                && !BotLaunch.isValidToken("0123456789abcdef0123456789abcde")
                && "c1".equals(BotLaunch.sanitizeChatId("  c1  "))
                && "c1c2".equals(BotLaunch.sanitizeChatId("c1\nc2"))
                && BotLaunch.sanitizeChatId(repeat("x", 200)).length() == BotLaunch.MAX_CHAT_ID_CHARS,
                tokA + " / " + tokB);

        JSONObject launchStore = BotStore.emptyStore();
        long nowL = 1700010000000L;
        BotLaunch.issue(launchStore, tokA, "c1", nowL, BotLaunch.TTL_NOTIFY_MS);
        BotLaunch.issue(launchStore, tokB, "c2", nowL, 5000L);
        JSONObject cA = BotLaunch.consume(launchStore, tokA, nowL + 1000L);
        JSONObject cA2 = BotLaunch.consume(launchStore, tokA, nowL + 2000L);
        JSONObject cB = BotLaunch.consume(launchStore, tokB, nowL + 6000L);
        JSONObject cBad = BotLaunch.consume(launchStore, "not-a-token", nowL);
        check("bot_launch_token_oneshot_expiry",
                cA.optBoolean("ok", false) && "c1".equals(cA.optString("chat_id", ""))
                && !cA2.optBoolean("ok", true) && "expired".equals(cB.optString("reason", ""))
                && !cB.optBoolean("ok", true) && !cBad.optBoolean("ok", true)
                && launchStore.optJSONArray(BotLaunch.KEY_TOKENS) == null,
                "cA=" + cA + " cA2=" + cA2 + " cB=" + cB);

        // expiry prune + bounded token count
        JSONObject pruneStore = BotStore.emptyStore();
        BotLaunch.issue(pruneStore, BotLaunch.newToken(), "old", nowL, 1000L);
        BotLaunch.issue(pruneStore, tokA, "fresh", nowL, BotLaunch.TTL_NOTIFY_MS);
        int pruned = BotLaunch.prune(pruneStore, nowL + 2000L);
        JSONArray tokArr = pruneStore.optJSONArray(BotLaunch.KEY_TOKENS);
        JSONObject capStore = BotStore.emptyStore();
        for (int i = 0; i < BotLaunch.MAX_TOKENS + 5; i++) {
            BotLaunch.issue(capStore, BotLaunch.newToken(), "c" + i, nowL, BotLaunch.TTL_NOTIFY_MS);
        }
        JSONArray capArr = capStore.optJSONArray(BotLaunch.KEY_TOKENS);
        check("bot_launch_token_prune_cap",
                pruned == 1 && tokArr != null && tokArr.length() == 1
                && "fresh".equals(tokArr.optJSONObject(0).optString("chat_id", ""))
                && capArr != null && capArr.length() == BotLaunch.MAX_TOKENS,
                "pruned=" + pruned + " tokLen=" + (tokArr == null ? -1 : tokArr.length()) + " capLen=" + (capArr == null ? -1 : capArr.length()));

        // fixed trampoline Intent: component/action/extras never come from remote message content
        android.content.Intent fixedIt = BotLauncher.buildOpenIntent(tokA);
        String evilChat = "/shell rm -rf /sdcard\nandroid.intent.action.VIEW";
        JSONObject notifStore = BotStore.emptyStore();
        android.content.Intent notifIt = BotLauncher.intentWithTokenInStore(notifStore, evilChat, nowL, BotLaunch.TTL_NOTIFY_MS);
        String notifTok = notifIt.extras.get(BotLaunch.EXTRA_TOKEN);
        JSONObject notifRec = null;
        JSONArray notifToks = notifStore.optJSONArray(BotLaunch.KEY_TOKENS);
        if (notifToks != null && notifToks.length() > 0) notifRec = notifToks.optJSONObject(0);
        JSONObject notifConsume = BotLaunch.consume(notifStore, notifTok, nowL + 1L);
        check("bot_launcher_trampoline_intent",
                BotLaunch.AMOO_PKG.equals(fixedIt.pkg)
                && BotLaunch.TRAMPOLINE_CLS.equals(fixedIt.className)
                && BotLaunch.ACTION.equals(fixedIt.action)
                && (fixedIt.flags & android.content.Intent.FLAG_ACTIVITY_NEW_TASK) != 0
                && fixedIt.extras.size() == 1 && tokA.equals(fixedIt.extras.get(BotLaunch.EXTRA_TOKEN))
                && BotLaunch.AMOO_PKG.equals(notifIt.pkg)
                && BotLaunch.TRAMPOLINE_CLS.equals(notifIt.className)
                && BotLaunch.ACTION.equals(notifIt.action)
                && notifIt.extras.size() == 1
                && BotLaunch.isValidToken(notifTok)
                && notifRec != null && notifRec.optString("chat_id", "").indexOf('\n') < 0
                && notifRec.optString("chat_id", "").length() <= BotLaunch.MAX_CHAT_ID_CHARS
                && notifConsume.optBoolean("ok", false)
                && notifConsume.optString("chat_id", "").indexOf('\n') < 0,
                "fixed=" + fixedIt.pkg + "/" + fixedIt.className + "/" + fixedIt.action + " extras=" + fixedIt.extras);

        // Settings button path: persisted token (cross-process store) -> fixed trampoline Intent -> one-shot consume
        Context launchCtx = new Context();
        int startedBeforeL = Context.started.size();
        boolean opened = BotLauncher.openNative(launchCtx, "c2");
        android.content.Intent settingsIt = Context.started.size() > startedBeforeL
                ? Context.started.get(Context.started.size() - 1) : null;
        String settingsTok = settingsIt == null ? "" : settingsIt.extras.get(BotLaunch.EXTRA_TOKEN);
        JSONObject persistedBefore = BotConnector.loadStore(launchCtx);
        JSONArray persistedToks = persistedBefore.optJSONArray(BotLaunch.KEY_TOKENS);
        JSONObject settingsConsume = BotConnector.consumeLaunchToken(launchCtx, settingsTok);
        JSONObject settingsReplay = BotConnector.consumeLaunchToken(launchCtx, settingsTok);
        JSONObject settingsBad = BotConnector.consumeLaunchToken(launchCtx, "00000000000000000000000000000000");
        JSONObject persistedAfter = BotConnector.loadStore(launchCtx);
        check("bot_launcher_settings_path",
                opened && Context.started.size() == startedBeforeL + 1 && settingsIt != null
                && BotLaunch.AMOO_PKG.equals(settingsIt.pkg)
                && BotLaunch.TRAMPOLINE_CLS.equals(settingsIt.className)
                && BotLaunch.ACTION.equals(settingsIt.action)
                && settingsIt.extras.size() == 1 && BotLaunch.isValidToken(settingsTok)
                && persistedToks != null && persistedToks.length() == 1
                && settingsTok.equals(persistedToks.optJSONObject(0).optString("token", ""))
                && settingsConsume.optBoolean("ok", false) && "c2".equals(settingsConsume.optString("chat_id", ""))
                && !settingsReplay.optBoolean("ok", true)
                && !settingsBad.optBoolean("ok", true)
                && persistedAfter.optJSONArray(BotLaunch.KEY_TOKENS) == null,
                "opened=" + opened + " consume=" + settingsConsume + " replay=" + settingsReplay);

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }
}
