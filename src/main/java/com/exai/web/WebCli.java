package com.exai.web;

import com.exai.i18n.Lang;

import com.exai.config.Config;
import com.exai.service.LLMService;
import com.exai.service.ToolConversation;
import com.exai.web.tool.ToolContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网页终端的自然语言配置助手。
 *
 * <p>终端输入默认作为自然语言交给 LLM，由 {@link PluginConfigTool} 暴露的受限工具读取/提出
 * YAML 配置修改；写入前必须先生成预览和确认 ID，再由用户输入 {@code 确认 <id>} 执行。
 */
public final class WebCli {
    private WebCli() {}

    public static WebAiSessionStore.DeleteStatus deleteSession(String id) {
        synchronized (PluginConfigTool.class) {
            WebAiSessionStore.DeleteStatus status = WebAiSessionStore.deleteSession(id);
            if (status == WebAiSessionStore.DeleteStatus.DELETED) PluginConfigTool.cancelSessionPending(id);
            return status;
        }
    }

    public interface StreamSink {
        void meta(Map<String, Object> data) throws IOException;
        void status(String message) throws IOException;
        default void toolError(String message) throws IOException { status(message); }
        void delta(String text) throws IOException;
        void done(Map<String, Object> data) throws IOException;
        void error(Map<String, Object> data) throws IOException;
    }

    /** 执行一条终端输入，返回 {ok, cwd, output, aiSessionId}。 */
    public static Map<String, Object> exec(String cmdLine, String cwd) {
        return exec(cmdLine, cwd, null);
    }

    public static Map<String, Object> exec(String cmdLine, String cwd, String aiSessionId) {
        String sid = WebAiSessionStore.ensure(aiSessionId);
        if (!WebAiSessionStore.acquire(sid)) return errorResult(normCwd(cwd), sid, Lang.text("本会话正在执行，请等待当前请求结束", "This session is busy. Wait for the current request to finish."));
        try { return execLocked(cmdLine, cwd, sid); }
        finally { WebAiSessionStore.release(sid); }
    }

