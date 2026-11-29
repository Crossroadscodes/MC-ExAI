package com.exai.web;

import com.exai.ExAI;
import com.exai.config.Config;
import com.exai.web.tool.ToolContext;
import com.exai.web.tool.ToolDefinition;
import com.exai.web.tool.ToolHandler;
import com.exai.entity.PluginDescriptionEntry;
import com.exai.manager.PluginDescriptionManager;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 给 Web CLI 的大模型 function calling 使用的配置工具。
 *
 * <p>所有路径都限制在 {@code plugins/} 下；读取和修改仅面向 .yml/.yaml。写工具只创建待确认修改，
 * 用户确认待确认 ID 后才真正落盘，写前备份 .bak；修改 ExAI 自身 config.yml 后触发热重载。
 */
public final class PluginConfigTool {

    private static final long MAX_READ_BYTES = 2_000_000L;
    private static final int MAX_LIST_ENTRIES = 200;
    private static final int MAX_PLUGIN_RESULTS = 20;
    private static final int MAX_SNIPPETS = 10;
    private static final int MAX_SNIPPET_CHARS = 8000;
    private static final long PENDING_TTL_MS = 10L * 60L * 1000L;
    private static final Map<String, PendingChange> PENDING = new LinkedHashMap<>();
    private static final String APPLIED_STORE_FILE = "web-cli-changes.json";
    private static final Gson GSON = new Gson();
    private static final List<AppliedChange> APPLIED = new ArrayList<>();
    private static boolean appliedLoaded;

    private static final List<String> COMPATIBILITY_TOOLS = Collections.unmodifiableList(Arrays.asList(
            "list_yaml_keys", "search_yaml_keys", "search_yaml_values", "search_file_content",
            "read_yaml_snippet", "read_yaml_lines", "get_yaml_value"));

    private static final Map<String, ToolDefinition> TOOL_DEFINITIONS = buildToolDefinitions();

    private PluginConfigTool() {}

    private static Map<String, ToolDefinition> buildToolDefinitions() {
        Map<String, ToolDefinition> tools = new LinkedHashMap<>();
        register(tools, tool("list_plugin_yaml",
                "List directories and YAML files under the Minecraft plugins directory. Paths are relative to plugins/.",
                objProps(
                        prop("path", "string", "Directory path relative to plugins/. Empty means plugins root or current cwd.")),
                new String[]{}),
                (context, args) -> listPluginYaml(context.getCwd(), args));
        register(tools, tool("list_yaml_keys",
                "List immediate child keys under a YAML section. Scalar previews are masked for secret-looking keys.",
                objProps(
                        prop("file", "string", "YAML file path relative to plugins/."),
                        prop("path", "string", "YAML section path. Empty or omitted means root.")),
                new String[]{"file"}),
                (context, args) -> listYamlKeys(context.getCwd(), args));
        register(tools, tool("get_yaml_value",
                "Get a YAML value by path. Secret-looking paths are masked.",
                objProps(
                        prop("file", "string", "YAML file path relative to plugins/."),
                        prop("path", "string", "YAML key path.")),
                new String[]{"file", "path"}),
                (context, args) -> getYamlValue(context.getCwd(), args));
        register(tools, tool("search_yaml_keys",
                "Search YAML keys and file names with ranked, diversified results. Supply keyword or keywords. Uses file batches and result pages; exhaust next_offset in the same batch before following next_file_offset with offset=0. Reports skipped files and scan completion.",
                searchProperties(false),
                new String[]{}),
                (context, args) -> searchYamlKeys(context.getCwd(), args));
        register(tools, tool("list_plugins",
                "List plugin JARs found directly under plugins/, including plugins that are not currently loaded. Each result includes loaded to indicate runtime state. Use this first for fuzzy Chinese plugin names so the model can choose the closest candidate.",
                objProps(prop("include_disabled", "boolean", "Whether to include disabled plugin-description entries.")),
                new String[]{}),
                (context, args) -> listPlugins(args));
        register(tools, tool("search_plugins",
                "Search installed/scanned plugins by fuzzy name, description, command names/descriptions, and data folder.",
                objProps(
                        prop("query", "string", "Fuzzy plugin name or description keyword, e.g. 远征, expedition, quest."),
                        prop("include_disabled", "boolean", "Whether to include disabled plugin-description entries.")),
                new String[]{"query"}),
                (context, args) -> searchPlugins(args));
        register(tools, tool("get_plugin_metadata",
                "Get metadata and likely YAML config files for one installed/scanned plugin.",
                objProps(prop("name", "string", "Plugin name or close candidate name.")),
                new String[]{"name"}),
                (context, args) -> getPluginMetadata(args));
        register(tools, tool("find_plugin_files",
                "Find plugin data-folder files by plugin/folder name and optional keyword. Searches from plugins root.",
                objProps(
                        prop("plugin", "string", "Plugin name or folder name."),
                        prop("keyword", "string", "Optional file/path keyword."),
                        prop("yaml_only", "boolean", "Return only .yml/.yaml files.")),
                new String[]{}),
                (context, args) -> findPluginFiles(args));
        register(tools, tool("search_yaml_values",
                "Search complete YAML scalar/list/map values, keys and file names, never truncated previews. Secret values are excluded. Optionally search raw comments. Supply keyword or keywords. Exhaust next_offset in the same file batch before following next_file_offset with offset=0. Reports ranked, diversified results, scan counts, cache hits and skipped files.",
                searchProperties(true),
                new String[]{}),
                (context, args) -> searchYamlValues(context.getCwd(), args));
        register(tools, tool("read_yaml_snippet",
                "Read limited raw YAML snippets around a keyword or key path, preserving comments with secrets redacted.",
                objProps(
                        prop("file", "string", "YAML file path relative to plugins/."),
                        prop("keyword", "string", "Optional raw text keyword to search, including comments."),
                        prop("path", "string", "Optional YAML key path; last segment is used as a key hint."),
                        prop("context_lines", "integer", "Number of lines before/after each match, 0-10.")),
                new String[]{"file"}),
                (context, args) -> readYamlSnippet(context.getCwd(), args));
        register(tools, tool("read_yaml_lines",
                "Read a bounded range of raw YAML lines, including comments. Use next_line to continue.",
                objProps(prop("file", "string", "YAML file path relative to plugins/."),
                        prop("start_line", "integer", "First line, starting at 1."),
                        prop("line_count", "integer", "Number of lines, 1-100; defaults to 50.")),
                new String[]{"file", "start_line"}),
                (context, args) -> readYamlLines(context.getCwd(), args));
        JsonObject proposeProps = objProps(
                prop("file", "string", "YAML file path relative to plugins/."),
                prop("path", "string", "YAML key path to change."),
                propAny("value", "New YAML value. Use JSON null when delete is true."),
                prop("delete", "boolean", "If true, delete the key instead of setting it."),
                prop("reason", "string", "Short user-facing reason for this change."));
        register(tools, tool("propose_yaml_set",
                "Propose setting or deleting a YAML config value. This does not write immediately; it returns a confirmation id.",
                proposeProps,
                new String[]{"file", "path"}),
                (context, args) -> proposeYamlSet(context.getCwd(), args, context.getSessionId(), context.getTurnId()));
        register(tools, tool("search_file_content",
                "Compatibility entry for saved calls. New searches use search_config with the same arguments.",
                textSearchProperties(), new String[]{}),
                (context, args) -> searchConfig(args));
        register(tools, tool("search_config",
                "Search and read YAML configuration. For plugin-wide questions, start with action=search, the plugin's directory, result_mode=files, and keyword or keywords. Omit file to scan every subdirectory. Files mode returns one match per YAML file. Follow next_cursor with identical scope and matching arguments before summarizing coverage. For line searches use result_mode=lines (default). action=read_lines requires file and start_line and returns masked context with next_line for pagination. action=get_value requires file and path for an exact key. Verify the exact key and current value before proposing edits.",
                configReadProperties(), new String[]{}),
                (context, args) -> inspectConfig(args));
        return Collections.unmodifiableMap(tools);
    }

    private static void register(Map<String, ToolDefinition> tools, JsonObject schema, ToolHandler handler) {
        ToolDefinition definition = new ToolDefinition(schema, handler);
        if (tools.putIfAbsent(definition.getName(), definition) != null) {
            throw new IllegalStateException("Duplicate tool: " + definition.getName());
        }
    }

