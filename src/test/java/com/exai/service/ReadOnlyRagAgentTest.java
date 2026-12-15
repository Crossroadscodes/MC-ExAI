package com.exai.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.ArrayList;

import static org.junit.Assert.*;

public class ReadOnlyRagAgentTest {
    private static final String FILE = "Example/settings.yml";

    @Test public void answersOnlyWithReadEvidenceAndRejectsRevocation() {
        Sources sources = new Sources();
        Model model = new Model(call("search_config", "{\"action\":\"search\",\"keyword\":\"mercenary\"}"), readCall(), reply(FILE));
        ReadOnlyRagAgent.Result answer = ReadOnlyRagAgent.answer(model, sources, "佣兵开启了吗？");
        assertNotNull(answer);
        assertEquals(Collections.singletonList(FILE), answer.sources);
        assertEquals("佣兵已开启", answer.answer);
        assertEquals(2, sources.calls);

        model = new Model(readCall(), reply(FILE));
        model.beforeFinal = () -> sources.allowed = false;
        assertNull(ReadOnlyRagAgent.answer(model, sources, "佣兵开启了吗？"));
    }

    @Test public void listsPathsThenSearchesAScopedDirectoryAndReadsTheHit() {
        Sources sources = new Sources();
        Model model = new Model(
                call("search_config", "{\"action\":\"list_files\",\"glob\":\"Example/**/*.y?l\",\"keyword\":\"Example\"}"),
                call("search_config", "{\"action\":\"search\",\"directory\":\"Example\",\"keywords\":[\"mercenary\",\"true\"],"
                        + "\"match_mode\":\"all\",\"result_mode\":\"files\",\"limit\":5}"),
                readCall(), reply(FILE));
        assertNotNull(ReadOnlyRagAgent.answer(model, sources, "佣兵开启了吗？"));
        assertEquals(3, sources.calls);
        assertTrue(sources.lastListing.includes(FILE));
        assertTrue(sources.lastListing.includes("Example/items/nested/settings.yml"));
        assertFalse(sources.lastListing.includes("Other/items/settings.yml"));
        assertFalse(sources.lastListing.includes("Example/items/settings.yaml"));
        assertEquals("Example", sources.lastSearch.directory);
        assertTrue(sources.lastSearch.byFile);
        assertTrue(sources.lastSearch.all);
        assertEquals(5, sources.lastSearch.limit);
    }

    @Test public void rejectsMutationCommandsAndForgedEvidence() {
        for (String tool : new String[]{"propose_yaml_set", "run_command", "http_request", "read_skill"}) {
            Sources sources = new Sources();
            assertNull(ReadOnlyRagAgent.answer(new Model(call(tool, "{}")), sources, "读取配置"));
            assertEquals(0, sources.calls);
        }
        Sources sources = new Sources();
        Sources noMatches = new Sources();
        noMatches.searchHits = false;
        assertNull(ReadOnlyRagAgent.answer(new Model(reply(FILE), reply(FILE)), noMatches, "读取配置"));
        assertEquals(1, noMatches.calls);
        assertNull(ReadOnlyRagAgent.answer(new Model(call("search_config",
                "{\"action\":\"read_lines\",\"file\":\"" + FILE + "\",\"line\":2,\"command\":\"stop\"}")), sources, "读取配置"));
        assertNull(ReadOnlyRagAgent.answer(new Model(call("search_config", "{\"action\":\"get_value\"}")), sources, "读取配置"));
        for (String arguments : new String[]{
                "{\"action\":\"list_files\",\"directory\":\"../private\"}",
                "{\"action\":\"list_files\",\"directory\":\"C:\\\\private\"}",
                "{\"action\":\"list_files\",\"glob\":\"Example/../**/*.yml\"}",
                "{\"action\":\"list_files\",\"glob\":\"C:/private/**/*.yml\"}",
                "{\"action\":\"search\",\"keyword\":\"x\",\"glob\":\"Example/**/*.yml\"}",
                "{\"action\":\"list_files\",\"file\":\"Example/settings.yml\"}",
                "{\"action\":\"search\",\"keyword\":\"x\",\"file\":\"Other/settings.yml\"}",
                "{\"action\":\"search\",\"keyword\":\"x\",\"directory\":\"Example\",\"file\":\"Other/settings.yml\"}"}) {
            assertNull(ReadOnlyRagAgent.answer(new Model(call("search_config", arguments)), sources, "读取配置"));
        }
        assertEquals(0, sources.calls);
        assertNull(ReadOnlyRagAgent.answer(new Model(readCall(), reply("Other/config.yml")), sources, "读取配置"));
    }