    private static Map<String, Object> execLocked(String cmdLine, String cwd, String aiSessionId) {
        String normCwd = normCwd(cwd);
        String sid = WebAiSessionStore.ensure(aiSessionId);
        Map<String, Object> res = baseResult(true, normCwd, sid);
        try {
            String input = cmdLine == null ? "" : cmdLine.trim();
            if (input.isEmpty()) {
                return res;
            }

            String control = handleControl(input, sid);
            if (control != null) {
                res.put("output", control);
                res.putAll(WebAiSessionStore.taskMeta(sid));
                return res;
            }

            res.put("output", doAi(normCwd, normalizeRequest(input), sid));
        } catch (CliException ce) {
            res.put("ok", false);
            res.put("output", ce.getMessage());
        } catch (SecurityException se) {
            res.put("ok", false);
            res.put("output", Lang.text("拒绝: ", "Denied: ") + se.getMessage());
        } catch (Exception e) {
            WebAiSessionStore.interrupted(sid, e);
            res.put("ok", false);
            res.put("output", Lang.text("错误: ", "Error: ") + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        res.putAll(WebAiSessionStore.taskMeta(sid));
        return res;
    }

    public static void execStream(String cmdLine, String cwd, String aiSessionId, StreamSink sink) throws IOException {
        String sid = WebAiSessionStore.ensure(aiSessionId);
        if (!WebAiSessionStore.acquire(sid)) {
            sink.error(errorResult(normCwd(cwd), sid, Lang.text("本会话正在执行，请等待当前请求结束", "This session is busy. Wait for the current request to finish.")));
            return;
        }
        try { execStreamLocked(cmdLine, cwd, sid, sink); }
        finally { WebAiSessionStore.release(sid); }
    }

    private static void execStreamLocked(String cmdLine, String cwd, String aiSessionId, StreamSink sink) throws IOException {
        String normCwd = normCwd(cwd);
        String sid = WebAiSessionStore.ensure(aiSessionId);
        sink.meta(baseResult(true, normCwd, sid));
        try {
            String input = cmdLine == null ? "" : cmdLine.trim();
            if (input.isEmpty()) {
                sink.done(baseResult(true, normCwd, sid));
                return;
            }

            String control = handleControl(input, sid);
            if (control != null) {
                Map<String, Object> done = baseResult(true, normCwd, sid);
                done.put("output", control);
                sink.delta(control);
                sink.done(done);
                return;
            }

            List<String> confirmationIds = new ArrayList<>();
            String output = doAiStream(normCwd, normalizeRequest(input), sid, sink, confirmationIds);
            Map<String, Object> done = baseResult(true, normCwd, sid);
            done.put("output", output);
            done.put("confirmationIds", confirmationIds);
            sink.done(done);
        } catch (CliException ce) {
            sink.error(errorResult(normCwd, sid, ce.getMessage()));
        } catch (SecurityException se) {
            sink.error(errorResult(normCwd, sid, Lang.text("拒绝: ", "Denied: ") + se.getMessage()));
        } catch (Exception e) {
            WebAiSessionStore.interrupted(sid, e);
            sink.error(errorResult(normCwd, sid, Lang.text("错误: ", "Error: ") + e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
    }

    private static Map<String, Object> baseResult(boolean ok, String cwd, String sessionId) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", ok);
        res.put("cwd", cwd);
        res.put("aiSessionId", sessionId);
        res.put("output", "");
        res.putAll(WebAiSessionStore.taskMeta(sessionId));
        return res;
    }

    private static Map<String, Object> errorResult(String cwd, String sessionId, String message) {
        Map<String, Object> res = baseResult(false, cwd, sessionId);
        res.put("output", message);
        res.put("error", message);
        return res;
    }

    private static String handleControl(String input, String sessionId) {
        List<Tok> toks = tokenize(input);
        if (toks.isEmpty()) {
            return "";
        }
        int i = "ai".equalsIgnoreCase(toks.get(0).text) ? 1 : 0;
        if (i >= toks.size()) {
            return help();
        }
        String rawOp = toks.get(i).text;
        if (!rawOp.startsWith("/")) {
            return null;
        }
        String op = rawOp.substring(1);
        if (op.isEmpty()) {
            return help();
        }
        String lower = op.toLowerCase();

        if ("help".equals(lower) || "?".equals(op) || "帮助".equals(op)) {
            return help();
        }
        if ("reset".equals(lower) || "重置".equals(op) || "重置对话".equals(op) || "清空对话".equals(op)) {
            PluginConfigTool.cancelSessionPending(sessionId);
            WebAiSessionStore.reset(sessionId);
            return Lang.text("对话已重置", "Conversation reset");
        }
        if ("history".equals(lower) || "历史".equals(op) || "对话历史".equals(op)) {
            return Lang.text("当前对话已记住 ", "Saved turns: ") + WebAiSessionStore.size(sessionId)
                    + Lang.text(" 轮；可撤回轮次: ", ". Available rewind IDs: ") + WebAiSessionStore.turnIds(sessionId);
        }
        if (i + 1 < toks.size() && isRewindWord(op) && isTurnId(toks.get(i + 1).text)) {
            return rewindFromTurn(sessionId, Long.parseLong(toks.get(i + 1).text));
        }
        if (i + 1 < toks.size() && isConfirmWord(op) && isLikelyId(toks.get(i + 1).text)) {
            return PluginConfigTool.confirmPending(toks.get(i + 1).text);
        }
        if (i + 1 < toks.size() && isCancelWord(op) && isLikelyId(toks.get(i + 1).text)) {
            return PluginConfigTool.cancelPending(toks.get(i + 1).text);
        }
        return null;
    }

    private static boolean isConfirmWord(String s) {
        return "confirm".equalsIgnoreCase(s)
                || "确认".equals(s)
                || "执行".equals(s)
                || "应用".equals(s)
                || "保存".equals(s);
    }

    private static boolean isCancelWord(String s) {
        return "cancel".equalsIgnoreCase(s)
                || "取消".equals(s)
                || "撤销".equals(s)
                || "放弃".equals(s);
    }

    private static boolean isRewindWord(String s) {
        return "rewind".equalsIgnoreCase(s)
                || "rollback".equalsIgnoreCase(s)
                || "撤回".equals(s)
                || "撤回到".equals(s);
    }

    private static boolean isTurnId(String s) {
        try {
            return s != null && Long.parseLong(s) > 0L;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isLikelyId(String s) {
        return s != null && s.matches("[A-Za-z0-9_-]{4,}");
    }

    private static String rewindFromTurn(String sessionId, long turnId) {
        if (!WebAiSessionStore.turnIds(sessionId).contains(turnId)) {
            return Lang.text("轮次不存在或已不在当前会话记忆中: ", "Turn missing or no longer in this session: ") + turnId;
        }
        PluginConfigTool.RollbackResult changes = PluginConfigTool.rollbackFromTurn(sessionId, turnId);
        if (!changes.isOk()) {
            return changes.getError();
        }
        PluginConfigTool.cancelSessionPending(sessionId);
        WebAiSessionStore.RewindResult conversation = WebAiSessionStore.rewindFrom(sessionId, turnId);
        if (!conversation.isOk()) {
            return conversation.getError();
        }
        return Lang.text("已撤回第 ", "Rewound to turn ") + turnId + Lang.text(" 轮及后续对话 ", ". Removed turns: ") + conversation.getRemovedTurns()
                + Lang.text(" 轮，并恢复配置修改 ", ". Reverted changes: ") + changes.getRevertedChanges() + Lang.text(" 项", ".");
    }

    private static String doAi(String cwd, String request, String sessionId) {
        return runTask(cwd, request, sessionId, null, new ArrayList<>());
    }

    private static String doAiStream(String cwd, String request, String sessionId,
                                     StreamSink sink, List<String> confirmationIds) {
        return runTask(cwd, request, sessionId, sink, confirmationIds);
    }

    private static String runTask(String cwd, String request, String sessionId,
                                  StreamSink sink, List<String> confirmationIds) {
        if (request.trim().isEmpty()) throw new CliException(Lang.text("请输入自然语言需求", "Enter a request"));
        boolean resume = "/continue".equalsIgnoreCase(request.trim()) || "继续".equals(request.trim());
        ToolConversation state = WebAiSessionStore.execution(sessionId);
        if (resume && !state.canContinue()) throw new CliException(Lang.text("当前没有可以继续的暂停任务", "No paused task to resume"));
        LLMService llm = Config.llm;
        if (llm == null || !llm.isConfigured()) throw new CliException(Lang.text("模型 API 未配置，请设置 llm.apiKey 后重载插件。", "Set llm.apiKey and reload the plugin first."));
        int contextBudgetChars = llm.contextBudgetChars();
        WebSkills skills = new WebSkills(Config.webSkills.snapshot(), contextBudgetChars);
        String skillPrompt = skills.promptSuffix();
        contextBudgetChars -= skillPrompt.length();
        if (!resume && request.length() > contextBudgetChars - 256)
            throw new CliException(Lang.text("输入超过上下文预算（", "Input exceeds the context budget of ") + contextBudgetChars + Lang.text(" 字符），请缩小请求", " characters. Narrow the request."));
        // Flush any previous unsaved state before advancing or replacing the task.
        WebAiSessionStore.checkpoint(sessionId);
        long turnId = WebAiSessionStore.beginTurn(sessionId);
        state.turnId = turnId;
        if (!resume) {
            state.pendingInput = "";
            LLMService.closePendingCalls(state);
            if (state.canContinue()) {
                PluginConfigTool.cancelSessionPending(sessionId);
                state.addText("user", Lang.text("[任务状态] 用户已提出新需求，旧暂停任务结束，旧的待确认修改已取消。", "[Task status] The user started a new task. The previous paused task ended and pending changes were cancelled."));
            }
            state.taskId = java.util.UUID.randomUUID().toString();
            state.cwd = cwd;
            state.iterations = 0;
            state.totalIterations = 0;
            state.taskStartMessage = state.messages.size();
            state.addText("user", request);
        } else {
            state.pendingInput = Lang.text("继续上次任务。历史配置仅是快照，提出修改前须重新核实当前值。\n", "Continue the previous task. Historical configuration is a snapshot. Check current values before proposing changes.\n")
                    + PluginConfigTool.confirmationState(sessionId, state);
        }
        state.status = "RUNNING";
        state.reason = "";
        WebAiSessionStore.appendExchange(sessionId, turnId, request, Lang.text("任务执行中，进度将逐步保存。", "Task running. Progress will be saved as it runs."));
        FailureTrace trace = new FailureTrace();
        LLMService.ToolStreamListener listener = sink == null ? null : new LLMService.ToolStreamListener() {
            public void onContentDelta(String text) throws IOException { trace.appendContent(text); sink.delta(text); }
            public void onStatus(String text) throws IOException { trace.appendStatus(text); sink.status(text); }
            public void onToolCallStarted(String name) throws IOException { sink.status(Lang.text("正在调用工具: ", "Calling tool: ") + name); }
            public void onToolCallFinished(String name, JsonObject result) throws IOException {
                if (result.has("ok") && !result.get("ok").getAsBoolean()) {
                    sink.toolError(WebToolFeedback.describe(name, result));
                    return;
                }
                sink.status(Lang.text("工具完成: ", "Tool completed: ") + name);
                if (result.has("confirmation_id") && !result.get("confirmation_id").isJsonNull()) {
                    String id = result.get("confirmation_id").getAsString();
                    confirmationIds.add(id);
                    sink.status(Lang.text("已生成修改预览: ", "Created change preview: ") + id);
                }
            }
        };
        JsonArray schemas = PluginConfigTool.toolSchemas();
        skills.addToolSchema(schemas);
        LLMService.ToolChatResult result = llm.runWithTools(
                PluginConfigTool.buildSystemPrompt(state.cwd) + skillPrompt
                        + Lang.text("\n工具返回 retryable=true 时，根据 argument、error、hint 修正参数后重新调用。", "\nIf retryable=true, correct the arguments using argument, error and hint before calling again. ")
                        + Lang.text("example 只是参数片段，保留实际目标和其他正确参数，不要照抄示例或原样重复失败调用。", "Examples are partial. Keep the real target and other valid arguments. Never copy the example or repeat a failed call unchanged. ")
                        + Lang.text("不可重试时不要重复失败操作，权限拒绝时不得绕过限制。", "Never repeat non-retryable operations or bypass permission checks."), state, schemas,
                toolExecutor(state.cwd, sessionId, turnId, trace, skills), listener, 0.2, 4096,
                Config.webAiMaxIterations, contextBudgetChars, Config.webAiRecentMessageGroups,
                Config.webAiSummaryMaxChars, () -> WebAiSessionStore.checkpoint(sessionId));
        if (!result.isOk()) {
            saveFailedExchange(sessionId, turnId, request, result.getError(), result.getIterations(), trace);
            throw new CliException(Lang.text("AI 调用失败: ", "AI request failed: ") + result.getError() + Lang.text("；可在修复后输入 /continue 继续。", ". Fix the problem and enter /continue to resume."));
        }
        String output = result.getContent();
        String display = "PAUSED".equals(result.getStatus()) && !trace.snapshot().isEmpty()
                ? trace.snapshot() + "\n\n" + output : output;
        WebAiSessionStore.appendExchange(sessionId, turnId, request, display);
        if (sink != null && "PAUSED".equals(result.getStatus())) {
            try { sink.delta("\n\n" + output); } catch (IOException e) { throw new CliException(e.getMessage()); }
        }
        return output;
    }

    private static LLMService.ToolExecutor toolExecutor(final String cwd, final String sessionId,
                                                        final long turnId, final FailureTrace trace, WebSkills skills) {
        final ToolContext context = new ToolContext(cwd, sessionId, turnId);
        return new LLMService.ToolExecutor() {
            @Override
            public JsonObject recover(String name, JsonObject arguments) {
                return "propose_yaml_set".equals(name) ? PluginConfigTool.recoverPreview(context, arguments) : null;
            }
            @Override
            public JsonArray requiredToolFollowUps(ToolConversation state) {
                return ConfigSearchFollowUp.pendingSearchPages(state);
            }
            @Override
            public JsonArray toolCallsBeforeFinalReply(ToolConversation state) {
                return ConfigSearchFollowUp.toolCalls(state);
            }
            @Override
            public JsonObject execute(String name, JsonObject arguments) {
                trace.appendStatus(Lang.text("正在调用工具: ", "Calling tool: ") + name);
                try {
                    JsonObject result = WebToolFeedback.execute(context, skills, name, arguments);
                    trace.appendToolResult(name, result);
                    return result;
                } catch (RuntimeException e) {
                    trace.appendStatus(Lang.text("工具失败: ", "Tool failed: ") + name + " - " + exceptionMessage(e));
                    throw e;
                }
            }
        };
    }

    private static void saveFailedExchange(String sessionId, long turnId, String request,
                                           String error, int iterations, FailureTrace trace) {
        String reason = error == null || error.trim().isEmpty() ? Lang.text("未知错误", "Unknown error") : error.trim();
        StringBuilder assistant = new StringBuilder();
        assistant.append(Lang.text("**本轮执行失败**\n\n", "**Task failed**\n\n"));
        assistant.append(Lang.text("错误：", "Error: ")).append(reason);
        if (iterations > 0) {
            assistant.append(Lang.text("\n\n模型调用轮次：", "\n\nModel rounds: ")).append(iterations);
        }
        String process = trace.snapshot();
        if (!process.isEmpty()) {
            assistant.append(Lang.text("\n\n**失败前的执行过程**\n\n", "\n\n**Progress before failure**\n\n")).append(process);
        }
        WebAiSessionStore.appendExchange(sessionId, turnId, request, assistant.toString());
    }

    private static String exceptionMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.trim().isEmpty()
                ? e.getClass().getSimpleName()
                : message.trim();
    }

    private static final class FailureTrace {
        private final StringBuilder process = new StringBuilder();
        private String lastStatus;

        synchronized void appendContent(String text) {
            append(text);
            if (text != null && !text.isEmpty()) {
                lastStatus = null;
            }
        }

        synchronized void appendStatus(String status) {
            if (status == null || status.trim().isEmpty()) {
                return;
            }
            String normalized = status.trim();
            if (normalized.equals(lastStatus)) {
                return;
            }
            if (process.length() > 0 && process.charAt(process.length() - 1) != '\n') {
                append("\n");
            }
            append("[" + normalized + "]\n");
            lastStatus = normalized;
        }

        synchronized void appendToolResult(String name, JsonObject result) {
            try {
                if (result != null && result.has("confirmation_id") && !result.get("confirmation_id").isJsonNull()) {
                    appendStatus(Lang.text("已生成修改预览: ", "Created change preview: ") + result.get("confirmation_id").getAsString());
                    return;
                }
                if (result != null && result.has("ok") && !result.get("ok").isJsonNull()
                        && !result.get("ok").getAsBoolean()) {
                    String detail = result.has("error") && !result.get("error").isJsonNull()
                            ? result.get("error").getAsString() : Lang.text("工具返回失败", "Tool returned an error");
                    appendStatus(Lang.text("工具失败: ", "Tool failed: ") + name + " - " + detail);
                    return;
                }
            } catch (RuntimeException ignored) {
                // Recording diagnostic details must never change the tool call result.
            }
            appendStatus(Lang.text("工具完成: ", "Tool completed: ") + name);
        }

        synchronized String snapshot() {
            return process.toString().trim();
        }

        private void append(String text) {
            if (text != null) process.append(text);
        }
    }

    /** 兼容旧输入：如果用户仍输入 ai <需求>，去掉 ai 前缀后作为自然语言处理。 */
    private static String normalizeRequest(String input) {
        List<Tok> toks = tokenize(input);
        if (!toks.isEmpty() && "ai".equalsIgnoreCase(toks.get(0).text)) {
            String s = input.trim();
            return s.length() <= 2 ? "" : s.substring(2).trim();
        }
        return input;
    }

    private static String help() {
        return Lang.text("直接输入自然语言即可与配置助手对话。控制指令统一使用 / 前缀：\n", "Enter a request in plain language or use these commands:\n")
                + Lang.text("  /help                 显示本帮助\n", "  /help                 Show this help\n")
                + Lang.text("  /continue             继续最近的暂停任务（也可单独输入：继续）\n", "  /continue             Resume the last paused task\n")
                + Lang.text("  /history              查看可撤回轮次\n", "  /history              Show available rewind IDs\n")
                + Lang.text("  /reset                清空对话记忆\n", "  /reset                Clear conversation history\n")
                + Lang.text("  /confirm <id>         确认配置修改预览\n", "  /confirm <id>         Apply a previewed change\n")
                + Lang.text("  /cancel <id>          取消配置修改预览\n", "  /cancel <id>          Cancel a pending change\n")
                + Lang.text("  /rewind <turnId>      撤回该轮及后续对话和修改\n\n", "  /rewind <turnId>      Undo this and subsequent turns and changes\n\n")
                + Lang.text("安全范围：只访问 plugins/ 下的 .yml/.yaml；保存前自动备份 .bak。", "Only .yml and .yaml files under plugins/ are accessible. A .bak backup is made before saving.");
    }

    /** 归一化 cwd：反斜杠转正斜杠，去首尾斜杠。 */
    private static String normCwd(String cwd) {
        if (cwd == null) {
            return "";
        }
        String s = cwd.replace('\\', '/').trim();
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** 分词：空白分隔，支持单/双引号包裹带空格的参数，并记录该 token 是否被引号包裹。 */
    private static List<Tok> tokenize(String line) {
        List<Tok> out = new ArrayList<>();
        if (line == null) {
            return out;
        }
        StringBuilder cur = new StringBuilder();
        boolean inTok = false;
        boolean quoted = false;
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    cur.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
                inTok = true;
                quoted = true;
            } else if (c == ' ' || c == '\t') {
                if (inTok) {
                    out.add(new Tok(cur.toString(), quoted));
                    cur.setLength(0);
                    inTok = false;
                    quoted = false;
                }
            } else {
                cur.append(c);
                inTok = true;
            }
        }
        if (inTok) {
            out.add(new Tok(cur.toString(), quoted));
        }
        return out;
    }

    private static final class Tok {
        final String text;
        final boolean quoted;

        Tok(String text, boolean quoted) {
            this.text = text;
            this.quoted = quoted;
        }
    }

    /** 面向用户的命令错误：消息直接作为终端输出（ok=false）。 */
    private static final class CliException extends RuntimeException {
        CliException(String message) {
            super(message);
        }
    }
}
