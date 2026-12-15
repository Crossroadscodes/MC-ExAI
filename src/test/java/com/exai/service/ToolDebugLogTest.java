package com.exai.service;

import com.exai.config.Config;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ToolDebugLogTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private File root;
    private boolean previousDebug;

    @Before public void setup() {
        root = temp.getRoot();
        previousDebug = Config.webAiDebug;
        ToolDebugLog.useDirectoryForTest(root);
        Config.webAiDebug = true;
    }

    @After public void teardown() {
        Config.webAiDebug = previousDebug;
        ToolDebugLog.useDirectoryForTest(null);
    }

    private List<String> events() throws IOException {
        List<String> result = new java.util.ArrayList<>();
        for (String line : allEvents()) {
            String name = JsonParser.parseString(line).getAsJsonObject().get("event").getAsString();
            if (!name.startsWith("phase_")) result.add(line);
        }
        return result;
    }

    private List<String> allEvents() throws IOException {
        File[] logs = new File(root, "logs/tool-debug").listFiles();
        assertNotNull(logs);
        assertEquals(1, logs.length);
        return Files.readAllLines(logs[0].toPath(), StandardCharsets.UTF_8);
    }

    private JsonObject call() {
        return ToolConversationTest.tool("call1", "search_config").getAsJsonArray("tool_calls").get(0).getAsJsonObject();
    }

    private LLMService.ToolChatResult run(ToolConversation state, LLMService.ToolExecutor executor) {
        return new ToolConversationTest.Model(1).runWithTools("system", state, new JsonArray(), executor,
                null, 0, 1000, 20, 24000, 8, 4000, () -> {});
    }

    @Test public void debugDefaultsToDisabledAndDoesNotCreateDirectories() {
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(new File("src/main/resources/config.yml"));
        assertTrue(yaml.contains("webui.ai.debug"));
        assertFalse(yaml.getBoolean("webui.ai.debug"));
        Config.webAiDebug = false;
        assertNull(ToolDebugLog.start("test", new ToolConversation(), call(), false));
        ToolDebugLog.taskFailed("test", new ToolConversation(), new IOException("secret"));
        assertFalse(new File(root, "logs").exists());
    }

    @Test public void logsCorrelatedStartFinishAndRedactsValuesAndResultContent() throws Exception {
        ToolConversation state = new ToolConversation();
        state.taskId = "task"; state.turnId = 7; state.iterations = 2;
        JsonObject call = call();
        call.getAsJsonObject("function").addProperty("arguments",
                "{\"file\":\"Example/config.yml\",\"path\":\"database.password\",\"value\":\"secret-value\",\"keyword\":\"secret-keyword\",\"password\":\"secret-password\"}");
        ToolDebugLog.Call trace = ToolDebugLog.start("model", state, call, false);
        JsonObject message = new JsonObject();
        message.addProperty("content", "{\"ok\":true,\"value\":\"secret-result\",\"results\":[\"secret-preview\"],\"truncated\":true}");
        trace.finish(message);
        List<String> lines = events();
        assertEquals(2, lines.size());
        JsonObject start = JsonParser.parseString(lines.get(0)).getAsJsonObject();
        JsonObject finish = JsonParser.parseString(lines.get(1)).getAsJsonObject();
        assertEquals("tool_start", start.get("event").getAsString());
        assertEquals("tool_finish", finish.get("event").getAsString());
        assertEquals(start.get("executionId"), finish.get("executionId"));
        assertEquals("task", start.get("taskId").getAsString());
        assertEquals(7, start.get("turnId").getAsInt());
        assertEquals("call1", start.get("callId").getAsString());
        assertEquals("Example/config.yml", start.getAsJsonObject("arguments").get("file").getAsString());
        assertEquals("[redacted]", start.getAsJsonObject("arguments").get("value").getAsString());
        assertEquals(1, finish.get("resultsCount").getAsInt());
        assertTrue(finish.get("ok").getAsBoolean());
        assertTrue(finish.get("durationMs").getAsLong() >= 0);
        for (String line : lines) assertFalse(line.contains("secret-"));
    }

    @Test public void pathFailureCodesRemainDistinctInToolDiagnostics() throws Exception {
        for (String code : new String[]{"SCOPE_MISMATCH", "OUTSIDE_PLUGINS", "ACCESS_DENIED"}) {
            ToolDebugLog.Call trace = ToolDebugLog.start("model", new ToolConversation(), call(), false);
            JsonObject message = new JsonObject();
            message.addProperty("content", "{\"ok\":false,\"error_code\":\"" + code + "\",\"error\":\"private-path-detail\"}");
            trace.finish(message);
            List<String> lines = events();
            JsonObject finish = JsonParser.parseString(lines.get(lines.size() - 1)).getAsJsonObject();
            assertEquals(code, finish.get("errorCode").getAsString());
            assertFalse(lines.toString().contains("private-path-detail"));
        }
    }

    @Test public void executorFailureIsLoggedWithoutExceptionMessage() throws Exception {
        ToolConversation state = new ToolConversation();
        assertTrue(run(state, (name, args) -> { throw new IllegalStateException("secret-exception"); }).isOk());
        JsonObject finish = JsonParser.parseString(events().get(1)).getAsJsonObject();
        assertTrue(finish.get("hasError").getAsBoolean());
        assertEquals("IllegalStateException", finish.get("errorType").getAsString());
        assertFalse(events().toString().contains("secret-exception"));
    }

    @Test public void linkageFailureProducesToolAndTaskDiagnostics() throws Exception {
        ToolConversation state = new ToolConversation();
        assertFalse(run(state, (name, args) -> { throw new NoSuchMethodError("secret-internal-message"); }).isOk());
        List<String> lines = events();
        assertEquals(3, lines.size());
        JsonObject tool = JsonParser.parseString(lines.get(1)).getAsJsonObject();
        assertEquals("tool_error", tool.get("event").getAsString());
        assertEquals("NoSuchMethodError", tool.get("errorType").getAsString());
        assertEquals("task_error", JsonParser.parseString(lines.get(2)).getAsJsonObject().get("event").getAsString());
        assertFalse(lines.toString().contains("secret-internal-message"));
    }

    @Test public void rawSearchMetricsAreLoggedWithoutPatternsCursorOrSnippets() throws Exception {
        JsonObject call = call();
        call.getAsJsonObject("function").addProperty("name", "search_config");
        call.getAsJsonObject("function").addProperty("arguments",
                "{\"regex\":true,\"keyword\":\"secret-pattern\",\"cursor\":\"secret-cursor\"}");
        ToolDebugLog.Call trace = ToolDebugLog.start("model", new ToolConversation(), call, false);
        JsonObject message = new JsonObject();
        message.addProperty("content", "{\"ok\":true,\"scanned_bytes\":123,\"candidate_files\":1,\"parsed_files\":1,\"redaction_bytes\":456,\"pause_reason\":\"byte_budget\",\"next_cursor\":\"secret-cursor\",\"results\":[{\"text\":\"secret-preview\"}]}");
        trace.finish(message);
        JsonObject finish = JsonParser.parseString(events().get(1)).getAsJsonObject();
        assertEquals(123, finish.get("scanned_bytes").getAsInt());
        assertEquals(1, finish.get("parsed_files").getAsInt());
        assertEquals("byte_budget", finish.get("pause_reason").getAsString());
        assertFalse(events().toString().contains("secret-"));
    }

    @Test public void disablingDebugStopsWritesAndPreservesExistingLogs() throws Exception {
        ToolDebugLog.Call trace = ToolDebugLog.start("test", new ToolConversation(), call(), false);
        Config.webAiDebug = false;
        JsonObject result = new JsonObject(); result.addProperty("content", "{\"ok\":true}");
        trace.finish(result);
        assertNull(ToolDebugLog.start("test", new ToolConversation(), call(), false));
        assertEquals(1, events().size());
    }

    @Test public void malformedArgumentsAreDiagnosedWithoutRawText() throws Exception {
        JsonObject call = call();
        call.getAsJsonObject("function").addProperty("arguments", "secret-invalid-json");
        ToolDebugLog.start("test", new ToolConversation(), call, false);
        assertTrue(JsonParser.parseString(events().get(0)).getAsJsonObject().getAsJsonObject("arguments").has("parseError"));
        assertFalse(events().toString().contains("secret-invalid-json"));
    }

    @Test public void uncertainWritesAreLoggedWithoutReexecution() throws Exception {
        ToolConversation state = new ToolConversation();
        state.add(ToolConversationTest.tool("pending", "propose_yaml_set"));
        state.startedCalls.add("pending");
        AtomicInteger writes = new AtomicInteger();
        assertTrue(run(state, (name, args) -> { writes.incrementAndGet(); return new JsonObject(); }).isOk());
        JsonObject start = JsonParser.parseString(events().get(0)).getAsJsonObject();
        JsonObject finish = JsonParser.parseString(events().get(1)).getAsJsonObject();
        assertTrue(start.get("recovering").getAsBoolean());
        assertTrue(finish.get("hasError").getAsBoolean());
        assertEquals(1, writes.get());
    }

    @Test public void loggingFailureDoesNotStopToolExecution() throws Exception {
        Files.write(new File(root, "logs").toPath(), new byte[]{1});
        AtomicInteger executions = new AtomicInteger();
        assertTrue(run(new ToolConversation(), (name, args) -> {
            executions.incrementAndGet(); return new JsonObject();
        }).isOk());
        assertEquals(1, executions.get());
    }

    @Test public void taskFailureOnlyLogsExceptionType() throws Exception {
        LLMService.ToolChatResult result = new ToolConversationTest.Model(0).runWithTools("system", new ToolConversation(),
                new JsonArray(), null, null, 0, 1000, 20, 24000, 8, 4000,
                () -> { throw new IllegalStateException("secret-checkpoint"); });
        assertFalse(result.isOk());
        String line = events().get(0);
        JsonObject event = JsonParser.parseString(line).getAsJsonObject();
        assertEquals("task_error", event.get("event").getAsString());
        assertEquals("IllegalStateException", event.get("errorType").getAsString());
        assertFalse(line.contains("secret-checkpoint"));
    }

    @Test public void phaseTimingsSeparateToolExecutionSavingContextAndNextModelRequest() throws Exception {
        ToolConversation state = new ToolConversation(); state.taskId = "timing-task";
        assertTrue(run(state, (name, args) -> { JsonObject result = new JsonObject(); result.addProperty("ok", true); return result; }).isOk());
        List<String> lines = allEvents();
        int tool = -1;
        int saved = -1;
        int nextContext = -1;
        int nextModel = -1;
        for (int index = 0; index < lines.size(); index++) {
            JsonObject event = JsonParser.parseString(lines.get(index)).getAsJsonObject();
            if ("tool_finish".equals(event.get("event").getAsString())) tool = index;
            if (!event.has("stage")) continue;
            if (!"phase_finish".equals(event.get("event").getAsString())) continue;
            assertTrue(event.get("durationMs").getAsLong() >= 0);
            assertEquals("timing-task", event.get("taskId").getAsString());
            if ("checkpoint".equals(event.get("stage").getAsString()) && "tool_result".equals(event.get("checkpoint").getAsString())) {
                saved = index;
                assertEquals("call1", event.get("callId").getAsString());
                assertEquals("search_config", event.get("tool").getAsString());
            }
            if (event.get("iteration").getAsInt() == 2 && "context_prepare".equals(event.get("stage").getAsString())) nextContext = index;
            if (event.get("iteration").getAsInt() == 2 && "model_request".equals(event.get("stage").getAsString())) {
                nextModel = index;
                assertFalse(event.get("streaming").getAsBoolean());
                assertFalse(event.has("firstResponseMs"));
            }
        }
        assertTrue(tool >= 0 && saved > tool && nextContext > saved && nextModel > nextContext);
    }

    @Test public void contextSummariesHaveTheirOwnTimingsWithoutLoggingPromptOrResult() throws Exception {
        ToolConversation state = new ToolConversation();
        String content = String.join("", java.util.Collections.nCopies(200, "secret-history"));
        for (int index = 0; index < 8; index++) state.addText(index % 2 == 0 ? "user" : "assistant", content);
        LLMService.ToolChatResult result = new ToolConversationTest.Model(0).runWithTools("system", state, new JsonArray(),
                null, null, 0, 1000, 20, 4000, 1, 1000, () -> {});
        assertTrue(result.isOk());
        int summaries = 0;
        for (String line : allEvents()) {
            assertFalse(line.contains("secret-history"));
            JsonObject event = JsonParser.parseString(line).getAsJsonObject();
            if (event.has("stage") && "context_summary".equals(event.get("stage").getAsString())
                    && "phase_finish".equals(event.get("event").getAsString())) {
                summaries++;
                assertTrue(event.get("inputChars").getAsInt() > 0);
                assertEquals(7, event.get("outputChars").getAsInt());
                assertTrue(event.get("ok").getAsBoolean());
            }
        }
        assertEquals(state.summaryCalls, summaries);
        assertTrue(summaries > 0);
    }

    @Test public void checkpointFailureLogsCorrelatedPhaseErrorWithoutMessage() throws Exception {
        LLMService.ToolChatResult result = new ToolConversationTest.Model(0).runWithTools("system", new ToolConversation(),
                new JsonArray(), null, null, 0, 1000, 20, 24000, 8, 4000,
                () -> { throw new IllegalStateException("secret-storage-message"); });
        assertFalse(result.isOk());
        JsonObject start = JsonParser.parseString(allEvents().get(0)).getAsJsonObject();
        JsonObject failed = JsonParser.parseString(allEvents().get(1)).getAsJsonObject();
        assertEquals("phase_start", start.get("event").getAsString());
        assertEquals("phase_error", failed.get("event").getAsString());
        assertEquals(start.get("phaseId"), failed.get("phaseId"));
        assertEquals("checkpoint", failed.get("stage").getAsString());
        assertEquals("IllegalStateException", failed.get("errorType").getAsString());
        assertFalse(allEvents().toString().contains("secret-storage-message"));
    }

    @Test public void frontendStatusStillWorksWithDebugDisabledAndCreatesNoLogs() {
        Config.webAiDebug = false;
        List<String> statuses = new java.util.ArrayList<>();
        LLMService.ToolStreamListener listener = listener(statuses);
        ToolConversation state = new ToolConversation();
        LLMService.ToolChatResult result = new ToolConversationTest.Model(0).runWithTools("system", state,
                new JsonArray(), null, listener, 0, 1000, 20, 24000, 8, 4000, () -> {});
        assertTrue(result.isOk());
        assertTrue(statuses.stream().anyMatch(value -> value.contains("正在保存")));
        assertTrue(statuses.stream().anyMatch(value -> value.contains("整理模型上下文")));
        assertTrue(statuses.stream().anyMatch(value -> value.contains("等待模型响应")));
        assertFalse(new File(root, "logs").exists());
    }

    private LLMService.ToolStreamListener listener(List<String> statuses) {
        return new LLMService.ToolStreamListener() {
            public void onContentDelta(String text) { }
            public void onStatus(String text) { statuses.add(text); }
            public void onToolCallStarted(String name) { }
            public void onToolCallFinished(String name, JsonObject result) { }
        };
    }

    @Test public void realStreamingTracksFirstResponseAndToolOnlyOutput() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            String delta = requests.incrementAndGet() == 1
                    ? "{\"tool_calls\":[{\"index\":0,\"id\":\"call\",\"function\":{\"name\":\"search_config\",\"arguments\":\"{\\\"action\\\":\\\"list_files\\\"}\"}}]}"
                    : "{\"content\":\"private-model-content\"}";
            String stream = "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":" + delta + "}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
            byte[] bytes = stream.getBytes(StandardCharsets.UTF_8);
            exchange.getRequestBody().close(); exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        TokenUsageStore.useDirectoryForTest(root);
        try {
            LLMService service = new LLMService("private-api-key", "http://127.0.0.1:" + server.getAddress().getPort(), "test", 0);
            LLMService.ToolChatResult result = service.runWithTools("private-system-prompt", new ToolConversation(), new JsonArray(),
                    (name, args) -> { JsonObject output = new JsonObject(); output.addProperty("ok", true); return output; },
                    listener(new java.util.ArrayList<>()), 0, 1000, 20, 24000, 8, 4000, () -> {});
            assertTrue(result.isOk());
            int finished = 0;
            int milestones = 0;
            for (String line : allEvents()) {
                assertFalse(line.contains("private-"));
                JsonObject event = JsonParser.parseString(line).getAsJsonObject();
                if (!event.has("stage") || !"model_request".equals(event.get("stage").getAsString())) continue;
                if ("phase_progress".equals(event.get("event").getAsString())) milestones++;
                if ("phase_finish".equals(event.get("event").getAsString())) {
                    finished++;
                    long first = event.get("firstResponseMs").getAsLong();
                    long output = event.get("firstOutputMs").getAsLong();
                    assertTrue(first >= 0 && output >= first && event.get("durationMs").getAsLong() >= output);
                }
            }
            assertEquals(2, finished);
            assertEquals(4, milestones);
        } finally { server.stop(0); TokenUsageStore.useDirectoryForTest(null); }
    }
}