    @Test public void asksTheModelToSelectAHitInsteadOfExpandingTheFirstMatch() {
        Sources sources = new Sources();
        List<String> events = new ArrayList<>();
        QuestionTrace trace = (stage, details) -> events.add(stage);
        ReadOnlyRagAgent.Result result = ReadOnlyRagAgent.answerTraced(
                new Model(json("{\"content\":\"No evidence\"}"), json("{\"content\":\"Search is enough\"}"), readCall(), reply(FILE)),
                sources, "濯清秋这个道具有什么用", trace);

        assertNotNull(result);
        assertEquals(Collections.singletonList("濯清秋"), sources.lastKeywords);
        assertEquals(2, sources.calls);
        assertTrue(events.contains("agent_search_fallback"));
        assertEquals(4, Collections.frequency(events, "agent_round"));
        assertEquals(2, Collections.frequency(events, "tool_call"));
    }

    @Test public void tracesValidatedToolsWithoutModelReasoningOrRejectedArguments() {
        Sources sources = new Sources();
        JsonObject search = call("search_config", "{\"keywords\":[\"mercenary\"]}");
        search.addProperty("reasoning_content", "private-reasoning");
        List<String> events = new ArrayList<>();
        QuestionTrace trace = (stage, details) -> events.add(stage + " " + details);
        assertNotNull(ReadOnlyRagAgent.answerTraced(new Model(search, readCall(), reply(FILE)), sources, "读取配置", trace));
        assertTrue(events.stream().anyMatch(event -> event.startsWith("tool_call") && event.contains("mercenary")));
        assertTrue(events.stream().anyMatch(event -> event.startsWith("tool_result") && event.contains("mercenary: true")));
        assertTrue(events.stream().noneMatch(event -> event.contains("private-reasoning")));

        events.clear();
        assertNull(ReadOnlyRagAgent.answerTraced(new Model(call("run_command", "{\"command\":\"raw-input\"}")),
                sources, "读取配置", trace));
        assertTrue(events.stream().anyMatch(event -> event.contains("TOOL_DENIED")));
        assertTrue(events.stream().noneMatch(event -> event.contains("raw-input")));
    }

    @Test public void invalidArgumentTraceShowsFieldAndFiltersSensitiveValues() {
        Sources sources = new Sources();
        List<String> events = new ArrayList<>();
        QuestionTrace trace = (stage, details) -> {
            if ("tool_rejected".equals(stage)) {
                events.add(details.get("status") + " " + details.get("field") + " " + details.get("arguments"));
            }
        };
        String search = "{\"keyword\":\"item\",\"limit\":99}";
        String read = "{\"action\":\"read_lines\",\"file\":\"" + FILE + "\",\"line\":1.5}";
        String list = "{\"action\":\"list_files\",\"directory\":\"../private\"}";
        for (String args : new String[]{search, read, list, "{\"keyword\":\"item\",\"password\":\"private-value\"}"}) {
            assertNull(ReadOnlyRagAgent.answerTraced(new Model(call("search_config", args)), sources, "读取配置", trace));
        }
        assertEquals(4, events.size());
        assertEquals("INVALID_ARGUMENTS limit " + search, events.get(0));
        assertEquals("INVALID_ARGUMENTS line " + read, events.get(1));
        assertEquals("INVALID_ARGUMENTS directory " + list, events.get(2));
        assertEquals("INVALID_ARGUMENTS [redacted] [redacted]", events.get(3));
        assertEquals(0, sources.calls);
    }