    public static JsonArray toolSchemas() {
        JsonArray schemas = new JsonArray();
        for (ToolDefinition definition : TOOL_DEFINITIONS.values()) {
            if (!COMPATIBILITY_TOOLS.contains(definition.getName())) schemas.add(definition.getSchema());
        }
        return schemas;
    }

    public static List<String> toolNames() {
        List<String> names = new ArrayList<>(TOOL_DEFINITIONS.keySet());
        names.removeAll(COMPATIBILITY_TOOLS);
        return names;
    }

    public static boolean hasTool(String name) {
        return TOOL_DEFINITIONS.containsKey(name);
    }

    /** Returns a defensive copy, or null if the tool does not exist. */
    public static JsonObject toolSchema(String name) {
        ToolDefinition definition = TOOL_DEFINITIONS.get(name);
        return definition == null ? null : definition.getSchema();
    }

    public static JsonObject executeTool(String cwd, String name, JsonObject args) {
        return executeTool(new ToolContext(cwd, "", 0L), name, args);
    }

    public static JsonObject executeTool(String cwd, String name, JsonObject args, String sessionId, long turnId) {
        return executeTool(new ToolContext(cwd, sessionId, turnId), name, args);
    }

    public static JsonObject executeTool(ToolContext context, String name, JsonObject arguments) {
        ToolDefinition definition = TOOL_DEFINITIONS.get(name);
        if (definition == null) return error("未知工具: " + name, "TOOL_NOT_FOUND");
        try {
            JsonObject result = definition.execute(context == null ? ToolContext.anonymous() : context,
                    arguments == null ? new JsonObject() : arguments);
            return result == null ? error("工具返回 null", "EXECUTION_ERROR") : result;
        } catch (Exception e) {
            return executionError(e);
        }
    }

    static JsonObject executionError(Exception e) {
        if (e instanceof ConfigPaths.Violation) {
            ConfigPaths.Violation violation = (ConfigPaths.Violation) e;
            JsonObject out = error(violation.getMessage(), violation.reason.name());
            out.addProperty("category", violation.reason == ConfigPaths.Reason.SCOPE_MISMATCH ? "path_arguments" : "path_boundary");
            if (violation.reason == ConfigPaths.Reason.SCOPE_MISMATCH) {
                out.addProperty("hint", "搜索整个插件时只传 directory=CMI，省略 file；查单个文件时使用相对 plugins/ 的完整路径 file=CMI/config.yml。");
            }
            return out;
        }
        if (e instanceof java.nio.file.AccessDeniedException || e instanceof SecurityException) {
            return error("操作系统或运行环境拒绝访问，请检查文件及目录读取权限。", "ACCESS_DENIED");
        }
        if (e instanceof TextContentSearch.SearchFailure) {
            String code = ((TextContentSearch.SearchFailure) e).code;
            return error("原文搜索未完成: " + code + "；检查表达式/游标，文件变化时从头搜索。", code);
        }
        if (e instanceof SafeYamlSource.Unavailable) {
            boolean denied = "access_denied".equals(((SafeYamlSource.Unavailable) e).reason);
            JsonObject out = error(denied ? "操作系统拒绝读取文件，请检查文件及目录权限。" : "无法安全读取 YAML 原文，未返回未脱敏内容",
                    denied ? "ACCESS_DENIED" : "SOURCE_UNAVAILABLE");
            out.addProperty("reason", ((SafeYamlSource.Unavailable) e).reason);
            return out;
        }
        if (e instanceof FileNotFoundException || e instanceof java.nio.file.NoSuchFileException) {
            return error("YAML 文件不存在或资源已删除", "NOT_FOUND");
        }
        if (e instanceof IllegalArgumentException) {
            // Do not echo exception messages: parsers can include secret argument values.
            return error("参数无效或缺少必填参数", "INVALID_ARGUMENT");
        }
        java.util.logging.Logger.getLogger(PluginConfigTool.class.getName())
                .log(java.util.logging.Level.WARNING, "工具执行失败", e);
        return error("工具执行失败，请检查服务器日志或配置", "EXECUTION_ERROR");
    }

    public static String buildSystemPrompt(String cwd) {
        String where = cwd == null || cwd.trim().isEmpty() ? "plugins/" : "plugins/" + cwd;
        return "你是 ExAI 网页终端里的 Minecraft 插件 YAML 配置助手。\n"
                + "你必须通过提供的工具读取 plugins/ 下的 YAML 配置，不能猜测文件内容。\n"
                + "所有路径都相对 plugins/。当前终端目录: " + where + "\n\n"
                + "查找和读取 YAML 只用 search_config：action=search 定位原文，action=read_lines 按行读取上下文，action=get_value 按键路径精确取值。文件和键路径已知时直接用 get_value。不要新调用未在本轮工具定义中提供的历史工具名。\n"
                + "遇到模糊插件名时，必须先调用 list_plugins 列出服务器所有插件，由你根据名称/描述/data_dir 判断最相似候选；不要直接把翻译词当目录名调用 list_plugin_yaml。\n"
                + "若 list_plugins 后仍不确定，再调用 search_plugins、get_plugin_metadata 和 find_plugin_files 辅助定位。\n"
                + "在同一次原文搜索中查找 YAML 键名、内容和注释。要求列出某配置节的子项时，先定位节名，再用 action=read_lines 读完整缩进块。需要解码后的值、跨行值或验证准确键路径时，用 action=get_value。\n"
                + "原文搜索默认字面匹配且忽略大小写，可用 keywords 搜索同义词；需要正则时设置 regex=true，采用 RE2 语法，不支持环视或反向引用，不能当作完整 PCRE。原文 all 模式要求全部表达式在同一行命中。\n"
                + "用户问某插件中有哪些配置、哪些文件与某主题相关或要求排查整个插件时，必须先递归搜索已确认的插件目录。传 directory 和 result_mode=files，省略 file，使用 keywords 和 match_mode=any 一次查找具体术语及同义词。例：盘点 CMI 的命令配置，传 directory=CMI、result_mode=files、keywords=[command, alias, permission]、limit=60。即使前一轮已查看主配置，这类问题仍要做目录搜索。\n"
                + "遍历过程中保持相同搜索条件，用 next_cursor 继续到 scan_complete=true，汇总各页命中的文件后再用 read_lines 或 get_value 核实。文件名命中只有路径，需读正文验证。区分真正的配置项和语言文案等附带命中。scan_complete 只表示 scope 范围搜完；若 scope_type=file，仍未覆盖同级文件和子目录。若搜索未完成或有跳过项，回答时说明覆盖范围和原因。SEARCH_CHANGED 时从头搜索。\n"
                + "file 始终相对 plugins/，即使指定 directory=CMI，也要传 file=CMI/config.yml。SCOPE_MISMATCH 是路径参数不一致，应修正参数；OUTSIDE_PLUGINS 是根目录边界拒绝；只有 ACCESS_DENIED 或 access_denied 跳过项才表示读取权限问题。不得据此猜测主 config.yml 有特殊禁读策略。\n"
                + "片段上下文不足或配置块未结束时，使用 action=read_lines 按行继续读取，直到相关配置块完整。将 next_line 作为下次的 start_line。无法读全时明确说明。\n"
                + "中文需求可以联想到英文同义词辅助判断：佣兵=mercenary/hireling/companion/npc/soldier；远征=expedition/quest/adventure，但英文词只能用于搜索/判断，不能当作已存在目录。\n"
                + "当前目录只在用户明确说当前目录/这里/这个文件时作为主要范围；插件发现默认从 plugins 根搜索。\n"
                + "如果目标插件不明确，或写入时有多个候选文件或键，询问用户选择。列举类查询应展示多个相关位置。\n"
                + "如果用户要求“增加几个设置”但没有具体数量/路径/值，先搜索并展示候选设置，再问用户要新增哪些或改成什么值。\n"
                + "创建新 key 只允许在目标文件和父节点明确、且注释/附近结构表明支持该设置时进行。\n"
                + "当用户要求修改配置时：\n"
                + "1. 先定位准确文件和键；\n"
                + "2. 读取当前值；\n"
                + "3. 调用 propose_yaml_set 创建待确认修改；\n"
                + "4. 最终回答必须列出 file/path/旧值/新值/原因，并提示用户输入 确认 <id>。\n\n"
                + "propose_yaml_set 不会立即写入文件。只有用户确认对应 id 才会真正保存。\n"
                + "不要声称已经修改成功，除非用户已经确认对应 id。\n"
                + "不要泄露已遮罩的 secret 值。";
    }

