package com.exai.web;

import com.google.gson.JsonObject;
import com.exai.service.ReadOnlyRagAgent;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;

import static org.junit.Assert.*;

public class RagAgentConfigFilesTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void filtersFilesAndRedactsBeforeSearchAndRead() throws Exception {
        Path root = temp.newFolder("plugins").toPath().toRealPath();
        String allowed = "Example/settings.yml";
        byte[] original = ("# mercenary private-comment\nmercenary: true # inline-private\n"
                + "password: private-password\npass: another-password\ncopy: another-password\n"
                + "url: https://admin:private-url@example.test\nprivate-key: key-material\n").getBytes(StandardCharsets.UTF_8);
        write(root, allowed, original);
        write(root, "Other/settings.yml", "mercenary: private-file\n".getBytes(StandardCharsets.UTF_8));
        write(root, "Example/broken.yml", "mercenary: [\n".getBytes(StandardCharsets.UTF_8));
        write(root, "ExAI/config.yml", "mercenary: private-exai\n".getBytes(StandardCharsets.UTF_8));
        List<String> paths = new ArrayList<>(Arrays.asList(allowed, "Example/broken.yml", "ExAI/config.yml"));
        RagAgentConfigFiles sources = new RagAgentConfigFiles(root, root.resolve("ExAI"), () -> paths);

