package com.exai.service;

import com.exai.i18n.Lang;

import com.exai.utils.HttpJsonClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

public class LLMService {
    private static final int DEFAULT_CONTEXT_BUDGET_CHARS = 100_000;

    private final String apiKey;
    private final String baseUrl;
    private final String model;
    private final double answerTemperature;
    private volatile int contextWindowTokens;

    public LLMService(String apiKey, String baseUrl, String model, double answerTemperature) {
        this.apiKey = apiKey;
        this.baseUrl = stripTrailingSlash(baseUrl);
        this.model = model;
        this.answerTemperature = answerTemperature;
    }

    /** Returns whether all fields required for an OpenAI-compatible request are configured. */
    public boolean isConfigured() {
        if (!hasText(apiKey) || !hasText(baseUrl) || !hasText(model)) {
            return false;
        }
        String key = apiKey.trim().toLowerCase(java.util.Locale.ROOT);
        return !key.contains("your-api")
                && !key.contains("your_api")
                && !key.contains("填你自己的");
    }

    public JsonObject lookupContextWindow() throws IOException {
        JsonObject metadata = ModelContextWindow.lookup(baseUrl, apiKey, model);
        JsonElement window = metadata.get("contextWindowTokens");
        contextWindowTokens = window == null ? 0 : window.getAsInt();
        return metadata;
    }

