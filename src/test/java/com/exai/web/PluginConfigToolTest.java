package com.exai.web;

import com.exai.web.tool.ToolContext;
import com.exai.web.tool.ToolDefinition;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import static org.junit.Assert.*;

public class PluginConfigToolTest {
    @Test
    public void registryPreservesNamesOrderAndSchemas() {
        List<String> names = PluginConfigTool.toolNames();
        assertEquals(Arrays.asList("propose_yaml_set", "search_config"), names);
        JsonArray schemas = PluginConfigTool.toolSchemas();
        assertEquals(2, schemas.size());
        assertEquals(names.size(), new HashSet<>(names).size());
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            assertTrue(PluginConfigTool.hasTool(name));
            JsonObject schema = schemas.get(i).getAsJsonObject();
            assertEquals(schema, PluginConfigTool.toolSchema(name));
            assertEquals("function", schema.get("type").getAsString());
            JsonObject function = schema.getAsJsonObject("function");
            assertEquals(name, function.get("name").getAsString());
            assertFalse(function.get("description").getAsString().isEmpty());
            JsonObject parameters = function.getAsJsonObject("parameters");
            assertEquals("object", parameters.get("type").getAsString());
            assertFalse(parameters.get("additionalProperties").getAsBoolean());
            for (JsonElement required : parameters.getAsJsonArray("required")) {
                assertTrue(parameters.getAsJsonObject("properties").has(required.getAsString()));
            }
        }
    }

    @Test
    public void discoveryDoesNotExposeRegistryState() {
        JsonObject expected = PluginConfigTool.toolSchema("propose_yaml_set");
        PluginConfigTool.toolSchema("propose_yaml_set").getAsJsonObject("function").remove("parameters");
        PluginConfigTool.toolSchemas().get(0).getAsJsonObject().remove("function");
        PluginConfigTool.toolNames().clear();
        assertEquals(expected, PluginConfigTool.toolSchema("propose_yaml_set"));
        assertEquals(2, PluginConfigTool.toolNames().size());
    }


    @Test
    public void rawSearchSchemaAndPromptDefineRegexAndSingleCursorWorkflow() {
        JsonObject function = PluginConfigTool.toolSchema("search_config").getAsJsonObject("function");
        JsonObject properties = function.getAsJsonObject("parameters").getAsJsonObject("properties");
        for (String key : Arrays.asList("action", "start_line", "line_count", "path", "directory", "file",
                "keyword", "keywords", "regex", "case_sensitive", "match_mode", "result_mode", "limit", "cursor")) {
            assertTrue(properties.has(key));
        }
        assertEquals(JsonParser.parseString("[\"list_files\",\"search\",\"read_lines\",\"get_value\"]"),
                properties.getAsJsonObject("action").getAsJsonArray("enum"));
        assertFalse(properties.has("offset"));
        JsonObject limit = properties.getAsJsonObject("limit");
        assertEquals(30, limit.get("default").getAsInt());
        assertEquals(100, limit.get("maximum").getAsInt());
        assertTrue(function.get("description").getAsString().contains("Use limit=30 for normal searches"));
        String prompt = PluginConfigTool.buildSystemPrompt("");
        assertTrue(prompt.contains("只用 search_config"));
        assertTrue(prompt.contains("action=read_lines"));
        assertTrue(prompt.contains("action=get_value"));
        assertTrue(prompt.contains("result_mode=files，省略 file"));
        assertTrue(prompt.contains("用 next_cursor 继续到 scan_complete=true"));
    }

    @Test
    public void promptLocatesPathsBeforeSearchingContent() {
        String prompt = PluginConfigTool.buildSystemPrompt("CurrentPlugin");
        assertTrue(prompt.contains("先用 action=list_files"));
        assertTrue(prompt.contains("文件名不足以确认范围时，必须用 search_config 从 plugins/ 根目录递归搜索"));
        assertTrue(prompt.contains("result_mode=files、match_mode=any、limit=30"));
        assertFalse(prompt.contains("limit=100"));
        assertTrue(prompt.contains("省略 directory 和 file"));
        assertTrue(prompt.contains("禁止先猜插件名"));
        assertTrue(prompt.contains("用户给出的名字未解析到目录时"));
        String description = PluginConfigTool.toolSchema("search_config").getAsJsonObject("function")
                .get("description").getAsString();
        assertTrue(description.contains("Use action=list_files to find YAML paths recursively without reading contents"));
    }

    @Test
    public void retiredToolsAreAbsentFromRegistryAndCannotExecute() {
        String prompt = PluginConfigTool.buildSystemPrompt("");
        for (String name : Arrays.asList("list_plugins", "list_plugin_yaml", "list_plugins_yml", "search_plugins", "get_plugin_metadata",
                "find_plugin_files", "list_yaml_keys", "search_yaml_keys", "search_yaml_values",
                "search_file_content", "read_yaml_snippet", "read_yaml_lines", "get_yaml_value")) {
            assertFalse(PluginConfigTool.hasTool(name));
            assertNull(PluginConfigTool.toolSchema(name));
            assertFalse(prompt.contains(name));
            assertFailure(PluginConfigTool.executeTool(ToolContext.anonymous(), name, new JsonObject()), "TOOL_NOT_FOUND");
        }
    }

    @Test
    public void unifiedToolValidatesActionAndActionSpecificArguments() {
        String[][] cases = {
                {"{\"action\":\"unknown\"}", "action"},
                {"{\"action\":7}", "action"},
                {"{\"action\":\"list_files\",\"file\":\"example.yml\"}", "file"},
                {"{\"action\":\"list_files\",\"directory\":false}", "directory"},
                {"{\"action\":\"read_lines\"}", "file"},
                {"{\"action\":\"read_lines\",\"file\":\"example.yml\"}", "start_line"},
                {"{\"action\":\"read_lines\",\"file\":\"example.yml\",\"start_line\":1.5}", "start_line"},
                {"{\"action\":\"read_lines\",\"file\":\"example.yml\",\"start_line\":1,\"line_count\":101}", "line_count"},
                {"{\"action\":\"get_value\",\"file\":\"example.yml\"}", "path"},
                {"{\"action\":\"get_value\",\"file\":\"example.yml\",\"path\":false}", "path"},
                {"{\"keyword\":\"foo\",\"limit\":101}", "limit"},
                {"{\"keyword\":\"foo\",\"directory\":false}", "directory"}
        };
        for (String[] testCase : cases) {
            JsonObject result = PluginConfigTool.executeTool(ToolContext.anonymous(), "search_config",
                    JsonParser.parseString(testCase[0]).getAsJsonObject());
            assertFailure(result, "INVALID_ARGUMENT");
            assertEquals(testCase[1], result.get("argument").getAsString());
        }
    }

    @Test
    public void keywordOverflowsReportCountsWithoutEchoingSearchTerms() throws Exception {
        JsonObject args = new JsonObject();
        JsonArray keywords = new JsonArray();
        for (int i = 0; i < 10; i++) keywords.add("private-search-term-" + i);
        args.add("keywords", keywords);
        args.addProperty("keyword", "private-search-term-0");
        assertEquals(10, TextContentSearch.Request.parse(args).terms.size());

        args.addProperty("keyword", "extra-private-search-term");
        JsonObject merged = PluginConfigTool.executeTool("", "search_config", args);
        assertKeywordOverflow(merged, 11);

        for (int i = 0; i < 4; i++) keywords.add("private-search-term-0");
        JsonObject array = PluginConfigTool.executeTool("", "search_config", args);
        assertKeywordOverflow(array, 14);
    }

    private static void assertKeywordOverflow(JsonObject result, int actualCount) {
        assertFailure(result, "INVALID_ARGUMENT");
        assertEquals("keywords", result.get("argument").getAsString());
        assertEquals(actualCount, result.get("actual_count").getAsInt());
        assertEquals(10, result.get("max_count").getAsInt());
        assertTrue(result.get("error").getAsString().contains("实际收到 " + actualCount + " 项"));
        assertFalse(result.toString().contains("private-search-term"));
    }

    @Test
    public void unknownAndNullNamesAreStructuredFailures() {
        for (String name : Arrays.asList("unknown_tool", null)) {
            assertFalse(PluginConfigTool.hasTool(name));
            assertNull(PluginConfigTool.toolSchema(name));
            assertFailure(PluginConfigTool.executeTool((ToolContext) null, name, null), "TOOL_NOT_FOUND");
        }
    }

    @Test
    public void missingArgumentsFailBeforeBukkitAccess() {
        for (String name : Arrays.asList("propose_yaml_set", "search_config")) {
            assertFailure(PluginConfigTool.executeTool((ToolContext) null, name, null), "INVALID_ARGUMENT");
        }
    }

    @Test
    public void malformedArgumentsDoNotLeakValues() {
        JsonObject args = new JsonObject();
        JsonObject secret = new JsonObject();
        secret.addProperty("token", "private-value");
        args.add("file", secret);
        JsonObject result = PluginConfigTool.executeTool(ToolContext.anonymous(), "search_config", args);
        assertFailure(result, "INVALID_ARGUMENT");
        assertFalse(result.toString().contains("private-value"));
    }

    @Test
    public void definitionPassesContextAndOwnsSchema() throws Exception {
        JsonObject schema = PluginConfigTool.toolSchema("propose_yaml_set");
        JsonObject expected = schema.deepCopy();
        ToolContext context = new ToolContext("Example", "session-1", 42L);
        JsonObject args = new JsonObject();
        ToolDefinition definition = new ToolDefinition(schema, (receivedContext, receivedArgs) -> {
            assertSame(context, receivedContext);
            assertSame(args, receivedArgs);
            assertEquals("Example", receivedContext.getCwd());
            assertEquals("session-1", receivedContext.getSessionId());
            assertEquals(42L, receivedContext.getTurnId());
            return receivedArgs;
        });
        schema.remove("function");
        definition.getSchema().getAsJsonObject("function").remove("parameters");
        assertEquals(expected, definition.getSchema());
        assertEquals("propose_yaml_set", definition.getName());
        assertSame(args, definition.execute(context, args));
    }

    @Test
    public void contextNormalizesNullStrings() {
        ToolContext context = new ToolContext(null, null, 7L);
        assertEquals("", context.getCwd());
        assertEquals("", context.getSessionId());
        assertEquals(7L, context.getTurnId());
        assertEquals(0L, ToolContext.anonymous().getTurnId());
    }

    @Test
    public void missingConfirmationsKeepCliTextAndStructuredStatus() {
        String id = "missing-test-id";
        JsonObject result = PluginConfigTool.confirmPendingResult(id);
        assertFailure(result, "NOT_FOUND");
        assertEquals(id, result.get("confirmation_id").getAsString());
        assertFailure(PluginConfigTool.cancelPendingResult(id), "NOT_FOUND");
        String message = "待确认修改不存在或已过期: " + id;
        assertEquals(message, PluginConfigTool.confirmPending(id));
        assertEquals(message, PluginConfigTool.cancelPending(id));
        assertEquals("全部确认完成：0/1 个已保存\n- " + id + ": " + message,
                PluginConfigTool.confirmPendingAll(Arrays.asList(id)));
        assertEquals("没有可确认的修改", PluginConfigTool.confirmPendingAll(null));
    }

    private static void assertFailure(JsonObject result, String code) {
        assertNotNull(result);
        assertFalse(result.get("ok").getAsBoolean());
        assertEquals(code, result.get("error_code").getAsString());
        assertFalse(result.get("retryable").getAsBoolean());
        assertFalse(result.get("error").getAsString().isEmpty());
    }
}
