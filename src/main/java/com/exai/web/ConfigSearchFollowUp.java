package com.exai.web;

import com.exai.i18n.Lang;

import com.exai.service.ToolConversation;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Bounded read-only follow-up for a reply based on unverified search hits. */
final class ConfigSearchFollowUp {
    private static final String READ_CALL_PREFIX = "call_exai_read_";
    private static final int MAX_FILES = 3;

    private ConfigSearchFollowUp() {}

    static JsonArray pendingSearchPages(ToolConversation state) {
        JsonArray nextCalls = new JsonArray();
        int assistantIndex = state.messages.size() - 1;
        int taskStart = Math.max(0, state.taskStartMessage);
        while (assistantIndex >= taskStart
                && !"assistant".equals(string(state.messages.get(assistantIndex).getAsJsonObject(), "role"))) assistantIndex--;
        if (assistantIndex < taskStart) return nextCalls;

        Map<String, JsonObject> completed = new HashMap<>();
        for (int i = assistantIndex + 1; i < state.messages.size(); i++) {
            JsonObject message = state.messages.get(i).getAsJsonObject();
            if ("tool".equals(string(message, "role"))) completed.put(string(message, "tool_call_id"), parseResult(message));
        }
        for (JsonElement item : array(state.messages.get(assistantIndex).getAsJsonObject(), "tool_calls")) {
            if (!item.isJsonObject()) continue;
            JsonObject call = item.getAsJsonObject();
            JsonElement function = call.get("function");
            if (function == null || !function.isJsonObject()) continue;
            JsonObject definition = function.getAsJsonObject();
            if (!"search_config".equals(string(definition, "name"))) continue;
            JsonObject result = completed.get(string(call, "id"));
            if (result == null || !flag(result, "ok") || !"false".equals(string(result, "scan_complete"))) continue;
            String pause = string(result, "pause_reason");
            if (!"byte_budget".equals(pause) && !"file_budget".equals(pause)) continue;
            String cursor = string(result, "next_cursor");
            if (cursor.isEmpty()) continue;
            JsonObject arguments = parseObject(string(definition, "arguments"));
            if (arguments == null || !"search".equals(TextContentSearch.Request.string(arguments, "action", "search"))) continue;
            int remaining = TextContentSearch.Request.integer(arguments, "limit", TextContentSearch.DEFAULT_RESULT_LIMIT)
                    - array(result, "results").size();
            if (remaining <= 0) continue;
            if (cursor.equals(string(arguments, "cursor"))) throw new IllegalStateException(Lang.text("搜索游标未推进，无法完成扫描。", "The search cursor did not advance. The scan cannot finish."));
            arguments.addProperty("cursor", cursor);
            arguments.addProperty("limit", remaining);
            nextCalls.add(configCall("call_exai_search_", arguments));
        }
        return nextCalls;
    }

    static JsonArray toolCalls(ToolConversation state) {
        Map<String, Set<Integer>> matches = new LinkedHashMap<>();
        Map<String, Set<Integer>> readLines = new HashMap<>();
        Set<String> checkedValues = new HashSet<>();
        Set<String> configCalls = new HashSet<>();
        for (int i = Math.max(0, state.taskStartMessage); i < state.messages.size(); i++) {
            JsonObject message = state.messages.get(i).getAsJsonObject();
            String role = string(message, "role");
            if ("assistant".equals(role)) {
                configCalls.clear();
                JsonArray calls = array(message, "tool_calls");
                if (calls.size() == 0) {
                    matches.clear();
                    readLines.clear();
                    checkedValues.clear();
                    continue;
                }
                for (JsonElement item : calls) {
                    if (!item.isJsonObject()) continue;
                    JsonObject call = item.getAsJsonObject();
                    JsonElement function = call.get("function");
                    if (function == null || !function.isJsonObject()
                            || !"search_config".equals(string(function.getAsJsonObject(), "name"))) continue;
                    String id = string(call, "id");
                    configCalls.add(id);
                    // A saved fallback consumes this batch, even if a file was removed before the read.
                    if (id.startsWith(READ_CALL_PREFIX)) matches.clear();
                }
            } else if ("tool".equals(role) && configCalls.contains(string(message, "tool_call_id"))) {
                JsonObject result = parseResult(message);
                if (result == null || !flag(result, "ok")) continue;
                for (JsonElement hit : array(result, "results")) {
                    JsonObject item = hit.getAsJsonObject();
                    matches.computeIfAbsent(string(item, "file"), key -> new LinkedHashSet<>())
                            .add(item.get("line").getAsInt());
                }
                String file = string(result, "file");
                if (file.isEmpty()) continue;
                if (flag(result, "exists") && result.has("path")) checkedValues.add(file);
                for (JsonElement line : array(result, "lines")) {
                    readLines.computeIfAbsent(file, key -> new HashSet<>())
                            .add(line.getAsJsonObject().get("line").getAsInt());
                }
            }
        }

        JsonArray calls = new JsonArray();
        for (Map.Entry<String, Set<Integer>> match : matches.entrySet()) {
            String file = match.getKey();
            if (file.isEmpty() || checkedValues.contains(file)) continue;
            Set<Integer> seen = readLines.get(file);
            for (int line : match.getValue()) {
                if (seen != null && seen.contains(line)) continue;
                calls.add(readCall(file, line));
                break;
            }
            if (calls.size() == MAX_FILES) break;
        }
        return calls;
    }

    private static JsonObject readCall(String file, int line) {
        int radius = PluginConfigTool.SEARCH_CONTEXT_RADIUS;
        int start = Math.max(1, line - radius);
        JsonObject arguments = new JsonObject();
        arguments.addProperty("action", "read_lines");
        arguments.addProperty("file", file);
        arguments.addProperty("start_line", start);
        arguments.addProperty("line_count", line - start + 1 + radius);
        return configCall(READ_CALL_PREFIX, arguments);
    }

    private static JsonObject configCall(String prefix, JsonObject arguments) {
        JsonObject function = new JsonObject();
        function.addProperty("name", "search_config");
        function.addProperty("arguments", arguments.toString());
        JsonObject call = new JsonObject();
        call.addProperty("id", prefix + UUID.randomUUID().toString().replace("-", ""));
        call.addProperty("type", "function");
        call.add("function", function);
        return call;
    }

    private static JsonObject parseResult(JsonObject message) {
        return parseObject(string(message, "content"));
    }

    private static JsonObject parseObject(String content) {
        try {
            JsonElement result = JsonParser.parseString(content);
            return result.isJsonObject() ? result.getAsJsonObject() : null;
        } catch (JsonParseException error) {
            return null;
        }
    }

    private static JsonArray array(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : new JsonArray();
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static boolean flag(JsonObject object, String key) {
        return "true".equals(string(object, key));
    }
}