    public int contextBudgetChars() {
        int window = contextWindowTokens;
        return window > 0 ? Math.max(1, (int) (window * 4L / 5)) : DEFAULT_CONTEXT_BUDGET_CHARS;
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /** 本地工具执行器：收到模型返回的 function name 与 arguments，返回工具结果 JSON。 */
    public interface ToolExecutor {
        JsonObject execute(String name, JsonObject arguments);
        default JsonObject recover(String name, JsonObject arguments) { return null; }
        /** Supplies required local calls to complete a tool operation before asking the model again. */
        default JsonArray requiredToolFollowUps(ToolConversation state) { return new JsonArray(); }
        /** Supplies local read-only calls to run if the next model response would end the task. */
        default JsonArray toolCallsBeforeFinalReply(ToolConversation state) { return new JsonArray(); }
    }

    /** 流式工具调用监听器。 */
    public interface ToolStreamListener {
        void onContentDelta(String text) throws IOException;
        void onStatus(String message) throws IOException;
        void onToolCallStarted(String name) throws IOException;
        void onToolCallFinished(String name, JsonObject result) throws IOException;
        default void onModelResponse(boolean hasOutput) { }
    }

    /** 带工具调用的对话结果。 */
    public static final class ToolChatResult {
        private final boolean ok;
        private final String content;
        private final String error;
        private final int iterations;
        private String status;

        public ToolChatResult(boolean ok, String content, String error, int iterations) {
            this.ok = ok;
            this.content = content;
            this.error = error;
            this.iterations = iterations;
            this.status = ok ? "COMPLETED" : "FAILED";
        }

        public static ToolChatResult paused(String reason, int iterations) {
            ToolChatResult result = new ToolChatResult(true, reason, null, iterations);
            result.status = "PAUSED";
            return result;
        }
        public String getStatus() { return status; }
        public boolean isOk() { return ok; }
        public String getContent() { return content; }
        public String getError() { return error; }
        public int getIterations() { return iterations; }
    }

    public String generateResponse(String prompt) {
        if (!isConfigured()) {
            return com.exai.i18n.Lang.get("service.llm.not-configured");
        }
        try {
            String content = request(prompt, answerTemperature, 500);
            return content != null ? content : com.exai.i18n.Lang.get("service.llm.empty");
        } catch (Exception e) {
            System.err.println("LLM call error: " + e.getMessage());
            return com.exai.i18n.Lang.get("service.llm.error");
        }
    }

    /**
     * 通用补全调用，可自定义温度与最大 token。失败或无内容时返回 null（不返回提示文案），
     * 便于调用方（如知识初审）自行判断与降级。
     */
    public String complete(String prompt, double temperature, int maxTokens) {
        if (!isConfigured()) {
            return null;
        }
        try {
            return request(prompt, temperature, maxTokens);
        } catch (Exception e) {
            System.err.println("LLM call error: " + e.getMessage());
            return null;
        }
    }

    public interface Checkpoint { void save(); }

    private static final int MAX_TOOL_CORRECTIONS = 2;

    /** A completed tool response is persisted before advancing to the next tool/model request. */
    public ToolChatResult runWithTools(String systemPrompt, ToolConversation state, JsonArray tools,
                                      ToolExecutor executor, ToolStreamListener listener, double temperature,
                                      int maxTokens, int maxIterations, int contextChars, int recentGroups,
                                      int summaryChars, Checkpoint checkpoint) {
        int limit = Math.max(1, maxIterations);
        state.status = "RUNNING";
        state.reason = "";
        state.iterations = 0;
        state.correctionCount = 0;
        try {
            saveCheckpoint(state, checkpoint, listener, "task_start", null);
            finishPendingTools(state, executor, listener, checkpoint);
            if (state.correctionCount > MAX_TOOL_CORRECTIONS) return pauseCorrections(state, checkpoint, listener);
            finishRequiredToolFollowUps(state, executor, listener, checkpoint);
            if (!state.pendingInput.isEmpty()) {
                state.addText("user", state.pendingInput);
                state.pendingInput = "";
                saveCheckpoint(state, checkpoint, listener, "pending_input", null);
            }
            for (int i = 1; i <= limit; i++) {
                if (state.correctionCount > MAX_TOOL_CORRECTIONS) return pauseCorrections(state, checkpoint, listener);
                JsonArray messages = prepareContext(state, systemPrompt, contextChars, recentGroups, summaryChars, listener, i);
                state.iterations = i;
                state.totalIterations++;
                saveCheckpoint(state, checkpoint, listener, "before_model", null);
                JsonObject body = new JsonObject();
                body.addProperty("model", model);
                body.addProperty("temperature", temperature);
                body.addProperty("max_tokens", maxTokens);
                body.add("messages", messages);
                if (tools != null && tools.size() > 0) {
                    body.add("tools", tools);
                    body.addProperty("tool_choice", "auto");
                }
                JsonArray followUp = executor == null ? new JsonArray() : executor.toolCallsBeforeFinalReply(state);
                boolean deferContent = followUp.size() > 0;
                JsonObject msg = timedModelRequest(body, state, listener, deferContent);
                if (msg == null) throw new IOException(Lang.text("模型响应中没有 message", "Missing message in model response"));
                if (!msg.has("role")) msg.addProperty("role", "assistant");
                JsonArray calls = getToolCalls(msg);
                if (deferContent && (calls == null || calls.size() == 0)) {
                    status(listener, Lang.text("正在读取搜索命中的配置上下文", "Reading configuration around search results"));
                    msg = new JsonObject();
                    msg.addProperty("role", "assistant");
                    msg.add("tool_calls", followUp);
                    calls = followUp;
                }
                if (calls != null) {
                    java.util.Set<String> ids = new java.util.HashSet<>();
                    for (JsonElement call : calls) {
                        String id = str(call.getAsJsonObject(), "id");
                        if (id == null || id.isEmpty() || !ids.add(id))
                            throw new IOException(Lang.text("工具调用 ID 缺失或重复，未执行此批调用", "Missing or duplicate tool call ID. This batch was skipped."));
                    }
                }
                String content = contentOf(msg);
                if ((calls == null || calls.size() == 0) && (content == null || content.trim().isEmpty()))
                    throw new IOException(Lang.text("模型未返回内容", "The model returned no content"));
                if (deferContent && listener != null && hasText(content)) listener.onContentDelta(content);
                state.add(msg);
                saveCheckpoint(state, checkpoint, listener, "model_response", null);
                if (calls != null && calls.size() > 0) {
                    finishPendingTools(state, executor, listener, checkpoint);
                    if (state.correctionCount > MAX_TOOL_CORRECTIONS) return pauseCorrections(state, checkpoint, listener);
                    finishRequiredToolFollowUps(state, executor, listener, checkpoint);
                    continue;
                }
                state.status = "COMPLETED";
                saveCheckpoint(state, checkpoint, listener, "task_complete", null);
                return new ToolChatResult(true, content.trim(), null, i);
            }
            state.status = "PAUSED";
            state.reason = Lang.text("已达到本次 ", "Reached the limit of ") + limit + Lang.text(" 轮模型调用上限，进度已保存。点击继续或输入 /continue 可接着执行。", " model rounds. Progress saved. Select Continue or enter /continue to resume.");
            saveCheckpoint(state, checkpoint, listener, "task_pause", null);
            return ToolChatResult.paused(state.reason, state.iterations);
        } catch (Exception | LinkageError e) {
            state.status = "FAILED";
            ToolDebugLog.taskFailed(model, state, e);
            if (e instanceof LinkageError) {
                java.util.logging.Logger.getLogger(LLMService.class.getName())
                        .log(java.util.logging.Level.SEVERE, "Agent runtime dependency failure", e);
                state.reason = Lang.text("插件运行依赖缺失或冲突（", "Missing or incompatible plugin dependency (") + e.getClass().getSimpleName() + Lang.text("），请查看服务端日志并重新部署完整插件 JAR", "). Check server logs and redeploy the complete plugin JAR.");
            } else state.reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            try { saveCheckpoint(state, checkpoint, null, "task_failure", null); }
            catch (Exception saveError) { state.reason = saveError.getMessage(); }
            return new ToolChatResult(false, null, state.reason, state.iterations);
        }
    }

    private ToolChatResult pauseCorrections(ToolConversation state, Checkpoint checkpoint,
                                            ToolStreamListener listener) throws IOException {
        state.status = "PAUSED";
        state.reason = Lang.text("已用完本次 2 次参数纠错机会，进度已保存。请检查工具参数后输入 /continue 继续。", "Both argument correction attempts have been used. Progress saved. Review the arguments and enter /continue to resume.");
        saveCheckpoint(state, checkpoint, listener, "task_pause", null);
        return ToolChatResult.paused(state.reason, state.iterations);
    }

    private void finishRequiredToolFollowUps(ToolConversation state, ToolExecutor executor,
                                             ToolStreamListener listener, Checkpoint checkpoint) throws IOException {
        if (executor == null) return;
        JsonArray calls;
        while ((calls = executor.requiredToolFollowUps(state)).size() > 0) {
            status(listener, Lang.text("正在自动继续搜索 YAML 配置", "Continuing YAML search"));
            JsonObject assistant = new JsonObject();
            assistant.addProperty("role", "assistant");
            assistant.add("tool_calls", calls);
            state.add(assistant);
            saveCheckpoint(state, checkpoint, listener, "tool_follow_up", null);
            finishPendingTools(state, executor, listener, checkpoint);
            if (state.correctionCount > MAX_TOOL_CORRECTIONS) return;
        }
    }

    private void saveCheckpoint(ToolConversation state, Checkpoint checkpoint, ToolStreamListener listener,
                                String reason, JsonElement call) throws IOException {
        ToolDebugLog.Phase phase = ToolDebugLog.phase(model, state, "checkpoint", reason, call);
        try {
            status(listener, "tool_result".equals(reason) ? Lang.text("正在保存工具结果与会话进度", "Saving tool result and conversation progress") : Lang.text("正在保存会话进度", "Saving conversation progress"));
            checkpoint.save();
        } catch (IOException | RuntimeException | LinkageError error) {
            phase.fail(error);
            throw error;
        }
        phase.finish(true);
        status(listener, Lang.text("会话进度已保存", "Progress saved") + elapsed(phase));
    }

    private JsonArray prepareContext(ToolConversation state, String system, int maxChars, int recentGroups,
                                     int summaryChars, ToolStreamListener listener, int iteration) throws IOException {
        long totalIterations = state.totalIterations + 1L;
        ToolDebugLog.Phase phase = ToolDebugLog.iterationPhase(model, state, "context_prepare", iteration, totalIterations)
                .number("contextBudgetChars", maxChars);
        int summaries = state.summaryCalls;
        JsonArray messages;
        try {
            status(listener, Lang.text("正在整理模型上下文", "Preparing model context"));
            messages = ConversationContext.prepare(state, system, maxChars, recentGroups, summaryChars,
                    prompt -> summarizeContext(prompt, state, listener, summaryChars, iteration, totalIterations));
            phase.number("messageCount", messages.size()).number("contextChars", messages.toString().length())
                    .number("summaryCalls", state.summaryCalls - summaries);
        } catch (IOException | RuntimeException | LinkageError error) {
            phase.fail(error);
            throw error;
        }
        phase.finish(true);
        status(listener, Lang.text("上下文整理完成", "Context ready") + elapsed(phase));
        return messages;
    }

    private String summarizeContext(String prompt, ToolConversation state, ToolStreamListener listener,
                                    int summaryChars, int iteration, long totalIterations) {
        ToolDebugLog.Phase phase = ToolDebugLog.iterationPhase(model, state, "context_summary", iteration, totalIterations);
        phase.number("inputChars", prompt.length());
        String result;
        try {
            status(listener, Lang.text("正在调用模型压缩历史上下文", "Summarizing earlier messages"));
            result = complete(prompt, 0.0, Math.max(512, summaryChars));
        } catch (IOException error) {
            phase.fail(error);
            throw new java.io.UncheckedIOException(error);
        } catch (RuntimeException | LinkageError error) {
            phase.fail(error);
            throw error;
        }
        boolean ok = result != null && !result.trim().isEmpty();
        phase.number("outputChars", result == null ? 0 : result.length());
        phase.finish(ok);
        try { status(listener, (ok ? Lang.text("历史摘要完成", "Summary ready") : Lang.text("历史摘要未生成，将使用安全片段", "No summary generated. Using safe excerpts.")) + elapsed(phase)); }
        catch (IOException error) { throw new java.io.UncheckedIOException(error); }
        return result;
    }

    private JsonObject timedModelRequest(JsonObject body, ToolConversation state, ToolStreamListener listener,
                                         boolean deferContent) throws IOException {
        ToolDebugLog.Phase phase = ToolDebugLog.phase(model, state, "model_request", null, null).flag("streaming", listener != null);
        RequestTiming timing = listener == null ? null : new RequestTiming(listener, phase, deferContent);
        JsonObject message;
        try {
            status(listener, Lang.text("等待模型响应（第 ", "Waiting for the model (round ") + state.iterations + Lang.text(" 轮）", ")"));
            message = requestToolMessage(body, timing);
            JsonArray calls = message == null ? null : getToolCalls(message);
            phase.number("toolCallCount", calls == null ? 0 : calls.size());
        } catch (IOException | RuntimeException | LinkageError error) {
            phase.fail(error);
            throw error;
        }
        phase.finish(message != null);
        status(listener, Lang.text("模型响应完成", "Model response complete") + elapsed(phase));
        return message;
    }

    private static void status(ToolStreamListener listener, String message) throws IOException {
        if (listener != null) listener.onStatus(message);
    }

    private static String elapsed(ToolDebugLog.Phase phase) {
        return Lang.text("（", " (") + phase.elapsedMs() + Lang.text(" ms）", " ms)");
    }

    private static final class RequestTiming implements ToolStreamListener {
        private final ToolStreamListener delegate;
        private final ToolDebugLog.Phase phase;
        private final boolean deferContent;
        private boolean response;
        private boolean output;

        RequestTiming(ToolStreamListener delegate, ToolDebugLog.Phase phase, boolean deferContent) {
            this.delegate = delegate;
            this.phase = phase;
            this.deferContent = deferContent;
        }

        @Override public void onModelResponse(boolean hasOutput) {
            if (!response) {
                response = true;
                phase.number("firstResponseMs", phase.elapsedMs());
                phase.progress("first_response");
            }
            if (hasOutput && !output) {
                output = true;
                phase.number("firstOutputMs", phase.elapsedMs());
                phase.progress("first_output");
            }
            delegate.onModelResponse(hasOutput);
        }
        @Override public void onContentDelta(String text) throws IOException {
            if (text != null && !text.isEmpty()) onModelResponse(true);
            if (!deferContent) delegate.onContentDelta(text);
        }
        @Override public void onStatus(String text) throws IOException { delegate.onStatus(text); }
        @Override public void onToolCallStarted(String name) throws IOException { delegate.onToolCallStarted(name); }
        @Override public void onToolCallFinished(String name, JsonObject result) throws IOException { delegate.onToolCallFinished(name, result); }
    }

    /** Dedicated untracked transport for the short-lived player RAG agent. */
    protected JsonObject requestRagAgentMessage(JsonArray messages, JsonArray tools, long deadlineNanos) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("temperature", 0.0);
        body.addProperty("max_tokens", 500);
        body.add("messages", messages);
        body.add("tools", tools);
        body.addProperty("tool_choice", "auto");
        JsonObject response = HttpJsonClient.postBoundedJson(baseUrl + "/chat/completions", apiKey, body, deadlineNanos);
        JsonArray choices = response.getAsJsonArray("choices");
        if (choices == null || choices.size() == 0) return null;
        checkFinishReason(str(choices.get(0).getAsJsonObject(), "finish_reason"));
        return firstMessage(response);
    }

