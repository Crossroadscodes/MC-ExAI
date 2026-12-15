package com.exai.service;

import com.exai.i18n.Lang;

import com.exai.ExAI;
import com.google.gson.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.*;

/** Daily model-reported token totals; missing provider usage is counted as unknown. */
public final class TokenUsageStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<String, Day> DAYS = new TreeMap<>();
    private static File rootOverride;
    private static boolean loaded;
    private TokenUsageStore() {}

    public static synchronized void record(String model, JsonObject usage) {
        record(model, usage, false, 0L, null, null);
    }

    public static synchronized void record(String model, JsonObject usage, boolean streaming,
                                           long durationMs, JsonObject response, Exception error) {
        load();
        String date = new SimpleDateFormat("yyyy-MM-dd").format(new Date());
        Day day = DAYS.computeIfAbsent(date, k -> new Day());
        Model total = day.models.computeIfAbsent(model == null ? "unknown" : model, k -> new Model());
        total.calls++;
        boolean unknown = error != null || !validTotal(usage);
        if (unknown) total.unknown++;
        else {
            total.prompt += number(usage, "prompt_tokens");
            total.completion += number(usage, "completion_tokens");
            total.total += number(usage, "total_tokens");
        }
        save();
        if (unknown) diagnose(model, usage, streaming, durationMs, response, error);
    }

    private static boolean validTotal(JsonObject usage) {
        if (usage == null || !usage.has("total_tokens")) return false;
        JsonElement value = usage.get("total_tokens");
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return false;
        try { return value.getAsBigDecimal().longValueExact() >= 0; }
        catch (RuntimeException e) { return false; }
    }

    private static void diagnose(String model, JsonObject usage, boolean streaming, long durationMs,
                                 JsonObject response, Exception error) {
        try {
            Date now = new Date();
            JsonObject event = new JsonObject();
            event.addProperty("timestamp", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX").format(now));
            event.addProperty("model", model == null ? "unknown" : model);
            event.addProperty("streaming", streaming);
            event.addProperty("durationMs", Math.max(0L, durationMs));
            String reason = error != null ? "request_failed" : usage == null ? "missing_usage"
                    : !usage.has("total_tokens") ? "missing_total_tokens" : "invalid_total_tokens";
            event.addProperty("reason", reason);
            event.addProperty("reasonDescription", reasonDescription(reason));
            event.addProperty("responseObserved", response != null);
            event.addProperty("responseHasError", response != null && response.has("error"));
            event.addProperty("usageObserved", usage != null);
            event.addProperty("usageType", jsonType(response == null ? null : response.get("usage")));
            event.addProperty("totalTokensType", jsonType(usage == null ? null : usage.get("total_tokens")));
            JsonObject counters = new JsonObject();
            if (usage != null) for (String key : new String[]{"prompt_tokens", "completion_tokens", "total_tokens"}) {
                JsonElement value = usage.get(key);
                if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                    counters.add(key, value);
                }
            }
            event.add("reportedTokens", counters);
            if (error != null) {
                event.addProperty("errorType", error.getClass().getSimpleName());
                String message = error.getMessage();
                java.util.regex.Matcher status = java.util.regex.Pattern.compile("^HTTP ([0-9]{3}):").matcher(message == null ? "" : message);
                if (status.find()) {
                    event.addProperty("failureKind", "http_error");
                    event.addProperty("httpStatus", Integer.parseInt(status.group(1)));
                } else if (error instanceof java.net.SocketTimeoutException) {
                    event.addProperty("failureKind", "timeout");
                } else if (error instanceof java.net.UnknownHostException) {
                    event.addProperty("failureKind", "dns_error");
                } else if (error instanceof java.net.ConnectException) {
                    event.addProperty("failureKind", "connection_failed");
                } else if ("模型流式响应在结束标记前断开".equals(message)) {
                    event.addProperty("failureKind", "stream_interrupted");
                } else {
                    event.addProperty("failureKind", error instanceof java.io.IOException ? "io_error" : "invalid_response");
                }
            }
            File directory = diagnosticDirectory();
            Files.createDirectories(directory.toPath());
            File log = new File(directory, new SimpleDateFormat("yyyy-MM-dd").format(now) + ".log");
            Files.write(log.toPath(), (GSON.toJson(event) + "\n\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            System.err.println("Unable to write token usage diagnostics: " + e.getClass().getSimpleName());
        }
    }

    private static String reasonDescription(String reason) {
        if ("missing_usage".equals(reason)) return Lang.text("接口未返回有效的 usage 用量对象", "No valid usage object in the response");
        if ("missing_total_tokens".equals(reason)) return Lang.text("usage 中缺少 total_tokens 总用量字段", "Missing total_tokens in usage");
        if ("invalid_total_tokens".equals(reason)) return Lang.text("total_tokens 不是有效的非负整数", "total_tokens must be a nonnegative integer");
        if ("request_failed".equals(reason)) return Lang.text("请求发生异常，无法确认完整 Token 用量", "Request failed. Total token usage is unknown.");
        return Lang.text("历史用量诊断记录", "Historical usage diagnostics");
    }

    private static String jsonType(JsonElement value) {
        if (value == null) return "missing";
        if (value.isJsonNull()) return "null";
        if (value.isJsonObject()) return "object";
        if (value.isJsonArray()) return "array";
        if (value.getAsJsonPrimitive().isNumber()) return "number";
        return value.getAsJsonPrimitive().isBoolean() ? "boolean" : "string";
    }

    public static synchronized List<Map<String, Object>> recent(int days) {
        load();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<String, Day> entry : DAYS.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", entry.getKey());
            long prompt = 0, completion = 0, total = 0, calls = 0, unknown = 0;
            List<Map<String, Object>> models = new ArrayList<>();
            for (Map.Entry<String, Model> item : entry.getValue().models.entrySet()) {
                Model m = item.getValue(); calls += m.calls; unknown += m.unknown;
                prompt += m.prompt; completion += m.completion; total += m.total;
                Map<String, Object> model = new LinkedHashMap<>();
                model.put("model", item.getKey()); model.put("calls", m.calls);
                model.put("promptTokens", m.prompt); model.put("completionTokens", m.completion);
                model.put("totalTokens", m.total); model.put("unknownCalls", m.unknown); models.add(model);
            }
            row.put("calls", calls); row.put("unknownCalls", unknown); row.put("promptTokens", prompt);
            row.put("completionTokens", completion); row.put("totalTokens", total); row.put("models", models);
            result.add(row);
        }
        int start = Math.max(0, result.size() - Math.max(1, days));
        return new ArrayList<>(result.subList(start, result.size()));
    }

    static synchronized void useDirectoryForTest(File root) { rootOverride = root; loaded = false; DAYS.clear(); }

    private static long number(JsonObject object, String key) {
        try { return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsLong() : 0; }
        catch (RuntimeException e) { return 0; }
    }
    private static File dataRoot() { return rootOverride != null ? rootOverride : ExAI.getInstance().getDataFolder(); }
    private static File file() { return new File(dataRoot(), "data/token-usage/summary.json"); }
    private static File diagnosticDirectory() { return new File(dataRoot(), "logs/token-usage-unknown"); }

    private static void load() {
        if (loaded) return;
        loaded = true;
        try {
            File legacy = new File(dataRoot(), "data/token-usage.json");
            boolean migrating = !file().exists() && legacy.isFile();
            File source = migrating ? legacy : file();
            if (source.isFile()) {
                JsonObject root = JsonParser.parseString(new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8)).getAsJsonObject();
                boolean modern = root.has("formatVersion") && root.get("formatVersion").getAsInt() == 2;
                Map<String, Day> decoded = new TreeMap<>();
                for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject("days").entrySet()) {
                    Day day = new Day();
                    JsonObject data = entry.getValue().getAsJsonObject();
                    JsonObject models = modern ? data.getAsJsonObject("models") : data;
                    for (Map.Entry<String, JsonElement> model : models.entrySet()) {
                        JsonObject value = model.getValue().getAsJsonObject();
                        Model item = new Model();
                        item.calls = number(value, "calls");
                        item.unknown = number(value, modern ? "unknownCalls" : "unknown");
                        item.prompt = number(value, modern ? "promptTokens" : "prompt");
                        item.completion = number(value, modern ? "completionTokens" : "completion");
                        item.total = number(value, modern ? "totalTokens" : "total");
                        day.models.put(model.getKey(), item);
                    }
                    decoded.put(entry.getKey(), day);
                }
                DAYS.putAll(decoded);
                if (migrating && save()) archive(legacy, new File(dataRoot(), "data/token-usage/legacy/token-usage.json"));
            }
        } catch (Exception e) { System.err.println("Unable to load token usage: " + e.getMessage()); }
        try { migrateDiagnostics(); }
        catch (Exception e) { System.err.println("Unable to migrate token usage diagnostics: " + e.getClass().getSimpleName()); }
    }

    private static boolean save() {
        try {
            JsonObject root = new JsonObject(), days = new JsonObject();
            root.addProperty("formatVersion", 2);
            for (Map.Entry<String, Day> entry : DAYS.entrySet()) {
                JsonObject models = new JsonObject();
                Model totals = new Model();
                for (Map.Entry<String, Model> model : entry.getValue().models.entrySet()) {
                    Model value = model.getValue();
                    models.add(model.getKey(), value.json());
                    totals.calls += value.calls; totals.unknown += value.unknown;
                    totals.prompt += value.prompt; totals.completion += value.completion; totals.total += value.total;
                }
                JsonObject day = new JsonObject();
                day.add("totals", totals.json()); day.add("models", models);
                days.add(entry.getKey(), day);
            }
            root.add("days", days);
            write(file(), GSON.toJson(root) + "\n");
            return true;
        } catch (Exception e) { System.err.println("Unable to save token usage: " + e.getMessage()); }
        return false;
    }

    private static void write(File target, String content) throws java.io.IOException {
        Files.createDirectories(target.toPath().getParent());
        File temp = new File(target.getPath() + ".tmp");
        Files.write(temp.toPath(), content.getBytes(StandardCharsets.UTF_8));
        try { Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
    }

    private static void archive(File source, File target) throws java.io.IOException {
        Files.createDirectories(target.toPath().getParent());
        if (!target.exists()) Files.move(source.toPath(), target.toPath());
    }

    private static void migrateDiagnostics() throws java.io.IOException {
        File logs = new File(dataRoot(), "logs");
        File[] files = logs.listFiles((directory, name) -> name.matches("token-usage-[0-9]{4}-[0-9]{2}-[0-9]{2}\\.jsonl"));
        if (files == null) return;
        for (File legacy : files) {
            if (!legacy.isFile()) continue;
            String stem = legacy.getName().substring(0, legacy.getName().length() - 6);
            File formatted = new File(diagnosticDirectory(), "legacy/" + stem + ".log");
            if (!formatted.exists()) {
                File temp = new File(formatted.getPath() + ".tmp");
                Files.createDirectories(temp.toPath().getParent());
                try (java.io.BufferedReader reader = Files.newBufferedReader(legacy.toPath(), StandardCharsets.UTF_8);
                     java.io.BufferedWriter writer = Files.newBufferedWriter(temp.toPath(), StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.trim().isEmpty()) continue;
                        JsonObject event;
                        try { event = JsonParser.parseString(line).getAsJsonObject(); }
                        catch (RuntimeException error) { throw new java.io.IOException("Invalid legacy diagnostic", error); }
                        String reason = event.has("reason") ? event.get("reason").getAsString() : "legacy";
                        event.addProperty("reasonDescription", reasonDescription(reason));
                        writer.write(GSON.toJson(event)); writer.write("\n\n");
                    }
                }
                Files.move(temp.toPath(), formatted.toPath());
            }
            archive(legacy, new File(diagnosticDirectory(), "legacy/raw/" + legacy.getName()));
        }
    }

    private static final class Day { final Map<String, Model> models = new TreeMap<>(); }
    private static final class Model {
        long calls, unknown, prompt, completion, total;
        JsonObject json() {
            JsonObject value = new JsonObject();
            value.addProperty("calls", calls); value.addProperty("unknownCalls", unknown);
            value.addProperty("promptTokens", prompt); value.addProperty("completionTokens", completion); value.addProperty("totalTokens", total);
            return value;
        }
    }
}
