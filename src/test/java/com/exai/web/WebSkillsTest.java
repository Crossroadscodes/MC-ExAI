package com.exai.web;

import com.exai.config.Config;
import com.exai.service.LLMService;
import com.exai.service.SkillRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.logging.Logger;

import static org.junit.Assert.*;

public class WebSkillsTest {
    private static final String NAME = "config-audit";
    private static final String BODY = "# 核对配置键的实际值\n";
    private static final Logger LOGGER = Logger.getLogger(WebSkillsTest.class.getName());

    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private LLMService previous;
    private Path data;
    private Path emptyData;

    @Before public void setup() throws IOException {
        previous = Config.llm;
        data = temp.newFolder().toPath();
        emptyData = temp.newFolder().toPath();
        WebAiSessionStore.useDirectory(temp.newFolder());
    }

    @After public void teardown() {
        Config.llm = previous;
        Config.webSkills.reload(emptyData, LOGGER);
        WebAiSessionStore.useDirectory(null);
    }

    @Test public void ordinaryAndStreamingRequestsReadTheBodyOnlyOnDemand() throws IOException {
        writeSkill(NAME, "检查插件配置时使用", BODY);
        Config.webSkills.reload(data, LOGGER);
        for (boolean streaming : new boolean[]{false, true}) {
            SkillModel model = new SkillModel();
            Config.llm = model;
            if (streaming) {
                WebCliMemoryTest.Sink sink = new WebCliMemoryTest.Sink();
                WebCli.execStream("检查插件配置", "", "stream", sink);
                assertNull(sink.error);
                assertEquals("COMPLETED", sink.done.get("taskStatus"));
            } else {
                assertEquals(true, WebCli.exec("检查插件配置", "", "ordinary").get("ok"));
            }
            assertEquals(2, model.requests);
        }
        assertFalse(PluginConfigTool.hasTool("read_skill"));
    }

    @Test public void anInFlightReadUsesItsSnapshotAfterReloadAndNewRequestsSeeRemoval() throws IOException {
        writeSkill(NAME, "检查插件配置时使用", BODY);
        Config.webSkills.reload(data, LOGGER);
        SkillModel model = new SkillModel();
        model.beforeRead = () -> Config.webSkills.reload(emptyData, LOGGER);
        Config.llm = model;
        assertEquals(true, WebCli.exec("检查插件配置", "", "before-reload").get("ok"));
        assertEquals(2, model.requests);

        Config.llm = new LLMService("test", "http://unused", "test", 0) {
            @Override protected JsonObject requestToolMessage(JsonObject body, ToolStreamListener listener) {
                assertFalse(body.getAsJsonArray("tools").toString().contains("read_skill"));
                assertFalse(body.getAsJsonArray("messages").toString().contains(NAME));
                return answer();
            }
        };
        assertEquals(true, WebCli.exec("检查插件配置", "", "after-reload").get("ok"));
    }

    @Test public void catalogAndReadResultsRespectBudgetsAndValidateNames() throws IOException {
        writeSkill("a-large-metadata", repeated('a', 1024), BODY);
        writeSkill(NAME, "检查配置", repeated('x', 1000));
        SkillRegistry registry = new SkillRegistry();
        registry.reload(data, LOGGER);
        WebSkills skills = new WebSkills(registry.snapshot(), 2400);
        assertTrue(skills.promptSuffix().contains(NAME));
        assertFalse(skills.promptSuffix().contains("a-large-metadata"));
        assertTrue(skills.promptSuffix().length() <= 300);
        assertEquals("SKILL_TOO_LARGE", errorCode(skills.read(arguments(NAME))));
        assertEquals("SKILL_NOT_FOUND", errorCode(skills.read(arguments("a-large-metadata"))));
        assertEquals("INVALID_ARGUMENT", errorCode(skills.read(arguments("../outside"))));
        JsonObject extra = arguments(NAME);
        extra.addProperty("path", "outside.md");
        assertEquals("INVALID_ARGUMENT", errorCode(skills.read(extra)));
    }

    private void writeSkill(String name, String description, String body) throws IOException {
        Path folder = Files.createDirectories(data.resolve("skills").resolve(name));
        String document = "---\nname: " + name + "\ndescription: " + description + "\n---\n" + body;
        Files.write(folder.resolve("SKILL.md"), document.getBytes(StandardCharsets.UTF_8));
    }

    private static String repeated(char value, int length) {
        char[] chars = new char[length];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    private static JsonObject arguments(String name) {
        JsonObject result = new JsonObject();
        result.addProperty("name", name);
        return result;
    }

    private static String errorCode(JsonObject result) {
        return result.get("error_code").getAsString();
    }

    private static JsonObject answer() {
        JsonObject result = new JsonObject();
        result.addProperty("content", "checked");
        return result;
    }

    private static final class SkillModel extends LLMService {
        int requests;
        Runnable beforeRead = () -> {};

        SkillModel() { super("test", "http://unused", "test", 0); }

        @Override protected JsonObject requestToolMessage(JsonObject body, ToolStreamListener listener) throws IOException {
            requests++;
            JsonArray messages = body.getAsJsonArray("messages");
            if (requests == 1) {
                String system = messages.get(0).getAsJsonObject().get("content").getAsString();
                assertTrue(system.contains(NAME));
                assertTrue(system.contains("检查插件配置时使用"));
                assertFalse(system.contains("核对配置键的实际值"));
                assertTrue(system.contains("只有用户确认对应 id 才会真正保存"));
                assertTrue(body.getAsJsonArray("tools").toString().contains("read_skill"));
                beforeRead.run();
                JsonObject function = new JsonObject();
                function.addProperty("name", "read_skill");
                function.addProperty("arguments", arguments(NAME).toString());
                JsonObject call = new JsonObject();
                call.addProperty("id", "skill-read");
                call.addProperty("type", "function");
                call.add("function", function);
                JsonArray calls = new JsonArray();
                calls.add(call);
                JsonObject result = new JsonObject();
                result.add("tool_calls", calls);
                return result;
            }
            JsonObject tool = null;
            for (JsonElement element : messages) {
                JsonObject message = element.getAsJsonObject();
                if ("tool".equals(message.get("role").getAsString())) tool = message;
            }
            assertNotNull(tool);
            assertEquals("skill-read", tool.get("tool_call_id").getAsString());
            assertTrue(tool.get("content").getAsString().contains("核对配置键的实际值"));
            if (listener != null) listener.onContentDelta("checked");
            return answer();
        }
    }
}