    @Test public void correctsGlobWithPairedToolFeedback() {
        Sources sources = new Sources();
        Model model = new Model(
                call("search_config", "{\"action\":\"list_files\",\"glob\":\"**/通路灵石**.yml\"}"),
                call("search_config", "{\"action\":\"list_files\",\"glob\":\"**/通路灵石*.yml\"}"),
                readCall(), reply(FILE));
        assertNotNull(ReadOnlyRagAgent.answer(model, sources, "通路灵石是什么"));
        assertEquals(2, sources.calls);
        assertEquals("**/通路灵石*.yml", sources.lastListing.glob);
        JsonObject feedback = model.feedback.get(0);
        assertEquals("glob", feedback.get("field").getAsString());
        assertTrue(feedback.get("hint").getAsString().contains("**/*item*.yml"));
        assertTrue(feedback.get("retryable").getAsBoolean());
    }

    @Test public void limitsCorrectionsAndDoesNotReplaySecrets() {
        Sources sources = new Sources();
        Model model = new Model(call("search_config", "{\"password\":\"private-value\"}"),
                call("search_config", "{"), call("search_config", "{\"limit\":0}"), readCall());
        List<Object> retries = new ArrayList<>();
        assertNull(ReadOnlyRagAgent.answerTraced(model, sources, "读取配置", (stage, details) -> {
            if ("tool_rejected".equals(stage)) retries.add(details.get("retryable"));
        }));
        assertEquals(java.util.Arrays.asList(true, true, false), retries);
        assertEquals(3, model.index);
        assertEquals(0, sources.calls);
        assertEquals("arguments", model.feedback.get(1).get("field").getAsString());
    }

    @Test public void invalidReadCanBeCorrectedButDeniedSourceStopsImmediately() {
        Sources sources = new Sources();
        Model model = new Model(call("search_config", "{\"action\":\"read_lines\",\"file\":\"" + FILE
                + "\",\"line\":0}"), readCall(), reply(FILE));
        assertNotNull(ReadOnlyRagAgent.answer(model, sources, "读取配置"));
        assertEquals("line", model.feedback.get(0).get("field").getAsString());
        Model denied = new Model(call("search_config", "{\"file\":\"Other/settings.yml\",\"keyword\":\"x\"}"), readCall());
        assertNull(ReadOnlyRagAgent.answer(denied, sources, "读取配置"));
        assertEquals(1, denied.index);
    }

    @Test public void englishFallbackSearchKeepsMultiwordItemNames() {
        Sources sources = new Sources();
        ReadOnlyRagAgent.answer(new Model(json("{\"content\":\"No evidence\"}"), readCall(), reply(FILE)),
                sources, "What is the Starfall Seal used for?");
        assertEquals("Starfall Seal", sources.lastKeywords.get(0));
        assertFalse(sources.lastKeywords.contains("What"));
    }

    private static JsonObject readCall() {
        return call("search_config", "{\"action\":\"read_lines\",\"file\":\"" + FILE + "\",\"line\":2}");
    }

    @Test public void tracesMalformedContentButHidesSecretsAndReasoning() {
        List<String> replies = new ArrayList<>();
        for (String content : new String[]{"invalid <b>json</b>", "{\"pass\\u0077ord\":\"private-value\"}", "Bearer abcdefghijkl"}) {
            JsonObject response = new JsonObject();
            response.addProperty("content", content);
            response.addProperty("reasoning_content", "private-reasoning");
            assertNull(ReadOnlyRagAgent.answerTraced(new Model(readCall(), response), new Sources(), "读取配置",
                    (stage, details) -> {
                        if ("agent_model_reply".equals(stage)) replies.add((String) details.get("content"));
                    }));
        }
        assertEquals(java.util.Arrays.asList("invalid <b>json</b>", "[redacted]", "[redacted]"), replies);
    }