        assertEquals(1, sources.search(Collections.singletonList("mercenary"), Long.MAX_VALUE).getAsJsonArray("results").size());
        JsonObject noMatches = sources.search(Collections.singletonList("private"), Long.MAX_VALUE);
        assertEquals(0, noMatches.getAsJsonArray("results").size());
        assertEquals(3, noMatches.get("configured_paths").getAsInt());
        assertEquals(2, noMatches.get("allowlisted_files").getAsInt());
        assertEquals(1, noMatches.get("scanned_files").getAsInt());
        assertEquals(1, noMatches.get("skipped_files").getAsInt());
        String visible = sources.read(allowed, 4).get("text").getAsString();
        assertTrue(visible.contains("mercenary: true"));
        for (String secret : Arrays.asList("private-comment", "inline-private", "private-password", "another-password",
                "private-url", "key-material")) assertFalse(visible.contains(secret));
        for (String file : Arrays.asList("Other/settings.yml", "../Example/settings.yml", "Example/broken.yml", "ExAI/config.yml")) {
            assertEquals("", sources.read(file, 1).get("text").getAsString());
        }
        paths.remove(allowed);
        assertFalse(sources.isAllowed(allowed));
        assertEquals("", sources.read(allowed, 2).get("text").getAsString());
        assertArrayEquals(original, Files.readAllBytes(root.resolve(allowed)));
    }

    @Test public void explicitlyListedSymlinksStillCannotBeRead() throws Exception {
        Path root = temp.newFolder("plugins").toPath().toRealPath();
        Path external = temp.newFile("outside.yml").toPath();
        try { Files.createSymbolicLink(root.resolve("linked.yml"), external); }
        catch (IOException | UnsupportedOperationException | SecurityException error) { Assume.assumeNoException(error); }
        RagAgentConfigFiles sources = new RagAgentConfigFiles(root, root.resolve("ExAI"),
                () -> Collections.singletonList("linked.yml"));
        assertFalse(sources.isAllowed("linked.yml"));
        assertEquals("", sources.read("linked.yml", 1).get("text").getAsString());
    }

    @Test public void folderSelectionIncludesNestedYamlAndExcludesConfigEvenWhenPreviouslyListed() throws Exception {
        Path root = temp.newFolder("plugins").toPath().toRealPath();
        byte[] content = "feature: enabled\n".getBytes(StandardCharsets.UTF_8);
        for (String path : Arrays.asList("Example/settings.yml", "Example/deep/options.YAML",
                "Example/config.yml", "Example/deep/CONFIG.YAML", "Example/deep/readme.txt", "Other/options.yml")) {
            write(root, path, content);
        }
        List<String> oldAllowlist = Arrays.asList("Example/config.yml", "Example/deep/CONFIG.YAML");
        RagAgentConfigFiles sources = new RagAgentConfigFiles(root, root.resolve("ExAI"), () -> oldAllowlist);
        assertEquals(new HashSet<>(Arrays.asList("Example/settings.yml", "Example/deep/options.YAML")),
                sources.eligibleFilesIn("Example"));
        assertTrue(sources.eligibleFilesIn("Example/../Other").isEmpty());
        assertTrue(RagAgentConfigFiles.normalizedPaths(oldAllowlist).isEmpty());
        for (String path : oldAllowlist) {
            assertFalse(sources.isAllowed(path));
            assertEquals("", sources.read(path, 1).get("text").getAsString());
        }
        JsonObject blocked = sources.search(Collections.singletonList("feature"), Long.MAX_VALUE);
        assertEquals(0, blocked.getAsJsonArray("results").size());
        assertEquals(2, blocked.get("configured_paths").getAsInt());
        assertEquals(0, blocked.get("allowlisted_files").getAsInt());
        assertEquals(0, blocked.get("scanned_files").getAsInt());
    }

    @Test public void readsSevenLinesAndSuggestsMoreWhenTheItemBlockContinues() throws Exception {
        Path root = temp.newFolder("plugins").toPath().toRealPath();
        String file = "Example/items.yml";
        write(root, file, ("Item:\n  Id: DIAMOND\n  Display: Test\n  Description: Example\n  Lore:\n"
                + "  - '{\"color\":\"#FF00FF\",\"text\":\"Unlocks expeditions\"}' # private-comment\n"
                + "  password: private-value\n  Options:\n    Unbreakable: true\nOther:\n  Id: GOLD\n").getBytes(StandardCharsets.UTF_8));
        RagAgentConfigFiles sources = new RagAgentConfigFiles(root, root.resolve("ExAI"),
                () -> Collections.singletonList(file));

        JsonObject atStart = sources.read(file, 1);
        assertEquals(1, atStart.get("start_line").getAsInt());
        assertEquals(4, atStart.get("end_line").getAsInt());
        assertEquals(5, atStart.get("next_line").getAsInt());
        JsonObject result = sources.read(file, 4);
        String text = result.get("text").getAsString();
        assertFalse(result.has("lines"));
        assertFalse(result.get("block_complete").getAsBoolean());
        assertEquals(9, result.get("block_end").getAsInt());
        assertEquals(1, result.get("start_line").getAsInt());
        assertEquals(7, result.get("end_line").getAsInt());
        assertEquals(8, result.get("next_line").getAsInt());
        assertTrue(result.get("context_hint").getAsString().contains("search for relevant keys"));
        assertTrue(text.startsWith("Item:\n  Id: DIAMOND\n  Display: Test\n  Description: Example\n  Lore:\n"));
        assertTrue(text.endsWith("\n"));
        assertTrue(text.contains("#FF00FF"));
        assertTrue(text.contains("Unlocks expeditions"));
        assertFalse(text.contains("private-comment"));
        assertFalse(text.contains("private-value"));
        assertFalse(text.contains("Other:"));
        assertTrue(sources.read(file, 4, 8).get("text").getAsString().contains("Unbreakable: true"));
        JsonObject loreHit = sources.read(file, 6);
        assertEquals(1, loreHit.get("block_start").getAsInt());
        assertEquals(9, loreHit.get("block_end").getAsInt());
        assertFalse(loreHit.get("block_complete").getAsBoolean());
        JsonObject selected = sources.readSelected(file, 6, 16000);
        assertTrue(selected.get("block_complete").getAsBoolean());
        assertEquals(1, selected.get("start_line").getAsInt());
        assertEquals(9, selected.get("end_line").getAsInt());
        assertFalse(selected.toString().contains("private-value"));
        assertFalse(selected.toString().contains("Other:"));
        assertFalse(sources.readSelected(file, 6, 50).get("block_complete").getAsBoolean());
    }

    @Test public void paginatesLongBlocksAndStopsBeforeTheNextItem() throws Exception {
        Path root = temp.newFolder("plugins").toPath().toRealPath();
        String file = "Example/items.yml";
        StringBuilder yaml = new StringBuilder("Item:\n");
        for (int i = 0; i < 50; i++) yaml.append("  option").append(i).append(": public\n");
        yaml.append("Other:\n  option: other\n");
        write(root, file, yaml.toString().getBytes(StandardCharsets.UTF_8));
        RagAgentConfigFiles sources = new RagAgentConfigFiles(root, root.resolve("ExAI"),
                () -> Collections.singletonList(file));

        JsonObject first = sources.readSelected(file, 46, 16000);
        assertFalse(first.get("block_complete").getAsBoolean());
        assertEquals(43, first.get("start_line").getAsInt());
        assertEquals(49, first.get("end_line").getAsInt());
        assertEquals(50, first.get("next_line").getAsInt());
        assertEquals(22, first.get("previous_start_line").getAsInt());
        JsonObject preceding = sources.read(file, 46, first.get("previous_start_line").getAsInt());
        assertEquals(22, preceding.get("start_line").getAsInt());
        assertEquals(42, preceding.get("end_line").getAsInt());
        JsonObject second = sources.read(file, 46, first.get("next_line").getAsInt());
        assertFalse(second.has("next_line"));
        assertEquals(50, second.get("start_line").getAsInt());
        assertEquals(51, second.get("end_line").getAsInt());
        assertTrue(second.get("text").getAsString().contains("  option49: public"));
        assertFalse(second.get("text").getAsString().contains("Other:"));
    }

    @Test public void listsAndSearchesOnlyAllowlistedFilesWithinTheRequestedScope() throws Exception {
        Path root = temp.newFolder("plugins").toPath().toRealPath();
        byte[] contents = "name: Mercenary\nflag: mercenary enabled\nmore: mercenary enabled\n".getBytes(StandardCharsets.UTF_8);
        write(root, "Example/items/public.yml", contents);
        write(root, "Example/items/private.yml", contents);
        write(root, "ExamplePlus/items/public.yml", contents);
        write(root, "Example/items/broken.yml", "x: [\n".getBytes(StandardCharsets.UTF_8));
        write(root, "Example/items/config.yml", contents);
        List<String> allowlist = Arrays.asList("Example/items/public.yml", "ExamplePlus/items/public.yml",
                "Example/items/broken.yml", "Example/items/config.yml");
        RagAgentConfigFiles sources = new RagAgentConfigFiles(root, root.resolve("ExAI"), () -> allowlist);
        ReadOnlyRagAgent.Query paths = new ReadOnlyRagAgent.Query(Collections.singletonList("ITEMS"), "Example", "",
                true, false, false, 20);
        JsonObject listing = sources.listFiles(paths, Long.MAX_VALUE);
        assertEquals(2, listing.getAsJsonArray("files").size());
        assertTrue(listing.toString().contains("broken.yml"));
        assertFalse(listing.toString().contains("ExamplePlus"));
        assertFalse(listing.toString().contains("private.yml"));
        assertFalse(listing.toString().contains("config.yml"));

        ReadOnlyRagAgent.Query text = new ReadOnlyRagAgent.Query(Arrays.asList("mercenary", "enabled"), "Example", "",
                true, true, false, 20);
        JsonObject result = sources.search(text, Long.MAX_VALUE);
        assertEquals(1, result.get("matched_files").getAsInt());
        assertEquals(1, result.getAsJsonArray("results").size());
        assertEquals(2, result.getAsJsonArray("results").get(0).getAsJsonObject().get("line").getAsInt());
    }

    @Test public void ripgrepPrefiltersOnlyExplicitFilesAndJavaStillFiltersTheHits() throws Exception {
        Path root = temp.newFolder("plugins").toPath().toRealPath();
        String approved = "Example/items/public.yml";
        String other = "Example/items/unapproved.yml";
        String unrelated = "Example/items/other.yml";
        byte[] text = "name: 濯经秋\npassword: private-marker\nflags: mercenary active\n".getBytes(StandardCharsets.UTF_8);
        write(root, approved, text);
        write(root, other, text);
        write(root, unrelated, "name: other\n".getBytes(StandardCharsets.UTF_8));
        List<String> allowlist = Arrays.asList(approved, unrelated);
        RagAgentConfigFiles baseline = new RagAgentConfigFiles(root, root.resolve("ExAI"), () -> allowlist);
        RagAgentConfigFiles accelerated = new RagAgentConfigFiles(root, root.resolve("ExAI"), () -> allowlist, () -> "rg");
        ReadOnlyRagAgent.Query query = new ReadOnlyRagAgent.Query(Arrays.asList("濯经秋", "private-marker"),
                "Example/items", "", false, false, false, 20);
        JsonObject result = accelerated.search(query, Long.MAX_VALUE);
        assertEquals(baseline.search(query, Long.MAX_VALUE).get("results"), result.get("results"));
        assertEquals(1, result.getAsJsonArray("results").size());
        assertEquals(approved, result.getAsJsonArray("results").get(0).getAsJsonObject().get("file").getAsString());
        assertFalse(result.toString().contains("private-marker"));
        Assume.assumeTrue("ripgrep is not available", "ripgrep_prefilter".equals(result.get("search_backend").getAsString()));
        assertEquals(Collections.singleton(root.resolve(approved)), RipgrepSearch.candidates(root, "rg", query.keywords,
                false, new HashSet<>(Arrays.asList(root.resolve(approved), root.resolve(unrelated))), Long.MAX_VALUE));
    }

    private static void write(Path root, String path, byte[] contents) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.write(file, contents);
    }
}