    public static synchronized void cancelSessionPending(String sessionId) {
        PENDING.values().removeIf(change -> change.sessionId.equals(sessionId));
    }

    public static synchronized String confirmationState(String sessionId, com.exai.service.ToolConversation state) {
        cleanupExpired();
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        for (JsonElement element : state.messages) {
            JsonObject message = element.getAsJsonObject();
            if (!"tool".equals(string(message, "role"))) continue;
            try {
                JsonObject result = com.google.gson.JsonParser.parseString(string(message, "content")).getAsJsonObject();
                if (result.has("confirmation_id")) ids.add(string(result, "confirmation_id"));
            } catch (RuntimeException ignored) { }
        }
        if (ids.isEmpty()) return "没有历史确认项。";
        loadAppliedChanges();
        StringBuilder out = new StringBuilder("确认项状态（以此刻检查为准）：");
        for (String id : ids) {
            PendingChange pending = PENDING.get(id);
            String status = pending != null && sessionId.equals(pending.sessionId) ? "待确认" : "已取消、过期或重启失效";
            for (AppliedChange applied : APPLIED) {
                if (applied.id.equals(id) && applied.sessionId.equals(sessionId)) {
                    status = applied.reverted ? "已撤回" : "已确认并保存";
                    break;
                }
            }
            out.append('\n').append(id).append(": ").append(status);
        }
        return out.toString();
    }