    @Test public void acceptsAListWithASeparateVerifiedSourcesFooter() {
        JsonObject reply = new JsonObject();
        String text = "濯经秋的用途：  \r\n- 自动拾取；  \r\n- 单人副本掉落加成 20%。\r\n\r\n";
        reply.addProperty("content", text + "sources: [\"" + FILE + "\"]");
        ReadOnlyRagAgent.Result result = ReadOnlyRagAgent.answer(new Model(readCall(), reply), new Sources(), "濯经秋有什么用");
        assertNotNull(result);
        assertEquals("濯经秋的用途： 自动拾取； 单人副本掉落加成 20%。", result.answer);
        assertEquals(Collections.singletonList(FILE), result.sources);
        reply.addProperty("content", text + "sources: [\"Other/items.yml\"]");
        assertNull(ReadOnlyRagAgent.answer(new Model(readCall(), reply), new Sources(), "濯经秋有什么用"));
        reply.addProperty("content", text + "sources: []");
        assertNull(ReadOnlyRagAgent.answer(new Model(readCall(), reply), new Sources(), "濯经秋有什么用"));
    }

    @Test public void reportsTheSpecificFinalFailure() {
        for (String[] example : new String[][]{
                {"not valid json", "INVALID_JSON"},
                {"{\"answer\":\"\"}", "EMPTY_ANSWER"},
                {"{\"answer\":\"ok\",\"sources\":[]}", "EMPTY_SOURCES"},
                {"{\"answer\":\"ok\",\"sources\":[\"other.yml\"]}", "UNREAD_SOURCE"},
                {"{\"answer\":\"a\\nb\"}", "INVALID_FORMAT"},
                {"{\"answer\":\"https://example.invalid\"}", "UNSAFE_ANSWER"}}) {
            JsonObject response = new JsonObject();
            response.addProperty("content", example[0]);
            List<String> statuses = new ArrayList<>();
            assertNull(ReadOnlyRagAgent.answerTraced(new Model(readCall(), response), new Sources(), "读取配置",
                    (stage, details) -> {
                        if ("agent_finished".equals(stage)) statuses.add((String) details.get("status"));
                    }));
            assertEquals(Collections.singletonList(example[1]), statuses);
        }
    }

    @Test public void fillsBothSidesOfTheBlockBeforeAcceptingAnEarlyAnswer() {
        Sources sources = new Sources();
        sources.blockEnd = 14;
        List<String> events = new ArrayList<>();
        Model model = new Model(readCall(), reply(FILE), reply(FILE));
        model.beforeFinal = () -> assertEquals(java.util.Arrays.asList(0, 1, 11), sources.readStarts);
        assertNotNull(ReadOnlyRagAgent.answerTraced(model, sources, "读取配置", (stage, details) -> events.add(stage)));
        assertEquals(java.util.Arrays.asList(0, 1, 11), sources.readStarts);
        assertEquals(1, Collections.frequency(events, "agent_block_read_fallback"));
        assertEquals(3, Collections.frequency(events, "agent_round"));

        sources.readStarts.clear();
        JsonObject followUp = call("search_config",
                "{\"action\":\"read_lines\",\"file\":\"" + FILE + "\",\"line\":2,\"start_line\":11}");
        assertNotNull(ReadOnlyRagAgent.answer(new Model(readCall(), followUp, reply(FILE), reply(FILE)), sources, "读取配置"));
        assertEquals(java.util.Arrays.asList(0, 11, 1), sources.readStarts);
    }

