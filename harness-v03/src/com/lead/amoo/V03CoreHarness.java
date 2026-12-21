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

        // ---- 10. FsTools path sandbox & non-root command audit ----
        check("fs_resolve_alias_cn", "/storage/emulated/0/Download/a.txt".equals(FsTools.resolvePath("下载/a.txt")), FsTools.resolvePath("下载/a.txt"));
        check("fs_resolve_sdcard", "/storage/emulated/0/Documents/b.md".equals(FsTools.resolvePath("/sdcard/Documents/b.md")), FsTools.resolvePath("/sdcard/Documents/b.md"));
        check("fs_sandbox_block_data", !FsTools.isInsideUserStorage("/data/data/com.termux/files"), "should block /data/data");
        check("fs_sandbox_block_system", !FsTools.isWritableSafe("/system/bin/sh"), "should block /system");
        check("fs_protect_root_dirs", !FsTools.isDeletableSafe("/storage/emulated/0/Download")
                && !FsTools.isDeletableSafe("/storage/emulated/0/DCIM")
                && FsTools.isDeletableSafe("/storage/emulated/0/Download/tmp.txt"), "protected dirs");
        check("sys_audit_block_su", FsTools.auditSysCmdRisk("su -c id").startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("su -c id"));
        check("sys_audit_block_ksud", FsTools.auditSysCmdRisk("ksud --version").startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("ksud --version"));
        check("sys_audit_block_data_adb", FsTools.auditSysCmdRisk("ls /data/adb").startsWith("BLOCKED:"), FsTools.auditSysCmdRisk("ls /data/adb"));
        check("sys_audit_readonly_ok", "SAFE_READONLY".equals(FsTools.auditSysCmdRisk("ls -la /storage/emulated/0/Download | head -n 5")),
                FsTools.auditSysCmdRisk("ls -la /storage/emulated/0/Download | head -n 5"));
        check("sys_audit_mutating_needs_approval", FsTools.auditSysCmdRisk("rm /storage/emulated/0/Download/a.txt").startsWith("NEEDS_APPROVAL:"),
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
        // full_access mode: normal ops allowed, STILL hard-blocks su & protected paths!
        check("perm_full_del_allow", PermissionGate.evaluatePolicy("full_access", "fs_delete", "{\"path\":\"Download/a.txt\"}", false).action == PermissionGate.ACT_ALLOW, "");
        check("perm_full_still_blocks_su", PermissionGate.evaluatePolicy("full_access", "sys_cmd", "{\"cmd\":\"su -c id\"}", false).action == PermissionGate.ACT_DENY, "");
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
        PermissionGate.PolicyResult prHard = PermissionGate.evaluatePolicy("auto_review", "sys_cmd", "{\"cmd\":\"su -c id\"}", false);
        PermissionGate.PolicyResult prTap = PermissionGate.evaluatePolicy("auto_review", "vs_tap", "{\"text\":\"确认\"}", false);
        PermissionGate.PolicyResult prShWrite = PermissionGate.evaluatePolicy("auto_review", "fs_write", "{\"path\":\"tmp/run.sh\",\"content\":\"#!/bin/sh\\necho hi\"}", false);
        check("ai_review_scope_high_risk", AiReviewer.shouldUseAiReview("auto_review", aiCfg, "sys_cmd", "{\"cmd\":\"ls\"}", prSys)
                && !AiReviewer.shouldUseAiReview("auto_review", aiCfg, "sys_cmd", "{\"cmd\":\"su -c id\"}", prHard)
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

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }
}
