package com.exai.service;

import com.exai.utils.HttpJsonClient;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;

final class ModelContextWindow {
    private static final String ALIYUN_CHINA_BASE_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1";

    private ModelContextWindow() {}

    static JsonObject lookup(String baseUrl, String apiKey, String model) throws IOException {
        JsonObject result = new JsonObject();
        result.addProperty("model", model);
        result.addProperty("source", "unreported");

        JsonObject entry = null;
        try {
            JsonObject catalog = HttpJsonClient.getJson(baseUrl + "/models", apiKey);
            entry = findModel(catalog, model);
        } catch (HttpJsonClient.HttpStatusException e) {
            int status = e.getStatus();
            if (status != 404 && status != 405 && status != 501) {
                throw e;
            }
        }

        JsonObject provider = entry == null ? null : asObject(entry.get("top_provider"));
        int window = tokenLimit(entry, "context_length", "context_window", "max_model_len");
        if (window == 0) {
            window = tokenLimit(provider, "context_length");
        }
        if (window == 0 && ALIYUN_CHINA_BASE_URL.equals(baseUrl) && "qwen-plus".equals(model)) {
            // Mainland China model alias, per https://help.aliyun.com/zh/model-studio/qwen-plus
            result.addProperty("source", "aliyun_documentation");
            result.addProperty("contextWindowTokens", 1_000_000);
            return result;
        }

        int input = tokenLimit(entry, "max_input_tokens", "input_token_limit");
        int output = tokenLimit(entry, "max_output_tokens", "max_completion_tokens");
        if (output == 0) {
            output = tokenLimit(provider, "max_completion_tokens");
        }
        if (window > 0 || input > 0 || output > 0) {
            result.addProperty("source", "provider");
        }
        if (window > 0) {
            result.addProperty("contextWindowTokens", window);
        }
        if (input > 0) {
            result.addProperty("maxInputTokens", input);
        }
        if (output > 0) {
            result.addProperty("maxOutputTokens", output);
        }
        return result;
    }

    private static JsonObject findModel(JsonObject catalog, String model) throws IOException {
        JsonElement data = catalog.get("data");
        if (data == null || !data.isJsonArray()) {
            throw new IOException("Invalid model list");
        }
        for (JsonElement item : data.getAsJsonArray()) {
            JsonObject entry = asObject(item);
            if (entry == null) {
                continue;
            }
            JsonElement id = entry.get("id");
            if (id != null && id.isJsonPrimitive() && id.getAsJsonPrimitive().isString()
                    && model.equals(id.getAsString())) {
                return entry;
            }
        }
        return null;
    }

    private static JsonObject asObject(JsonElement value) {
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static int tokenLimit(JsonObject object, String... fields) {
        if (object == null) {
            return 0;
        }
        for (String field : fields) {
            JsonElement value = object.get(field);
            if (value == null || !value.isJsonPrimitive()) {
                continue;
            }
            try {
                int limit = value.getAsBigDecimal().intValueExact();
                if (limit > 0) {
                    return limit;
                }
            } catch (NumberFormatException | ArithmeticException ignored) {
                // Unrecognized metadata leaves this limit unset.
            }
        }
        return 0;
    }
}