    @Test public void withholdsAnAnswerWhenLocalCompletionExhaustsTheToolBudget() {
        Sources sources = new Sources();
        sources.blockEnd = 100;
        List<String> events = new ArrayList<>();
        assertNull(ReadOnlyRagAgent.answerTraced(new Model(readCall(), reply(FILE)),
                sources, "读取配置", (stage, details) -> events.add(stage)));
        assertEquals(2, Collections.frequency(events, "agent_round"));
        assertEquals(8, sources.readStarts.size());
        assertTrue(sources.readStarts.get(sources.readStarts.size() - 1) < sources.blockEnd);
    }

    private static JsonObject call(String tool, String args) {
        JsonObject call = json("{\"type\":\"function\",\"id\":\"call1\",\"function\":{}}");
        call.getAsJsonObject("function").addProperty("name", tool);
        call.getAsJsonObject("function").addProperty("arguments", args);
        JsonObject reply = json("{\"tool_calls\":[]}");
        reply.getAsJsonArray("tool_calls").add(call);
        return reply;
    }

    private static JsonObject reply(String file) {
        JsonObject answer = new JsonObject();
        answer.addProperty("answer", "佣兵已开启");
        JsonArray citations = new JsonArray();
        citations.add(file);
        answer.add("sources", citations);
        JsonObject message = new JsonObject();
        message.addProperty("content", answer.toString());
        return message;
    }

    private static JsonObject json(String text) { return JsonParser.parseString(text).getAsJsonObject(); }

    private static final class Model extends LLMService {
        private final JsonObject[] replies;
        private int index;
        private final List<JsonObject> feedback = new ArrayList<>();
        private Runnable beforeFinal = () -> {};

        Model(JsonObject... replies) { super("test-key", "http://unused", "test", 0); this.replies = replies; }

        @Override protected JsonObject requestRagAgentMessage(JsonArray messages, JsonArray tools, long deadline) {
            assertFalse(messages.toString().contains("private-value"));
            JsonObject last = messages.get(messages.size() - 1).getAsJsonObject();
            if ("tool".equals(last.get("role").getAsString())) {
                JsonObject body = json(last.get("content").getAsString());
                if (body.has("retryable")) {
                    assertEquals("call1", last.get("tool_call_id").getAsString());
                    feedback.add(body);
                }
            }
            if (index == replies.length) return null;
            assertEquals(1, tools.size());
            assertEquals("search_config", tools.get(0).getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
            if (index == replies.length - 1) beforeFinal.run();
            return replies[index++];
        }
    }

    private static final class Sources implements ReadOnlyRagAgent.Sources {
        private boolean allowed = true;
        private boolean searchHits = true;
        private int blockEnd = 5;
        private int calls;
        private List<String> lastKeywords;
        private ReadOnlyRagAgent.Query lastSearch;
        private ReadOnlyRagAgent.Query lastListing;
        private final List<Integer> readStarts = new ArrayList<>();

        @Override public JsonObject listFiles(ReadOnlyRagAgent.Query query, long deadline) {
            calls++;
            lastListing = query;
            return json("{\"files\":[\"" + FILE + "\"]}");
        }
        @Override public JsonObject search(ReadOnlyRagAgent.Query query, long deadline) {
            calls++;
            lastKeywords = query.keywords;
            lastSearch = query;
            return searchHits ? json("{\"results\":[{\"file\":\"" + FILE + "\",\"line\":2}]}") : json("{\"results\":[]}");
        }
        @Override public JsonObject read(String file, int line, int startLine) {
            calls++;
            readStarts.add(startLine);
            JsonObject page = new JsonObject();
            page.addProperty("text", isAllowed(file) ? "mercenary: true" : "");
            int first = startLine == 0 ? (blockEnd > 5 ? 4 : 1) : startLine;
            int last = Math.min(blockEnd, first + 6);
            page.addProperty("block_start", 1);
            page.addProperty("block_end", blockEnd);
            page.addProperty("start_line", first);
            page.addProperty("end_line", last);
            if (last < blockEnd) page.addProperty("next_line", last + 1);
            return page;
        }
        @Override public boolean isAllowed(String file) { return allowed && FILE.equals(file); }
    }
}
