package com.exai.web;

import com.exai.web.tool.ToolContext;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;
import static org.junit.Assert.*;

public class WebToolFeedbackTest {
    @Test public void feedbackAndPromptFollowLiveLocaleChanges() throws Exception {
        java.lang.reflect.Field locale = com.exai.i18n.Lang.class.getDeclaredField("currentLocale");
        locale.setAccessible(true);
        Object previous = locale.get(null);
        try {
            JsonObject args = JsonParser.parseString("{\"keyword\":\"item\",\"limit\":150}").getAsJsonObject();
            for (String lang : new String[]{"en_US", "zh_CN", "en_US"}) {
                locale.set(null, lang);
                boolean english = "en_US".equals(lang);
                String prompt = PluginConfigTool.buildSystemPrompt("");
                assertTrue(prompt.contains(english ? "/confirm <id>" : "确认 <id>"));
                JsonObject result = WebToolFeedback.execute(ToolContext.anonymous(), null, "search_config", args);
                assertEquals("INVALID_ARGUMENT", result.get("error_code").getAsString());
                String display = WebToolFeedback.describe("search_config", result);
                assertTrue(display.contains(english ? "Sent to the model" : "已反馈给模型"));
                if (english) assertFalse(display.matches("(?s).*\\p{IsHan}.*"));
            }
        } finally {
            locale.set(null, previous);
        }
    }

    @Test public void searchFeedbackIncludesExampleAndOnlySafeNumericValue() {
        JsonObject args = JsonParser.parseString("{\"keyword\":\"private-term\",\"limit\":200}").getAsJsonObject();
        JsonObject result = WebToolFeedback.execute(ToolContext.anonymous(), null, "search_config", args);
        assertTrue(result.get("retryable").getAsBoolean());
        assertEquals(200, result.get("actual_value").getAsInt());
        assertEquals(20, result.getAsJsonObject("example").get("limit").getAsInt());
        String display = WebToolFeedback.describe("search_config", result);
        assertTrue(display.contains("limit"));
        assertFalse(display.contains("private-term"));
        assertFalse(PluginConfigTool.executeTool(ToolContext.anonymous(), "search_config", args)
                .get("retryable").getAsBoolean());
    }

    @Test public void previewFailureDoesNotEchoValueOrCreateConfirmation() {
        JsonObject args = JsonParser.parseString("{\"file\":\"test.yml\",\"value\":\"private-value\"}").getAsJsonObject();
        JsonObject result = WebToolFeedback.execute(ToolContext.anonymous(), null, "propose_yaml_set", args);
        assertEquals("path", result.get("argument").getAsString());
        assertTrue(result.get("retryable").getAsBoolean());
        assertFalse(result.toString().contains("private-value"));
        assertFalse(result.has("confirmation_id"));
    }

    @Test public void boundaryAndExecutionFailuresRemainNonRetryable() {
        for (String code : new String[]{"ACCESS_DENIED", "OUTSIDE_PLUGINS", "EXECUTION_ERROR", "TOOL_NOT_FOUND"}) {
            JsonObject result = WebToolFeedback.enrich("search_config", new JsonObject(), PluginConfigTool.error("blocked", code));
            assertFalse(result.get("retryable").getAsBoolean());
        }
    }
}