    static synchronized JsonObject recoverPreview(ToolContext context, JsonObject args) {
        cleanupExpired();
        try {
            String file = toRel(requireYaml(context.getCwd(), reqString(args, "file"), true));
            String path = reqString(args, "path");
            boolean delete = args.has("delete") && args.get("delete").getAsBoolean();
            Object value = delete ? null : jsonToYamlValue(args.has("value") ? args.get("value") : JsonNull.INSTANCE);
            String expected = comparable(!delete, value);
            for (PendingChange pending : PENDING.values()) {
                if (pending.sessionId.equals(context.getSessionId()) && pending.fileRel.equals(file)
                        && pending.path.equals(path) && pending.newComparable.equals(expected)) {
                    JsonObject result = ok();
                    result.addProperty("confirmation_id", pending.id);
                    result.addProperty("requires_confirmation", true);
                    result.addProperty("file", file);
                    result.addProperty("path", path);
                    result.addProperty("old_value", pending.oldPreview);
                    result.addProperty("new_value", pending.newPreview);
                    result.addProperty("message", "已找回先前创建的预览，仍需用户确认");
                    return result;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    public static synchronized String confirmPending(String id) {
        return confirmationMessage(confirmPendingResult(id));
    }

    public static synchronized JsonObject confirmPendingResult(String id) {
        cleanupExpired();
        PendingChange p = PENDING.get(id);
        if (p == null) {
            return confirmationResult(error("待确认修改不存在或已过期: " + id, "NOT_FOUND"), id);
        }
        if (!WebAiSessionStore.acquireControl(p.sessionId))
            return confirmationResult(error("本会话正在执行，请等待当前请求结束", "EXECUTION_ERROR"), id);
        try {
            File f = requireYaml("", p.fileRel, true);
            YamlConfiguration conf = YamlConfiguration.loadConfiguration(f);
            String nowComparable = comparable(conf.contains(p.path), conf.get(p.path));
            if (!nowComparable.equals(p.oldComparable)) {
                return confirmationResult(error("配置在创建确认项后已被修改，已取消执行。请重新运行 ai 生成新的修改计划。", "EXECUTION_ERROR"), id);
            }
            backup(f);
            conf.set(p.path, p.delete ? null : p.value);
            conf.save(f);
            YamlContentSearch.invalidate(f);
            SafeYamlSource.invalidate(f);
            PENDING.remove(id);
            loadAppliedChanges();
            APPLIED.add(new AppliedChange(p));
            saveAppliedChanges();
            String msg = p.delete
                    ? "已删除 " + p.fileRel + " -> " + p.path
                    : "已设置 " + p.fileRel + " -> " + p.path + " = " + p.newPreview;
            if (isExaiConfig(f)) {
                Bukkit.getScheduler().runTaskAsynchronously(ExAI.getInstance(), Config::loadAll);
                msg += "\n已保存并备份 .bak；这是 ExAI 自身配置，已触发即时重载";
            } else {
                msg += "\n已保存并备份 .bak；如需生效请让该插件 reload 或重启服务器";
            }
            JsonObject result = confirmationResult(ok(), id);
            result.addProperty("applied", true);
            result.addProperty("file", p.fileRel);
            result.addProperty("path", p.path);
            result.addProperty("deleted", p.delete);
            result.addProperty("message", msg);
            try { WebAiSessionStore.recordEvent(p.sessionId, id + ": " + msg); }
            catch (RuntimeException saveError) {
                result.addProperty("memory_warning", saveError.getMessage());
                result.addProperty("message", msg + "；记忆保存失败：" + saveError.getMessage());
            }
            return result;
        } catch (Exception e) {
            JsonObject result = executionError(e);
            result.addProperty("error", "确认执行失败: " + result.get("error").getAsString());
            return confirmationResult(result, id);
        } finally {
            WebAiSessionStore.release(p.sessionId);
        }
    }

    public static synchronized String cancelPending(String id) {
        return confirmationMessage(cancelPendingResult(id));
    }

    public static synchronized JsonObject cancelPendingResult(String id) {
        cleanupExpired();
        PendingChange p = PENDING.get(id);
        if (p == null) {
            return confirmationResult(error("待确认修改不存在或已过期: " + id, "NOT_FOUND"), id);
        }
        if (!WebAiSessionStore.acquireControl(p.sessionId))
            return confirmationResult(error("本会话正在执行，请等待当前请求结束", "EXECUTION_ERROR"), id);
        try {
            PENDING.remove(id);
            WebAiSessionStore.recordEvent(p.sessionId, "已取消待确认修改: " + id);
            JsonObject result = confirmationResult(ok(), id);
            result.addProperty("cancelled", true);
            result.addProperty("message", "已取消待确认修改: " + id);
            return result;
        } finally {
            WebAiSessionStore.release(p.sessionId);
        }
    }

    private static JsonObject confirmationResult(JsonObject result, String id) {
        result.addProperty("confirmation_id", id);
        return result;
    }

    private static String confirmationMessage(JsonObject result) {
        return result.get(result.get("ok").getAsBoolean() ? "message" : "error").getAsString();
    }

    /** Reverts all confirmed changes in this session from the target turn onward. */
    public static synchronized RollbackResult rollbackFromTurn(String sessionId, long turnId) {
        loadAppliedChanges();
        List<AppliedChange> changes = new ArrayList<>();
        for (AppliedChange change : APPLIED) {
            if (!change.reverted && change.sessionId.equals(sessionId) && change.turnId >= turnId) {
                changes.add(change);
            }
        }
        if (changes.isEmpty()) {
            return new RollbackResult(true, 0, "");
        }

        Map<String, String> expected = new LinkedHashMap<>();
        try {
            for (int i = changes.size() - 1; i >= 0; i--) {
                AppliedChange change = changes.get(i);
                String key = change.fileRel + "\u0000" + change.path;
                String current = expected.get(key);
                if (current == null) {
                    File file = requireYaml("", change.fileRel, true);
                    YamlConfiguration conf = YamlConfiguration.loadConfiguration(file);
                    current = comparable(conf.contains(change.path), conf.get(change.path));
                }
                if (!change.newComparable.equals(current)) {
                    return new RollbackResult(false, 0,
                            "配置已在之后被修改，不能安全撤回: " + change.fileRel + " -> " + change.path);
                }
                expected.put(key, change.oldComparable);
            }

            Map<String, Boolean> backedUp = new LinkedHashMap<>();
            boolean reloadExai = false;
            for (int i = changes.size() - 1; i >= 0; i--) {
                AppliedChange change = changes.get(i);
                File file = requireYaml("", change.fileRel, true);
                String fileKey = file.getCanonicalPath();
                if (!backedUp.containsKey(fileKey)) {
                    backup(file);
                    backedUp.put(fileKey, true);
                }
                YamlConfiguration conf = YamlConfiguration.loadConfiguration(file);
                conf.set(change.path, change.oldExists ? jsonToYamlValue(change.oldValue) : null);
                conf.save(file);
                YamlContentSearch.invalidate(file);
                SafeYamlSource.invalidate(file);
                change.reverted = true;
                change.revertedAt = System.currentTimeMillis();
                reloadExai |= isExaiConfig(file);
            }
            saveAppliedChanges();
            if (reloadExai) {
                Bukkit.getScheduler().runTaskAsynchronously(ExAI.getInstance(), Config::loadAll);
            }
            return new RollbackResult(true, changes.size(), "");
        } catch (Exception e) {
            return new RollbackResult(false, 0, "撤回配置失败: " + e.getMessage());
        }
    }

    public static synchronized String confirmPendingAll(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return "没有可确认的修改";
        }
        StringBuilder sb = new StringBuilder();
        int ok = 0;
        for (String id : ids) {
            JsonObject result = confirmPendingResult(id);
            String r = confirmationMessage(result);
            if (result.get("ok").getAsBoolean()) {
                ok++;
            }
            sb.append("- ").append(id).append(": ").append(r).append('\n');
        }
        return "全部确认完成：" + ok + "/" + ids.size() + " 个已保存\n" + sb.toString().trim();
    }

    // ===== tool handlers =====

    private static JsonObject listPluginYaml(String cwd, JsonObject args) throws IOException {
        File dir = resolve(cwd, optString(args, "path"));
        if (!dir.isDirectory()) {
            return error("不是目录: " + toRel(dir), dir.exists() ? "INVALID_ARGUMENT" : "NOT_FOUND");
        }
        File[] files = dir.listFiles();
        JsonObject out = ok();
        out.addProperty("path", toRel(dir));
        JsonArray entries = new JsonArray();
        if (files != null) {
            Arrays.sort(files, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            });
            int count = 0;
            for (File f : files) {
                if (!f.isDirectory() && !isYamlName(f.getName())) continue;
                if (count++ >= MAX_LIST_ENTRIES) break;
                JsonObject e = new JsonObject();
                e.addProperty("name", f.getName());
                e.addProperty("path", toRel(f));
                e.addProperty("dir", f.isDirectory());
                e.addProperty("size", f.isDirectory() ? 0L : f.length());
                entries.add(e);
            }
            out.addProperty("truncated", count >= MAX_LIST_ENTRIES);
        }
        out.add("entries", entries);
        return out;
    }

    private static JsonObject listYamlKeys(String cwd, JsonObject args) throws IOException {
        File f = requireYaml(cwd, reqString(args, "file"), true);
        YamlConfiguration conf = YamlConfiguration.loadConfiguration(f);
        String path = optString(args, "path");
        ConfigurationSection sec = (path == null || path.trim().isEmpty()) ? conf : conf.getConfigurationSection(path);
        if (sec == null) {
            return error(conf.contains(path) ? "该路径是标量，请用 get_yaml_value" : "路径不存在: " + path,
                    conf.contains(path) ? "INVALID_ARGUMENT" : "NOT_FOUND");
        }
        JsonObject out = ok();
        out.addProperty("file", toRel(f));
        out.addProperty("path", path == null ? "" : path);
        JsonArray keys = new JsonArray();
        for (String k : sec.getKeys(false)) {
            String full = path == null || path.trim().isEmpty() ? k : path + "." + k;
            JsonObject item = new JsonObject();
            item.addProperty("name", k);
            item.addProperty("path", full);
            boolean section = sec.isConfigurationSection(k);
            item.addProperty("section", section);
            if (!section) {
                Object v = sec.get(k);
                item.addProperty("type", typeOf(v));
                boolean secret = isSecretPath(full);
                item.addProperty("preview", secret ? "******" : preview(v));
                if (secret) item.addProperty("masked", true);
            }
            keys.add(item);
        }
        out.add("keys", keys);
        return out;
    }

    private static JsonObject getYamlValue(String cwd, JsonObject args) throws IOException {
        return getYamlValue(cwd, reqString(args, "file"), reqString(args, "path"));
    }

    private static JsonObject getYamlValue(String cwd, String filename, String path) throws IOException {
        File f = requireYaml(cwd, filename, true);
        YamlConfiguration conf = YamlConfiguration.loadConfiguration(f);
        JsonObject out = ok();
        out.addProperty("file", toRel(f));
        out.addProperty("path", path);
        boolean exists = conf.contains(path);
        out.addProperty("exists", exists);
        if (!exists) return out;
        Object v = conf.isConfigurationSection(path) ? conf.getConfigurationSection(path).getValues(false) : conf.get(path);
        out.addProperty("type", typeOf(v));
        boolean secret = isSecretPath(path);
        if (secret) {
            out.addProperty("masked", true);
            out.addProperty("value", "******");
        } else {
            out.add("value", valueToJson(v, false, path));
        }
        return out;
    }

    private static JsonObject searchYamlKeys(String cwd, JsonObject args) throws IOException {
        return searchYaml(cwd, args, true);
    }

    private static JsonObject listPlugins(JsonObject args) throws Exception {
        boolean includeDisabled = args != null && args.has("include_disabled") && !args.get("include_disabled").isJsonNull()
                && args.get("include_disabled").getAsBoolean();
        JsonObject out = ok();
        JsonArray plugins = new JsonArray();
        for (PluginInfo info : pluginInfos()) {
            if (!includeDisabled && !info.enabled) continue;
            JsonObject p = new JsonObject();
            p.addProperty("name", info.name);
            p.addProperty("version", info.version);
            p.addProperty("installed", info.installed);
            p.addProperty("enabled", info.enabled);
            p.addProperty("loaded", info.loaded);
            p.addProperty("data_dir", info.dataDir);
            p.addProperty("description_preview", preview(firstNonEmpty(info.pluginDesc, info.description)));
            p.addProperty("commands_preview", preview(info.commands));
            plugins.add(p);
            if (plugins.size() >= 200) break;
        }
        out.add("plugins", plugins);
        out.addProperty("truncated", plugins.size() >= 200);
        return out;
    }

    private static JsonObject searchPlugins(JsonObject args) throws Exception {
        String query = reqString(args, "query");
        boolean includeDisabled = args.has("include_disabled") && !args.get("include_disabled").isJsonNull()
                && args.get("include_disabled").getAsBoolean();
        JsonObject out = ok();
        out.addProperty("query", query);
        JsonArray matches = new JsonArray();
        List<PluginInfo> infos = pluginInfos();
        for (PluginInfo info : infos) {
            if (!includeDisabled && !info.enabled) continue;
            JsonArray hits = new JsonArray();
            int score = pluginScore(info, query, hits);
            if (score <= 0) continue;
            JsonObject m = new JsonObject();
            m.addProperty("name", info.name);
            m.addProperty("version", info.version);
            m.addProperty("installed", info.installed);
            m.addProperty("enabled", info.enabled);
            m.addProperty("loaded", info.loaded);
            m.addProperty("data_dir", info.dataDir);
            m.addProperty("description_preview", preview(firstNonEmpty(info.pluginDesc, info.description)));
            m.addProperty("commands_preview", preview(info.commands));
            m.addProperty("score", score);
            m.add("hit_fields", hits);
            matches.add(m);
            if (matches.size() >= MAX_PLUGIN_RESULTS) break;
        }
        out.add("matches", matches);
        return out;
    }

    private static JsonObject getPluginMetadata(JsonObject args) throws Exception {
        String name = reqString(args, "name");
        List<PluginInfo> infos = pluginInfos();
        PluginInfo exact = null;
        for (PluginInfo i : infos) {
            if (i.name.equalsIgnoreCase(name)) { exact = i; break; }
        }
        if (exact == null) {
            JsonObject fake = new JsonObject();
            fake.addProperty("query", name);
            return searchPlugins(fake);
        }
        JsonObject out = ok();
        out.addProperty("name", exact.name);
        out.addProperty("version", exact.version);
        out.addProperty("installed", exact.installed);
        out.addProperty("enabled", exact.enabled);
        out.addProperty("loaded", exact.loaded);
        out.addProperty("description", firstNonEmpty(exact.pluginDesc, exact.description));
        out.addProperty("authors", exact.authors);
        out.addProperty("commands", exact.commands);
        out.addProperty("data_dir", exact.dataDir);
        JsonArray files = new JsonArray();
        if (exact.dataDir != null && !exact.dataDir.isEmpty()) {
            collectFileEntries(resolve("", exact.dataDir), files, true, null, 80);
        }
        out.add("likely_config_files", files);
        return out;
    }

    private static JsonObject findPluginFiles(JsonObject args) throws Exception {
        String plugin = optString(args, "plugin");
        String keyword = optString(args, "keyword");
        boolean yamlOnly = !args.has("yaml_only") || args.get("yaml_only").isJsonNull() || args.get("yaml_only").getAsBoolean();
        JsonObject out = ok();
        JsonArray files = new JsonArray();
        List<File> roots = new ArrayList<>();
        if (plugin != null && !plugin.trim().isEmpty()) {
            for (PluginInfo i : pluginInfos()) {
                if ((normMatch(i.name).contains(normMatch(plugin)) || normMatch(i.dataDir).contains(normMatch(plugin)))
                        && i.dataDir != null && !i.dataDir.trim().isEmpty()) {
                    roots.add(resolve("", i.dataDir));
                }
            }
            File root = WebServer.pluginsRoot();
            File[] dirs = root.listFiles();
            if (dirs != null) {
                for (File d : dirs) {
                    if (d.isDirectory() && normMatch(d.getName()).contains(normMatch(plugin))) roots.add(d);
                }
            }
        } else {
            roots.add(WebServer.pluginsRoot());
        }
        for (File root : roots) {
            collectFileEntries(root, files, yamlOnly, keyword, 120);
            if (files.size() >= 120) break;
        }
        out.add("files", files);
        out.addProperty("truncated", files.size() >= 120);
        return out;
    }

    private static JsonObject searchYamlValues(String cwd, JsonObject args) throws IOException {
        return searchYaml(cwd, args, false);
    }

    private static JsonObject inspectConfig(JsonObject args) throws IOException {
        switch (TextContentSearch.Request.string(args, "action", "search")) {
            case "search":
                return searchConfig(args);
            case "read_lines":
                return readYamlLines("", requiredConfigString(args, "file"), configLineNumber(args, "start_line", 0),
                        configLineNumber(args, "line_count", 50));
            case "get_value":
                return getYamlValue("", requiredConfigString(args, "file"), requiredConfigString(args, "path"));
            default:
                return error("action 必须是 search、read_lines 或 get_value");
        }
    }

    private static String requiredConfigString(JsonObject args, String name) {
        String value = TextContentSearch.Request.string(args, name, "");
        if (value.trim().isEmpty()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }

    private static int configLineNumber(JsonObject args, String name, int fallback) {
        if (!args.has(name)) return fallback;
        JsonElement value = args.get(name);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Invalid " + name);
        }
        try {
            return value.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException error) {
            throw new IllegalArgumentException("Invalid " + name, error);
        }
    }

    private static JsonObject searchConfig(JsonObject args) throws IOException {
        TextContentSearch.Request request = TextContentSearch.Request.parse(args);
        File root = WebServer.pluginsRoot();
        String directory = TextContentSearch.Request.string(args, "directory", "");
        String file = TextContentSearch.Request.string(args, "file", "");
        File scope = ConfigPaths.searchScope(root, directory, file);
        if (!file.isEmpty()) {
            if (!isYamlName(scope.getName())) throw new IllegalArgumentException("Only YAML files can be searched");
        }
        return TextContentSearch.search(root, scope, request);
    }

    private static JsonObject searchYaml(String cwd, JsonObject args, boolean keysOnly) throws IOException {
        YamlContentSearch.keywords(args);
        String file = optString(args, "file");
        String directory = optString(args, "directory");
        File root = WebServer.pluginsRoot();
        File scope = directory == null || directory.trim().isEmpty() ? root : WebServer.resolveSafe(directory);
        if (directory != null && !scope.isDirectory()) throw new FileNotFoundException("Search directory not found");
        if (file != null && !file.trim().isEmpty()) {
            File selected = resolve(cwd, file);
            if (!selected.isFile()) throw new FileNotFoundException("Search file not found");
            if (!isYamlName(selected.getName())) throw new IllegalArgumentException("Only YAML files can be searched");
            if (!selected.toPath().startsWith(scope.toPath())) throw new ConfigPaths.Violation(ConfigPaths.Reason.SCOPE_MISMATCH);
            scope = selected;
        }
        return YamlContentSearch.search(root, scope, args, keysOnly);
    }

    private static JsonObject readYamlSnippet(String cwd, JsonObject args) throws IOException {
        File f = requireYaml(cwd, reqString(args, "file"), true);
        String keyword = optString(args, "keyword");
        String path = optString(args, "path");
        int ctx = args.has("context_lines") && !args.get("context_lines").isJsonNull()
                ? Math.max(0, Math.min(10, args.get("context_lines").getAsInt())) : 6;
        String needle = keyword != null && !keyword.trim().isEmpty() ? keyword.trim().toLowerCase() : lastPathPart(path).toLowerCase();
        if (needle.isEmpty()) return error("keyword 或 path 至少提供一个");
        SafeYamlSource.Snapshot source = SafeYamlSource.load(f).snapshot;
        List<String> lines = source.lines;
        JsonArray snippets = new JsonArray();
        int chars = 0;
        for (int i = 0; i < lines.size() && snippets.size() < MAX_SNIPPETS && chars < MAX_SNIPPET_CHARS; i++) {
            if (!lines.get(i).toLowerCase().contains(needle)) continue;
            int from = Math.max(0, i - ctx), to = Math.min(lines.size() - 1, i + ctx);
            StringBuilder text = new StringBuilder();
            boolean masked = false;
            for (int n = from; n <= to; n++) {
                String line = lines.get(n);
                if (source.masked.get(n)) masked = true;
                text.append(n + 1).append(": ").append(line).append('\n');
            }
            JsonObject s = new JsonObject();
            s.addProperty("start", from + 1);
            s.addProperty("end", to + 1);
            s.addProperty("text", text.toString().trim());
            if (masked) s.addProperty("masked", true);
            snippets.add(s);
            chars += text.length();
        }
        JsonObject out = ok();
        out.addProperty("file", toRel(f));
        out.add("snippets", snippets);
        out.addProperty("truncated", chars >= MAX_SNIPPET_CHARS || snippets.size() >= MAX_SNIPPETS);
        return out;
    }

    private static JsonObject readYamlLines(String cwd, JsonObject args) throws IOException {
        String filename = reqString(args, "file");
        int start = args.get("start_line").getAsInt();
        int count = args.has("line_count") && !args.get("line_count").isJsonNull()
                ? args.get("line_count").getAsInt() : 50;
        return readYamlLines(cwd, filename, start, count);
    }

    private static JsonObject readYamlLines(String cwd, String filename, int start, int count) throws IOException {
        if (start < 1 || count < 1 || count > 100) throw new IllegalArgumentException("invalid line range");
        File file = requireYaml(cwd, filename, true);
        SafeYamlSource.Snapshot source = SafeYamlSource.load(file).snapshot;
        List<String> lines = source.lines;
        JsonArray result = new JsonArray();
        int index = Math.min(start - 1, lines.size());
        int chars = 0;
        while (index < lines.size() && result.size() < count) {
            String line = lines.get(index);
            if (chars + line.length() > MAX_SNIPPET_CHARS && result.size() > 0) break;
            JsonObject item = new JsonObject();
            if (source.masked.get(index)) item.addProperty("masked", true);
            if (line.length() > MAX_SNIPPET_CHARS) {
                line = line.substring(0, MAX_SNIPPET_CHARS) + "...";
                item.addProperty("truncated", true);
            }
            item.addProperty("line", index + 1);
            item.addProperty("text", line);
            result.add(item);
            chars += line.length();
            index++;
        }
        JsonObject out = ok();
        out.addProperty("file", toRel(file));
        out.addProperty("total_lines", lines.size());
        out.add("lines", result);
        if (index < lines.size()) out.addProperty("next_line", index + 1);
        return out;
    }

    private static synchronized JsonObject proposeYamlSet(String cwd, JsonObject args, String sessionId, long turnId) throws IOException {
        cleanupExpired();
        File f = requireYaml(cwd, reqString(args, "file"), true);
        String path = reqString(args, "path");
        if (path.trim().isEmpty()) {
            return error("path 不能为空");
        }
        boolean delete = args.has("delete") && !args.get("delete").isJsonNull() && args.get("delete").getAsBoolean();
        Object value = delete ? null : jsonToYamlValue(args.has("value") ? args.get("value") : JsonNull.INSTANCE);
        String reason = optString(args, "reason");
        YamlConfiguration conf = YamlConfiguration.loadConfiguration(f);
        boolean exists = conf.contains(path);
        Object old = exists ? (conf.isConfigurationSection(path) ? conf.getConfigurationSection(path).getValues(false) : conf.get(path)) : null;
        String id = newId();
        boolean secret = isSecretPath(path);
        PendingChange p = new PendingChange(id, toRel(f), path, value, delete,
                exists, valueToJson(old, false, path), comparable(exists, old),
                comparable(!delete, delete ? null : value), secret ? "******" : preview(old),
                secret ? "******" : preview(value), reason, sessionId, turnId);
        PENDING.put(id, p);

        JsonObject out = ok();
        out.addProperty("requires_confirmation", true);
        out.addProperty("confirmation_id", id);
        out.addProperty("file", p.fileRel);
        out.addProperty("path", p.path);
        out.addProperty("exists", exists);
        out.addProperty("old_type", typeOf(old));
        out.addProperty("new_type", typeOf(value));
        if (secret) {
            out.addProperty("masked", true);
            out.addProperty("old_value", "******");
            out.addProperty("new_value", "******");
        } else {
            out.add("old_value", valueToJson(old, false, path));
            out.add("new_value", valueToJson(value, false, path));
        }
        out.addProperty("message", "已创建待确认修改。请让用户输入 确认 " + id);
        return out;
    }

    // ===== helpers =====

    private static JsonObject tool(String name, String desc, JsonObject properties, String[] required) {
        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        params.add("properties", properties);
        JsonArray req = new JsonArray();
        for (String r : required) req.add(r);
        params.add("required", req);
        params.addProperty("additionalProperties", false);
        JsonObject fn = new JsonObject();
        fn.addProperty("name", name);
        fn.addProperty("description", desc);
        fn.add("parameters", params);
        JsonObject t = new JsonObject();
        t.addProperty("type", "function");
        t.add("function", fn);
        return t;
    }

    private static JsonObject objProps(JsonObject... props) {
        JsonObject o = new JsonObject();
        for (JsonObject p : props) {
            Iterator<Map.Entry<String, JsonElement>> it = p.entrySet().iterator();
            if (it.hasNext()) {
                Map.Entry<String, JsonElement> e = it.next();
                o.add(e.getKey(), e.getValue());
            }
        }
        return o;
    }

    private static JsonObject searchProperties(boolean values) {
        JsonObject properties = objProps(
                prop("keyword", "string", "One keyword. Supply keyword and/or keywords; 1-10 distinct nonempty terms total."),
                prop("keywords", "array", "Alternative or additional keywords, e.g. [佣兵, mercenary]."),
                prop("match_mode", "string", "any (default) for synonyms; all requires every keyword in one result's path/value/file context."),
                prop("file", "string", "Optional single YAML file relative to plugins/."),
                prop("directory", "string", "Optional plugin directory relative to plugins/, e.g. MythicMobs. Default is plugins root, not cwd."),
                prop("path", "string", "Optional YAML key/section prefix; comments are only searched without a path filter."),
                prop("file_offset", "integer", "File batch offset, default 0. Continue with next_file_offset after consuming result pages."),
                prop("file_limit", "integer", "Files to process per batch, 1-100, default 100."),
                prop("offset", "integer", "Result offset within this file batch, default 0. Continue with next_offset."),
                prop("limit", "integer", "Results per response, 1-100, default 30."),
                prop("per_file_limit", "integer", "Diversification group size per file, 1-100, default 5. Additional hits remain available on later pages."));
        JsonObject item = new JsonObject(); item.addProperty("type", "string");
        properties.getAsJsonObject("keywords").add("items", item);
        if (values) {
            JsonObject comment = prop("include_comments", "boolean", "Also search full raw YAML comments (not block scalar contents); default false. Returns line numbers and masked comment previews.");
            properties.add("include_comments", comment.get("include_comments"));
        }
        return properties;
    }

    private static JsonObject configReadProperties() {
        JsonObject properties = objProps(
                prop("action", "string", "search scans source, read_lines reads a numbered range, and get_value reads an exact YAML key. Default search."),
                prop("file", "string", "A .yml/.yaml file relative to plugins/. Required for read_lines and get_value. For search, use only to restrict to a specific file within directory. Omit for plugin-wide searches."),
                prop("start_line", "integer", "Required for read_lines. First line to read, starting at 1. Use next_line to continue."),
                prop("line_count", "integer", "For read_lines, number of lines (1-100). Default 50."),
                prop("path", "string", "Required for get_value. Exact dotted YAML key path."));
        JsonArray actions = new JsonArray();
        actions.add("search");
        actions.add("read_lines");
        actions.add("get_value");
        properties.getAsJsonObject("action").add("enum", actions);
        for (Map.Entry<String, JsonElement> property : textSearchProperties().entrySet()) {
            if (!properties.has(property.getKey())) properties.add(property.getKey(), property.getValue());
        }
        return properties;
    }

    private static JsonObject textSearchProperties() {
        JsonObject properties = objProps(
                prop("directory", "string", "Directory relative to plugins/. Recursively searches all subdirectories when file is omitted. Defaults to plugins root."),
                prop("file", "string", "Optional single .yml/.yaml file relative to plugins/; must be within directory if supplied."),
                prop("keyword", "string", "One literal term or regex, 1-1000 characters, no physical newlines."),
                prop("keywords", "array", "Additional/alternative terms or regexes; at most 10 total."),
                prop("regex", "boolean", "Default false. True enables RE2 regular expressions, not PCRE lookarounds/backreferences. Matching is line-based."),
                prop("case_sensitive", "boolean", "Default false; set true for case-sensitive matching."),
                prop("match_mode", "string", "any (default) or all. All requires every term/expression on the same physical line."),
                prop("result_mode", "string", "lines (default) returns matching content lines. files returns one result per YAML file, matching its basename or the first masked matching line."),
                prop("limit", "integer", "1-100 Results per page; default 30. Counts files in files mode and lines in lines mode."),
                prop("cursor", "string", "Opaque next_cursor from the previous page. Keep scope and matching arguments unchanged."));
        JsonObject item = new JsonObject(); item.addProperty("type", "string");
        properties.getAsJsonObject("keywords").add("items", item);
        JsonArray modes = new JsonArray(); modes.add("lines"); modes.add("files");
        properties.getAsJsonObject("result_mode").add("enum", modes);
        return properties;
    }

    private static JsonObject prop(String name, String type, String desc) {
        JsonObject spec = new JsonObject();
        spec.addProperty("type", type);
        spec.addProperty("description", desc);
        JsonObject o = new JsonObject();
        o.add(name, spec);
        return o;
    }

    private static JsonObject propAny(String name, String desc) {
        JsonObject spec = new JsonObject();
        spec.addProperty("description", desc);
        JsonObject o = new JsonObject();
        o.add(name, spec);
        return o;
    }

    private static JsonObject ok() {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        return o;
    }

    private static JsonObject error(String msg) {
        return error(msg, "INVALID_ARGUMENT");
    }

    private static JsonObject error(String msg, String code) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", msg == null ? "unknown" : msg);
        o.addProperty("error_code", code);
        o.addProperty("retryable", false);
        return o;
    }

    private static File resolve(String cwd, String arg) throws IOException {
        String c = norm(cwd);
        String rel;
        if (arg == null || arg.trim().isEmpty()) {
            rel = c;
        } else {
            String a = arg.replace('\\', '/').trim();
            boolean rootAbsolute = a.startsWith("/");
            while (a.startsWith("/")) a = a.substring(1);
            rel = rootAbsolute || c.isEmpty() || a.contains("/") ? a : c + "/" + a;
        }
        return WebServer.resolveSafe(rel);
    }

    private static File requireYaml(String cwd, String path, boolean mustExist) throws IOException {
        File f = resolve(cwd, path);
        if (mustExist) {
            java.nio.file.attribute.BasicFileAttributes attributes = Files.readAttributes(f.toPath(), java.nio.file.attribute.BasicFileAttributes.class);
            if (!attributes.isRegularFile()) throw new FileNotFoundException("YAML 文件不存在: " + path);
            if (!Files.isReadable(f.toPath())) throw new java.nio.file.AccessDeniedException(f.toString());
        }
        if (!isYamlName(f.getName())) throw new IllegalArgumentException("仅支持 .yml/.yaml 文件");
        if (f.exists() && f.length() > MAX_READ_BYTES) throw new IllegalArgumentException("文件过大(>2MB)");
        return f;
    }

    private static boolean isYamlName(String name) {
        String n = name.toLowerCase();
        return n.endsWith(".yml") || n.endsWith(".yaml");
    }

    private static String toRel(File f) throws IOException {
        return WebServer.relPath(WebServer.pluginsRoot(), f);
    }

    private static String norm(String s) {
        if (s == null) return "";
        String x = s.replace('\\', '/').trim();
        while (x.startsWith("/")) x = x.substring(1);
        while (x.endsWith("/")) x = x.substring(0, x.length() - 1);
        return x;
    }

    private static void backup(File f) throws IOException {
        if (f.exists()) {
            Files.copy(f.toPath(), new File(f.getPath() + ".bak").toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isExaiConfig(File f) throws IOException {
        File cfg = new File(ExAI.getInstance().getDataFolder(), "config.yml").getCanonicalFile();
        return f.getCanonicalFile().equals(cfg);
    }

    private static void collectFileEntries(File root, JsonArray out, boolean yamlOnly, String keyword, int max) throws IOException {
        if (root == null || !root.exists() || out.size() >= max) return;
        String kw = keyword == null ? "" : keyword.toLowerCase();
        if (root.isFile()) {
            if (yamlOnly && !isYamlName(root.getName())) return;
            String rel = toRel(root);
            if (!kw.isEmpty() && !rel.toLowerCase().contains(kw)) return;
            JsonObject e = new JsonObject();
            e.addProperty("name", root.getName());
            e.addProperty("path", rel);
            e.addProperty("dir", false);
            e.addProperty("size", root.length());
            out.add(e);
            return;
        }
        File[] files = root.listFiles();
        if (files == null) return;
        Arrays.sort(files, (a, b) -> {
            if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
            return a.getName().compareToIgnoreCase(b.getName());
        });
        for (File f : files) {
            if (out.size() >= max) return;
            if (f.isDirectory()) {
                collectFileEntries(f, out, yamlOnly, keyword, max);
            } else {
                collectFileEntries(f, out, yamlOnly, keyword, max);
            }
        }
    }

    /**
     * Discovers plugins from JAR files in plugins/, so disabled or failed-to-load plugins are visible too.
     * Runtime Bukkit state is used only to enrich the result with the loaded flag and actual data directory.
     */
    private static List<PluginInfo> pluginInfos() throws Exception {
        final Map<String, PluginDescriptionEntry> descByName = new LinkedHashMap<>();
        for (PluginDescriptionEntry e : PluginDescriptionManager.readAll()) descByName.put(e.getName(), e);
        final Map<String, Plugin> loadedByName = new LinkedHashMap<>();
        Runnable loadedScan = () -> {
            for (Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
                loadedByName.put(plugin.getName().toLowerCase(), plugin);
            }
        };
        if (Bukkit.isPrimaryThread()) loadedScan.run();
        else Bukkit.getScheduler().callSyncMethod(ExAI.getInstance(), () -> { loadedScan.run(); return null; }).get();

        final List<PluginInfo> out = new ArrayList<>();
        File root = WebServer.pluginsRoot();
        File[] jars = root.listFiles(f -> f.isFile() && f.getName().toLowerCase().endsWith(".jar"));
        if (jars == null) return out;
        Arrays.sort(jars, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File jarFile : jars) {
            try (JarFile jar = new JarFile(jarFile)) {
                JarEntry entry = jar.getJarEntry("plugin.yml");
                if (entry == null) continue;
                PluginDescriptionFile d;
                try (InputStream in = jar.getInputStream(entry)) {
                    d = new PluginDescriptionFile(in);
                }
                String name = d.getName();
                Plugin p = loadedByName.get(name.toLowerCase());
                PluginDescriptionEntry saved = descByName.remove(name);
                PluginInfo info = new PluginInfo();
                info.name = name;
                info.version = d.getVersion() == null ? "" : d.getVersion();
                info.description = d.getDescription() == null ? "" : d.getDescription();
                info.pluginDesc = saved == null ? "" : saved.getDescription();
                info.installed = true;
                info.enabled = saved == null || saved.isEnabled();
                info.loaded = p != null && p.isEnabled();
                File dataDir = p == null ? new File(root, name) : p.getDataFolder();
                info.dataDir = dataDir.isDirectory() ? safeRel(dataDir) : name;
                info.authors = d.getAuthors() == null ? "" : d.getAuthors().toString();
                info.commands = commandPreview(d.getCommands());
                out.add(info);
            } catch (Exception e) {
                ExAI.getInstance().getLogger().warning("读取插件 JAR 失败 " + jarFile.getName() + ": " + e.getMessage());
            }
        }
        return out;
    }

    private static int pluginScore(PluginInfo i, String query, JsonArray hits) {
        int score = 0;
        String q = normMatch(query.replace("插件", ""));
        List<String> qs = new ArrayList<>(); qs.add(q);
        if (query.contains("远征")) { qs.add("expedition"); qs.add("quest"); qs.add("adventure"); }
        if (query.contains("佣兵")) { qs.add("mercenary"); qs.add("hireling"); qs.add("companion"); qs.add("npc"); qs.add("soldier"); }
        for (String x : qs) {
            if (x.isEmpty()) continue;
            score += hit(i.name, "name", x, hits, 10);
            score += hit(i.dataDir, "data_dir", x, hits, 8);
            score += hit(i.pluginDesc, "plugin_desc", x, hits, 7);
            score += hit(i.description, "description", x, hits, 5);
            score += hit(i.commands, "commands", x, hits, 4);
        }
        return score;
    }

    private static int hit(String text, String field, String q, JsonArray hits, int score) {
        if (text != null && normMatch(text).contains(q)) { hits.add(field); return score; }
        return 0;
    }

    private static String normMatch(String s) {
        return s == null ? "" : s.toLowerCase().replace(" ", "").replace("_", "").replace("-", "");
    }

    private static String firstNonEmpty(String a, String b) {
        return a != null && !a.trim().isEmpty() ? a : (b == null ? "" : b);
    }

    private static String safeRel(File f) {
        try { return toRel(f); } catch (Exception e) { return f == null ? "" : f.getName(); }
    }

    private static String commandPreview(Map<String, Map<String, Object>> commands) {
        if (commands == null || commands.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(); int n = 0;
        for (Map.Entry<String, Map<String, Object>> e : commands.entrySet()) {
            if (n++ >= 12) { sb.append("..."); break; }
            sb.append('/').append(e.getKey());
            Object d = e.getValue() == null ? null : e.getValue().get("description");
            if (d != null) sb.append('(').append(d).append(')');
            sb.append(' ');
        }
        return sb.toString().trim();
    }

    private static String lastPathPart(String path) {
        if (path == null) return "";
        String p = path.trim();
        int dot = p.lastIndexOf('.');
        return dot >= 0 ? p.substring(dot + 1) : p;
    }

    static String redactSecretLine(String line) {
        String t = line.trim();
        int colon = t.indexOf(':');
        if (colon <= 0) return line;
        String key = t.substring(0, colon).trim();
        if (!isSecretPath(key)) return line;
        int prefixLen = line.indexOf(key) + key.length();
        return line.substring(0, prefixLen) + ": ******";
    }

    private static String reqString(JsonObject obj, String key) {
        String s = optString(obj, key);
        if (s == null || s.trim().isEmpty()) throw new IllegalArgumentException("缺少参数: " + key);
        return s;
    }

    private static String optString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return null;
        JsonElement value = obj.get(key);
        if (!value.isJsonPrimitive()) throw new IllegalArgumentException("参数必须是标量: " + key);
        return value.getAsString();
    }

    private static Object jsonToYamlValue(JsonElement e) {
        if (e == null || e.isJsonNull()) return null;
        if (e.isJsonPrimitive()) {
            JsonPrimitive p = e.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isString()) return p.getAsString();
            if (p.isNumber()) return numberFromString(p.getAsString());
            return p.getAsString();
        }
        if (e.isJsonArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonElement child : e.getAsJsonArray()) list.add(jsonToYamlValue(child));
            return list;
        }
        if (e.isJsonObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> entry : e.getAsJsonObject().entrySet()) {
                map.put(entry.getKey(), jsonToYamlValue(entry.getValue()));
            }
            return map;
        }
        return String.valueOf(e);
    }

    private static Object numberFromString(String s) {
        if (s != null && s.matches("-?\\d+")) {
            try {
                long l = Long.parseLong(s);
                return (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) ? (int) l : l;
            } catch (NumberFormatException ignored) {}
        }
        try {
            return Double.parseDouble(s);
        } catch (Exception ignored) {
            return s;
        }
    }

    static boolean isSecretPath(String path) {
        if (path == null) return false;
        String[] parts = path.split("\\.");
        for (String part : parts) {
            String normalized = part.toLowerCase(java.util.Locale.ROOT).replace("_", "").replace("-", "");
            if (normalized.contains("password") || normalized.contains("passwd") || normalized.equals("pwd") || normalized.contains("secret")
                    || normalized.contains("token") || normalized.contains("apikey") || normalized.contains("credential")) return true;
        }
        return false;
    }

    static JsonElement valueToJson(Object v, boolean maskSecret, String path) {
        if (maskSecret || isSecretPath(path)) return new JsonPrimitive("******");
        if (v == null) return JsonNull.INSTANCE;
        if (v instanceof Boolean) return new JsonPrimitive((Boolean) v);
        if (v instanceof Number) return new JsonPrimitive((Number) v);
        if (v instanceof String) return new JsonPrimitive((String) v);
        if (v instanceof ConfigurationSection) return valueToJson(((ConfigurationSection) v).getValues(false), false, path);
        if (v instanceof Map) {
            JsonObject o = new JsonObject();
            @SuppressWarnings("unchecked") Map<Object, Object> m = (Map<Object, Object>) v;
            for (Map.Entry<Object, Object> e : m.entrySet()) {
                String child = path == null || path.isEmpty() ? String.valueOf(e.getKey()) : path + "." + e.getKey();
                o.add(String.valueOf(e.getKey()), valueToJson(e.getValue(), false, child));
            }
            return o;
        }
        if (v instanceof Iterable) {
            JsonArray arr = new JsonArray();
            for (Object x : (Iterable<?>) v) arr.add(valueToJson(x, false, path));
            return arr;
        }
        return new JsonPrimitive(String.valueOf(v));
    }

    private static String preview(Object v) {
        String s = String.valueOf(v);
        s = s.replace('\n', ' ');
        return s.length() > 80 ? s.substring(0, 77) + "..." : s;
    }

    private static String typeOf(Object v) {
        return v == null ? "null" : v.getClass().getSimpleName();
    }

    private static String comparable(boolean exists, Object v) {
        return exists + ":" + valueToJson(v, false, "").toString();
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private static synchronized void cleanupExpired() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, PendingChange>> it = PENDING.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().createdAt > PENDING_TTL_MS) {
                it.remove();
            }
        }
    }

    private static void loadAppliedChanges() {
        if (appliedLoaded) return;
        appliedLoaded = true;
        File file = appliedStoreFile();
        if (!file.isFile()) return;
        try (Reader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            JsonElement root = new com.google.gson.JsonParser().parse(reader);
            if (root == null || !root.isJsonArray()) return;
            for (JsonElement element : root.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                AppliedChange change = AppliedChange.fromJson(element.getAsJsonObject());
                if (change != null) APPLIED.add(change);
            }
        } catch (Exception e) {
            ExAI.getInstance().getLogger().warning("读取 CLI 修改记录失败: " + e.getMessage());
        }
    }

    private static void saveAppliedChanges() {
        JsonArray out = new JsonArray();
        for (AppliedChange change : APPLIED) out.add(change.toJson());
        try {
            File file = appliedStoreFile();
            File parent = file.getParentFile();
            if (parent != null) Files.createDirectories(parent.toPath());
            Files.write(file.toPath(), GSON.toJson(out).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            ExAI.getInstance().getLogger().warning("保存 CLI 修改记录失败: " + e.getMessage());
        }
    }

    private static File appliedStoreFile() {
        return new File(ExAI.getInstance().getDataFolder(), APPLIED_STORE_FILE);
    }

    private static final class PluginInfo {
        String name = "";
        String version = "";
        String description = "";
        String pluginDesc = "";
        String dataDir = "";
        String authors = "";
        String commands = "";
        boolean installed;
        boolean enabled = true;
        boolean loaded;
    }

    private static final class PendingChange {
        final String id;
        final String fileRel;
        final String path;
        final Object value;
        final boolean delete;
        final boolean oldExists;
        final JsonElement oldValue;
        final String oldComparable;
        final String newComparable;
        final String oldPreview;
        final String newPreview;
        final String reason;
        final String sessionId;
        final long turnId;
        final long createdAt = System.currentTimeMillis();

        PendingChange(String id, String fileRel, String path, Object value, boolean delete,
                      boolean oldExists, JsonElement oldValue, String oldComparable, String newComparable,
                      String oldPreview, String newPreview, String reason, String sessionId, long turnId) {
            this.id = id;
            this.fileRel = fileRel;
            this.path = path;
            this.value = value;
            this.delete = delete;
            this.oldExists = oldExists;
            this.oldValue = oldValue;
            this.oldComparable = oldComparable;
            this.newComparable = newComparable;
            this.oldPreview = oldPreview;
            this.newPreview = newPreview;
            this.reason = reason;
            this.sessionId = sessionId == null ? "" : sessionId;
            this.turnId = turnId;
        }
    }

    private static final class AppliedChange {
        final String id;
        final String sessionId;
        final long turnId;
        final String fileRel;
        final String path;
        final boolean oldExists;
        final JsonElement oldValue;
        final String oldComparable;
        final String newComparable;
        final long appliedAt;
        boolean reverted;
        long revertedAt;

        AppliedChange(PendingChange pending) {
            this.id = pending.id;
            this.sessionId = pending.sessionId;
            this.turnId = pending.turnId;
            this.fileRel = pending.fileRel;
            this.path = pending.path;
            this.oldExists = pending.oldExists;
            this.oldValue = pending.oldValue;
            this.oldComparable = pending.oldComparable;
            this.newComparable = pending.newComparable;
            this.appliedAt = System.currentTimeMillis();
        }

        private AppliedChange(JsonObject data) {
            this.id = string(data, "id");
            this.sessionId = string(data, "sessionId");
            this.turnId = longValue(data, "turnId");
            this.fileRel = string(data, "fileRel");
            this.path = string(data, "path");
            this.oldExists = boolValue(data, "oldExists");
            JsonElement old = data.get("oldValue");
            this.oldValue = old == null ? JsonNull.INSTANCE : old;
            this.oldComparable = string(data, "oldComparable");
            this.newComparable = string(data, "newComparable");
            this.appliedAt = longValue(data, "appliedAt");
            this.reverted = boolValue(data, "reverted");
            this.revertedAt = longValue(data, "revertedAt");
        }

        static AppliedChange fromJson(JsonObject data) {
            AppliedChange change = new AppliedChange(data);
            return change.id.isEmpty() || change.fileRel.isEmpty() || change.path.isEmpty() ? null : change;
        }

        JsonObject toJson() {
            JsonObject data = new JsonObject();
            data.addProperty("id", id);
            data.addProperty("sessionId", sessionId);
            data.addProperty("turnId", turnId);
            data.addProperty("fileRel", fileRel);
            data.addProperty("path", path);
            data.addProperty("oldExists", oldExists);
            data.add("oldValue", oldValue);
            data.addProperty("oldComparable", oldComparable);
            data.addProperty("newComparable", newComparable);
            data.addProperty("appliedAt", appliedAt);
            data.addProperty("reverted", reverted);
            data.addProperty("revertedAt", revertedAt);
            return data;
        }
    }

    public static final class RollbackResult {
        private final boolean ok;
        private final int revertedChanges;
        private final String error;

        RollbackResult(boolean ok, int revertedChanges, String error) {
            this.ok = ok;
            this.revertedChanges = revertedChanges;
            this.error = error;
        }

        public boolean isOk() { return ok; }
        public int getRevertedChanges() { return revertedChanges; }
        public String getError() { return error; }
    }

    private static boolean boolValue(JsonObject data, String key) {
        try {
            JsonElement value = data.get(key);
            return value != null && !value.isJsonNull() && value.getAsBoolean();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String string(JsonObject data, String key) {
        JsonElement value = data.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static long longValue(JsonObject data, String key) {
        try {
            JsonElement value = data.get(key);
            return value == null || value.isJsonNull() ? 0L : value.getAsLong();
        } catch (Exception ignored) {
            return 0L;
        }
    }
}