    /** Transport seam used by deterministic tests. No partial streaming calls are executable. */
    protected JsonObject requestToolMessage(JsonObject body, ToolStreamListener listener) throws IOException {
        if (listener == null) {
            JsonObject response = postTracked(body);
            if (response != null && response.has("choices") && response.getAsJsonArray("choices").size() > 0) {
                String reason = str(response.getAsJsonArray("choices").get(0).getAsJsonObject(), "finish_reason");
                checkFinishReason(reason);
            }
            return firstMessage(response);
        }
        body.addProperty("stream", true);
        StreamAccumulator acc = new StreamAccumulator(listener);
        final JsonObject[] usage = new JsonObject[1];
        final JsonObject[] lastResponse = new JsonObject[1];
        long started = System.nanoTime();
        try {
            HttpJsonClient.postJsonStream(baseUrl + "/chat/completions", apiKey, body, acc,
                    data -> {
                        lastResponse[0] = data;
                        if (data.has("usage") && data.get("usage").isJsonObject()) usage[0] = data.getAsJsonObject("usage");
                    });
        } catch (IOException | RuntimeException e) {
            TokenUsageStore.record(model, usage[0], true, (System.nanoTime() - started) / 1_000_000L, lastResponse[0], e);
            throw e;
        }
        TokenUsageStore.record(model, usage[0], true, (System.nanoTime() - started) / 1_000_000L, lastResponse[0], null);
        if (!acc.done) throw new IOException(Lang.text("模型流式响应中断，未执行不完整的工具调用", "Model stream interrupted. Incomplete calls were not executed."));
        checkFinishReason(acc.finishReason);
        return acc.toAssistantMessage();
    }

