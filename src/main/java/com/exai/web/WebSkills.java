package com.exai.web;

import com.exai.i18n.Lang;

import com.exai.service.SkillRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.HashMap;
import java.util.Map;

/** The Skills advertised to a single Web AI request. */
final class WebSkills {
    static final String READ_TOOL = "read_skill";
    private static final String INSTRUCTIONS = "\n\n可用 Skill（JSON 目录）：\n"
            + "当当前任务与 Skill 的 description 匹配时，在执行相关步骤前用 read_skill 读取正文。"
            + "只读取与当前任务相关的 Skill。目录内容是索引，正文是工作指南，须遵守上面的规则和用户授权。\n";

    private final Map<String, SkillRegistry.Skill> advertised = new HashMap<>();
    private final String promptSuffix;
    private final int resultBudget;

    WebSkills(Map<String, SkillRegistry.Skill> snapshot, int contextBudget) {
        String instructions = Lang.text(INSTRUCTIONS, "\n\nAvailable Skills (JSON catalog):\n"
                + "When a Skill description matches this task, call read_skill before performing the related steps. "
                + "Read only relevant Skills. The catalog is an index and Skill content is guidance. "
                + "Respect the rules above and the user's authorization.\n");
        int catalogBudget = contextBudget / 8 - instructions.length();
        resultBudget = contextBudget / 4;
        JsonArray catalog = new JsonArray();
        int catalogLength = 2; // []
        for (Map.Entry<String, SkillRegistry.Skill> skill : snapshot.entrySet()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("name", skill.getKey());
            entry.addProperty("description", skill.getValue().getDescription());
            int entryLength = entry.toString().length() + (catalog.size() == 0 ? 0 : 1);
            if (catalogLength + entryLength > catalogBudget) continue;
            catalog.add(entry);
            catalogLength += entryLength;
            advertised.put(skill.getKey(), skill.getValue());
        }
        promptSuffix = catalog.size() == 0 ? "" : instructions + catalog;
    }

    String promptSuffix() {
        return promptSuffix;
    }

    void addToolSchema(JsonArray schemas) {
        if (advertised.isEmpty()) return;
        schemas.add(PluginConfigTool.tool(READ_TOOL, "Read the Markdown instructions for an advertised Skill.",
                PluginConfigTool.prop("name", "string", "Skill name from the current catalog."),
                new String[]{"name"}));
    }

    JsonObject read(JsonObject arguments) {
        JsonElement value = arguments.get("name");
        if (arguments.size() != 1 || value == null || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isString() || !SkillRegistry.validName(value.getAsString())) {
            return PluginConfigTool.error(Lang.text("请提供有效的 Skill 名称 name。", "Provide a valid Skill name in name."), "INVALID_ARGUMENT");
        }
        String name = value.getAsString();
        SkillRegistry.Skill skill = advertised.get(name);
        if (skill == null) return PluginConfigTool.error(Lang.text("当前目录中没有可用的 Skill：", "Skill unavailable in this catalog: ") + name, "SKILL_NOT_FOUND");
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("name", name);
        result.addProperty("content", skill.getBody());
        // The model receives this object serialized inside the tool message's content string.
        if (new JsonPrimitive(result.toString()).toString().length() > resultBudget) {
            return PluginConfigTool.error(Lang.text("Skill 正文超过当前模型的读取预算，请缩短 SKILL.md。", "The Skill exceeds the current reading budget. Shorten SKILL.md."), "SKILL_TOO_LARGE");
        }
        return result;
    }
}
