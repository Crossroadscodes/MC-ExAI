package com.exai.web;

import com.exai.i18n.Lang;

import com.exai.ExAI;
import com.exai.config.Config;
import com.exai.web.tool.ToolContext;
import com.exai.web.tool.ToolDefinition;
import com.exai.web.tool.ToolHandler;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 给 Web CLI 的大模型 function calling 使用的配置工具。
 *
 * <p>所有路径都限制在 {@code plugins/} 下；读取和修改仅面向 .yml/.yaml。写工具只创建待确认修改，
 * 用户确认待确认 ID 后才真正落盘，写前备份 .bak；修改 ExAI 自身 config.yml 后触发热重载。
 */
public final class PluginConfigTool {

    static final int SEARCH_CONTEXT_RADIUS = 3;
    private static final int DEFAULT_LINE_COUNT = SEARCH_CONTEXT_RADIUS * 2 + 1;
    private static final long MAX_READ_BYTES = 2_000_000L;
    private static final int MAX_SNIPPET_CHARS = 8000;
    private static final long PENDING_TTL_MS = 10L * 60L * 1000L;
    private static final Map<String, PendingChange> PENDING = new LinkedHashMap<>();
    private static final String APPLIED_STORE_FILE = "web-cli-changes.json";
    private static final Gson GSON = new Gson();
    private static final List<AppliedChange> APPLIED = new ArrayList<>();
    private static boolean appliedLoaded;

    private static final Map<String, ToolDefinition> TOOL_DEFINITIONS = buildToolDefinitions();

    private PluginConfigTool() {}

    private static Map<String, ToolDefinition> buildToolDefinitions() {
        Map<String, ToolDefinition> tools = new LinkedHashMap<>();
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
        register(tools, tool("search_config",
                "Find, search and read YAML configuration. Use action=list_files to find YAML paths recursively without reading contents. "
                        + "Path filters keyword and keywords are optional. For content discovery with no confirmed scope, use action=search, "
                        + "result_mode=files, and omit directory and file to recursively search all of plugins/. "
                        + "For an identified plugin, set directory to its confirmed data directory and omit file to search all its subdirectories. "
                        + "Use limit=" + TextContentSearch.DEFAULT_RESULT_LIMIT + " for normal searches. Files mode returns the first matching "
                        + "content line per YAML file and stops at limit matched files. "
                        + "When pause_reason=result_limit, use next_cursor with the same scope and matching arguments only if you need more matches. "
                        + "For line searches use result_mode=lines (default). "
                        + "action=read_lines requires file and start_line and returns masked context with next_line for pagination. "
                        + "action=get_value requires file and path for an exact key. Verify the exact key and current value before proposing edits.",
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
            schemas.add(definition.getSchema());
        }
        return schemas;
    }

    public static List<String> toolNames() {
        return new ArrayList<>(TOOL_DEFINITIONS.keySet());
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
        if (definition == null) return error(Lang.text("未知工具: ", "Unknown tool: ") + name, "TOOL_NOT_FOUND");
        try {
            JsonObject result = definition.execute(context == null ? ToolContext.anonymous() : context,
                    arguments == null ? new JsonObject() : arguments);
            return result == null ? error(Lang.text("工具返回 null", "Tool returned null"), "EXECUTION_ERROR") : result;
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
                out.addProperty("hint", Lang.text("搜索整个插件时只传 directory=CMI，省略 file；查单个文件时使用相对 plugins/ 的完整路径 file=CMI/config.yml。", "For a plugin, set directory=CMI and omit file. For one file use the full path relative to plugins/, e.g. file=CMI/config.yml."));
            }
            return out;
        }
        if (e instanceof java.nio.file.AccessDeniedException || e instanceof SecurityException) {
            return error(Lang.text("操作系统或运行环境拒绝访问，请检查文件及目录读取权限。", "Access denied by the operating system or runtime. Check read permissions."), "ACCESS_DENIED");
        }
        if (e instanceof TextContentSearch.SearchFailure) {
            String code = ((TextContentSearch.SearchFailure) e).code;
            return error(Lang.text("原文搜索未完成: ", "Search incomplete: ") + code + Lang.text("；检查表达式/游标，文件变化时从头搜索。", ". Check the expression and cursor. Restart the search if the file changed."), code);
        }
        if (e instanceof SafeYamlSource.Unavailable) {
            boolean denied = "access_denied".equals(((SafeYamlSource.Unavailable) e).reason);
            JsonObject out = error(denied ? Lang.text("操作系统拒绝读取文件，请检查文件及目录权限。", "Read access denied. Check file and directory permissions.") : Lang.text("无法安全读取 YAML 原文，未返回未脱敏内容", "Unable to read YAML safely. No unmasked content was returned."),
                    denied ? "ACCESS_DENIED" : "SOURCE_UNAVAILABLE");
            out.addProperty("reason", ((SafeYamlSource.Unavailable) e).reason);
            return out;
        }
        if (e instanceof FileNotFoundException || e instanceof java.nio.file.NoSuchFileException) {
            return error(Lang.text("YAML 文件不存在或资源已删除", "YAML file missing or resource deleted"), "NOT_FOUND");
        }
        if (e instanceof ToolArgumentException) {
            ToolArgumentException argumentError = (ToolArgumentException) e;
            JsonObject out = error(argumentError.getMessage(), "INVALID_ARGUMENT");
            out.addProperty("argument", argumentError.argument);
            if (argumentError.actualCount != null) {
                out.addProperty("actual_count", argumentError.actualCount);
                out.addProperty("max_count", argumentError.maxCount);
            }
            return out;
        }
        if (e instanceof IllegalArgumentException) {
            // Do not echo exception messages: parsers can include secret argument values.
            return error(Lang.text("参数无效或缺少必填参数", "Invalid or missing required arguments"), "INVALID_ARGUMENT");
        }
        java.util.logging.Logger.getLogger(PluginConfigTool.class.getName())
                .log(java.util.logging.Level.WARNING, Lang.text("工具执行失败", "Tool execution failed"), e);
        return error(Lang.text("工具执行失败，请检查服务器日志或配置", "Tool execution failed. Check server logs and settings."), "EXECUTION_ERROR");
    }