    private static void checkFinishReason(String reason) throws IOException {
        if ("length".equals(reason) || "content_filter".equals(reason))
            throw new IOException(Lang.text("模型响应未完整结束: ", "Incomplete model response: ") + reason + Lang.text("；未执行此批工具调用", ". Skipped this batch of tools."));
    }

    private void finishPendingTools(ToolConversation state, ToolExecutor executor,
                                    ToolStreamListener listener, Checkpoint checkpoint) throws IOException {
        int assistantIndex = -1;
        for (int i = state.messages.size() - 1; i >= 0; i--) {
            JsonObject message = state.messages.get(i).getAsJsonObject();
            if ("assistant".equals(str(message, "role"))) { assistantIndex = i; break; }
        }
        if (assistantIndex < 0) return;
        JsonArray calls = getToolCalls(state.messages.get(assistantIndex).getAsJsonObject());
        if (calls == null) return;
        boolean correctionCounted = false;
        for (JsonElement call : calls) {
            String id = str(call.getAsJsonObject(), "id");
            if (id == null || id.isEmpty()) throw new IOException(Lang.text("工具调用缺少 id，无法可靠恢复", "Cannot resume a tool call without an ID"));
            boolean completed = false;
            for (int j = assistantIndex + 1; j < state.messages.size(); j++) {
                JsonObject message = state.messages.get(j).getAsJsonObject();
                if ("tool".equals(str(message, "role")) && id.equals(str(message, "tool_call_id"))) completed = true;
            }
            if (completed) continue;
            String name = toolName(call);
            boolean uncertain = state.startedCalls.contains(id);
            if (!uncertain) state.startedCalls.add(id);
            saveCheckpoint(state, checkpoint, listener, "tool_start", call);
            ToolDebugLog.Call debug = ToolDebugLog.start(model, state, call, uncertain);
            if (listener != null) listener.onToolCallStarted(name == null ? "unknown" : name);
            JsonObject result;
            if (uncertain && !isReadOnlyTool(name)) {
                JsonObject recovered = null;
                try {
                    JsonObject fn = call.getAsJsonObject().getAsJsonObject("function");
                    if (executor != null) recovered = executor.recover(name,
                            JsonParser.parseString(str(fn, "arguments")).getAsJsonObject());
                } catch (RuntimeException error) {
                    if (debug != null) debug.failed(error);
                }
                result = toolMessage(id, recovered == null
                        ? errorJson(Lang.text("上次调用执行结果未知，禁止直接重放。请核查当前配置和确认项，再决定是否生成新预览。", "The previous outcome is unknown. Do not replay the call. Verify current settings and pending confirmations before requesting another preview.")) : recovered);
            } else {
                try { result = runToolCall(executor, call, debug); }
                catch (LinkageError error) {
                    if (debug != null) debug.abort(error);
                    throw error;
                }
            }
            JsonObject feedback = parseToolResult(result);
            if (feedback.has("retryable") && feedback.get("retryable").getAsBoolean()) {
                // All errors in this batch reach the model together in the next round.
                if (!correctionCounted) {
                    state.correctionCount++;
                    correctionCounted = true;
                }
                if (state.correctionCount > MAX_TOOL_CORRECTIONS) {
                    feedback.addProperty("retryable", false);
                    feedback.addProperty("correction_limit", true);
                    result = toolMessage(id, feedback);
                }
            }
            if (debug != null) debug.finish(result);
            state.add(result);
            state.startedCalls.remove(id);
            saveCheckpoint(state, checkpoint, listener, "tool_result", call);
            if (listener != null) listener.onToolCallFinished(name == null ? "unknown" : name, feedback);
        }
    }

