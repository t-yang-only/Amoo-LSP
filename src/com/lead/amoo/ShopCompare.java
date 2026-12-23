package com.lead.amoo;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 零经验 3 虚拟屏 × 3 并行子代理电商比价引擎（淘宝 / 京东 / 拼多多）。
 *
 * <p>特性：
 * <ul>
 *   <li><b>真并行</b>：为每个平台分配独立虚拟屏槽位（默认 淘宝=1 / 京东=2 / 拼多多=3）与独立子代理线程
 *       （各自独立的 ThreadLocal slot、会话 ID、messages 循环与超时预算，绝不共享或依赖 global activeSlot）；</li>
 *   <li><b>零先验经验</b>：不注入任何 apps/*.md / skills/*.md 经验文档，子代理凭通用视觉+控件规则自主完成
 *       「点击预填搜索按钮 / 关闭弹窗广告 / 等待加载 / 识别登录墙与验证码 / 提取价格与区分猜你喜欢」；</li>
 *   <li><b>双模直达</b>：关键词模式三屏并发 deep-link；以图搜款模式并行启动淘宝拍立淘（实机验证直达）
 *       + 单次视觉识图提取商品关键词，随后京东与拼多多立刻并发搜同款，并诚实标注每个平台的检索方式；</li>
 *   <li><b>容错隔离与收尾</b>：单个平台超时、报错或遇到风控/登录墙不影响其他平台返回结果；
 *       默认在 {@code finally} 中统一关闭本次比价分配的所有虚拟屏槽位。</li>
 * </ul>
 */
final class ShopCompare {
    private static final String TAG = "AmooShopCmp";
    private static final int DEFAULT_MAX_ROUNDS = 6;
    private static final int DEFAULT_TIMEOUT_SEC = 65;
    private static final int DEFAULT_MAX_ITEMS = 5;
    private static final Pattern NUM_PRICE_PAT = Pattern.compile("(\\d+(?:\\.\\d{1,2})?)");

    private ShopCompare() { }

    /** 解析平台列表，默认 [taobao, jd, pdd]，去重且最多 4 个。 */
    static List<String> parsePlatforms(JSONObject a) {
        Set<String> set = new LinkedHashSet<String>();
        if (a != null && a.has("platforms") && !a.isNull("platforms")) {
            Object raw = a.opt("platforms");
            if (raw instanceof JSONArray) {
                JSONArray arr = (JSONArray) raw;
                for (int i = 0; i < arr.length(); i++) {
                    String s = arr.optString(i, "").trim();
                    if (!s.isEmpty()) set.add(ShopSearch.normalizePlatform(s));
                }
            } else {
                String str = String.valueOf(raw).trim();
                if (!str.isEmpty()) {
                    for (String part : str.split("[,，、;；\\s]+")) {
                        if (!part.trim().isEmpty()) set.add(ShopSearch.normalizePlatform(part));
                    }
                }
            }
        }
        if (set.isEmpty()) {
            set.add("taobao");
            set.add("jd");
            set.add("pdd");
        }
        List<String> out = new ArrayList<String>();
        for (String p : set) {
            out.add(p);
            if (out.size() >= VsScreen.MAX_SLOTS) break;
        }
        return out;
    }

    /** Returns the list of currently idle slot ids (1..MAX_SLOTS) that are not occupied by any running virtual screen. */
    static List<Integer> idleSlots() {
        List<Integer> out = new ArrayList<Integer>();
        for (int s = 1; s <= VsScreen.MAX_SLOTS; s++) {
            try {
                if (VsScreen.getSlot(s) == null) out.add(Integer.valueOf(s));
            } catch (Throwable ignore) {
                out.add(Integer.valueOf(s));
            }
        }
        return out;
    }

    /** 为平台列表分配严格互不冲突且实际空闲的槽位；空闲不足时返回少于 platforms 的数量。 */
    static Map<String, Integer> allocatePlatformSlots(List<String> platforms, List<Integer> idle) {
        Map<String, Integer> assigned = new LinkedHashMap<String, Integer>();
        Set<Integer> used = new LinkedHashSet<Integer>();
        Set<Integer> free = idle == null ? null : new LinkedHashSet<Integer>(idle);
        for (String p : platforms) {
            int pref = preferredSlotFor(p);
            if (pref >= 1 && pref <= VsScreen.MAX_SLOTS && !used.contains(Integer.valueOf(pref))
                    && (free == null || free.contains(Integer.valueOf(pref)))) {
                assigned.put(p, Integer.valueOf(pref));
                used.add(Integer.valueOf(pref));
            }
        }
        for (String p : platforms) {
            if (assigned.containsKey(p)) continue;
            for (int s = 1; s <= VsScreen.MAX_SLOTS; s++) {
                if (!used.contains(Integer.valueOf(s)) && (free == null || free.contains(Integer.valueOf(s)))) {
                    assigned.put(p, Integer.valueOf(s));
                    used.add(Integer.valueOf(s));
                    break;
                }
            }
        }
        return assigned;
    }

    /** 为平台列表分配严格互不冲突的槽位（1..MAX_SLOTS）：默认 taobao=1, jd=2, pdd=3。 */
    static Map<String, Integer> allocatePlatformSlots(List<String> platforms) {
        return allocatePlatformSlots(platforms, null);
    }

    static Map<String, Integer> allocatePlatformSlotsLegacy(List<String> platforms) {
        Map<String, Integer> assigned = new LinkedHashMap<String, Integer>();
        Set<Integer> used = new LinkedHashSet<Integer>();
        // Preferred fixed slots for readability in UI progress cards
        for (String p : platforms) {
            int pref = preferredSlotFor(p);
            if (pref >= 1 && pref <= VsScreen.MAX_SLOTS && !used.contains(pref)) {
                assigned.put(p, Integer.valueOf(pref));
                used.add(Integer.valueOf(pref));
            }
        }
        for (String p : platforms) {
            if (assigned.containsKey(p)) continue;
            for (int s = 1; s <= VsScreen.MAX_SLOTS; s++) {
                if (!used.contains(Integer.valueOf(s))) {
                    assigned.put(p, Integer.valueOf(s));
                    used.add(Integer.valueOf(s));
                    break;
                }
            }
        }
        return assigned;
    }

