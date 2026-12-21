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

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }
}