    private static boolean isReadOnlyTool(String name) {
        return "search_config".equals(name) || "read_skill".equals(name);
    }

    /** Close incomplete groups before a new user request or control-event message is appended. */
    public static void closePendingCalls(ToolConversation state) {
        int lastAssistant = -1;
        for (int i = state.messages.size() - 1; i >= 0; i--) {
            if ("assistant".equals(str(state.messages.get(i).getAsJsonObject(), "role"))) { lastAssistant = i; break; }
        }
        if (lastAssistant >= 0) {
            java.util.Set<String> answered = new java.util.HashSet<>();
            for (int j = lastAssistant + 1; j < state.messages.size(); j++) {
                JsonObject message = state.messages.get(j).getAsJsonObject();
                if ("tool".equals(str(message, "role"))) answered.add(str(message, "tool_call_id"));
            }
            JsonArray calls = getToolCalls(state.messages.get(lastAssistant).getAsJsonObject());
            if (calls != null) for (JsonElement call : calls) {
                String id = str(call.getAsJsonObject(), "id");
                if (!answered.contains(id)) state.add(toolMessage(id, errorJson(Lang.text("任务中断，调用未完成或结果未知；请核查后再操作。", "Interrupted call. Verify the outcome before taking further action."))));
            }
        }
        state.startedCalls.clear();
    }

