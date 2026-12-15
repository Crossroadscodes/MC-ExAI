package com.exai.web;

import com.exai.i18n.Lang;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class TextContentSearch {
    static final int DEFAULT_RESULT_LIMIT = 30;
    static final int MAX_RESULT_LIMIT = 100;
    private static final long BYTE_BUDGET = 16L * 1024 * 1024;
    private static final byte[] CURSOR_KEY = cursorKey();

    private TextContentSearch() {}

    private static byte[] cursorKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private static byte[] sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(CURSOR_KEY, "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException error) { throw new IllegalStateException(error); }
    }

    static JsonObject search(File root, File scope, JsonObject args) throws IOException {
        return search(root, scope, Request.parse(args), BYTE_BUDGET);
    }

    static JsonObject search(File root, File scope, Request request) throws IOException {
        return search(root, scope, request, BYTE_BUDGET);
    }

    static JsonObject searchForAdmin(File root, File scope, Request request, String ripgrepExecutable) throws IOException {
        return search(root, scope, request, BYTE_BUDGET, ripgrepExecutable);
    }

    static JsonObject listFiles(File root, File scope, Request request) throws IOException {
        Path base = root.getCanonicalFile().toPath();
        Path target = scope.toPath().toAbsolutePath().normalize();
        ConfigPaths.requireInsideRoot(base, target);
        if (!Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory()) {
            throw new ToolArgumentException("directory", Lang.text("list_files 的 directory 必须是目录。", "directory must be a directory for list_files."));
        }
        String fingerprint = request.fingerprint(base, target);
        Cursor resume = Cursor.decode(request.cursor, fingerprint, base, target);
        Stats stats = new Stats(base);
        Traversal traversal = new Traversal(base, target, stats);
        JsonArray files = new JsonArray();
        Cursor position = null;
        boolean foundResume = resume == null;
        boolean reachedLimit = false;
        Path file;
        while ((file = traversal.next()) != null) {
            String relative = relative(base, file);
            if (!foundResume) {
                if (relative.equals(resume.file)) foundResume = true;
                continue;
            }
            stats.scannedFiles++;
            if (!request.terms.isEmpty() && request.match(relative) < 0) continue;
            BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isRegularFile()) continue;
            } catch (IOException | SecurityException error) {
                stats.skip(file, error instanceof java.nio.file.AccessDeniedException || error instanceof SecurityException
                        ? "access_denied" : "io_error");
                continue;
            }
            if (files.size() == request.limit) { reachedLimit = true; break; }
            files.add(relative);
            position = Cursor.end(fingerprint, relative, attributes);
        }
        if (!foundResume) throw new SearchFailure("SEARCH_CHANGED");
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("scope", relative(base, target));
        out.add("files", files);
        out.addProperty("matched_files", files.size());
        out.addProperty("scanned_files", stats.scannedFiles);
        out.addProperty("scan_complete", !reachedLimit);
        out.addProperty("skipped_files", stats.skippedCount);
        if (reachedLimit) out.addProperty("next_cursor", position.encode());
        return out;
    }

    static JsonObject search(File root, File scope, Request request, long byteBudget) throws IOException {
        return search(root, scope, request, byteBudget, "");
    }

    private static JsonObject search(File root, File scope, Request request, long byteBudget,
                                     String ripgrepExecutable) throws IOException {
        long started = System.nanoTime();
        Path base = root.getCanonicalFile().toPath();
        Path target = scope.toPath().toAbsolutePath().normalize();
        ConfigPaths.requireInsideRoot(base, target);
        BasicFileAttributes scopeAttributes = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String fingerprint = request.fingerprint(base, target);
        Cursor resume = Cursor.decode(request.cursor, fingerprint, base, target);
        long prefilterStart = System.currentTimeMillis();
        Set<Path> prefilter = !request.regex && resume == null && target.equals(base)
                ? RipgrepSearch.candidates(target, ripgrepExecutable, request.terms, request.caseSensitive) : null;
        Stats stats = new Stats(base);
        Traversal traversal = new Traversal(base, target, stats);
        JsonArray results = new JsonArray();
        Cursor position = resume;
        boolean foundResume = resume == null;
        String paused = null;
        Path file;
        while ((file = traversal.next()) != null) {
            String relative = relative(base, file);
            if (!foundResume) {
                if (!relative.equals(resume.file)) continue;
                foundResume = true;
            }
            if (stats.scannedBytes >= byteBudget) {
                paused = "byte_budget";
                break;
            }
            try {
                BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                long offset = resume != null && relative.equals(resume.file) ? resume.offset : 0;
                int line = resume != null && relative.equals(resume.file) ? resume.line : 1;
                if (resume != null && relative.equals(resume.file)) resume.verify(before);
                if (before.size() > SafeYamlSource.MAX_BYTES) { stats.skip(file, "too_large"); position = Cursor.end(fingerprint, relative, before); continue; }
                if (!Files.isReadable(file)) { stats.skip(file, "access_denied"); position = Cursor.end(fingerprint, relative, before); continue; }
                if (offset == before.size() && resume != null && relative.equals(resume.file)) continue;
                stats.scannedFiles++;
                if (prefilter != null && !prefilter.contains(file)
                        && before.lastModifiedTime().toMillis() < prefilterStart
                        && before.creationTime().toMillis() < prefilterStart) continue;
                List<JsonObject> fileResults = new ArrayList<>();
                SafeYamlSource.Loaded safe = null;
                try (LineReader reader = new LineReader(file, offset, line)) {
                    Line current;
                    while ((current = readNext(reader, stats)) != null) {
                        position = new Cursor(fingerprint, relative, reader.offset, reader.line, before.size(), before.lastModifiedTime().toString());
                        int match = request.match(current.text);
                        if (match >= 0) {
                            if (safe == null) {
                                stats.candidateFiles++;
                                safe = SafeYamlSource.load(file.toFile(), stats.safety);
                                if (safe.snapshot.size != before.size() || !safe.snapshot.modified.equals(before.lastModifiedTime())) throw new SearchFailure("SEARCH_CHANGED");
                            }
                            if (current.number > safe.snapshot.lines.size()) throw new SearchFailure("SEARCH_CHANGED");
                            String text = safe.snapshot.lines.get(current.number - 1);
                            int safeMatch = request.match(text);
                            if (safeMatch >= 0) {
                                JsonObject hit = new JsonObject();
                                hit.addProperty("file", relative);
                                hit.addProperty("line", current.number);
                                hit.addProperty("text", snippet(text, safeMatch));
                                hit.addProperty("masked", safe.snapshot.masked.get(current.number - 1));
                                hit.addProperty("truncated", text.length() > 160);
                                fileResults.add(hit);
                                if (request.byFile) {
                                    hit.addProperty("match_type", "line");
                                    position = Cursor.end(fingerprint, relative, before);
                                    break;
                                }
                            }
                        }
                        if (results.size() + fileResults.size() >= request.limit) break;
                        if (stats.scannedBytes >= byteBudget) {
                            paused = "byte_budget";
                            break;
                        }
                    }
                    if (current == null) position = new Cursor(fingerprint, relative, reader.offset, reader.line, before.size(), before.lastModifiedTime().toString());
                }
                if (!SafeYamlSource.same(before, Files.readAttributes(file, BasicFileAttributes.class))) throw new SearchFailure("SEARCH_CHANGED");
                for (JsonObject hit : fileResults) results.add(hit);
                if (results.size() >= request.limit) paused = "result_limit";
                if (paused != null) break;
            } catch (SearchFailure error) { throw error; }
            catch (SafeYamlSource.Unavailable error) {
                if ("changed_during_read".equals(error.reason)) throw new SearchFailure("SEARCH_CHANGED");
                stats.skip(file, error.reason);
                position = endOf(file, fingerprint, relative);
            } catch (IOException error) {
                stats.skip(file, error instanceof java.nio.file.AccessDeniedException ? "access_denied" : "io_error");
                position = endOf(file, fingerprint, relative);
            } catch (SecurityException error) {
                stats.skip(file, "access_denied");
                position = endOf(file, fingerprint, relative);
            }
        }
        if (!foundResume) throw new SearchFailure("SEARCH_CHANGED");
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("scope", relative(base, target));
        out.addProperty("scope_type", scopeAttributes.isDirectory() ? "directory" : "file");
        out.addProperty("result_mode", request.byFile ? "files" : "lines");
        out.add("results", results);
        out.addProperty("scanned_files", stats.scannedFiles);
        out.addProperty("search_backend", prefilter == null ? "java" : "ripgrep_prefilter");
        out.addProperty("scanned_bytes", stats.scannedBytes);
        out.addProperty("candidate_files", stats.candidateFiles);
        out.addProperty("parsed_files", stats.safety.parsed);
        out.addProperty("cache_hits", stats.safety.cacheHits);
        out.addProperty("redaction_bytes", stats.safety.bytes);
        out.addProperty("duration_ms", (System.nanoTime() - started) / 1_000_000L);
        Set<String> matchedFiles = new HashSet<>();
        for (JsonElement element : results) matchedFiles.add(element.getAsJsonObject().get("file").getAsString());
        out.addProperty("matched_files", matchedFiles.size());
        out.addProperty("scan_complete", paused == null);
        out.addProperty("complete", paused == null && stats.skippedCount == 0);
        out.addProperty("truncated", paused != null);
        out.addProperty("pause_reason", paused == null ? "exhausted" : paused);
        if ("result_limit".equals(paused)) {
            out.addProperty("resume_hint", "The match limit was reached. Review these results first; "
                    + "use next_cursor as cursor with the same scope and matching options if more results are needed.");
        }
        out.addProperty("skipped_files", stats.skippedCount);
        out.add("skipped_counts", stats.counts);
        out.add("skipped", stats.skipped);
        out.addProperty("skipped_details_truncated", stats.skippedCount > stats.skipped.size());
        if (paused != null && position != null) out.addProperty("next_cursor", position.encode());
        return out;
    }

    private static Line readNext(LineReader reader, Stats stats) throws IOException {
        long before = reader.offset;
        try { return reader.next(); }
        finally { stats.scannedBytes += reader.offset - before; }
    }

    private static Cursor endOf(Path file, String query, String relative) throws IOException {
        try { return Cursor.end(query, relative, Files.readAttributes(file, BasicFileAttributes.class)); }
        catch (IOException | SecurityException error) { throw new SearchFailure("SEARCH_CHANGED"); }
    }

    private static String snippet(String text, int match) {
        if (text.length() <= 160) return text;
        int from = Math.max(0, Math.min(match - 50, text.length() - 154));
        if (from > 0 && Character.isLowSurrogate(text.charAt(from))) from--;
        int to = Math.min(text.length(), from + 154);
        if (to < text.length() && Character.isLowSurrogate(text.charAt(to))) to--;
        return (from > 0 ? "..." : "") + text.substring(from, to) + (to < text.length() ? "..." : "");
    }

    private static String relative(Path root, Path file) { return root.relativize(file).toString().replace(File.separatorChar, '/'); }

    private static boolean containsSymlink(Path root, Path file) {
        Path current = root;
        for (Path part : root.relativize(file)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) return true;
        }
        return false;
    }

    static final class Request {
        private static final int MAX_KEYWORDS = 10;

        final List<String> terms;
        final List<Pattern> patterns;
        final boolean regex;
        final boolean caseSensitive;
        final boolean all;
        final boolean byFile;
        final boolean pathOnly;
        final int limit;
        final String cursor;

        private Request(List<String> terms, boolean regex, boolean caseSensitive, boolean all, boolean byFile, boolean pathOnly,
                        int limit, String cursor) throws SearchFailure {
            this.terms = terms; this.regex = regex; this.caseSensitive = caseSensitive; this.all = all;
            this.byFile = byFile; this.pathOnly = pathOnly; this.limit = limit; this.cursor = cursor;
            patterns = new ArrayList<>();
            try {
                for (String term : terms) patterns.add(Pattern.compile(regex ? term : Pattern.quote(term), caseSensitive ? 0 : Pattern.CASE_INSENSITIVE));
            } catch (PatternSyntaxException error) { throw new SearchFailure("INVALID_REGEX"); }
        }

        static Request parse(JsonObject args) throws SearchFailure {
            return parse(args, false);
        }

        static Request parseListing(JsonObject args) throws SearchFailure {
            return parse(args, true);
        }

        private static Request parse(JsonObject args, boolean pathOnly) throws SearchFailure {
            Set<String> terms = new LinkedHashSet<>();
            if (args.has("keyword")) add(terms, args.get("keyword"), "keyword");
            if (args.has("keywords")) {
                if (!args.get("keywords").isJsonArray()) {
                    throw new ToolArgumentException("keywords", Lang.text("keywords 必须是字符串数组。", "keywords must be an array of strings."));
                }
                JsonArray keywords = args.getAsJsonArray("keywords");
                if (keywords.size() > MAX_KEYWORDS) {
                    throw tooManyKeywords(Lang.text("keywords 数组", "The keywords array"), keywords.size());
                }
                for (int i = 0; i < keywords.size(); i++) {
                    add(terms, keywords.get(i), "keywords[" + i + "]");
                }
            }
            if (!pathOnly && terms.isEmpty()) throw new ToolArgumentException("keywords", Lang.text("请通过 keyword 或 keywords 提供至少 1 个搜索词。", "Supply at least one term in keyword or keywords."));
            if (terms.size() > MAX_KEYWORDS) throw tooManyKeywords(Lang.text("keyword 和 keywords 合并去重后", "The combined, deduplicated keyword list"), terms.size());
            String mode = string(args, "match_mode", "any");
            if (!"any".equals(mode) && !"all".equals(mode)) {
                throw new ToolArgumentException("match_mode", Lang.text("match_mode 必须是 any 或 all。", "match_mode must be any or all."));
            }
            String resultMode = string(args, "result_mode", "lines");
            if (!"lines".equals(resultMode) && !"files".equals(resultMode)) {
                throw new ToolArgumentException("result_mode", Lang.text("result_mode 必须是 lines 或 files。", "result_mode must be lines or files."));
            }
            int limit = integer(args, "limit", DEFAULT_RESULT_LIMIT);
            if (limit < 1 || limit > MAX_RESULT_LIMIT) {
                throw new ToolArgumentException("limit", Lang.text("limit 必须在 1 到 ", "limit must be between 1 and ") + MAX_RESULT_LIMIT + Lang.text(" 之间。", "."));
            }
            return new Request(new ArrayList<>(terms), bool(args, "regex"), bool(args, "case_sensitive"), "all".equals(mode),
                    "files".equals(resultMode), pathOnly, limit, string(args, "cursor", ""));
        }

        private static ToolArgumentException tooManyKeywords(String subject, int count) {
            return new ToolArgumentException("keywords", subject + Lang.text("最多允许 ", " allows at most ") + MAX_KEYWORDS + Lang.text(" 项，实际收到 ", " terms. Received ") + count
                    + Lang.text(" 项。请减少搜索词后重新调用。", ". Retry with fewer terms."), count, MAX_KEYWORDS);
        }

        private static void add(Set<String> terms, JsonElement value, String argument) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new ToolArgumentException(argument, argument + Lang.text(" 必须是字符串。", " must be a string."));
            }
            String text = value.getAsString();
            if (text.trim().isEmpty()) throw new ToolArgumentException(argument, argument + Lang.text(" 不能为空。", " cannot be empty."));
            if (text.length() > 1000) throw new ToolArgumentException(argument, argument + Lang.text(" 最多允许 1000 个字符。", " cannot exceed 1000 characters."));
            if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
                throw new ToolArgumentException(argument, argument + Lang.text(" 不能包含换行。", " cannot contain line breaks."));
            }
            terms.add(text);
        }

        static int integer(JsonObject args, String key, int fallback) {
            if (!args.has(key)) return fallback;
            JsonElement value = args.get(key);
            String message = key + Lang.text(" 必须是整数。", " must be an integer.");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
                throw new ToolArgumentException(key, message);
            }
            try {
                return value.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException | NumberFormatException error) {
                throw new ToolArgumentException(key, message);
            }
        }

        private static boolean bool(JsonObject args, String key) {
            if (!args.has(key)) return false;
            JsonElement value = args.get(key);
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
                throw new ToolArgumentException(key, key + Lang.text(" 必须是布尔值 true 或 false。", " must be true or false."));
            }
            return value.getAsBoolean();
        }

        static String string(JsonObject args, String key, String fallback) {
            if (!args.has(key)) return fallback;
            JsonElement value = args.get(key);
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new ToolArgumentException(key, key + Lang.text(" 必须是字符串。", " must be a string."));
            }
            return value.getAsString();
        }

        int match(String text) {
            int first = Integer.MAX_VALUE;
            for (Pattern pattern : patterns) {
                Matcher matcher = pattern.matcher(text);
                if (matcher.find()) first = Math.min(first, matcher.start());
                else if (all) return -1;
            }
            return first == Integer.MAX_VALUE ? -1 : first;
        }

        String fingerprint(Path root, Path scope) {
            JsonObject options = new JsonObject();
            options.addProperty("root", root.toString()); options.addProperty("scope", scope.toString());
            options.addProperty("regex", regex); options.addProperty("case_sensitive", caseSensitive); options.addProperty("all", all);
            if (pathOnly) options.addProperty("action", "list_files");
            if (byFile) options.addProperty("result_mode", "files");
            JsonArray query = new JsonArray(); for (String term : terms) query.add(term); options.add("terms", query);
            try { return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(options.toString().getBytes(StandardCharsets.UTF_8))); }
            catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
        }
    }

    static final class SearchFailure extends IOException {
        final String code;
        SearchFailure(String code) { super(code); this.code = code; }
    }

    private static final class Cursor {
        final String query;
        final String file;
        final long offset;
        final int line;
        final long size;
        final String modified;
        Cursor(String query, String file, long offset, int line, long size, String modified) {
            this.query = query; this.file = file; this.offset = offset; this.line = line; this.size = size; this.modified = modified;
        }
        static Cursor end(String query, String file, BasicFileAttributes attributes) { return new Cursor(query, file, attributes.size(), 1, attributes.size(), attributes.lastModifiedTime().toString()); }
        void verify(BasicFileAttributes attributes) throws SearchFailure {
            if (attributes.size() != size || !attributes.lastModifiedTime().toString().equals(modified)) throw new SearchFailure("SEARCH_CHANGED");
        }
        String encode() {
            JsonObject value = new JsonObject();
            value.addProperty("version", 1); value.addProperty("query", query); value.addProperty("file", file);
            value.addProperty("offset", offset); value.addProperty("line", line); value.addProperty("size", size); value.addProperty("modified", modified);
            String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toString().getBytes(StandardCharsets.UTF_8));
            return payload + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sign(payload));
        }
        static Cursor decode(String text, String query, Path root, Path scope) throws IOException {
            if (text.isEmpty()) return null;
            Cursor result;
            Path path;
            try {
                if (text.length() > 8192) throw new IllegalArgumentException("Long cursor");
                int separator = text.indexOf('.');
                if (separator < 1) throw new IllegalArgumentException("Unsigned cursor");
                String payload = text.substring(0, separator);
                byte[] signature = Base64.getUrlDecoder().decode(text.substring(separator + 1));
                if (!MessageDigest.isEqual(sign(payload), signature)) throw new IllegalArgumentException("Invalid signature");
                JsonObject value = JsonParser.parseString(new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8)).getAsJsonObject();
                if (value.get("version").getAsInt() != 1 || !query.equals(value.get("query").getAsString())) throw new IllegalArgumentException("Query mismatch");
                result = new Cursor(query, value.get("file").getAsString(), value.get("offset").getAsBigDecimal().longValueExact(),
                        value.get("line").getAsBigDecimal().intValueExact(), value.get("size").getAsBigDecimal().longValueExact(), value.get("modified").getAsString());
                path = root.resolve(result.file).normalize();
                if (result.offset < 0 || result.offset > result.size || result.line < 1 || !path.startsWith(root)
                        || !path.startsWith(scope) || !relative(root, path).equals(result.file)) throw new IllegalArgumentException("Invalid position");
            } catch (RuntimeException error) { throw new SearchFailure("INVALID_CURSOR"); }
            try {
                if (containsSymlink(root, path) || !path.toFile().getCanonicalFile().toPath().startsWith(root)
                        || !Files.isRegularFile(path)) throw new SearchFailure("SEARCH_CHANGED");
                result.verify(Files.readAttributes(path, BasicFileAttributes.class));
            } catch (IOException | SecurityException error) { throw new SearchFailure("SEARCH_CHANGED"); }
            return result;
        }
    }

    private static final class Stats {
        final Path root;
        final JsonArray skipped = new JsonArray();
        final JsonObject counts = new JsonObject();
        int scannedFiles;
        long scannedBytes;
        int candidateFiles;
        final SafeYamlSource.Usage safety = new SafeYamlSource.Usage();
        int skippedCount;
        Stats(Path root) { this.root = root; }
        void skip(Path file, String reason) {
            skippedCount++;
            counts.addProperty(reason, counts.has(reason) ? counts.get(reason).getAsInt() + 1 : 1);
            if (skipped.size() < 100) {
                JsonObject detail = new JsonObject(); detail.addProperty("file", relative(root, file)); detail.addProperty("reason", reason); skipped.add(detail);
            }
        }
    }

    private static final class Traversal {
        final Path root;
        final Stats stats;
        final Deque<Iterator<Path>> stack = new ArrayDeque<>();
        final Set<Path> directories = new HashSet<>();
        Traversal(Path root, Path scope, Stats stats) { this.root = root; this.stats = stats; stack.push(Collections.singleton(scope).iterator()); }
        Path next() throws IOException {
            while (!stack.isEmpty()) {
                if (!stack.peek().hasNext()) { stack.pop(); continue; }
                Path path = stack.peek().next();
                try {
                    if (containsSymlink(root, path)) { stats.skip(path, "symbolic_link"); continue; }
                    Path canonical = path.toFile().getCanonicalFile().toPath();
                    if (!canonical.startsWith(root)) { stats.skip(path, "outside_root"); continue; }
                    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                        if (!directories.add(canonical)) { stats.skip(path, "already_visited"); continue; }
                        List<Path> children = new ArrayList<>();
                        try (DirectoryStream<Path> stream = Files.newDirectoryStream(path)) { for (Path child : stream) children.add(child); }
                        children.sort(Comparator.comparing(child -> child.getFileName().toString()));
                        stack.push(children.iterator());
                    } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                        if (name.endsWith(".yml") || name.endsWith(".yaml")) return path;
                    }
                } catch (IOException error) { stats.skip(path, error instanceof java.nio.file.AccessDeniedException ? "access_denied" : "io_error"); }
                catch (java.nio.file.DirectoryIteratorException error) { stats.skip(path, "io_error"); }
                catch (SecurityException error) { stats.skip(path, "access_denied"); }
            }
            return null;
        }
    }

    private static final class Line {
        final String text;
        final int number;
        final long bytes;
        Line(String text, int number, long bytes) { this.text = text; this.number = number; this.bytes = bytes; }
    }

    private static final class LineReader implements AutoCloseable {
        final InputStream input;
        long offset;
        int line;
        LineReader(Path file, long offset, int line) throws IOException {
            FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
            try { channel.position(offset); input = new BufferedInputStream(Channels.newInputStream(channel)); }
            catch (IOException | RuntimeException error) { channel.close(); throw error; }
            this.offset = offset; this.line = line;
        }
        Line next() throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            long start = offset;
            int value;
            while ((value = input.read()) != -1) {
                if (++offset > SafeYamlSource.MAX_BYTES) throw new SafeYamlSource.Unavailable("too_large");
                if (value == '\n') break;
                if (value == '\r') {
                    input.mark(1);
                    if (input.read() == '\n') offset++; else input.reset();
                    break;
                }
                bytes.write(value);
            }
            if (offset == start && bytes.size() == 0) return null;
            String text = SafeYamlSource.decode(bytes.toByteArray());
            if (line == 1 && text.startsWith("\uFEFF")) text = text.substring(1);
            return new Line(text, line++, offset - start);
        }
        @Override public void close() throws IOException { input.close(); }
    }
}
