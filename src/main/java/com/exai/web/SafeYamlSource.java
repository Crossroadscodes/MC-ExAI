package com.exai.web;

import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Compose;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.common.FlowStyle;
import org.snakeyaml.engine.v2.comments.CommentType;
import org.snakeyaml.engine.v2.events.CommentEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.nodes.CollectionNode;
import org.snakeyaml.engine.v2.nodes.MappingNode;
import org.snakeyaml.engine.v2.nodes.Node;
import org.snakeyaml.engine.v2.nodes.NodeTuple;
import org.snakeyaml.engine.v2.nodes.ScalarNode;
import org.snakeyaml.engine.v2.nodes.SequenceNode;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class SafeYamlSource {
    static final long MAX_BYTES = 2_000_000L;
    private static final Map<String, Snapshot> CACHE = new LinkedHashMap<String, Snapshot>(16, 0.75f, true);
    private static long cachedBytes;

    private SafeYamlSource() {}

    static Loaded load(File file) throws IOException {
        return load(file, new Usage());
    }

    static Loaded load(File file, Usage usage) throws IOException {
        return load(file.getCanonicalFile().toPath(), usage, false);
    }

    static Snapshot loadForAgent(Path checkedPath) throws IOException {
        return load(checkedPath, new Usage(), true).snapshot;
    }

    private static Loaded load(Path path, Usage usage, boolean agent) throws IOException {
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile()) throw new Unavailable("unsafe_yaml");
        if (!Files.isReadable(path)) throw new Unavailable("access_denied");
        if (before.size() > MAX_BYTES) throw new Unavailable("too_large");
        String key = agent ? "agent:" + path : path.toString();
        synchronized (SafeYamlSource.class) {
            Snapshot snapshot = CACHE.get(key);
            if (snapshot != null && snapshot.size == before.size()
                    && snapshot.modified.equals(before.lastModifiedTime())
                    && java.util.Objects.equals(snapshot.fileKey, before.fileKey())) {
                usage.cacheHits++;
                return new Loaded(snapshot, true, 0);
            }
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_BYTES) throw new Unavailable("too_large");
                output.write(buffer, 0, count);
            }
            bytes = output.toByteArray();
        }
        usage.bytes += bytes.length;
        String raw = decode(bytes);
        if (raw.startsWith("\uFEFF")) raw = raw.substring(1);
        usage.parsed++;
        Snapshot snapshot = redact(raw, before, agent);
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!same(before, after)) throw new Unavailable("changed_during_read");
        synchronized (SafeYamlSource.class) {
            Snapshot previous = CACHE.put(key, snapshot);
            if (previous != null) cachedBytes -= previous.size;
            cachedBytes += snapshot.size;
            while (CACHE.size() > 64 || cachedBytes > 16L * 1024 * 1024) {
                String eldest = CACHE.keySet().iterator().next();
                cachedBytes -= CACHE.remove(eldest).size;
            }
        }
        return new Loaded(snapshot, false, bytes.length);
    }

    static String decode(byte[] bytes) throws Unavailable {
        for (byte value : bytes) if (value == 0) throw new Unavailable("binary");
        try { return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (CharacterCodingException error) { throw new Unavailable("invalid_encoding"); }
    }

    static boolean same(BasicFileAttributes first, BasicFileAttributes second) {
        return first.size() == second.size() && first.lastModifiedTime().equals(second.lastModifiedTime())
                && java.util.Objects.equals(first.fileKey(), second.fileKey());
    }

    private static Snapshot redact(String raw, BasicFileAttributes attributes, boolean agent) throws IOException {
        Redactor redactor = new Redactor(raw, agent);
        Map<Integer, Integer> comments = new LinkedHashMap<>();
        try {
            LoadSettings settings = LoadSettings.builder().setUseMarks(true).setMaxAliasesForCollections(50)
                    .setCodePointLimit((int) MAX_BYTES).build();
            for (Node document : new Compose(settings).composeAllFromString(raw)) redactor.visit(document, "", false, 0);
            if (agent) {
                LoadSettings commentSettings = LoadSettings.builder().setUseMarks(true).setParseComments(true)
                        .setCodePointLimit((int) MAX_BYTES).build();
                for (Event event : new Parse(commentSettings).parseString(raw)) {
                    if (event instanceof CommentEvent && ((CommentEvent) event).getCommentType() != CommentType.BLANK_LINE
                            && event.getStartMark().isPresent()) {
                        Mark mark = event.getStartMark().get();
                        comments.merge(mark.getLine(), mark.getColumn(), Math::min);
                    }
                }
            }
        } catch (Unavailable error) { throw error; }
        catch (RuntimeException error) { throw new Unavailable("invalid_yaml"); }
        catch (StackOverflowError error) { throw new Unavailable("unsafe_yaml"); }
        List<String> original = lines(raw);
        char[] output = raw.toCharArray();
        for (int index = redactor.hidden.nextSetBit(0); index >= 0; index = redactor.hidden.nextSetBit(index + 1)) {
            if (output[index] != '\n' && output[index] != '\r') output[index] = '*';
        }
        List<String> safe = lines(new String(output));
        List<String> secrets = new ArrayList<>(redactor.secrets);
        secrets.sort(Comparator.comparingInt(String::length).reversed());
        List<Boolean> masked = new ArrayList<>();
        for (int index = 0; index < safe.size(); index++) {
            String line = safe.get(index);
            String originalLine = original.get(index);
            Integer column = comments.get(index);
            if (column != null && column <= originalLine.codePointCount(0, originalLine.length())) {
                int end = originalLine.offsetByCodePoints(0, column);
                originalLine = originalLine.substring(0, end);
                line = line.substring(0, end);
            }
            for (String secret : secrets) line = line.replace(secret, "******");
            line = PluginConfigTool.redactSecretLine(line);
            safe.set(index, line);
            masked.add(!line.equals(originalLine));
        }
        return new Snapshot(attributes, Collections.unmodifiableList(safe), Collections.unmodifiableList(masked),
                Collections.unmodifiableList(redactor.sections));
    }

    private static List<String> lines(String text) throws IOException {
        List<String> result = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new StringReader(text))) {
            String line;
            while ((line = reader.readLine()) != null) result.add(line);
        }
        return result;
    }

    static synchronized void invalidate(File file) {
        try {
            String path = file.getCanonicalPath();
            Snapshot snapshot = CACHE.remove(path);
            if (snapshot != null) cachedBytes -= snapshot.size;
            snapshot = CACHE.remove("agent:" + path);
            if (snapshot != null) cachedBytes -= snapshot.size;
        } catch (IOException error) { clearCache(); }
    }

    static synchronized void clearCache() { CACHE.clear(); cachedBytes = 0; }

    static final class Loaded {
        final Snapshot snapshot;
        final boolean cached;
        final long bytes;
        Loaded(Snapshot snapshot, boolean cached, long bytes) { this.snapshot = snapshot; this.cached = cached; this.bytes = bytes; }
    }

    static final class Usage {
        int parsed;
        int cacheHits;
        long bytes;
    }

    static final class Snapshot {
        final long size;
        final FileTime modified;
        final Object fileKey;
        final List<String> lines;
        final List<Boolean> masked;
        final List<Section> sections;
        Snapshot(BasicFileAttributes attributes, List<String> lines, List<Boolean> masked, List<Section> sections) {
            this.size = attributes.size(); this.modified = attributes.lastModifiedTime(); this.fileKey = attributes.fileKey();
            this.lines = lines; this.masked = masked;
            this.sections = sections;
        }
    }

    static final class Section {
        final int first;
        final int end;
        final boolean mapping;

        Section(int first, int end, boolean mapping) {
            this.first = first;
            this.end = end;
            this.mapping = mapping;
        }
    }

    static final class Unavailable extends IOException {
        final String reason;
        Unavailable(String reason) { super(reason); this.reason = reason; }
    }

    private static final class Redactor {
        final String raw;
        final boolean agent;
        final BitSet hidden = new BitSet();
        final List<Section> sections = new ArrayList<>();
        int[] offsets;
        final Set<String> secrets = new LinkedHashSet<>();
        final Set<Node> normal = Collections.newSetFromMap(new IdentityHashMap<Node, Boolean>());
        final Set<Node> sensitive = Collections.newSetFromMap(new IdentityHashMap<Node, Boolean>());
        int visited;
        final int codePoints;

        Redactor(String raw, boolean agent) {
            this.raw = raw;
            this.agent = agent;
            this.codePoints = agent ? raw.codePointCount(0, raw.length()) : 0;
        }

        void visit(Node node, String path, boolean inherited, int depth) throws Unavailable {
            if (node == null) return;
            if (depth > 64 || ++visited > 20000) throw new Unavailable("unsafe_yaml");
            boolean secret = inherited || PluginConfigTool.isSecretPath(path) || (agent && isAgentSecret(path));
            if (!(secret ? sensitive : normal).add(node)) return;
            if (secret) {
                if (!node.getStartMark().isPresent() || !node.getEndMark().isPresent()) throw new Unavailable("unsafe_yaml");
                mask(node.getStartMark().get(), node.getEndMark().get());
            }
            if (node instanceof MappingNode) {
                for (NodeTuple tuple : ((MappingNode) node).getValue()) {
                    if (!(tuple.getKeyNode() instanceof ScalarNode)) throw new Unavailable("unsafe_yaml");
                    if (agent && !secret) addSection(tuple);
                    String key = ((ScalarNode) tuple.getKeyNode()).getValue();
                    visit(tuple.getValueNode(), path.isEmpty() ? key : path + "." + key, secret, depth + 1);
                }
            } else if (node instanceof SequenceNode) {
                for (Node child : ((SequenceNode) node).getValue()) visit(child, path, secret, depth + 1);
            } else if (node instanceof ScalarNode && secret) {
                for (String line : ((ScalarNode) node).getValue().split("\\R")) if (!line.trim().isEmpty()) secrets.add(line.trim());
            }
        }

        private void addSection(NodeTuple tuple) {
            Node key = tuple.getKeyNode();
            Node value = tuple.getValueNode();
            if (!(value instanceof CollectionNode) || !key.getStartMark().isPresent()
                    || !value.getStartMark().isPresent() || !value.getEndMark().isPresent()) return;
            Mark start = key.getStartMark().get();
            Mark end = value.getEndMark().get();
            if (value.getStartMark().get().getIndex() < start.getIndex()) return;
            int last = end.getLine();
            if (end.getColumn() > 0 && (end.getIndex() == codePoints
                    || ((CollectionNode<?>) value).getFlowStyle() == FlowStyle.FLOW)) last++;
            if (last > start.getLine() + 1) sections.add(new Section(start.getLine(), last, value instanceof MappingNode));
        }

        private static boolean isAgentSecret(String path) {
            int start = path.lastIndexOf('.') + 1;
            String key = path.substring(start).toLowerCase(java.util.Locale.ROOT).replace("-", "").replace("_", "");
            return key.equals("pass") || key.equals("auth") || key.equals("authorization") || key.equals("cookie")
                    || key.equals("connectionstring") || key.equals("dsn") || key.equals("licensekey")
                    || key.endsWith("privatekey") || key.endsWith("accesskey") || key.endsWith("sessionid")
                    || key.contains("密码") || key.contains("令牌") || key.contains("密钥") || key.contains("口令");
        }

        private void mask(Mark start, Mark end) throws Unavailable {
            try {
                if (offsets == null) {
                    offsets = new int[raw.codePointCount(0, raw.length()) + 1];
                    int position = 0;
                    for (int index = 0; index < offsets.length; index++) {
                        offsets[index] = position;
                        if (position < raw.length()) position += Character.charCount(raw.codePointAt(position));
                    }
                }
                hidden.set(offsets[start.getIndex()], offsets[end.getIndex()]);
            } catch (RuntimeException error) { throw new Unavailable("unsafe_yaml"); }
        }
    }
}