    public static String buildSystemPrompt(String cwd) {
        String where = cwd == null || cwd.trim().isEmpty() ? "plugins/" : "plugins/" + cwd;
        if (Lang.isEnglish()) {
            return "You are ExAI's Minecraft YAML configuration assistant. Respond in English. "
                    + "Use tools to verify all file contents. Paths are relative to plugins/. Current directory: " + where + "\n"
                    + "Use only currently advertised tools. For YAML reads use search_config. When file and key are known, use action=get_value directly. "
                    + "Otherwise use action=list_files to identify paths, filtering with keywords if useful. Paths cannot prove installation, activation or plugin counts. "
                    + "Only prioritize the working directory when the user explicitly refers to it. Never guess directories or require a plugin name.\n"
                    + "If the scope is unknown, recursively search from plugins/ with action=search, result_mode=files, match_mode=any, limit="
                    + TextContentSearch.DEFAULT_RESULT_LIMIT + ", omitting directory and file. Use terms and synonyms from the request. "
                    + "For a plugin-wide question always search its confirmed directory recursively, even after inspecting its main configuration. "
                    + "Set directory and omit file. For a single file always use the full relative path, e.g. file=CMI/config.yml even with directory=CMI. "
                    + "Correct SCOPE_MISMATCH. Respect OUTSIDE_PLUGINS. Only ACCESS_DENIED or access_denied indicates permission failure.\n"
                    + "Search includes keys, values and comments. Distinguish configuration from messages. Literal case-insensitive matching is default. "
                    + "regex=true uses RE2 without lookaround or backreferences. all requires matches on the same line. "
                    + "Files mode returns the first hit per file. Byte pagination is automatic. At pause_reason=result_limit use next_cursor with unchanged scope "
                    + "and terms until scan_complete=true if evidence is insufficient or an exhaustive list was requested. Restart on SEARCH_CHANGED. "
                    + "Disclose incomplete coverage and skipped files. Cite only verified results.\n"
                    + "Follow relevant hits immediately with action=read_lines covering three lines on each side (start_line >= 1) or get_value to verify exact values. "
                    + "Use next_line as start_line to finish indented blocks. Do not ask permission for reads. "
                    + "For ambiguous edits, inspect options before asking which target or value to use. Create keys only under a verified parent when nearby structure or comments support them. "
                    + "For edits verify file, path and current value, then call propose_yaml_set. Report file, path, old and new values, reason and /confirm <id>. "
                    + "A preview does not write anything. Never claim a change was saved before confirmation. Never reveal masked secrets.";
        }
        return "你是 ExAI 网页终端里的 Minecraft 插件 YAML 配置助手。\n"
                + "你必须通过提供的工具读取 plugins/ 下的 YAML 配置，不能猜测文件内容。\n"
                + "所有路径都相对 plugins/。当前终端目录: " + where + "\n\n"
                + "查找和读取 YAML 只用 search_config：action=list_files 查文件路径，action=search 定位原文，action=read_lines 按行读取上下文，action=get_value 按键路径精确取值。文件和键路径已知时直接用 get_value。不要新调用未在本轮工具定义中提供的历史工具名。\n"
                + "需要定位插件目录或配置文件时，先用 action=list_files。directory 已确认就传入该目录，范围未知就省略 directory。"
                + "可以把用户提到的插件名、文件名和功能词作为 keywords 筛选路径，例如搜 [items, 道具]。文件清单只说明路径存在。"
                + "根据用户意图选择已确认相关的目录，并用 action=search 搜正文。文件名不足以确认范围时，必须用 search_config 从 plugins/ 根目录递归搜索，"
                + "传 action=search、result_mode=files、match_mode=any、limit=" + TextContentSearch.DEFAULT_RESULT_LIMIT
                + "，省略 directory 和 file。根据问题里的配置名、功能和中英文同义词填写 keywords。禁止先猜插件名、用猜测的目录缩小范围或要求用户提供插件名。\n"
                + "用户给出的名字未解析到目录时，按上述默认命中上限从 plugins/ 根目录递归搜索。\n"
                + "YAML 路径只能用于确认配置位置，无法据此确认插件是否已安装、是否启用或统计插件总数。仅引用实际执行过的工具及其结果。\n"
                + "在同一次原文搜索中查找 YAML 键名、内容和注释。要求列出某配置节的子项时，先定位节名，再用 action=read_lines 读完整缩进块。需要解码后的值、跨行值或验证准确键路径时，用 action=get_value。\n"
                + "原文搜索默认字面匹配且忽略大小写，可用 keywords 搜索同义词；需要正则时设置 regex=true，采用 RE2 语法，不支持环视或反向引用，不能当作完整 PCRE。原文 all 模式要求全部表达式在同一行命中。\n"
                + "用户问某插件中有哪些配置、哪些文件与某主题相关或要求排查整个插件时，必须先递归搜索已确认的插件目录。传 directory 和 result_mode=files，省略 file，使用 keywords 和 match_mode=any 一次查找具体术语及同义词。"
                + "例如盘点 CMI 的命令配置时，传 directory=CMI、result_mode=files、keywords=[command, alias, permission]、limit="
                + TextContentSearch.DEFAULT_RESULT_LIMIT + "。即使前一轮已查看主配置，这类问题仍要做目录搜索。\n"
                + "网页工具执行器遇到字节分页会自动推进，直到达到命中上限或扫描完当前范围。files 模式按命中文件计数，每个文件返回首条命中。"
                + "pause_reason=result_limit 时先判断现有结果是否足以回答；仅在缺少依据或用户要完整清单时，保持范围和关键词一致，用 next_cursor 继续到 scan_complete=true。"
                + "区分配置项和语言文案等附带命中。若搜索未完成或有跳过项，回答时说明覆盖范围和原因。SEARCH_CHANGED 时从头搜索。\n"
                + "file 始终相对 plugins/，即使指定 directory=CMI，也要传 file=CMI/config.yml。SCOPE_MISMATCH 是路径参数不一致，应修正参数；OUTSIDE_PLUGINS 是根目录边界拒绝；只有 ACCESS_DENIED 或 access_denied 跳过项才表示读取权限问题。不得据此猜测主 config.yml 有特殊禁读策略。\n"
                + "搜索命中后在同一轮继续读取与问题有关的配置。用 action=read_lines 读取命中行及上下各 3 行（起始行最小为 1），或用 action=get_value 核实准确键值。读取是只读操作，直接执行，无需询问用户是否继续。片段上下文不足或配置块未结束时，将 next_line 作为下次的 start_line 继续读取。无法读全时明确说明。\n"
                + "中文需求可以联想到英文同义词辅助判断：佣兵=mercenary/hireling/companion/npc/soldier；远征=expedition/quest/adventure，但英文词只能用于搜索/判断，不能当作已存在目录。\n"
                + "只有用户明确说当前目录/这里/这个文件时，才把当前终端目录作为主要搜索范围。\n"
                + "列举类查询应展示实际搜索确认的相关位置。写入时如果搜索并核实后仍有多个可能的目标文件或键，再询问用户选择。\n"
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
        if (ids.isEmpty()) return Lang.text("没有历史确认项。", "No previous confirmation requests.");
        loadAppliedChanges();
        StringBuilder out = new StringBuilder(Lang.text("确认项状态（以此刻检查为准）：", "Current confirmation status:"));
        for (String id : ids) {
            PendingChange pending = PENDING.get(id);
            String status = pending != null && sessionId.equals(pending.sessionId) ? Lang.text("待确认", "Pending confirmation") : Lang.text("已取消、过期或重启失效", "Cancelled, expired or invalidated on restart");
            for (AppliedChange applied : APPLIED) {
                if (applied.id.equals(id) && applied.sessionId.equals(sessionId)) {
                    status = applied.reverted ? Lang.text("已撤回", "Reverted") : Lang.text("已确认并保存", "Confirmed and saved");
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
                    result.addProperty("message", Lang.text("已找回先前创建的预览，仍需用户确认", "Recovered a previous preview. User confirmation is still required."));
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
            return confirmationResult(error(Lang.text("待确认修改不存在或已过期: ", "Missing or expired change: ") + id, "NOT_FOUND"), id);
        }
        if (!WebAiSessionStore.acquireControl(p.sessionId))
            return confirmationResult(error(Lang.text("本会话正在执行，请等待当前请求结束", "Session busy. Wait for the current request to finish."), "EXECUTION_ERROR"), id);
        try {
            File f = requireYaml("", p.fileRel, true);
            YamlConfiguration conf = YamlConfiguration.loadConfiguration(f);
            String nowComparable = comparable(conf.contains(p.path), conf.get(p.path));
            if (!nowComparable.equals(p.oldComparable)) {
                return confirmationResult(error(Lang.text("配置在创建确认项后已被修改，已取消执行。请重新运行 ai 生成新的修改计划。", "The file changed after preview. No changes were applied. Generate a fresh preview."), "EXECUTION_ERROR"), id);
            }
            backup(f);
            conf.set(p.path, p.delete ? null : p.value);
            conf.save(f);
            SafeYamlSource.invalidate(f);
            PENDING.remove(id);
            loadAppliedChanges();
            APPLIED.add(new AppliedChange(p));
            saveAppliedChanges();
            String msg = p.delete
                    ? Lang.text("已删除 ", "Deleted ") + p.fileRel + " -> " + p.path
                    : Lang.text("已设置 ", "Set ") + p.fileRel + " -> " + p.path + " = " + p.newPreview;
            if (isExaiConfig(f)) {
                Bukkit.getScheduler().runTaskAsynchronously(ExAI.getInstance(), Config::loadAll);
                msg += Lang.text("\n已保存并备份 .bak；这是 ExAI 自身配置，已触发即时重载", "\nSaved with a .bak backup. ExAI configuration reload requested.");
            } else {
                msg += Lang.text("\n已保存并备份 .bak；如需生效请让该插件 reload 或重启服务器", "\nSaved with a .bak backup. Reload the plugin or restart the server if needed.");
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
                result.addProperty("message", msg + Lang.text("；记忆保存失败：", ". Failed to save conversation: ") + saveError.getMessage());
            }
            return result;
        } catch (Exception e) {
            JsonObject result = executionError(e);
            result.addProperty("error", Lang.text("确认执行失败: ", "Confirmation failed: ") + result.get("error").getAsString());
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
            return confirmationResult(error(Lang.text("待确认修改不存在或已过期: ", "Missing or expired change: ") + id, "NOT_FOUND"), id);
        }
        if (!WebAiSessionStore.acquireControl(p.sessionId))
            return confirmationResult(error(Lang.text("本会话正在执行，请等待当前请求结束", "Session busy. Wait for the current request to finish."), "EXECUTION_ERROR"), id);
        try {
            PENDING.remove(id);
            WebAiSessionStore.recordEvent(p.sessionId, Lang.text("已取消待确认修改: ", "Cancelled pending change: ") + id);
            JsonObject result = confirmationResult(ok(), id);
            result.addProperty("cancelled", true);
            result.addProperty("message", Lang.text("已取消待确认修改: ", "Cancelled pending change: ") + id);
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
                            Lang.text("配置已在之后被修改，不能安全撤回: ", "Cannot safely rewind a setting changed later: ") + change.fileRel + " -> " + change.path);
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
            return new RollbackResult(false, 0, Lang.text("撤回配置失败: ", "Revert failed: ") + e.getMessage());
        }
    }

    public static synchronized String confirmPendingAll(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Lang.text("没有可确认的修改", "No pending changes");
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
        return Lang.text("全部确认完成：", "Confirmation complete. ") + ok + "/" + ids.size() + Lang.text(" 个已保存\n", " saved\n") + sb.toString().trim();
    }

    // ===== tool handlers =====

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

    private static JsonObject inspectConfig(JsonObject args) throws IOException {
        switch (TextContentSearch.Request.string(args, "action", "search")) {
            case "list_files":
                return listYamlFiles(args);
            case "search":
                return searchConfig(args);
            case "read_lines":
                return readYamlLines("", requiredConfigString(args, "file"), TextContentSearch.Request.integer(args, "start_line", 0),
                        TextContentSearch.Request.integer(args, "line_count", DEFAULT_LINE_COUNT));
            case "get_value":
                return getYamlValue("", requiredConfigString(args, "file"), requiredConfigString(args, "path"));
            default:
                throw new ToolArgumentException("action", Lang.text("action 必须是 list_files、search、read_lines 或 get_value。", "action must be list_files, search, read_lines or get_value."));
        }
    }

    private static JsonObject listYamlFiles(JsonObject args) throws IOException {
        TextContentSearch.Request request = TextContentSearch.Request.parseListing(args);
        String directory = TextContentSearch.Request.string(args, "directory", "");
        if (!TextContentSearch.Request.string(args, "file", "").isEmpty()) {
            throw new ToolArgumentException("file", Lang.text("list_files 通过 directory 指定范围，请省略 file。", "Use directory for list_files and omit file."));
        }
        File root = WebServer.pluginsRoot();
        File scope = ConfigPaths.searchScope(root, directory, "");
        return TextContentSearch.listFiles(root, scope, request);
    }

    private static String requiredConfigString(JsonObject args, String name) {
        String value = TextContentSearch.Request.string(args, name, "");
        if (value.trim().isEmpty()) throw new ToolArgumentException(name, name + Lang.text(" 是必填参数，必须是非空字符串。", " is required and must be a nonempty string."));
        return value;
    }

    private static JsonObject searchConfig(JsonObject args) throws IOException {
        TextContentSearch.Request request = TextContentSearch.Request.parse(args);
        String directory = TextContentSearch.Request.string(args, "directory", "");
        String file = TextContentSearch.Request.string(args, "file", "");
        File root = WebServer.pluginsRoot();
        File scope = ConfigPaths.searchScope(root, directory, file);
        if (!file.isEmpty() && !isYamlName(scope.getName())) {
            throw new ToolArgumentException("file", Lang.text("file 必须指向 .yml 或 .yaml 文件。", "file must identify a .yml or .yaml file."));
        }
        return TextContentSearch.searchForAdmin(root, scope, request, Config.webAiRipgrepExecutable);
    }

    private static JsonObject readYamlLines(String cwd, String filename, int start, int count) throws IOException {
        if (start < 1) throw new ToolArgumentException("start_line", Lang.text("start_line 是必填参数，必须是大于或等于 1 的行号。", "start_line is required and must be an integer of at least 1."));
        if (count < 1 || count > 100) throw new ToolArgumentException("line_count", Lang.text("line_count 必须在 1 到 100 之间。", "line_count must be between 1 and 100."));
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
            return error(Lang.text("path 不能为空", "path cannot be empty"));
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
        out.addProperty("message", Lang.text("已创建待确认修改。请让用户输入 确认 ", "Preview created. Ask the user to enter /confirm ") + id);
        return out;
    }

    // ===== helpers =====

    static JsonObject tool(String name, String desc, JsonObject properties, String[] required) {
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

    private static JsonObject configReadProperties() {
        JsonObject properties = objProps(
                prop("action", "string", "list_files finds YAML paths, search scans source, read_lines reads a numbered range, and get_value reads an exact YAML key. Default search."),
                prop("file", "string", "A .yml/.yaml file relative to plugins/. Required for read_lines and get_value. For search, use only to restrict to a specific file within directory. Omit for plugin-wide searches."),
                prop("start_line", "integer", "Required for read_lines. First line to read, starting at 1. Use next_line to continue."),
                prop("line_count", "integer", "For read_lines, number of lines (1-100). Default " + DEFAULT_LINE_COUNT + "."),
                prop("path", "string", "Required for get_value. Exact dotted YAML key path."));
        JsonArray actions = new JsonArray();
        actions.add("list_files");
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
                prop("directory", "string", "Directory relative to plugins/. Omit directory and file for a recursive search from plugins/. Set directory only when the search scope has been identified."),
                prop("file", "string", "Optional single .yml/.yaml file relative to plugins/; must be within directory if supplied."),
                prop("keyword", "string", "One literal term or regex, 1-1000 characters, no physical newlines. Matches paths in list_files and content in search."),
                prop("keywords", "array", "Additional/alternative terms or regexes; at most 10 total. Optional for list_files."),
                prop("regex", "boolean", "Default false. True enables RE2 regular expressions on the relative path for list_files or a content line for search."),
                prop("case_sensitive", "boolean", "Default false; set true for case-sensitive matching."),
                prop("match_mode", "string", "any (default) or all. All requires every term on the same path in list_files or the same physical line in search."),
                prop("result_mode", "string", "lines (default) returns matching content lines. files returns the path, line number and first masked matching snippet per YAML file."),
                prop("limit", "integer", "Default " + TextContentSearch.DEFAULT_RESULT_LIMIT + " matches per page. Range 1–"
                        + TextContentSearch.MAX_RESULT_LIMIT + ". Counts paths for list_files, matched files for files mode and matching lines for lines mode."),
                prop("cursor", "string", "Opaque next_cursor from the previous page. Keep scope and matching arguments unchanged."));
        JsonObject item = new JsonObject(); item.addProperty("type", "string");
        properties.getAsJsonObject("keywords").add("items", item);
        JsonObject limit = properties.getAsJsonObject("limit");
        limit.addProperty("default", TextContentSearch.DEFAULT_RESULT_LIMIT);
        limit.addProperty("minimum", 1);
        limit.addProperty("maximum", TextContentSearch.MAX_RESULT_LIMIT);
        JsonArray modes = new JsonArray(); modes.add("lines"); modes.add("files");
        properties.getAsJsonObject("result_mode").add("enum", modes);
        return properties;
    }

    static JsonObject prop(String name, String type, String desc) {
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

    static JsonObject error(String msg, String code) {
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
            if (!attributes.isRegularFile()) throw new FileNotFoundException(Lang.text("YAML 文件不存在: ", "YAML file not found: ") + path);
            if (!Files.isReadable(f.toPath())) throw new java.nio.file.AccessDeniedException(f.toString());
        }
        if (!isYamlName(f.getName())) throw new IllegalArgumentException(Lang.text("仅支持 .yml/.yaml 文件", "Only .yml and .yaml files are supported"));
        if (f.exists() && f.length() > MAX_READ_BYTES) throw new IllegalArgumentException(Lang.text("文件过大(>2MB)", "File exceeds 2 MB"));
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
        if (s == null || s.trim().isEmpty()) throw new IllegalArgumentException(Lang.text("缺少参数: ", "Missing argument: ") + key);
        return s;
    }

    private static String optString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return null;
        JsonElement value = obj.get(key);
        if (!value.isJsonPrimitive()) throw new IllegalArgumentException(Lang.text("参数必须是标量: ", "Expected a scalar argument: ") + key);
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
            ExAI.getInstance().getLogger().warning(Lang.text("读取 CLI 修改记录失败: ", "Failed to read CLI changes: ") + e.getMessage());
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
            ExAI.getInstance().getLogger().warning(Lang.text("保存 CLI 修改记录失败: ", "Failed to save CLI changes: ") + e.getMessage());
        }
    }

    private static File appliedStoreFile() {
        return new File(ExAI.getInstance().getDataFolder(), APPLIED_STORE_FILE);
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
