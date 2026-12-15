package com.exai.web;

import com.exai.i18n.Lang;

import com.exai.web.tool.ToolContext;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Adds model-facing correction hints without changing the standalone tool API. */
final class WebToolFeedback {
    private WebToolFeedback() {}

    static JsonObject execute(ToolContext context, WebSkills skills, String tool, JsonObject args) {
        JsonObject result;
        try {
            if ("search_config".equals(tool) && args.has("glob")) {
                throw new ToolArgumentException("glob", Lang.text("Web 配置搜索不支持 glob，请用 keywords 筛选。", "Web search does not support glob. Filter with keywords instead."));
            }
            if ("propose_yaml_set".equals(tool)) {
                for (String key : new String[]{"file", "path", "reason"}) {
                    if ("reason".equals(key) && !args.has(key)) continue;
                    JsonElement value = args.get(key);
                    if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                            || (!"reason".equals(key) && value.getAsString().trim().isEmpty())) {
                        throw new ToolArgumentException(key, key + Lang.text(" 必须是有效字符串。", " must be a valid string."));
                    }
                }
                if (args.has("delete") && (!args.get("delete").isJsonPrimitive()
                        || !args.getAsJsonPrimitive("delete").isBoolean())) {
                    throw new ToolArgumentException("delete", Lang.text("delete 必须是布尔值。", "delete must be a boolean."));
                }
            }
            result = WebSkills.READ_TOOL.equals(tool) ? skills.read(args) : PluginConfigTool.executeTool(context, tool, args);
        } catch (ToolArgumentException e) {
            result = PluginConfigTool.executionError(e);
        }
        return enrich(tool, args, result);
    }

    static JsonObject enrich(String tool, JsonObject args, JsonObject result) {
        if (!result.has("error_code") || !result.has("ok") || result.get("ok").getAsBoolean()) return result;
        String field;
        switch (result.get("error_code").getAsString()) {
            case "INVALID_ARGUMENT":
                if (WebSkills.READ_TOOL.equals(tool)) field = "name";
                else if (result.has("argument")) field = result.get("argument").getAsString();
                else return result;
                break;
            case "SCOPE_MISMATCH": field = "file"; break;
            case "INVALID_REGEX": field = "regex"; break;
            case "INVALID_CURSOR": field = "cursor"; break;
            default: return result;
        }
        result.addProperty("argument", field);
        JsonElement value = args.get(field);
        if (field.matches("limit|line_count|start_line") && value != null && value.isJsonPrimitive()
                && value.getAsJsonPrimitive().isNumber() && value.toString().length() <= 20) {
            result.add("actual_value", value);
        }
        String example;
        String hint;
        switch (field) {
            case "limit": example = "{\"limit\":20}"; hint = Lang.text("请使用 1 到 100 的整数。", "Use an integer from 1 to 100."); break;
            case "start_line": example = "{\"start_line\":1}"; hint = Lang.text("首次读取从第 1 行开始，续读使用 next_line。", "Start at line 1, then use next_line to continue."); break;
            case "line_count": example = "{\"line_count\":20}"; hint = Lang.text("每次读取 1 到 100 行。", "Read 1 to 100 lines at a time."); break;
            case "regex": example = "{\"regex\":false}"; hint = Lang.text("普通文本请关闭正则匹配。", "Disable regex for plain text."); break;
            case "cursor": example = "{}"; hint = Lang.text("移除 cursor 重新搜索，翻页仅使用同一查询返回的 next_cursor。", "Remove cursor to restart. For pagination, use next_cursor from this query only."); break;
            case "match_mode": example = "{\"match_mode\":\"any\"}"; hint = Lang.text("使用 any 或 all。", "Use any or all."); break;
            case "result_mode": example = "{\"result_mode\":\"lines\"}"; hint = Lang.text("使用 lines 或 files。", "Use lines or files."); break;
            case "case_sensitive": example = "{\"case_sensitive\":false}"; hint = Lang.text("使用布尔值，不要加引号。", "Use an unquoted boolean."); break;
            case "delete": example = "{\"delete\":false}"; hint = Lang.text("使用布尔值，仅在明确要求删除时传 true。", "Use a boolean. Set true only for explicit deletion requests."); break;
            case "reason": example = Lang.text("{\"reason\":\"修改原因\"}", "{\"reason\":\"Reason for change\"}"); hint = Lang.text("用简短字符串说明修改原因。", "Briefly explain the change in a string."); break;
            case "path": example = "{\"path\":\"settings.enabled\"}"; hint = Lang.text("使用已核实的 YAML 键路径。", "Use a verified YAML key path."); break;
            case "name": example = "{\"name\":\"skill-name\"}"; hint = Lang.text("只传 name，使用当前目录公布的 Skill 名称。", "Supply only name, using a Skill listed in the current catalog."); break;
            case "action": example = "{\"action\":\"list_files\"}"; hint = Lang.text("从工具定义中选择支持的 action。", "Select a supported action from the tool definition."); break;
            case "directory": example = "{\"directory\":\"Example\"}"; hint = Lang.text("用相对 plugins/ 的目录，目录未知时省略。", "Use a directory relative to plugins/ or omit it if unknown."); break;
            case "file":
                if ("list_files".equals(text(args, "action"))) {
                    example = "{\"action\":\"list_files\",\"directory\":\"Example\"}";
                    hint = Lang.text("移除 file，使用 directory 限定目录。", "Remove file and use directory to limit the scope.");
                } else {
                    example = "{\"file\":\"Example/config.yml\"}";
                    hint = Lang.text("使用相对 plugins/ 的完整 YAML 文件路径。", "Use a full YAML path relative to plugins/.");
                }
                break;
            case "keyword": example = "{\"keyword\":\"item\"}"; hint = Lang.text("使用单个非空字符串。", "Use one nonempty string."); break;
            default:
                if (!field.startsWith("keywords") && !"glob".equals(field)) return result;
                example = "{\"keywords\":[\"item\"]}";
                hint = Lang.text("移除不支持的字段，使用最多 10 个非空关键词。", "Remove unsupported fields and supply up to 10 nonempty keywords.");
        }
        result.addProperty("retryable", true);
        if (!result.has("hint")) result.addProperty("hint", hint);
        result.add("example", JsonParser.parseString(example));
        return result;
    }

    private static String text(JsonObject obj, String key) {
        JsonElement value = obj.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    static String describe(String name, JsonObject result) {
        StringBuilder message = new StringBuilder(Lang.text("工具失败 · ", "Tool failed · ")).append(name);
        for (String key : new String[]{"error_code", "argument", "error"}) {
            if (result.has(key)) message.append(" · ").append(text(result, key));
        }
        if (result.has("actual_value")) message.append(Lang.text("（收到 ", " (received ")).append(result.get("actual_value")).append(Lang.text("）", ")"));
        if (result.has("hint")) message.append(Lang.text("\n修正建议：", "\nHint: ")).append(text(result, "hint"));
        if (result.has("example")) message.append(Lang.text("\n参数示例：", "\nExample: ")).append(result.get("example"));
        if (result.has("retryable") && result.get("retryable").getAsBoolean()) {
            message.append(Lang.text("\n已反馈给模型，等待修正", "\nSent to the model for correction"));
        }
        return message.toString();
    }
}
