package com.exai.web;

import com.exai.ExAI;
import com.exai.config.Config;
import com.exai.service.ReadOnlyRagAgent;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Resolves only explicitly allowed YAML files and exposes their filtered text. */
public final class RagAgentConfigFiles implements ReadOnlyRagAgent.Sources {
    private static final int MAX_LINE_CHARS = 300;
    private static final int CONTEXT_RADIUS = PluginConfigTool.SEARCH_CONTEXT_RADIUS;
    private static final int MAX_CONTINUATION_LINES = 21;
    private static final int MAX_READ_CHARS = 4_000;
    private static final int MAX_EXPANDED_LINES = 50;
    private static final int MAX_READ_LINE_CHARS = 2_000;
    private static final long MAX_SEARCH_BYTES = 16L * 1024 * 1024;

    private final Path root;
    private final Path privateDirectory;
    private final Supplier<List<String>> allowlist;
    private final Supplier<String> ripgrepExecutable;

    RagAgentConfigFiles(Path root, Path privateDirectory, Supplier<List<String>> allowlist) {
        this(root, privateDirectory, allowlist, () -> "");
    }

    RagAgentConfigFiles(Path root, Path privateDirectory, Supplier<List<String>> allowlist,
                        Supplier<String> ripgrepExecutable) {
        this.root = root;
        this.privateDirectory = privateDirectory;
        this.allowlist = allowlist;
        this.ripgrepExecutable = ripgrepExecutable;
    }

    public static RagAgentConfigFiles current() throws IOException {
        return new RagAgentConfigFiles(WebServer.pluginsRoot().toPath(),
                ExAI.getInstance().getDataFolder().getCanonicalFile().toPath(), () -> Config.ragAgentPaths,
                () -> Config.webAiRipgrepExecutable);
    }

    public static boolean hasConfiguredPaths() {
        return Config.ragAgentPaths.stream().anyMatch(path -> normalize(path) != null);
    }

    static String normalize(String path) {
        String normalized = normalizeRelativePath(path);
        if (normalized == null) return null;
        String name = normalized.substring(normalized.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        if ("config.yml".equals(name) || "config.yaml".equals(name)) return null;
        return name.endsWith(".yml") || name.endsWith(".yaml") ? normalized : null;
    }

    static String normalizeRelativePath(String path) {
        if (path == null || path.isEmpty() || path.length() > 512) return null;
        String normalized = path.replace('\\', '/');
        for (String part : normalized.split("/", -1)) {
            if (part.isEmpty() || part.startsWith(".") || part.endsWith(".") || !part.equals(part.trim())
                    || part.matches(".*[\\p{Cntrl}:*?<>|\"]+.*") || PluginConfigTool.isSecretPath(part)
                    || ReadOnlyRagAgent.containsSensitiveText(part)) return null;
        }
        return normalized;
    }

    boolean eligible(String path) {
        try { return resolve(path) != null; }
        catch (IOException | SecurityException error) { return false; }
    }

    private Path resolve(String path) throws IOException {
        if (normalize(path) == null) return null;
        Path target = checkedPath(path);
        return target != null && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                && Files.size(target) <= SafeYamlSource.MAX_BYTES ? target : null;
    }

    private Path checkedPath(String path) throws IOException {
        String normalized = normalizeRelativePath(path);
        if (normalized == null || !normalized.equals(path)) return null;
        Path target = root.resolve(normalized);
        if (target.startsWith(privateDirectory)) return null;
        Path current = root;
        for (Path part : root.relativize(target)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) return null;
        }
        ConfigPaths.requireInsideRoot(root, target);
        return target.equals(target.toRealPath()) ? target : null;
    }

