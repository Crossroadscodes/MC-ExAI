package com.exai.web;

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
        if (!WebAiSessionStore.acquire(sid)) return errorResult(normCwd(cwd), sid, "本会话正在执行，请等待当前请求结束");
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
            res.put("output", "拒绝: " + se.getMessage());
        } catch (Exception e) {
            WebAiSessionStore.interrupted(sid, e);
            res.put("ok", false);
            res.put("output", "错误: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        res.putAll(WebAiSessionStore.taskMeta(sid));
        return res;
    }

    public static void execStream(String cmdLine, String cwd, String aiSessionId, StreamSink sink) throws IOException {
        String sid = WebAiSessionStore.ensure(aiSessionId);
        if (!WebAiSessionStore.acquire(sid)) {
            sink.error(errorResult(normCwd(cwd), sid, "本会话正在执行，请等待当前请求结束"));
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
            sink.error(errorResult(normCwd, sid, "拒绝: " + se.getMessage()));
        } catch (Exception e) {
            WebAiSessionStore.interrupted(sid, e);
            sink.error(errorResult(normCwd, sid, "错误: " + e.getClass().getSimpleName() + ": " + e.getMessage()));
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
            return "对话已重置";
        }
        if ("history".equals(lower) || "历史".equals(op) || "对话历史".equals(op)) {
            return "当前对话已记住 " + WebAiSessionStore.size(sessionId)
                    + " 轮；可撤回轮次: " + WebAiSessionStore.turnIds(sessionId);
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
            return "轮次不存在或已不在当前会话记忆中: " + turnId;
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
        return "已撤回第 " + turnId + " 轮及后续对话 " + conversation.getRemovedTurns()
                + " 轮，并恢复配置修改 " + changes.getRevertedChanges() + " 项";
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
        if (request.trim().isEmpty()) throw new CliException("请输入自然语言需求");
        boolean resume = "/continue".equalsIgnoreCase(request.trim()) || "继续".equals(request.trim());
        ToolConversation state = WebAiSessionStore.execution(sessionId);
        if (resume && !state.canContinue()) throw new CliException("当前没有可以继续的暂停任务");
        LLMService llm = Config.llm;
        if (llm == null || !llm.isConfigured()) throw new CliException("模型 API 未配置，请设置 llm.apiKey 后重载插件。");
        int contextBudgetChars = llm.contextBudgetChars();
        if (!resume && request.length() > contextBudgetChars - 256)
            throw new CliException("输入超过上下文预算（" + contextBudgetChars + " 字符），请缩小请求");
        // Flush any previous unsaved state before advancing or replacing the task.
        WebAiSessionStore.checkpoint(sessionId);
        long turnId = WebAiSessionStore.beginTurn(sessionId);
        state.turnId = turnId;
        if (!resume) {
            state.pendingInput = "";
            LLMService.closePendingCalls(state);
            if (state.canContinue()) {
                PluginConfigTool.cancelSessionPending(sessionId);
                state.addText("user", "[任务状态] 用户已提出新需求，旧暂停任务结束，旧的待确认修改已取消。");
            }
            state.taskId = java.util.UUID.randomUUID().toString();
            state.cwd = cwd;
            state.iterations = 0;
            state.totalIterations = 0;
            state.addText("user", request);
        } else {
            state.pendingInput = "继续上次任务。历史配置仅是快照，提出修改前须重新核实当前值。\n"
                    + PluginConfigTool.confirmationState(sessionId, state);
        }
        state.status = "RUNNING";
        state.reason = "";
        WebAiSessionStore.appendExchange(sessionId, turnId, request, "任务执行中，进度将逐步保存。");
        FailureTrace trace = new FailureTrace();
        LLMService.ToolStreamListener listener = sink == null ? null : new LLMService.ToolStreamListener() {
            public void onContentDelta(String text) throws IOException { trace.appendContent(text); sink.delta(text); }
            public void onStatus(String text) throws IOException { trace.appendStatus(text); sink.status(text); }
            public void onToolCallStarted(String name) throws IOException { sink.status("正在调用工具: " + name); }
            public void onToolCallFinished(String name, JsonObject result) throws IOException {
                sink.status("工具完成: " + name);
                if (result.has("confirmation_id") && !result.get("confirmation_id").isJsonNull()) {
                    String id = result.get("confirmation_id").getAsString();
                    confirmationIds.add(id);
                    sink.status("已生成修改预览: " + id);
                }
            }
        };
        LLMService.ToolChatResult result = llm.runWithTools(
                PluginConfigTool.buildSystemPrompt(state.cwd), state, PluginConfigTool.toolSchemas(),
                toolExecutor(state.cwd, sessionId, turnId, trace), listener, 0.2, 1000,
                Config.webAiMaxIterations, contextBudgetChars, Config.webAiRecentMessageGroups,
                Config.webAiSummaryMaxChars, () -> WebAiSessionStore.checkpoint(sessionId));
        if (!result.isOk()) {
            saveFailedExchange(sessionId, turnId, request, result.getError(), result.getIterations(), trace);
            throw new CliException("AI 调用失败: " + result.getError() + "；可在修复后输入 /continue 继续。");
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
                                                        final long turnId, final FailureTrace trace) {
        final ToolContext context = new ToolContext(cwd, sessionId, turnId);
        return new LLMService.ToolExecutor() {
            @Override
            public JsonObject recover(String name, JsonObject arguments) {
                return "propose_yaml_set".equals(name) ? PluginConfigTool.recoverPreview(context, arguments) : null;
            }
            @Override
            public JsonObject execute(String name, JsonObject arguments) {
                trace.appendStatus("正在调用工具: " + name);
                try {
                    JsonObject result = PluginConfigTool.executeTool(context, name, arguments);
                    trace.appendToolResult(name, result);
                    return result;
                } catch (RuntimeException e) {
                    trace.appendStatus("工具失败: " + name + " - " + exceptionMessage(e));
                    throw e;
                }
            }
        };
    }

    private static void saveFailedExchange(String sessionId, long turnId, String request,
                                           String error, int iterations, FailureTrace trace) {
        String reason = error == null || error.trim().isEmpty() ? "未知错误" : error.trim();
        StringBuilder assistant = new StringBuilder();
        assistant.append("**本轮执行失败**\n\n");
        assistant.append("错误：").append(reason);
        if (iterations > 0) {
            assistant.append("\n\n模型调用轮次：").append(iterations);
        }
        String process = trace.snapshot();
        if (!process.isEmpty()) {
            assistant.append("\n\n**失败前的执行过程**\n\n").append(process);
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
                    appendStatus("已生成修改预览: " + result.get("confirmation_id").getAsString());
                    return;
                }
                if (result != null && result.has("ok") && !result.get("ok").isJsonNull()
                        && !result.get("ok").getAsBoolean()) {
                    String detail = result.has("error") && !result.get("error").isJsonNull()
                            ? result.get("error").getAsString() : "工具返回失败";
                    appendStatus("工具失败: " + name + " - " + detail);
                    return;
                }
            } catch (RuntimeException ignored) {
                // Recording diagnostic details must never change the tool call result.
            }
            appendStatus("工具完成: " + name);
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
        return "直接输入自然语言即可与配置助手对话。控制指令统一使用 / 前缀：\n"
                + "  /help                 显示本帮助\n"
                + "  /continue             继续最近的暂停任务（也可单独输入：继续）\n"
                + "  /history              查看可撤回轮次\n"
                + "  /reset                清空对话记忆\n"
                + "  /confirm <id>         确认配置修改预览\n"
                + "  /cancel <id>          取消配置修改预览\n"
                + "  /rewind <turnId>      撤回该轮及后续对话和修改\n\n"
                + "安全范围：只访问 plugins/ 下的 .yml/.yaml；保存前自动备份 .bak。";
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
