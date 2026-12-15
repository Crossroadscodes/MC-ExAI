package com.exai.web;

import com.exai.service.LLMService;
import com.exai.service.ToolConversation;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ConfigSearchFollowUpTest {
    @Test public void earlyReplyIsReplacedWithAContextReadAndOnlyVerifiedReplyIsStreamed() {
        Model model = new Model(searchCall(), reply("要继续读取吗？"), reply("配置已启用"));
        Executor executor = new Executor();
        ToolConversation state = task();
        Stream stream = new Stream();

        LLMService.ToolChatResult result = run(model, executor, state, stream, 3);

        assertEquals("COMPLETED", result.getStatus());
        assertEquals("配置已启用", result.getContent());
        assertEquals("配置已启用", stream.text.toString());
        assertEquals(Arrays.asList("search", "read_lines"), executor.actions);
        assertEquals(4, executor.readArguments.get("start_line").getAsInt());
        assertEquals(7, executor.readArguments.get("line_count").getAsInt());
        assertFalse(state.messages.toString().contains("要继续读取吗？"));
        assertTrue(model.lastMessages.toString().contains("enabled: true"));
    }

    @Test public void fallbackNearFileStartStillReadsOnlyThreeLinesBelowTheHit() {
        Model model = new Model(searchCall(), reply("是否继续？"), reply("配置已启用"));
        Executor executor = new Executor();
        executor.searchResult = json("{\"ok\":true,\"results\":[{\"file\":\"Example/config.yml\",\"line\":2}]}");
        executor.readResult = json("{\"ok\":true,\"file\":\"Example/config.yml\","
                + "\"lines\":[{\"line\":2,\"text\":\"enabled: true\"}]}");

        assertEquals("COMPLETED", run(model, executor, task(), null, 3).getStatus());
        assertEquals(1, executor.readArguments.get("start_line").getAsInt());
        assertEquals(5, executor.readArguments.get("line_count").getAsInt());
    }

    @Test public void modelReadThatCoversTheHitIsUsedWithoutAnExtraRead() {
        Model model = new Model(searchCall(), call("read", "{\"action\":\"read_lines\","
                + "\"file\":\"Example/config.yml\",\"start_line\":7}"), reply("配置已启用"));
        Executor executor = new Executor();

        assertEquals("COMPLETED", run(model, executor, task(), null, 3).getStatus());
        assertEquals(Arrays.asList("search", "read_lines"), executor.actions);
    }

    @Test public void noHitsAllowAnImmediateReply() {
        Model model = new Model(searchCall(), reply("没有匹配项"));
        Executor executor = new Executor();
        executor.searchResult = json("{\"ok\":true,\"results\":[]}");

        assertEquals("COMPLETED", run(model, executor, task(), null, 2).getStatus());
        assertEquals(Arrays.asList("search"), executor.actions);
    }

    @Test public void followsBytePagesAndCarriesTheRemainingMatchLimit() {
        JsonObject search = call("search", "{\"directory\":\"Example\",\"keywords\":[\"enabled\",\"active\"],\"result_mode\":\"files\",\"limit\":2}");
        Model model = new Model(search, call("read", "{\"action\":\"read_lines\",\"file\":\"Example/config.yml\",\"start_line\":7}"),
                reply("配置已启用"));
        Executor executor = new Executor();
        executor.searchPages.add(json("{\"ok\":true,\"scan_complete\":false,\"pause_reason\":\"byte_budget\",\"next_cursor\":\"page2\",\"results\":[]}"));
        executor.searchPages.add(json("{\"ok\":true,\"scan_complete\":false,\"pause_reason\":\"byte_budget\",\"next_cursor\":\"page3\","
                + "\"results\":[{\"file\":\"Example/config.yml\",\"line\":7}]}"));
        executor.searchPages.add(json("{\"ok\":true,\"scan_complete\":true,\"results\":[]}"));
        assertEquals("COMPLETED", run(model, executor, task(), null, 3).getStatus());
        assertEquals(Arrays.asList("search", "search", "search", "read_lines"), executor.actions);
        assertFalse(executor.searchArguments.get(0).has("cursor"));
        assertEquals("page2", executor.searchArguments.get(1).get("cursor").getAsString());
        assertEquals("page3", executor.searchArguments.get(2).get("cursor").getAsString());
        assertEquals(2, executor.searchArguments.get(1).get("limit").getAsInt());
        assertEquals(1, executor.searchArguments.get(2).get("limit").getAsInt());
        JsonObject originalScope = executor.searchArguments.get(0).deepCopy();
        originalScope.remove("limit");
        for (JsonObject arguments : executor.searchArguments) {
            JsonObject scope = arguments.deepCopy();
            scope.remove("cursor");
            scope.remove("limit");
            assertEquals(originalScope, scope);
        }
        assertEquals(3, model.request);
    }

    @Test public void reachingTheMatchLimitLeavesContinuationToTheModel() {
        for (boolean continueSearch : new boolean[]{false, true}) {
            Executor executor = new Executor();
            executor.searchPages.add(json("{\"ok\":true,\"scan_complete\":false,\"pause_reason\":\"result_limit\","
                    + "\"next_cursor\":\"page2\",\"results\":[{\"file\":\"Example/config.yml\",\"line\":7}]}"));
            executor.searchPages.add(json("{\"ok\":true,\"scan_complete\":true,\"results\":[]}"));
            JsonObject read = call("read", "{\"action\":\"read_lines\",\"file\":\"Example/config.yml\",\"start_line\":7}");
            JsonObject search = call("search", "{\"keyword\":\"enabled\",\"result_mode\":\"files\",\"limit\":1}");
            JsonObject continuation = call("page2", "{\"keyword\":\"enabled\",\"result_mode\":\"files\",\"cursor\":\"page2\"}");
            Model model = continueSearch ? new Model(search, read, continuation, reply("已检查")) : new Model(search, read, reply("已检查"));

            assertEquals("COMPLETED", run(model, executor, task(), null, 4).getStatus());
            assertEquals(continueSearch ? Arrays.asList("search", "read_lines", "search")
                    : Arrays.asList("search", "read_lines"), executor.actions);
        }
    }

    @Test public void pausedSearchRetainsItsFollowUpAndFailedReadDoesNotLoop() {
        Model model = new Model(searchCall(), reply("是否继续？"), reply("文件已无法读取"));
        Executor executor = new Executor();
        executor.readResult = json("{\"ok\":false,\"error_code\":\"NOT_FOUND\"}");
        ToolConversation state = task();
        assertEquals("PAUSED", run(model, executor, state, null, 1).getStatus());

        Gson gson = new Gson();
        ToolConversation restored = gson.fromJson(gson.toJson(state), ToolConversation.class);
        restored.turnId++;
        restored.pendingInput = "继续上次任务";
        assertEquals("COMPLETED", run(model, executor, restored, null, 2).getStatus());
        assertEquals(Arrays.asList("search", "read_lines"), executor.actions);
    }

    private static ToolConversation task() {
        ToolConversation state = new ToolConversation();
        state.turnId = 1;
        state.taskStartMessage = 0;
        state.addText("user", "查看 Example 的配置");
        return state;
    }

    private static LLMService.ToolChatResult run(Model model, Executor executor, ToolConversation state,
                                                 Stream stream, int limit) {
        return model.runWithTools("system", state, PluginConfigTool.toolSchemas(), executor, stream,
                0, 1000, limit, 24000, 8, 4000, () -> {});
    }

    private static JsonObject searchCall() {
        return call("search", "{\"keyword\":\"enabled\"}");
    }

    private static JsonObject call(String id, String arguments) {
        JsonObject message = json("{\"role\":\"assistant\",\"tool_calls\":[{\"type\":\"function\","
                + "\"function\":{\"name\":\"search_config\"}}]}");
        JsonObject call = message.getAsJsonArray("tool_calls").get(0).getAsJsonObject();
        call.addProperty("id", id);
        call.getAsJsonObject("function").addProperty("arguments", arguments);
        return message;
    }

    private static JsonObject reply(String content) {
        JsonObject message = json("{\"role\":\"assistant\"}");
        message.addProperty("content", content);
        return message;
    }

    private static JsonObject json(String source) {
        return JsonParser.parseString(source).getAsJsonObject();
    }

    private static final class Model extends LLMService {
        private final JsonObject[] responses;
        private int request;
        private JsonArray lastMessages;

        Model(JsonObject... responses) {
            super("test-key", "http://unused", "test", 0);
            this.responses = responses;
        }

        @Override protected JsonObject requestToolMessage(JsonObject body, ToolStreamListener listener) throws IOException {
            lastMessages = body.getAsJsonArray("messages");
            JsonObject response = responses[request++];
            if (listener != null && response.has("content")) listener.onContentDelta(response.get("content").getAsString());
            return response;
        }
    }

    private static final class Executor implements LLMService.ToolExecutor {
        private final List<String> actions = new ArrayList<>();
        private final List<JsonObject> searchPages = new ArrayList<>();
        private final List<JsonObject> searchArguments = new ArrayList<>();
        private JsonObject searchResult = json("{\"ok\":true,\"results\":[{\"file\":\"Example/config.yml\",\"line\":7}]}");
        private JsonObject readResult = json("{\"ok\":true,\"file\":\"Example/config.yml\","
                + "\"lines\":[{\"line\":7,\"text\":\"enabled: true\"}]}");
        private JsonObject readArguments;

        @Override public JsonObject execute(String name, JsonObject arguments) {
            assertEquals("search_config", name);
            String action = arguments.has("action") ? arguments.get("action").getAsString() : "search";
            actions.add(action);
            if ("search".equals(action)) {
                searchArguments.add(arguments.deepCopy());
                return searchPages.isEmpty() ? searchResult : searchPages.remove(0);
            }
            assertEquals("read_lines", action);
            assertEquals("Example/config.yml", arguments.get("file").getAsString());
            readArguments = arguments;
            return readResult;
        }

        @Override public JsonArray toolCallsBeforeFinalReply(ToolConversation state) {
            return ConfigSearchFollowUp.toolCalls(state);
        }

        @Override public JsonArray requiredToolFollowUps(ToolConversation state) {
            return ConfigSearchFollowUp.pendingSearchPages(state);
        }
    }

    private static final class Stream implements LLMService.ToolStreamListener {
        private final StringBuilder text = new StringBuilder();

        @Override public void onContentDelta(String delta) { text.append(delta); }
        @Override public void onStatus(String message) { }
        @Override public void onToolCallStarted(String name) { }
        @Override public void onToolCallFinished(String name, JsonObject result) { }
    }
}