    Set<String> eligibleFilesIn(String directory) throws IOException {
        Path folder = checkedPath(directory);
        if (folder == null || !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return java.util.Collections.emptySet();
        Set<String> files = new LinkedHashSet<>();
        Files.walkFileTree(folder, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) throws IOException {
                return checkedPath(relative(path)) != null ? FileVisitResult.CONTINUE : FileVisitResult.SKIP_SUBTREE;
            }

            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                String relative = relative(path);
                if (attributes.isRegularFile() && eligible(relative)) files.add(relative);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path path, IOException error) {
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    private String relative(Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    static Set<String> normalizedPaths(List<String> paths) {
        Set<String> result = new LinkedHashSet<>();
        for (String path : paths) {
            String normalized = normalize(path);
            if (normalized != null) result.add(normalized);
        }
        return result;
    }

    @Override public boolean isAllowed(String path) {
        return normalizedPaths(allowlist.get()).contains(path) && eligible(path);
    }

    @Override public JsonObject listFiles(ReadOnlyRagAgent.Query query, long deadlineNanos) {
        JsonArray files = new JsonArray();
        boolean complete = true;
        for (String path : normalizedPaths(allowlist.get())) {
            if (!query.includes(path)) continue;
            if (System.nanoTime() >= deadlineNanos || Thread.currentThread().isInterrupted()) {
                complete = false;
                break;
            }
            if ((!query.keywords.isEmpty() && query.match(path) < 0) || !isAllowed(path)) continue;
            if (files.size() >= query.limit) {
                complete = false;
                break;
            }
            files.add(path);
        }
        JsonObject result = new JsonObject();
        result.addProperty("scope", query.directory);
        if (!query.glob.isEmpty()) result.addProperty("glob", query.glob);
        result.add("files", files);
        result.addProperty("scan_complete", complete);
        if (!complete) addRefinementHint(result);
        return result;
    }

    @Override public JsonObject search(ReadOnlyRagAgent.Query query, long deadlineNanos) {
        List<String> configured = allowlist.get();
        Set<String> paths = normalizedPaths(configured);
        paths.removeIf(path -> !query.includes(path));
        Map<Path, BasicFileAttributes> prefilterFiles = new LinkedHashMap<>();
        Set<Path> candidates = candidates(paths, query, deadlineNanos, prefilterFiles);
        JsonArray hits = new JsonArray();
        Set<String> matched = new LinkedHashSet<>();
        long scannedBytes = 0;
        int scannedFiles = 0;
        int skippedFiles = 0;
        boolean complete = true;
        for (String path : paths) {
            if (hits.size() >= query.limit || scannedBytes >= MAX_SEARCH_BYTES
                    || System.nanoTime() >= deadlineNanos || Thread.currentThread().isInterrupted()) {
                complete = false;
                break;
            }
            Path target = root.resolve(path);
            BasicFileAttributes previous = prefilterFiles.get(target);
            if (candidates != null && previous != null && !candidates.contains(target)) {
                BasicFileAttributes current = searchableAttributes(path);
                if (current != null && SafeYamlSource.same(previous, current)) {
                    scannedFiles++;
                    scannedBytes += current.size();
                    continue;
                }
            }
            SafeYamlSource.Snapshot source = load(path);
            if (source == null) {
                skippedFiles++;
                complete = false;
                continue;
            }
            scannedFiles++;
            scannedBytes += source.size;
            int fileHits = 0;
            for (int i = 0; i < source.lines.size(); i++) {
                if ((i & 255) == 0 && (System.nanoTime() >= deadlineNanos || Thread.currentThread().isInterrupted())) {
                    complete = false;
                    break;
                }
                String line = visibleLine(source, i);
                if (line.isEmpty()) continue;
                int match = query.match(line);
                if (match < 0 || !isAllowed(path)) continue;
                int start = Math.min(Math.max(0, match - 60), Math.max(0, line.length() - MAX_LINE_CHARS));
                JsonObject hit = line(i + 1, line.substring(start, Math.min(line.length(), start + MAX_LINE_CHARS)));
                hit.addProperty("file", path);
                hits.add(hit);
                matched.add(path);
                if (query.byFile) break;
                if (++fileHits >= 3 || hits.size() >= query.limit) {
                    complete = false;
                    break;
                }
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("scope", query.file.isEmpty() ? query.directory : query.file);
        result.addProperty("result_mode", query.byFile ? "files" : "lines");
        result.add("results", hits);
        result.addProperty("matched_files", matched.size());
        result.addProperty("configured_paths", configured.size());
        result.addProperty("allowlisted_files", paths.size());
        result.addProperty("scanned_files", scannedFiles);
        result.addProperty("skipped_files", skippedFiles);
        result.addProperty("scan_complete", complete);
        result.addProperty("search_backend", candidates == null ? "java" : "ripgrep_prefilter");
        if (!complete) addRefinementHint(result);
        return result;
    }

    private Set<Path> candidates(Set<String> paths, ReadOnlyRagAgent.Query query, long deadlineNanos,
                                 Map<Path, BasicFileAttributes> files) {
        String executable = ripgrepExecutable.get();
        if (executable == null || executable.trim().isEmpty()) return null;
        long bytes = 0;
        for (String path : paths) {
            if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadlineNanos) return null;
            BasicFileAttributes attributes = searchableAttributes(path);
            if (attributes == null) continue;
            bytes += attributes.size();
            if (bytes > MAX_SEARCH_BYTES) return null;
            files.put(root.resolve(path), attributes);
        }
        List<String> terms = new ArrayList<>(query.keywords);
        // Java lowercases dotted capital I to two code points. Keep such files for Java to verify.
        if (!query.caseSensitive) terms.add("\u0130");
        try {
            return RipgrepSearch.candidates(root, executable, terms, query.caseSensitive, files.keySet(), deadlineNanos);
        } catch (IOException error) {
            return null;
        }
    }

    private BasicFileAttributes searchableAttributes(String path) {
        try {
            if (!normalizedPaths(allowlist.get()).contains(path)) return null;
            Path target = resolve(path);
            if (target == null || !Files.isReadable(target)) return null;
            return Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | SecurityException error) {
            return null;
        }
    }

    private static void addRefinementHint(JsonObject result) {
        result.addProperty("refine_hint", "If current results are insufficient, narrow the directory or use more specific keywords.");
    }

    @Override public JsonObject read(String path, int anchor, int startLine) {
        return readPage(path, anchor, startLine, false, MAX_READ_CHARS);
    }

    @Override public JsonObject readSelected(String path, int anchor, int remainingChars) {
        return readPage(path, anchor, 0, true, Math.min(MAX_READ_CHARS, remainingChars));
    }

    private JsonObject readPage(String path, int anchor, int startLine, boolean expand, int budget) {
        JsonObject result = new JsonObject();
        SafeYamlSource.Snapshot source = load(path);
        result.addProperty("text", "");
        if (source == null || anchor < 1 || anchor > source.lines.size()) return result;
        SafeYamlSource.Section block = section(source, anchor - 1);
        int blockEnd = Math.min(source.lines.size(), block.end);
        int index = startLine == 0 ? Math.max(0, anchor - 1 - CONTEXT_RADIUS) : startLine - 1;
        if (startLine != 0 && (index < block.first || index >= blockEnd)) return result;

        result.addProperty("file", path);
        result.addProperty("block_start", block.first + 1);
        result.addProperty("block_end", blockEnd);
        int pageEnd = startLine == 0 ? Math.min(source.lines.size(), anchor + CONTEXT_RADIUS)
                : Math.min(blockEnd, index + MAX_CONTINUATION_LINES);
        if (expand && blockEnd - block.first <= MAX_EXPANDED_LINES) {
            int size = blockEnd - block.first - 1;
            for (int i = block.first; i < blockEnd && size <= budget; i++) {
                size += visibleLine(source, i).length();
            }
            if (size <= budget) {
                index = block.first;
                pageEnd = blockEnd;
            }
        }
        result.addProperty("start_line", index + 1);
        int pageStart = index;
        int truncatedLines = 0;
        StringBuilder text = new StringBuilder();
        while (index < pageEnd) {
            String line = visibleLine(source, index);
            int length = Math.min(line.length(), expand ? MAX_READ_CHARS : MAX_READ_LINE_CHARS);
            int separator = index == pageStart ? 0 : 1;
            if (text.length() + separator + length > budget) break;
            if (separator == 1) text.append('\n');
            text.append(line, 0, length);
            if (length < line.length()) truncatedLines++;
            index++;
        }
        result.addProperty("text", text.toString());
        result.addProperty("end_line", index);
        if (truncatedLines > 0) result.addProperty("truncated_lines", truncatedLines);
        boolean blockComplete = pageStart <= block.first && index >= blockEnd && truncatedLines == 0;
        result.addProperty("block_complete", blockComplete);
        if (index < blockEnd) result.addProperty("next_line", index + 1);
        if (pageStart > block.first) {
            result.addProperty("previous_start_line", Math.max(block.first, pageStart - MAX_CONTINUATION_LINES) + 1);
        }
        if (!blockComplete) {
            result.addProperty("context_hint", "This window does not show the whole YAML block. If the evidence is insufficient, "
                    + "search for relevant keys, or call read_lines with the same file and line and set start_line to "
                    + "next_line or previous_start_line when available.");
        }
        return result;
    }

    private static SafeYamlSource.Section section(SafeYamlSource.Snapshot source, int anchor) {
        SafeYamlSource.Section nearest = null;
        SafeYamlSource.Section nearestMapping = null;
        for (SafeYamlSource.Section candidate : source.sections) {
            if (candidate.first > anchor || anchor >= candidate.end) continue;
            int size = candidate.end - candidate.first;
            if (nearest == null || size < nearest.end - nearest.first) nearest = candidate;
            if (candidate.mapping && (nearestMapping == null || size < nearestMapping.end - nearestMapping.first)) {
                nearestMapping = candidate;
            }
        }
        if (nearestMapping != null) return nearestMapping;
        return nearest != null ? nearest : new SafeYamlSource.Section(
                Math.max(0, anchor - CONTEXT_RADIUS), anchor + CONTEXT_RADIUS + 1, false);
    }

    private SafeYamlSource.Snapshot load(String path) {
        try {
            if (!normalizedPaths(allowlist.get()).contains(path)) return null;
            Path target = resolve(path);
            if (target == null) return null;
            BasicFileAttributes before = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            SafeYamlSource.Snapshot source = SafeYamlSource.loadForAgent(target);
            if (!isAllowed(path) || !SafeYamlSource.same(before,
                    Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS))) return null;
            return source;
        } catch (IOException | SecurityException error) { return null; }
    }

    private static String visibleLine(SafeYamlSource.Snapshot source, int index) {
        if (source.masked.get(index)) return "";
        String line = source.lines.get(index);
        if (ReadOnlyRagAgent.containsSensitiveText(line) || line.trim().isEmpty()) return "";
        return line;
    }

    private static JsonObject line(int number, String text) {
        JsonObject line = new JsonObject();
        line.addProperty("line", number);
        line.addProperty("text", text);
        return line;
    }
}