    /** In-process reservation set to avoid TOCTOU between idleSlots() and createSlot(). */
    private static final Object RESERVE_LOCK = new Object();
    private static final Set<Integer> RESERVED_SLOTS = new LinkedHashSet<Integer>();

    private static int preferredSlotFor(String platform) {
        if ("taobao".equals(platform)) return 1;
        if ("jd".equals(platform)) return 2;
        if ("pdd".equals(platform)) return 3;
        return 4;
    }

    static String resolveCompareMode(String explicitMode, String query, boolean hasImage) {
        return ShopSearch.resolveImageSearchMode(explicitMode, query, hasImage);
    }

    /** 主入口：由 ChatRelay.execTool("shop_compare", ...) 或 VsServer "/vs/shop/compare" 调用。 */
    static String execute(final Context ctx, String argsJson, String sessionLastImagePath, final String parentCid) {
        final long wallStart = SystemClock.uptimeMillis();
        JSONObject a = PermissionGate.parseArgsQuiet(argsJson);
        List<String> platforms = parsePlatforms(a);
        String explicitQuery = a.optString("query", a.optString("keyword", "")).trim();
        String explicitImg = a.optString("image_path", a.optString("image", a.optString("path", ""))).trim();
        final boolean keepOpen = "true".equalsIgnoreCase(String.valueOf(a.opt("keep_open")));
        final int maxRounds = clamp(a.optInt("max_rounds", DEFAULT_MAX_ROUNDS), 2, 10);
        final int timeoutSec = clamp(a.optInt("timeout_sec", DEFAULT_TIMEOUT_SEC), 20, 120);
        final int maxItems = clamp(a.optInt("max_items", DEFAULT_MAX_ITEMS), 1, 10);

        boolean allowFallback = !ChatRelay.hasExplicitSessionImageScope();
        final String imgPath = ShopSearch.resolveBestImagePath(explicitImg, sessionLastImagePath, allowFallback);
        final String mode = resolveCompareMode(a.optString("mode", ""), explicitQuery, !imgPath.isEmpty());
        if ("text".equals(mode) && explicitQuery.isEmpty()) {
            return "{\"ok\":false,\"error\":\"缺少比价关键词 query（或传入 image_path / 随消息上传图片进行以图比价）\"}";
        }
        if ("image".equals(mode) && imgPath.isEmpty() && explicitQuery.isEmpty()) {
            return "{\"ok\":false,\"error\":\"未找到可用于以图比价的图片（请先上传图片或提供 query 关键词）\"}";
        }

        // Load upstream API config once for all sub-agents
        JSONObject cfg = CfgClient.get(ctx);
        String base = Store.str(cfg, Store.K_BASE_URL, "").trim();
        final String apiKey = Store.str(cfg, Store.K_API_KEY, "").trim();
        String model = Store.str(cfg, Store.K_MODEL, "").trim();
        if (model.isEmpty() || "auto".equalsIgnoreCase(model)) model = Store.str(cfg, Store.K_THIRD_MODEL, "").trim();
        if (model.isEmpty() || "auto".equalsIgnoreCase(model)) model = "deepseek";
        final String finalModel = model;
        if (base.isEmpty()) {
            return "{\"ok\":false,\"error\":\"未配置上游 API base_url，无法启动并行比价子代理\"}";
        }
        final String upstreamUrl = AiReviewer.buildCompletionsUrl(base);

        final Map<String, Integer> slotMap;
        synchronized (RESERVE_LOCK) {
            List<Integer> free = idleSlots();
            free.removeAll(RESERVED_SLOTS);
            slotMap = allocatePlatformSlots(platforms, free);
            if (slotMap.size() < platforms.size()) {
                return "{\"ok\":false,\"error\":\"空闲虚拟屏槽位不足（需要 " + platforms.size() + " 个空闲槽位，当前空闲：" + free + "），请先关闭已占用的虚拟屏\"}";
            }
            // Reserve chosen slots atomically so concurrent ShopCompare calls cannot double-allocate.
            RESERVED_SLOTS.addAll(slotMap.values());
        }
        final ChatRelay.DeltaSink parentSink = ChatRelay.currentProgressSink();
        final Object sinkLock = new Object();
        final String parentRoute = ChatRelay.currentRoute();
        final String parentPrompt = ChatRelay.currentUserPrompt();
        final String baseCid = (parentCid == null || parentCid.trim().isEmpty()) ? ("cmp_" + System.currentTimeMillis()) : parentCid.trim();

        emitProgress(parentSink, sinkLock, "启动并行比价（" + mode + "，零经验模式）：共 " + platforms.size()
                + " 个平台 / " + platforms.size() + " 块独立虚拟屏并发执行…\n");

        final AtomicInteger thIdx = new AtomicInteger(1);
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, platforms.size() + 1), new ThreadFactory() {
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "amoo-cmp-" + thIdx.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        });

        final java.util.concurrent.atomic.AtomicReference<String> sharedQueryRef =
                new java.util.concurrent.atomic.AtomicReference<String>(explicitQuery == null ? "" : explicitQuery);
        // Backward-compatible array view removed: all readers/writers below use sharedQueryRef for JMM visibility.
        final java.util.concurrent.CountDownLatch queryReady = new java.util.concurrent.CountDownLatch(
                ("image".equals(mode) && explicitQuery.isEmpty()) ? 1 : 0);

        // Image mode: kick off fast single-shot vision keyword identification IN PARALLEL with Taobao 拍立淘!
        if ("image".equals(mode) && explicitQuery.isEmpty() && !imgPath.isEmpty()) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    long kt0 = SystemClock.uptimeMillis();
                    try {
                        emitProgress(parentSink, sinkLock, "[识图] 正在提取图片商品关键词供京东/拼多多并发检索…\n");
                        String kw = ChatRelay.identifyProductKeywordFromImage(upstreamUrl, apiKey, finalModel, imgPath);
                        if (kw != null && !kw.trim().isEmpty()) {
                            sharedQueryRef.set(kw.trim());
                            emitProgress(parentSink, sinkLock, "[识图] 已识别商品词：「" + sharedQueryRef.get()
                                    + "」（" + (SystemClock.uptimeMillis() - kt0) + "ms）\n");
                        } else {
                            emitProgress(parentSink, sinkLock, "[识图] 未提取到明确商品词，将等待淘宝拍立淘标题补充\n");
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "vision keyword err: " + t);
                    } finally {
                        // If vision gave no keyword, wait briefly for Taobao 拍立淘 title supplement before releasing waiters
                        if (sharedQueryRef.get() == null || sharedQueryRef.get().isEmpty()) {
                            long dl = SystemClock.uptimeMillis() + 12000L;
                            while (SystemClock.uptimeMillis() < dl
                                    && (sharedQueryRef.get() == null || sharedQueryRef.get().isEmpty())) {
                                try { Thread.sleep(200L); } catch (InterruptedException ie) { break; }
                            }
                        }
                        queryReady.countDown();
                    }
                }
            });
        }

        // Submit all platform sub-agents simultaneously!
        final List<Integer> openedSlots = Collections.synchronizedList(new ArrayList<Integer>());
        Map<String, Future<JSONObject>> futures = new LinkedHashMap<String, Future<JSONObject>>();
        for (final String platform : platforms) {
            final int slot = slotMap.containsKey(platform) ? slotMap.get(platform).intValue() : 1;
            final String label = ShopSearch.labelForPlatform(platform);
            futures.put(platform, pool.submit(new Callable<JSONObject>() {
                @Override public JSONObject call() {
                    long pt0 = SystemClock.uptimeMillis();
                    String myCid = baseCid + ":sub:" + platform;
                    String myTag = "[" + label + "·槽" + slot + "]";
                    final boolean[] openedByMe = new boolean[]{false};
                    try {
                        boolean useDirectImg = "image".equals(mode) && ShopSearch.isDirectImageSearchReliable(platform) && !imgPath.isEmpty();
                        String myQuery = sharedQueryRef.get();
                        String searchMethod = useDirectImg ? "direct_image_search" : "text_search";

                        if ("image".equals(mode) && !useDirectImg && (myQuery == null || myQuery.isEmpty())) {
                            // Wait briefly for parallel vision keyword identification (max 15s)
                            try { queryReady.await(15L, TimeUnit.SECONDS); } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                            long waitTitleDl = SystemClock.uptimeMillis() + 8000L;
                            while (SystemClock.uptimeMillis() < waitTitleDl
                                    && (sharedQueryRef.get() == null || sharedQueryRef.get().isEmpty())) {
                                try { Thread.sleep(200L); } catch (InterruptedException ie) { break; }
                            }
                            myQuery = sharedQueryRef.get();
                            if (myQuery == null || myQuery.isEmpty()) {
                                return buildErrorResult(platform, label, slot, -1, "image_keyword_unavailable",
                                        "该平台后台以图搜款在 Android 16 虚屏不可用，且未能从图片提取商品关键词",
                                        SystemClock.uptimeMillis() - pt0, 0);
                            }
                            searchMethod = "visual_keyword_search";
                        }

                        // Bind isolated ThreadLocals for this sub-agent
                        ChatRelay.bindSubAgentContext(slot, myCid, parentRoute, parentPrompt, finalModel, imgPath);

                        JSONObject launchArgs = new JSONObject();
                        launchArgs.put("platform", platform);
                        launchArgs.put("slot", slot);
                        if (useDirectImg) {
                            launchArgs.put("mode", "image");
                            launchArgs.put("image_path", imgPath);
                        } else {
                            launchArgs.put("mode", "text");
                            launchArgs.put("query", myQuery);
                        }
                        emitProgress(parentSink, sinkLock, myTag + " 启动虚拟屏"
                                + (useDirectImg ? "（拍立淘以图搜款）" : ("（搜「" + myQuery + "」）")) + "…\n");

                        String launchRes = ShopSearch.execute(ctx, launchArgs.toString(), imgPath);
                        JSONObject lo = parseJsonQuiet(launchRes);
                        if (lo == null || !lo.optBoolean("ok", false)) {
                            String err = lo == null ? launchRes : lo.optString("error", launchRes);
                            emitProgress(parentSink, sinkLock, myTag + " 启动失败：" + cut(err, 80) + "\n");
                            return buildErrorResult(platform, label, slot, -1, "launch_failed", err,
                                    SystemClock.uptimeMillis() - pt0, 0);
                        }
                        openedByMe[0] = true;
                        openedSlots.add(Integer.valueOf(slot));
                        int displayId = lo.optInt("displayId", VsScreen.displayId(slot));
                        emitProgress(parentSink, sinkLock, myTag + " displayId=" + displayId + " 已拉起，等待页面首帧…\n");

                        // Wait for initial render concurrently across all 3 displays
                        sleepQuiet(useDirectImg ? 3000L : 2400L);

                        JSONObject subRes = runSubAgentLoop(
                                ctx, myCid, upstreamUrl, apiKey, finalModel,
                                platform, label, slot, displayId, mode, myQuery, searchMethod,
                                maxRounds, maxItems, timeoutSec * 1000L, pt0, myTag, parentSink, sinkLock);

                        // If Taobao 拍立淘 got an exact title while vision keyword was still empty, populate it for late waiters
                        if (useDirectImg && sharedQueryRef.get().isEmpty()) {
                            JSONArray items = subRes.optJSONArray("items");
                            if (items != null && items.length() > 0) {
                                String t0 = items.optJSONObject(0).optString("title", "").trim();
                                if (!t0.isEmpty()) sharedQueryRef.compareAndSet("", cut(t0, 20));
                            }
                        }
                        return subRes;
                    } catch (Throwable t) {
                        Log.w(TAG, "subagent " + platform + " err: " + t);
                        emitProgress(parentSink, sinkLock, myTag + " 异常：" + cut(String.valueOf(t), 80) + "\n");
                        return buildErrorResult(platform, label, slot, VsScreen.displayId(slot), "exception",
                                String.valueOf(t), SystemClock.uptimeMillis() - pt0, 0);
                    } finally {
                        ChatRelay.clearSubAgentContext();
                        if (!keepOpen && openedByMe[0]) {
                            try {
                                VsScreen.closeSlot(ctx, slot, false, Boolean.FALSE);
                            } catch (Throwable ignore) { }
                        }
                    }
                }
            }));
        }

        // Gather all futures with bounded total wait
        List<JSONObject> results = new ArrayList<JSONObject>();
        long totalCapMs = (timeoutSec + 20L) * 1000L;
        long deadline = SystemClock.uptimeMillis() + totalCapMs;
        for (Map.Entry<String, Future<JSONObject>> e : futures.entrySet()) {
            String p = e.getKey();
            String label = ShopSearch.labelForPlatform(p);
            int slot = slotMap.containsKey(p) ? slotMap.get(p).intValue() : 1;
            long rem = Math.max(1000L, deadline - SystemClock.uptimeMillis());
            try {
                JSONObject r = e.getValue().get(rem, TimeUnit.MILLISECONDS);
                results.add(r != null ? r : buildErrorResult(p, label, slot, -1, "empty", "子代理返回空结果", 0L, 0));
            } catch (Throwable t) {
                e.getValue().cancel(true);
                results.add(buildErrorResult(p, label, slot, -1, "timeout", "平台比价子代理超时（>" + timeoutSec + "s）",
                        SystemClock.uptimeMillis() - wallStart, 0));
            }
        }
        pool.shutdownNow();

        // Safety sweep: ensure all slots we allocated are closed unless keep_open=true
        if (!keepOpen) {
            synchronized (openedSlots) {
                for (Integer sl : openedSlots) {
                    try {
                        if (VsScreen.getSlot(sl.intValue()) != null) {
                            VsScreen.closeSlot(ctx, sl.intValue(), false, Boolean.FALSE);
                        }
                    } catch (Throwable ignore) { }
                }
            }
        }
        synchronized (RESERVE_LOCK) { RESERVED_SLOTS.removeAll(slotMap.values()); }

        long wallElapsed = SystemClock.uptimeMillis() - wallStart;
        JSONObject merged = mergeAndSortComparison(mode, sharedQueryRef.get(), imgPath, results, wallElapsed, keepOpen);
        emitProgress(parentSink, sinkLock, "并行比价完成，总耗时 " + String.format(Locale.US, "%.1fs", wallElapsed / 1000.0)
                + "（加速比 " + merged.optString("parallel_speedup", "1.0x") + "），已提取 "
                + merged.optInt("total_items", 0) + " 条商品报价。\n");
        Log.i(TAG, "compare done mode=" + mode + " wall=" + wallElapsed + "ms items=" + merged.optInt("total_items", 0)
                + " speedup=" + merged.optString("parallel_speedup", "1.0x"));
        return merged.toString();
    }

    private static JSONObject runSubAgentLoop(
            Context ctx, String subCid, String upstreamUrl, String apiKey, String model,
            String platform, String label, int slot, int displayId,
            String mode, String query, String searchMethod,
            int maxRounds, int maxItems, long timeoutMs, long startedAt,
            String myTag, ChatRelay.DeltaSink parentSink, Object sinkLock) throws Exception {

        JSONArray messages = new JSONArray();
        messages.put(ChatRelay.msg("system", buildSubAgentSystemPrompt(platform, label, mode, query, searchMethod, maxItems)));

        // Round 0 bootstrap: immediately observe fresh screenshot + compact nodes without wasting an LLM round
        String shotJson = VsScreen.see(ctx, slot);
        JSONObject firstShot = parseJsonQuiet(shotJson);
        int sw = firstShot != null ? firstShot.optInt("screenW", 1200) : 1200;
        int sh = firstShot != null ? firstShot.optInt("screenH", 2670) : 2670;
        String firstPath = firstShot != null ? firstShot.optString("path", "") : "";
        String firstNodes = "";
        try {
            String dump = VsUi.dump(displayId);
            firstNodes = OfficialAutoBridge.compactNodesSummary(dump, sw, sh, 60).toString();
        } catch (Throwable ignore) { }
        if (firstPath.isEmpty() || (firstShot != null && firstShot.optBoolean("blankFrame", false))) {
            sleepQuiet(1800L);
            shotJson = VsScreen.see(ctx, slot);
            firstShot = parseJsonQuiet(shotJson);
            if (firstShot != null) {
                firstPath = firstShot.optString("path", firstPath);
                sw = firstShot.optInt("screenW", sw);
                sh = firstShot.optInt("screenH", sh);
            }
            try {
                firstNodes = OfficialAutoBridge.compactNodesSummary(VsUi.dump(displayId), sw, sh, 60).toString();
            } catch (Throwable ignore) { }
        }

        String initText = "这是「" + label + "」（槽" + slot + "，displayId=" + displayId + "）当前实时画面与精简控件。\n"
                + "目标：" + ("direct_image_search".equals(searchMethod) ? "从以图搜款结果页" : ("搜索「" + query + "」并从结果页"))
                + "提取最多 " + maxItems + " 条带真实价格的商品。\n"
                + "精简控件：" + cut(firstNodes, 2400);
        appendVisionOrTextMsg(messages, initText, firstPath);

        JSONArray tools = buildSubAgentTools();
        int[] reasoningDowngrade = new int[]{0};
        boolean[] visionDisabled = new boolean[]{false};
        boolean[] streamOptionsDisabled = new boolean[]{false};
        boolean[] hadPriorReasoning = new boolean[]{false};
        int steps = 0;

        String finalContent = "";
        for (int round = 0; round < maxRounds; round++) {
            long elapsed = SystemClock.uptimeMillis() - startedAt;
            if (elapsed >= timeoutMs) {
                emitProgress(parentSink, sinkLock, myTag + " 达到时间预算（" + (elapsed / 1000) + "s），中止并保留已获信息\n");
                return buildErrorResult(platform, label, slot, displayId, "timeout",
                        "子代理达到时间预算 " + (timeoutMs / 1000) + "s", elapsed, steps);
            }

            // Keep sub-agent context super slim: keep only latest 2 screenshots
            ChatRelay.pruneOldImagesInPlace(messages, 2);
            if (visionDisabled[0]) ChatRelay.flattenAllImagesToText(messages);

            JSONObject reqBody = new JSONObject();
            reqBody.put("model", model);
            reqBody.put("messages", messages);
            reqBody.put("tools", tools);
            reqBody.put("tool_choice", "auto");
            reqBody.put("stream", true);

            StringBuilder content = new StringBuilder();
            Map<Integer, String[]> calls = new HashMap<Integer, String[]>();
            String err = ChatRelay.streamUpstreamForSubAgent(
                    ctx, subCid, upstreamUrl, apiKey, model,
                    reqBody, messages, 32768,
                    reasoningDowngrade, visionDisabled, streamOptionsDisabled,
                    hadPriorReasoning, content, calls, round);
            if (err != null) {
                if (content.length() > 0) {
                    finalContent = content.toString();
                    break;
                }
                emitProgress(parentSink, sinkLock, myTag + " 上游错误：" + cut(err, 70) + "\n");
                return buildErrorResult(platform, label, slot, displayId, "upstream_error", err,
                        SystemClock.uptimeMillis() - startedAt, steps);
            }

            if (calls.isEmpty()) {
                finalContent = ChatRelay.stripDsmlLeak(content.toString()).trim();
                break;
            }

            // Execute sub-agent tool call(s) on its OWN isolated slot
            List<Integer> keys = new ArrayList<Integer>(calls.keySet());
            Collections.sort(keys);
            JSONArray tcArr = new JSONArray();
            for (Integer k : keys) {
                String[] cur = calls.get(k);
                JSONObject fnObj = new JSONObject();
                fnObj.put("name", cur[1]);
                fnObj.put("arguments", cur[2].isEmpty() ? "{}" : cur[2]);
                JSONObject tc = new JSONObject();
                tc.put("id", cur[0].isEmpty() ? ("sc_" + round + "_" + k) : cur[0]);
                tc.put("type", "function");
                tc.put("function", fnObj);
                tcArr.put(tc);
            }
            JSONObject am = new JSONObject();
            am.put("role", "assistant");
            am.put("content", content.toString());
            am.put("tool_calls", tcArr);
            messages.put(am);

            String latestShotPath = "";
            String latestNodes = "";
            int latestSw = sw, latestSh = sh;
            String lastToolName = "";
            for (Integer k : keys) {
                steps++;
                String[] cur = calls.get(k);
                String tName = cur[1];
                lastToolName = tName;
                String tArgs = cur[2].isEmpty() ? "{}" : cur[2];
                String tcid = cur[0].isEmpty() ? ("sc_" + round + "_" + k) : cur[0];
                // Force sub-agent's own slot on every single tool call
                String forcedArgs = forceSlotInArgs(tArgs, slot);

                if ("vs_tap".equals(tName) || "vs_swipe".equals(tName) || "vs_key".equals(tName) || "vs_type".equals(tName)) {
                    emitProgress(parentSink, sinkLock, myTag + " #" + steps + " " + tName + " "
                            + OfficialAutoBridge.compactArgSummary(tName, forcedArgs) + "\n");
                }

                String rawOut;
                if (isAllowedSubAgentTool(tName)) {
                    rawOut = ChatRelay.execTool(ctx, tName, forcedArgs, "比价子代理:" + label, subCid, "shop_subagent");
                } else {
                    rawOut = "{\"ok\":false,\"error\":\"子代理仅允许操作当前虚拟屏（vs_tap/vs_swipe/vs_see/vs_key/vs_type）\"}";
                }

                // Wait briefly after action and capture fresh frame + nodes
                if ("vs_see".equals(tName)) {
                    JSONObject so = parseJsonQuiet(rawOut);
                    if (so != null && so.optBoolean("ok", false)) {
                        latestShotPath = so.optString("path", "");
                        latestSw = so.optInt("screenW", latestSw);
                        latestSh = so.optInt("screenH", latestSh);
                    }
                    sleepQuiet(700L);
                } else if ("vs_tap".equals(tName) || "vs_swipe".equals(tName) || "vs_key".equals(tName)) {
                    sleepQuiet("vs_swipe".equals(tName) ? 450L : 1100L);
                    JSONObject so = parseJsonQuiet(VsScreen.see(ctx, slot));
                    if (so != null && so.optBoolean("ok", false)) {
                        latestShotPath = so.optString("path", "");
                        latestSw = so.optInt("screenW", latestSw);
                        latestSh = so.optInt("screenH", latestSh);
                    }
                }
                if (!latestShotPath.isEmpty()) {
                    try {
                        latestNodes = OfficialAutoBridge.compactNodesSummary(VsUi.dump(displayId), latestSw, latestSh, 60).toString();
                    } catch (Throwable ignore) { }
                }

                JSONObject tm = new JSONObject();
                tm.put("role", "tool");
                tm.put("tool_call_id", tcid);
                tm.put("content", cut(rawOut, 2600));
                messages.put(tm);
            }

            if (!latestShotPath.isEmpty()) {
                String cap = "[动作 " + lastToolName + " 后最新画面] " + label + "（槽" + slot + "）"
                        + "\n精简控件：" + cut(latestNodes, 2200)
                        + "\n如果现在已经看到商品与真实价格，请立刻停止调用工具并直接输出最终 JSON！";
                appendVisionOrTextMsg(messages, cap, latestShotPath);
            }
        }

        // If sub-agent exhausted rounds without returning JSON, force 1 clean no-tool extraction turn
        if (finalContent.isEmpty() || !finalContent.contains("{")) {
            try {
                messages.put(ChatRelay.msg("user", "不要再调用工具。请立即根据你已看到的画面，严格输出规定格式的 JSON 结果。"));
                JSONObject rb = new JSONObject();
                rb.put("model", model);
                rb.put("messages", messages);
                rb.put("stream", true);
                StringBuilder sum = new StringBuilder();
                ChatRelay.streamUpstreamForSubAgent(
                        ctx, subCid, upstreamUrl, apiKey, model,
                        rb, messages, 32768,
                        reasoningDowngrade, visionDisabled, streamOptionsDisabled,
                        hadPriorReasoning, sum, new HashMap<Integer, String[]>(), -1);
                finalContent = ChatRelay.stripDsmlLeak(sum.toString()).trim();
            } catch (Throwable ignore) { }
        }

        long totalMs = SystemClock.uptimeMillis() - startedAt;
        JSONObject parsed = parseSubAgentResultJson(finalContent, platform, label, slot, displayId, searchMethod, totalMs, steps, maxItems);
        int cnt = parsed.optJSONArray("items") != null ? parsed.optJSONArray("items").length() : 0;
        String blk = parsed.optString("blocked", "");
        if (!blk.isEmpty()) {
            emitProgress(parentSink, sinkLock, myTag + " 受阻（" + blk + "），耗时 " + String.format(Locale.US, "%.1fs", totalMs / 1000.0) + "\n");
        } else {
            emitProgress(parentSink, sinkLock, myTag + " 完成！提取 " + cnt + " 条商品（" + steps + " 步，"
                    + String.format(Locale.US, "%.1fs", totalMs / 1000.0) + "）\n");
        }
        return parsed;
    }

    private static boolean isAllowedSubAgentTool(String name) {
        return "vs_tap".equals(name) || "vs_swipe".equals(name) || "vs_see".equals(name)
                || "vs_key".equals(name) || "vs_type".equals(name) || "vs_nodes".equals(name);
    }

    private static String forceSlotInArgs(String argsJson, int slot) {
        try {
            JSONObject o = (argsJson == null || argsJson.trim().isEmpty()) ? new JSONObject() : new JSONObject(argsJson);
            o.put("slot", slot);
            return o.toString();
        } catch (Throwable ignore) {
            return "{\"slot\":" + slot + "}";
        }
    }

    private static void appendVisionOrTextMsg(JSONArray messages, String text, String imgPath) throws Exception {
        if (imgPath != null && !imgPath.isEmpty()) {
            String dataUrl = ChatRelay.encodeScreenshotAsJpegDataUrl(imgPath, 880, 76, true);
            if (dataUrl != null) {
                messages.put(ChatRelay.buildMultimodalUserMsg(text, Collections.singletonList(dataUrl), "auto"));
                return;
            }
        }
        messages.put(ChatRelay.msg("user", text));
    }

    private static String buildSubAgentSystemPrompt(String platform, String label, String mode,
                                                    String query, String searchMethod, int maxItems) {
        return "你是「" + label + "」（" + platform + "）购物比价子代理，运行在独立虚拟屏上，没有任何历史经验文档。\n"
                + "请凭实时截图和控件树自主完成提取：\n"
                + "1. 若当前停在【搜索框/热搜联想页】（看到右上角有「搜索」按钮但还没出商品卡片），立刻调用 vs_tap(text=\"搜索\") 提交搜索！\n"
                + "2. 若有开屏广告/弹窗/优惠券浮窗/权限提示挡住画面，先点「跳过/关闭/取消/×/暂不」。\n"
                + "3. 若页面空白、黑屏或还在加载转圈，调 1 次 vs_see 等待加载完成。\n"
                + "4. 若出现【登录墙 / 扫码登录 / 滑块验证码 / 风控拦截】导致看不到商品价格，严禁猜测或绕过，立刻返回：\n"
                + "   {\"ok\":false,\"blocked\":\"login_or_captcha\",\"reason\":\"简短说明\"}\n"
                + "5. 若页面提示「暂无相关商品 / 未找到同款」但下方有「猜你喜欢」推荐，请在对应商品标注 \"match_type\":\"guess_you_like\"，并在 note 中如实说明！\n"
                + "6. 一旦当前画面已经能看到商品标题和真实 ¥ 价格，**立刻停止操作（严禁点进详情页，也无需无意义下滑）**，直接输出严格 JSON（不要加 markdown 或多余文字）：\n"
                + "{\"ok\":true,\"page_state\":\"results\",\"items\":[{\"title\":\"商品名称\",\"price\":19.9,\"price_text\":\"¥19.9\",\"sales\":\"已售100+\",\"shop\":\"店铺名\",\"promo\":\"百亿补贴/券后等\",\"match_type\":\"exact|similar|guess_you_like\"}],\"note\":\"简短补充\"}\n"
                + "最多提取 " + maxItems + " 条最相关商品；price 必须是纯数字（如 19.9），不要捏造任何看不见的价格！\n"
                + "当前任务：" + ("direct_image_search".equals(searchMethod) ? "拍立淘以图搜款" : ("搜索「" + query + "」")) + "。";
    }

    private static JSONArray buildSubAgentTools() throws Exception {
        JSONArray a = new JSONArray();
        JSONObject tp = new JSONObject();
        tp.put("text", ChatRelay.prop("控件文字（建议配合 fx/fy）"));
        tp.put("fx", ChatRelay.prop("视觉横坐标 0..1"));
        tp.put("fy", ChatRelay.prop("视觉纵坐标 0..1"));
        a.put(ChatRelay.tool("vs_tap", "点击当前平台页面上的按钮/关闭弹窗/提交搜索", tp, new String[]{}));

        JSONObject sp = new JSONObject();
        sp.put("fx1", ChatRelay.prop("起点横坐标 0..1"));
        sp.put("fy1", ChatRelay.prop("起点纵坐标 0..1"));
        sp.put("fx2", ChatRelay.prop("终点横坐标 0..1"));
        sp.put("fy2", ChatRelay.prop("终点纵坐标 0..1"));
        a.put(ChatRelay.tool("vs_swipe", "滑动列表查看更多商品", sp, new String[]{"fx1", "fy1", "fx2", "fy2"}));

        a.put(ChatRelay.tool("vs_see", "等待加载并重新截取当前平台画面", new JSONObject(), new String[]{}));

        JSONObject kp = new JSONObject();
        kp.put("key", ChatRelay.prop("按键：back 或 enter"));
        a.put(ChatRelay.tool("vs_key", "发送返回键关闭弹层或回车提交搜索", kp, new String[]{"key"}));

        JSONObject typ = new JSONObject();
        typ.put("text", ChatRelay.prop("要输入的关键词"));
        typ.put("clear", ChatRelay.prop("true 清空再输"));
        a.put(ChatRelay.tool("vs_type", "向搜索框输入关键词", typ, new String[]{"text"}));
        return a;
    }

    /** 容错解析子代理输出的 JSON（支持剥离 ```json 围栏或前后闲聊）。 */
    static JSONObject parseSubAgentResultJson(String raw, String platform, String label, int slot, int displayId,
                                              String searchMethod, long elapsedMs, int steps, int maxItems) {
        JSONObject out = new JSONObject();
        try {
            out.put("platform", platform);
            out.put("label", label);
            out.put("slot", slot);
            out.put("displayId", displayId);
            out.put("search_method", searchMethod);
            out.put("elapsed_ms", elapsedMs);
            out.put("steps", steps);

            String s = raw == null ? "" : raw.trim();
            int start = s.indexOf('{');
            int end = s.lastIndexOf('}');
            JSONObject parsed = (start >= 0 && end > start) ? parseJsonQuiet(s.substring(start, end + 1)) : null;
            if (parsed == null) {
                out.put("ok", false);
                out.put("error", "子代理未能输出有效 JSON");
                out.put("raw_preview", cut(s, 240));
                out.put("items", new JSONArray());
                return out;
            }
            boolean ok = parsed.optBoolean("ok", true);
            String blocked = parsed.optString("blocked", "").trim();
            String reason = parsed.optString("reason", parsed.optString("error", "")).trim();
            String note = parsed.optString("note", "").trim();
            JSONArray rawItems = parsed.optJSONArray("items");
            JSONArray cleanItems = new JSONArray();
            if (rawItems != null) {
                for (int i = 0; i < rawItems.length() && cleanItems.length() < maxItems; i++) {
                    JSONObject it = rawItems.optJSONObject(i);
                    if (it == null) continue;
                    String title = it.optString("title", "").trim();
                    if (title.isEmpty()) continue;
                    String priceText = it.optString("price_text", it.optString("price", "")).trim();
                    double priceVal = parsePriceNumber(it.opt("price"), priceText);
                    JSONObject ci = new JSONObject();
                    ci.put("platform", platform);
                    ci.put("platform_label", label);
                    ci.put("title", title);
                    if (priceVal > 0.0) ci.put("price", Math.round(priceVal * 100.0) / 100.0);
                    ci.put("price_text", priceText.isEmpty() ? (priceVal > 0 ? ("¥" + priceVal) : "") : priceText);
                    String sales = it.optString("sales", "").trim();
                    String shop = it.optString("shop", "").trim();
                    String promo = it.optString("promo", "").trim();
                    String mt = it.optString("match_type", "similar").trim();
                    if (!sales.isEmpty()) ci.put("sales", sales);
                    if (!shop.isEmpty()) ci.put("shop", shop);
                    if (!promo.isEmpty()) ci.put("promo", promo);
                    ci.put("match_type", mt.isEmpty() ? "similar" : mt);
                    cleanItems.put(ci);
                }
            }
            if (!blocked.isEmpty()) {
                out.put("ok", false);
                out.put("blocked", blocked);
                out.put("error", reason.isEmpty() ? blocked : reason);
            } else {
                out.put("ok", ok && (cleanItems.length() > 0 || !note.isEmpty()));
                if (!reason.isEmpty() && !out.optBoolean("ok")) out.put("error", reason);
            }
            out.put("page_state", parsed.optString("page_state", ""));
            if (!note.isEmpty()) out.put("note", note);
            out.put("items", cleanItems);
            return out;
        } catch (Throwable t) {
            return buildErrorResult(platform, label, slot, displayId, "parse_error", String.valueOf(t), elapsedMs, steps);
        }
    }

    static double parsePriceNumber(Object rawPrice, String fallbackText) {
        if (rawPrice instanceof Number) {
            double d = ((Number) rawPrice).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d) && d > 0.0) return d;
        }
        String s = rawPrice == null ? "" : String.valueOf(rawPrice);
        Matcher m = NUM_PRICE_PAT.matcher(s.replace(",", ""));
        if (m.find()) {
            try { return Double.parseDouble(m.group(1)); } catch (Throwable ignore) { }
        }
        if (fallbackText != null && !fallbackText.isEmpty()) {
            Matcher m2 = NUM_PRICE_PAT.matcher(fallbackText.replace(",", ""));
            if (m2.find()) {
                try { return Double.parseDouble(m2.group(1)); } catch (Throwable ignore) { }
            }
        }
        return -1.0;
    }

    /** 汇总 3 平台结果、按价格升序排序、计算并发加速比与最低价。 */
    static JSONObject mergeAndSortComparison(String mode, String query, String imgPath,
                                             List<JSONObject> results, long wallElapsedMs, boolean keepOpen) {
        JSONObject out = new JSONObject();
        try {
            int okPlatforms = 0;
            long sumPlatformMs = 0L;
            List<JSONObject> allItems = new ArrayList<JSONObject>();
            JSONArray platArr = new JSONArray();

            for (JSONObject r : results) {
                platArr.put(r);
                sumPlatformMs += r.optLong("elapsed_ms", 0L);
                if (r.optBoolean("ok", false)) okPlatforms++;
                JSONArray items = r.optJSONArray("items");
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it != null) allItems.add(it);
                    }
                }
            }

            // Sort valid numeric prices ascending; guess_you_like ranked after exact/similar at equal priority
            Collections.sort(allItems, new Comparator<JSONObject>() {
                @Override public int compare(JSONObject a, JSONObject b) {
                    double pa = a.optDouble("price", -1.0);
                    double pb = b.optDouble("price", -1.0);
                    boolean va = pa > 0.0;
                    boolean vb = pb > 0.0;
                    if (va && !vb) return -1;
                    if (!va && vb) return 1;
                    if (!va && !vb) return 0;
                    return Double.compare(pa, pb);
                }
            });

            JSONArray sortedArr = new JSONArray();
            JSONObject lowestExactOrSimilar = null;
            JSONObject lowestAny = null;
            for (JSONObject it : allItems) {
                sortedArr.put(it);
                double p = it.optDouble("price", -1.0);
                if (p > 0.0) {
                    if (lowestAny == null) lowestAny = it;
                    String mt = it.optString("match_type", "similar");
                    if (lowestExactOrSimilar == null && !"guess_you_like".equals(mt)) {
                        lowestExactOrSimilar = it;
                    }
                }
            }

            double speedup = (wallElapsedMs > 0L && sumPlatformMs > 0L)
                    ? (sumPlatformMs / (double) wallElapsedMs) : 1.0;

            out.put("ok", okPlatforms > 0);
            out.put("mode", mode);
            out.put("zero_experience", true);
            out.put("parallel_slots", results.size());
            out.put("succeeded_platforms", okPlatforms);
            if (query != null && !query.isEmpty()) out.put("query", query);
            if (imgPath != null && !imgPath.isEmpty()) out.put("image_path", imgPath);
            out.put("keep_open", keepOpen);
            out.put("wall_elapsed_ms", wallElapsedMs);
            out.put("sum_platform_ms", sumPlatformMs);
            out.put("parallel_speedup", String.format(Locale.US, "%.2fx", speedup));
            out.put("total_items", sortedArr.length());
            JSONObject best = lowestExactOrSimilar != null ? lowestExactOrSimilar : lowestAny;
            if (best != null) out.put("lowest_item", best);
            out.put("platforms", platArr);
            out.put("items_by_price", sortedArr);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t));
            } catch (Throwable ignore) { }
        }
        return out;
    }

    /** 供 /compare 斜杠命令直接输出整洁 Markdown 比价表。 */
    static String formatMarkdownReport(String mergedJson) {
        JSONObject o = parseJsonQuiet(mergedJson);
        if (o == null) return mergedJson;
        if (!o.optBoolean("ok", false) && o.optInt("total_items", 0) == 0) {
            return "比价未获取到有效报价：" + o.optString("error", "各平台均失败或受阻");
        }
        StringBuilder sb = new StringBuilder();
        String q = o.optString("query", "");
        sb.append("### 三平台并行比价结果");
        if (!q.isEmpty()) sb.append("：").append(q);
        sb.append("\n\n");
        sb.append("- 模式：").append("image".equals(o.optString("mode")) ? "以图比价" : "关键词比价")
                .append("（").append(o.optInt("parallel_slots", 0)).append(" 屏并行，成功 ")
                .append(o.optInt("succeeded_platforms", 0)).append(" 个平台）\n");
        sb.append("- 总耗时：").append(String.format(Locale.US, "%.1fs", o.optLong("wall_elapsed_ms", 0L) / 1000.0))
                .append("（累计 ").append(String.format(Locale.US, "%.1fs", o.optLong("sum_platform_ms", 0L) / 1000.0))
                .append("，并发加速 ").append(o.optString("parallel_speedup", "1.0x")).append("）\n\n");

        JSONArray sorted = o.optJSONArray("items_by_price");
        if (sorted != null && sorted.length() > 0) {
            sb.append("| 平台 | 商品 | 价格 | 备注 |\n| --- | --- | --- | --- |\n");
            for (int i = 0; i < sorted.length() && i < 15; i++) {
                JSONObject it = sorted.optJSONObject(i);
                if (it == null) continue;
                String note = "";
                if ("guess_you_like".equals(it.optString("match_type"))) note = "猜你喜欢(非同款)";
                else if (!it.optString("promo").isEmpty()) note = it.optString("promo");
                else if (!it.optString("sales").isEmpty()) note = it.optString("sales");
                sb.append("| ").append(it.optString("platform_label"))
                        .append(" | ").append(cut(it.optString("title").replace("|", "/"), 28))
                        .append(" | ").append(it.optString("price_text"))
                        .append(" | ").append(note.replace("|", "/")).append(" |\n");
            }
            sb.append("\n");
        }
        JSONArray plats = o.optJSONArray("platforms");
        if (plats != null) {
            for (int i = 0; i < plats.length(); i++) {
                JSONObject p = plats.optJSONObject(i);
                if (p == null) continue;
                sb.append("- **").append(p.optString("label")).append("**：");
                if (p.optBoolean("ok", false)) {
                    sb.append(p.optJSONArray("items") != null ? p.optJSONArray("items").length() : 0)
                            .append(" 条，").append(String.format(Locale.US, "%.1fs", p.optLong("elapsed_ms", 0L) / 1000.0))
                            .append("（").append("direct_image_search".equals(p.optString("search_method")) ? "拍立淘原图搜" : "关键词直搜").append("）");
                    if (!p.optString("note").isEmpty()) sb.append(" — ").append(p.optString("note"));
                } else {
                    sb.append("未获取到（").append(p.optString("error", p.optString("blocked", "失败"))).append("）");
                }
                sb.append("\n");
            }
        }
        return sb.toString().trim();
    }

    private static JSONObject buildErrorResult(String platform, String label, int slot, int displayId,
                                               String errCode, String errMsg, long elapsedMs, int steps) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("platform", platform);
            o.put("label", label);
            o.put("slot", slot);
            o.put("displayId", displayId);
            o.put("blocked", errCode);
            o.put("error", errMsg == null ? errCode : errMsg);
            o.put("elapsed_ms", elapsedMs);
            o.put("steps", steps);
            o.put("items", new JSONArray());
        } catch (Throwable ignore) { }
        return o;
    }

    private static void emitProgress(ChatRelay.DeltaSink sink, Object lock, String line) {
        if (sink == null || line == null || line.isEmpty()) return;
        synchronized (lock) {
            try { sink.reasoning(line); } catch (Throwable ignore) { }
        }
    }

    private static JSONObject parseJsonQuiet(String s) {
        if (s == null || s.trim().isEmpty()) return null;
        try { return new JSONObject(s.trim()); } catch (Throwable ignore) { return null; }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    private static String cut(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) + "…" : s;
    }
}