    /**
     * 多模态视觉补全：把一段文字提示与一张图片一起送给视觉模型（如 qwen-vl-*）。
     * 本实例的 {@code model} 必须是支持视觉的模型。失败或无内容时返回 null。
     *
     * @param imageDataUrl 形如 {@code data:image/png;base64,xxxx} 的图片数据 URL
     */
    public String completeVision(String prompt, String imageDataUrl, double temperature, int maxTokens) {
        try {
            return requestVision(prompt, imageDataUrl, temperature, maxTokens);
        } catch (Exception e) {
            System.err.println("LLM vision call error: " + e.getMessage());
            return null;
        }
    }

    private JsonObject runToolCall(ToolExecutor executor, JsonElement el, ToolDebugLog.Call debug) {
        String id = "";
        JsonObject result;
        try {
            JsonObject call = el.getAsJsonObject();
            id = str(call, "id");
            JsonObject fn = call.has("function") && call.get("function").isJsonObject()
                    ? call.getAsJsonObject("function") : null;
            if (fn == null) {
                result = errorJson(Lang.text("tool_call 缺少 function", "Missing function in tool_call"));
            } else {
                String name = str(fn, "name");
                JsonObject args;
                try {
                    String argText = str(fn, "arguments");
                    args = (argText == null || argText.trim().isEmpty())
                            ? new JsonObject()
                            : JsonParser.parseString(argText).getAsJsonObject();
                } catch (Exception pe) {
                    if (debug != null) debug.failed(pe);
                    result = errorJson(Lang.text("工具参数必须是合法的 JSON 对象。", "Tool arguments must be a valid JSON object."));
                    result.addProperty("error_code", "INVALID_ARGUMENT");
                    result.addProperty("argument", "arguments");
                    result.addProperty("hint", Lang.text("请使用双引号并检查括号、逗号及转义，按工具定义重新生成参数。", "Use double quotes and check braces, commas and escaping against the tool schema."));
                    result.addProperty("retryable", true);
                    return toolMessage(id, result);
                }
                if (executor == null) {
                    result = errorJson(Lang.text("未配置本地工具执行器", "No tool executor configured"));
                } else {
                    try {
                        result = executor.execute(name, args);
                        if (result == null) {
                            result = errorJson(Lang.text("工具返回 null", "The tool returned null"));
                        }
                    } catch (Exception ex) {
                        if (debug != null) debug.failed(ex);
                        result = errorJson(Lang.text("工具执行失败: ", "Tool execution failed: ") + ex.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            if (debug != null) debug.failed(e);
            result = errorJson(Lang.text("解析 tool_call 失败: ", "Failed to parse tool_call: ") + e.getMessage());
        }
        return toolMessage(id, result);
    }

    private static JsonObject toolMessage(String id, JsonObject result) {
        JsonObject msg = new JsonObject();
        msg.addProperty("role", "tool");
        msg.addProperty("tool_call_id", id == null ? "" : id);
        msg.addProperty("content", result == null ? "{}" : result.toString());
        return msg;
    }

    private static JsonObject parseToolResult(JsonObject toolMsg) {
        try {
            String content = contentOf(toolMsg);
            if (content != null && !content.trim().isEmpty()) {
                return JsonParser.parseString(content).getAsJsonObject();
            }
        } catch (Exception ignored) {
        }
        return new JsonObject();
    }

    private static String toolName(JsonElement el) {
        try {
            JsonObject call = el.getAsJsonObject();
            JsonObject fn = call.has("function") && call.get("function").isJsonObject()
                    ? call.getAsJsonObject("function") : null;
            return fn == null ? null : str(fn, "name");
        } catch (Exception ignored) {
            return null;
        }
    }

    private static JsonObject errorJson(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", msg == null ? "unknown" : msg);
        return o;
    }

    private static String str(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }

    private String requestVision(String prompt, String imageDataUrl, double temperature, int maxTokens) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("temperature", temperature);
        body.addProperty("max_tokens", maxTokens);

        JsonArray content = new JsonArray();
        JsonObject textPart = new JsonObject();
        textPart.addProperty("type", "text");
        textPart.addProperty("text", prompt);
        content.add(textPart);
        JsonObject imagePart = new JsonObject();
        imagePart.addProperty("type", "image_url");
        JsonObject imageUrl = new JsonObject();
        imageUrl.addProperty("url", imageDataUrl);
        imagePart.add("image_url", imageUrl);
        content.add(imagePart);

        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.add("content", content);
        JsonArray messages = new JsonArray();
        messages.add(userMsg);
        body.add("messages", messages);

        return parseContent(postTracked(body));
    }

    private String request(String prompt, double temperature, int maxTokens) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("temperature", temperature);
        body.addProperty("max_tokens", maxTokens);

        JsonArray messages = new JsonArray();
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", prompt);
        messages.add(userMsg);
        body.add("messages", messages);

        return parseContent(postTracked(body));
    }

    private JsonObject postTracked(JsonObject body) throws IOException {
        long started = System.nanoTime();
        JsonObject response;
        try {
            response = HttpJsonClient.postJson(baseUrl + "/chat/completions", apiKey, body);
        } catch (IOException | RuntimeException e) {
            TokenUsageStore.record(model, null, false, (System.nanoTime() - started) / 1_000_000L, null, e);
            throw e;
        }
        JsonObject usage = response != null && response.has("usage") && response.get("usage").isJsonObject()
                ? response.getAsJsonObject("usage") : null;
        TokenUsageStore.record(model, usage, false, (System.nanoTime() - started) / 1_000_000L, response, null);
        return response;
    }

    private static String parseContent(JsonObject resp) {
        JsonObject msg = firstMessage(resp);
        return msg == null ? null : contentOf(msg);
    }

    private static final class StreamAccumulator implements HttpJsonClient.StreamHandler {
        private final ToolStreamListener listener;
        private final StringBuilder content = new StringBuilder();
        private boolean done;
        private String finishReason;
        private final Map<Integer, ToolCallPart> toolCalls = new LinkedHashMap<>();

        StreamAccumulator(ToolStreamListener listener) {
            this.listener = listener;
        }

        @Override
        public void onData(JsonObject data) throws IOException {
            if (listener != null) listener.onModelResponse(false);
            if (data == null || !data.has("choices")) {
                return;
            }
            JsonArray choices = data.getAsJsonArray("choices");
            if (choices.size() == 0 || !choices.get(0).isJsonObject()) {
                return;
            }
            JsonObject choice = choices.get(0).getAsJsonObject();
            String finish = str(choice, "finish_reason");
            if (finish != null) finishReason = finish;
            if (!choice.has("delta") || !choice.get("delta").isJsonObject()) {
                return;
            }
            JsonObject delta = choice.getAsJsonObject("delta");
            String text = str(delta, "content");
            String reasoning = str(delta, "reasoning_content");
            if (listener != null && ((text != null && !text.isEmpty()) || (reasoning != null && !reasoning.isEmpty())
                    || (delta.has("tool_calls") && delta.get("tool_calls").isJsonArray() && delta.getAsJsonArray("tool_calls").size() > 0))) {
                listener.onModelResponse(true);
            }
            if (text != null && !text.isEmpty()) {
                content.append(text);
                if (listener != null) {
                    listener.onContentDelta(text);
                }
            }
            if (delta.has("tool_calls") && delta.get("tool_calls").isJsonArray()) {
                JsonArray arr = delta.getAsJsonArray("tool_calls");
                for (JsonElement el : arr) {
                    if (el.isJsonObject()) {
                        addToolDelta(el.getAsJsonObject());
                    }
                }
            }
        }

        @Override
        public void onDone() {
            done = true;
        }

        JsonObject toAssistantMessage() {
            JsonObject msg = new JsonObject();
            msg.addProperty("role", "assistant");
            msg.addProperty("content", content.toString());
            if (!toolCalls.isEmpty()) {
                JsonArray arr = new JsonArray();
                for (ToolCallPart part : toolCalls.values()) {
                    arr.add(part.toJson());
                }
                msg.add("tool_calls", arr);
            }
            return msg;
        }

        private void addToolDelta(JsonObject delta) {
            int index = delta.has("index") && !delta.get("index").isJsonNull()
                    ? delta.get("index").getAsInt() : toolCalls.size();
            ToolCallPart part = toolCalls.get(index);
            if (part == null) {
                part = new ToolCallPart(index);
                toolCalls.put(index, part);
            }
            String id = str(delta, "id");
            if (id != null && !id.isEmpty()) {
                part.id = id;
            }
            String type = str(delta, "type");
            if (type != null && !type.isEmpty()) {
                part.type = type;
            }
            if (delta.has("function") && delta.get("function").isJsonObject()) {
                JsonObject fn = delta.getAsJsonObject("function");
                String name = str(fn, "name");
                if (name != null && !name.isEmpty()) {
                    part.name = name;
                }
                String args = str(fn, "arguments");
                if (args != null) {
                    part.arguments.append(args);
                }
            }
        }
    }

    private static final class ToolCallPart {
        final int index;
        String id;
        String type = "function";
        String name;
        final StringBuilder arguments = new StringBuilder();

        ToolCallPart(int index) {
            this.index = index;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id == null || id.isEmpty() ? "call_" + index : id);
            o.addProperty("type", type == null || type.isEmpty() ? "function" : type);
            JsonObject fn = new JsonObject();
            fn.addProperty("name", name == null ? "" : name);
            fn.addProperty("arguments", arguments.toString());
            o.add("function", fn);
            return o;
        }
    }

    private static JsonObject firstMessage(JsonObject resp) {
        if (resp != null && resp.has("choices")) {
            JsonArray choices = resp.getAsJsonArray("choices");
            if (choices.size() > 0) {
                JsonObject first = choices.get(0).getAsJsonObject();
                if (first.has("message") && first.get("message").isJsonObject()) {
                    return first.getAsJsonObject("message");
                }
            }
        }
        return null;
    }

    private static JsonArray getToolCalls(JsonObject msg) {
        return msg != null && msg.has("tool_calls") && msg.get("tool_calls").isJsonArray()
                ? msg.getAsJsonArray("tool_calls") : null;
    }

    private static String contentOf(JsonObject msg) {
        if (msg != null && msg.has("content") && !msg.get("content").isJsonNull()) {
            return msg.get("content").getAsString();
        }
        return null;
    }

    private static String stripTrailingSlash(String s) {
        if (s == null) return "";
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
