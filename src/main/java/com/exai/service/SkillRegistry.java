package com.exai.service;

import com.exai.i18n.Lang;

import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Loads administrator-installed Skill documents into an immutable catalog. */
public final class SkillRegistry {
    private static final int MAX_FILE_BYTES = 64 * 1024;
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern FRONTMATTER = Pattern.compile(
            "\\A---[ \\t]*\\r?\\n(.*?)^---[ \\t]*(?:\\r?\\n|\\z)", Pattern.MULTILINE | Pattern.DOTALL);
    private static final LoadSettings YAML_SETTINGS = LoadSettings.builder()
            .setAllowDuplicateKeys(false).setMaxAliasesForCollections(0).setCodePointLimit(MAX_FILE_BYTES).build();

    private volatile Map<String, Skill> skills = Collections.emptyMap();

    public Map<String, Skill> snapshot() {
        return skills;
    }

    public synchronized void reload(Path dataFolder, Logger logger) {
        try {
            skills = Collections.unmodifiableMap(scan(dataFolder, logger));
        } catch (IOException | DirectoryIteratorException | SecurityException e) {
            logger.warning(Lang.text("无法扫描 skills/，继续使用上一次的 Skill 目录（", "Skill scan failed. Keeping the previous catalog (") + e.getClass().getSimpleName() + Lang.text("）", ")"));
        }
    }

    private static Map<String, Skill> scan(Path dataFolder, Logger logger) throws IOException {
        Path root = dataFolder.resolve("skills");
        BasicFileAttributes rootAttributes;
        try {
            rootAttributes = attributes(root);
        } catch (NoSuchFileException e) {
            return Collections.emptyMap();
        }
        Path expected = dataFolder.toRealPath().resolve("skills");
        if (!rootAttributes.isDirectory() || !root.toRealPath().equals(expected)) {
            throw new IOException(Lang.text("skills/ 必须是插件数据目录内的普通目录", "skills/ must be a regular directory in the plugin data folder"));
        }

        Map<String, Skill> loaded = new TreeMap<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(expected)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                try {
                    BasicFileAttributes entryAttributes = attributes(entry);
                    if (entryAttributes.isSymbolicLink()) throw new IOException(Lang.text("Skill 目录不能是符号链接", "Skill directories cannot be symbolic links"));
                    if (!entryAttributes.isDirectory()) continue;
                    if (!entry.toRealPath().equals(entry)) throw new IOException(Lang.text("Skill 目录必须位于 skills/ 内", "Skill directories must be under skills/"));
                    Path file = entry.resolve("SKILL.md");
                    BasicFileAttributes fileAttributes = attributes(file);
                    if (!fileAttributes.isRegularFile() || !file.toRealPath().equals(file)) {
                        throw new IOException(Lang.text("SKILL.md 必须是 Skill 目录内的普通文件", "SKILL.md must be a regular file inside the Skill directory"));
                    }
                    if (fileAttributes.size() > MAX_FILE_BYTES) throw new IOException(Lang.text("文件超过 64 KiB", "File exceeds 64 KiB"));
                    loaded.put(name, parse(name, readDocument(file)));
                } catch (NoSuchFileException e) {
                    // A directory without SKILL.md is not a Skill.
                } catch (IOException | IllegalArgumentException e) {
                    logger.warning(Lang.text("跳过 skills/", "Skipping skills/") + name + Lang.text("/SKILL.md（", "/SKILL.md (") + e.getMessage() + Lang.text("）", ")"));
                } catch (SecurityException e) {
                    logger.warning(Lang.text("跳过 skills/", "Skipping skills/") + name + Lang.text("/SKILL.md（访问被拒绝）", "/SKILL.md (access denied)"));
                }
            }
        }
        return loaded;
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static String readDocument(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_FILE_BYTES) throw new IOException(Lang.text("文件超过 64 KiB", "File exceeds 64 KiB"));
                output.write(buffer, 0, count);
            }
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(output.toByteArray())).toString();
        }
    }

    private static Skill parse(String directoryName, String document) {
        if (document.startsWith("\uFEFF")) document = document.substring(1);
        Matcher frontmatter = FRONTMATTER.matcher(document);
        if (!frontmatter.find()) throw new IllegalArgumentException(Lang.text("缺少 YAML 文件头", "Missing YAML front matter"));
        Object metadata;
        try {
            metadata = new Load(YAML_SETTINGS).loadFromString(frontmatter.group(1));
        } catch (RuntimeException | StackOverflowError e) {
            throw new IllegalArgumentException(Lang.text("YAML 文件头无效", "Invalid YAML front matter"));
        }
        if (!(metadata instanceof Map)) throw new IllegalArgumentException(Lang.text("YAML 文件头必须是映射", "YAML front matter must be a mapping"));
        Map<?, ?> fields = (Map<?, ?>) metadata;
        Object name = fields.get("name");
        if (!(name instanceof String) || !validName((String) name) || !directoryName.equals(name)) {
            throw new IllegalArgumentException(Lang.text("name 必须符合 Skill 命名规则且与目录名一致", "name must follow Skill naming rules and match the directory name"));
        }
        Object descriptionField = fields.get("description");
        String description = descriptionField instanceof String ? ((String) descriptionField).trim() : "";
        if (description.isEmpty() || description.codePointCount(0, description.length()) > 1024) {
            throw new IllegalArgumentException(Lang.text("description 必须是 1–1024 字符的字符串", "description must be a string of 1 to 1024 characters"));
        }
        String body = document.substring(frontmatter.end());
        if (body.trim().isEmpty()) throw new IllegalArgumentException(Lang.text("缺少 Markdown 正文", "Missing Markdown body"));
        return new Skill(description, body);
    }

    public static boolean validName(String name) {
        return name.length() <= 64 && NAME.matcher(name).matches();
    }

    public static final class Skill {
        private final String description;
        private final String body;

        private Skill(String description, String body) {
            this.description = description;
            this.body = body;
        }

        public String getDescription() { return description; }

        public String getBody() { return body; }
    }
}
