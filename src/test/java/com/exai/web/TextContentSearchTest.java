package com.exai.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.*;

public class TextContentSearchTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private File root;
    @Before public void setup() throws Exception { root = temp.newFolder("plugins"); SafeYamlSource.clearCache(); }
    @After public void teardown() { SafeYamlSource.clearCache(); }

    private Path write(String name, String text) throws Exception {
        Path file = new File(root, name).toPath();
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        return file;
    }
    private JsonObject query(String text) { JsonObject args = new JsonObject(); args.addProperty("keyword", text); return args; }
    private JsonObject search(JsonObject args) throws Exception { return TextContentSearch.search(root, root, args); }
    private JsonArray hits(JsonObject args) throws Exception { return search(args).getAsJsonArray("results"); }

    @Test public void onlyCandidateFilesAreParsedAndWarmSearchUsesSafeCache() throws Exception {
        for (int index = 0; index < 50; index++) write(String.format("First/%03d.yml", index), "broken: [\n");
        write("Second/config.yml", "label: 佣兵\n# mercenary\n");
        JsonObject args = query("佣兵");
        JsonObject cold = search(args);
        assertEquals(51, cold.get("scanned_files").getAsInt());
        assertEquals(1, cold.get("candidate_files").getAsInt());
        assertEquals(1, cold.get("parsed_files").getAsInt());
        assertEquals(0, cold.get("skipped_files").getAsInt());
        assertTrue(cold.get("complete").getAsBoolean());
        JsonObject warm = search(args);
        assertEquals(0, warm.get("parsed_files").getAsInt());
        assertEquals(1, warm.get("cache_hits").getAsInt());
        assertEquals(cold.get("results"), warm.get("results"));
    }

    @Test public void supportsLiteralRegexCaseAndAllMatchingOnOneLine() throws Exception {
        write("Example/config.yml", "name: Mercenary123\nother: 佣兵\nliteral: 'a.b'\n");
        JsonObject args = query("mercenary"); assertEquals(1, hits(args).size());
        args.addProperty("case_sensitive", true); assertEquals(0, hits(args).size());
        args = query("^name:\\s+Mercenary\\d+$"); args.addProperty("regex", true); assertEquals(1, hits(args).size());
        args = new JsonObject(); JsonArray terms = new JsonArray(); terms.add("name"); terms.add("Mercenary");
        args.add("keywords", terms); args.addProperty("match_mode", "all"); assertEquals(1, hits(args).size());
        terms.remove(1); terms.add("佣兵"); assertEquals(0, hits(args).size());
        args = query("a.b"); assertEquals(1, hits(args).size());
    }

    @Test public void badRegexFailsBeforeAnyFilesystemOrBukkitAccess() throws Exception {
        for (String expression : new String[]{"[", "(?=mercenary)", "(a)\\1"}) {
            JsonObject args = query(expression); args.addProperty("regex", true);
            JsonObject result = PluginConfigTool.executeTool("", "search_config", args);
            assertEquals("INVALID_REGEX", result.get("error_code").getAsString());
            assertFalse(result.toString().contains(expression));
        }
    }

    @Test public void secretOnlyMatchesAreSuppressedAndSecretKeysHaveSafePreviews() throws Exception {
        write("Example/config.yml", "password: hidden-private\napiKey: |\n  block-private\n# copied hidden-private\n");
        assertEquals(0, hits(query("hidden-private")).size());
        assertEquals(0, hits(query("block-private")).size());
        JsonArray result = hits(query("password"));
        assertEquals(1, result.size());
        assertTrue(result.get(0).getAsJsonObject().get("masked").getAsBoolean());
        assertFalse(result.toString().contains("hidden-private"));
    }

    @Test public void pagesResumeByBytePositionWithUtf8BomCrLfAndNoDuplicates() throws Exception {
        write("Example/a.yml", "\uFEFFfirst: 佣兵\r\nsecond: 佣兵😀\r\nthird: 佣兵\r\n");
        write("Example/b.yml", "fourth: 佣兵\n");
        JsonObject args = query("佣兵"); args.addProperty("limit", 1);
        Set<String> seen = new HashSet<>();
        int pages = 0;
        while (true) {
            JsonObject page = search(args);
            for (JsonElement value : page.getAsJsonArray("results")) {
                JsonObject hit = value.getAsJsonObject();
                assertTrue(seen.add(hit.get("file").getAsString() + ":" + hit.get("line").getAsInt()));
            }
            if (!page.has("next_cursor")) { assertTrue(page.get("complete").getAsBoolean()); break; }
            args.add("cursor", page.get("next_cursor"));
            assertTrue(++pages < 10);
        }
        assertEquals(4, seen.size());
    }

    @Test public void fileOverviewPagesFindNestedFilesAfterAMatchHeavyMainConfig() throws Exception {
        StringBuilder main = new StringBuilder();
        for (int i = 0; i < 60; i++) main.append("# command option\n");
        write("CMI/config.yml", main.toString());
        write("CMI/settings/Alias.yml", "home: true\nalias: home\ncommand: home\n");
        write("CMI/settings/CommandNames.yml", "unrelated: true\n");
        write("CMI/settings/events/Modules.yml", "password: command-private\ncommand: audit\n");
        write("Other/commands.yml", "command: elsewhere\n");
        File directory = new File(root, "CMI");
        JsonObject args = query("command|alias");
        args.addProperty("regex", true);
        args.addProperty("limit", 2);
        args.addProperty("result_mode", "files");

        JsonObject first = TextContentSearch.search(root, directory, args);
        JsonArray firstHits = first.getAsJsonArray("results");
        assertEquals("directory", first.get("scope_type").getAsString());
        assertEquals(2, firstHits.size());
        assertEquals("CMI/config.yml", firstHits.get(0).getAsJsonObject().get("file").getAsString());
        JsonObject alias = firstHits.get(1).getAsJsonObject();
        assertEquals("CMI/settings/Alias.yml", alias.get("file").getAsString());
        assertEquals("line", alias.get("match_type").getAsString());
        assertEquals(2, alias.get("line").getAsInt());
        assertEquals("alias: home", alias.get("text").getAsString());
        assertFalse(first.get("scan_complete").getAsBoolean());

        args.add("cursor", first.get("next_cursor"));
        JsonObject second = TextContentSearch.search(root, directory, args);
        JsonArray secondHits = second.getAsJsonArray("results");
        assertTrue(second.get("scan_complete").getAsBoolean());
        assertEquals(1, secondHits.size());
        JsonObject module = secondHits.get(0).getAsJsonObject();
        assertEquals("CMI/settings/events/Modules.yml", module.get("file").getAsString());
        assertEquals("line", module.get("match_type").getAsString());
        assertEquals(2, module.get("line").getAsInt());
        assertFalse(second.toString().contains("command-private"));

        args.addProperty("result_mode", "lines");
        try { TextContentSearch.search(root, directory, args); fail(); }
        catch (TextContentSearch.SearchFailure error) { assertEquals("INVALID_CURSOR", error.code); }
    }

    @Test public void unscopedFileSearchFindsMatchesAcrossPluginsAndPages() throws Exception {
        write("First/settings/defaults.yml", "mercenary: true\n");
        write("Other/deep/settings.yml", "label: 佣兵\n");
        write("Unrelated/config.yml", "enabled: true\n");
        JsonObject args = new JsonObject();
        JsonArray keywords = new JsonArray();
        keywords.add("佣兵");
        keywords.add("mercenary");
        args.add("keywords", keywords);
        args.addProperty("result_mode", "files");
        args.addProperty("limit", 1);
        File scope = ConfigPaths.searchScope(root, "", "");

        JsonObject first = TextContentSearch.search(root, scope, args);
        assertEquals("", first.get("scope").getAsString());
        assertEquals("First/settings/defaults.yml", first.getAsJsonArray("results")
                .get(0).getAsJsonObject().get("file").getAsString());
        assertFalse(first.get("scan_complete").getAsBoolean());

        args.add("cursor", first.get("next_cursor"));
        JsonObject second = TextContentSearch.search(root, scope, args);
        assertEquals("Other/deep/settings.yml", second.getAsJsonArray("results")
                .get(0).getAsJsonObject().get("file").getAsString());
        args.add("cursor", second.get("next_cursor"));
        JsonObject last = TextContentSearch.search(root, scope, args);
        assertTrue(last.get("scan_complete").getAsBoolean());
        assertEquals(0, last.getAsJsonArray("results").size());
    }

    @Test public void cursorRejectsChangesDifferentQueriesTamperingAndDeletion() throws Exception {
        Path file = write("Example/a.yml", "first: target\nsecond: target\n");
        JsonObject args = query("target"); args.addProperty("limit", 1);
        String cursor = search(args).get("next_cursor").getAsString();
        args.addProperty("cursor", cursor); args.addProperty("keyword", "other"); assertFailure(args, "INVALID_CURSOR");
        args.addProperty("keyword", "target"); args.addProperty("cursor", cursor + "x"); assertFailure(args, "INVALID_CURSOR");
        args.addProperty("cursor", cursor);
        Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 5000));
        assertFailure(args, "SEARCH_CHANGED");
        Files.delete(file); assertFailure(args, "SEARCH_CHANGED");
    }

    private void assertFailure(JsonObject args, String code) throws Exception {
        try { search(args); fail(); } catch (TextContentSearch.SearchFailure error) { assertEquals(code, error.code); }
    }

    @Test public void nonMatchingFilesDoNotStopSearchAtAHundredFiles() throws Exception {
        for (int index = 0; index < 120; index++) write("First/" + index + ".yml", "label: nothing\n");
        write("Last/deep/items.yml", "label: target\n");
        JsonObject page = search(query("target"));
        assertEquals(121, page.get("scanned_files").getAsInt());
        assertEquals(1, page.getAsJsonArray("results").size());
        assertEquals("Last/deep/items.yml", page.getAsJsonArray("results").get(0).getAsJsonObject().get("file").getAsString());
        assertTrue(page.get("complete").getAsBoolean());
        assertFalse(page.has("next_cursor"));
    }

    @Test public void optionalRipgrepOnlyPrefiltersAndKeepsJavaValidationAndPagination() throws Exception {
        write("Example/a.yml", "password: private-marker\n");
        write("Example/b.YAML", "label: -FLAG\nstaged: more\n");
        write("Example/c.yml", "label: -flag\nother: nothing\n");
        write("Example/d.txt", "label: -flag\n");
        write("Example/e.yml", "label: nothing\n");
        JsonObject args = query("-flag");
        args.addProperty("result_mode", "files");
        args.addProperty("limit", 1);
        TextContentSearch.Request request = TextContentSearch.Request.parse(args);
        JsonObject baseline = TextContentSearch.search(root, root, request);
        JsonObject accelerated = TextContentSearch.searchForAdmin(root, root, request, "rg");
        org.junit.Assume.assumeTrue("ripgrep is not available", "ripgrep_prefilter".equals(accelerated.get("search_backend").getAsString()));
        assertEquals(baseline.get("results"), accelerated.get("results"));
        assertEquals("Example/b.YAML", accelerated.getAsJsonArray("results").get(0).getAsJsonObject().get("file").getAsString());
        assertEquals("result_limit", accelerated.get("pause_reason").getAsString());
        args.add("cursor", accelerated.get("next_cursor"));
        JsonObject next = TextContentSearch.searchForAdmin(root, root, TextContentSearch.Request.parse(args), "rg");
        assertEquals("java", next.get("search_backend").getAsString());
        assertEquals("Example/c.yml", next.getAsJsonArray("results").get(0).getAsJsonObject().get("file").getAsString());

        JsonObject secret = TextContentSearch.searchForAdmin(root, root, TextContentSearch.Request.parse(query("private-marker")), "rg");
        assertEquals("ripgrep_prefilter", secret.get("search_backend").getAsString());
        assertEquals(0, secret.getAsJsonArray("results").size());
        assertFalse(secret.toString().contains("private-marker"));
    }

    @Test public void missingRipgrepFallsBackToJava() throws Exception {
        write("Example/settings.yml", "label: target\n");
        String unavailable = new File(root, "unavailable-rg").getAbsolutePath();
        JsonObject page = TextContentSearch.searchForAdmin(root, root, TextContentSearch.Request.parse(query("target")), unavailable);
        assertEquals("java", page.get("search_backend").getAsString());
        assertEquals(1, page.getAsJsonArray("results").size());
    }

    @Test public void listsYamlPathsWithoutParsingContentsAndCanThenSearchTheSelectedPlugin() throws Exception {
        write("MythicMobs/items/invalid.yml", "feature: [\n");
        write("MythicMobs/items/nested/gear.YAML", "feature: expedition\n");
        write("MythicMobs/items/readme.txt", "feature: expedition\n");
        write("Other/config.yml", "feature: expedition\n");
        JsonObject args = query("items");
        args.addProperty("limit", 1);
        JsonObject first = TextContentSearch.listFiles(root, root, TextContentSearch.Request.parseListing(args));
        assertEquals("MythicMobs/items/invalid.yml", first.getAsJsonArray("files").get(0).getAsString());
        assertFalse(first.get("scan_complete").getAsBoolean());
        args.add("cursor", first.get("next_cursor"));
        JsonObject second = TextContentSearch.listFiles(root, root, TextContentSearch.Request.parseListing(args));
        assertEquals("MythicMobs/items/nested/gear.YAML", second.getAsJsonArray("files").get(0).getAsString());
        assertTrue(second.get("scan_complete").getAsBoolean());

        try { search(args); fail(); }
        catch (TextContentSearch.SearchFailure error) { assertEquals("INVALID_CURSOR", error.code); }

        File plugin = new File(root, "MythicMobs");
        JsonObject listing = TextContentSearch.listFiles(root, plugin, TextContentSearch.Request.parseListing(new JsonObject()));
        assertEquals(2, listing.getAsJsonArray("files").size());
        JsonObject scoped = TextContentSearch.search(root, plugin, query("expedition"));
        assertEquals(1, scoped.getAsJsonArray("results").size());
        assertEquals("MythicMobs/items/nested/gear.YAML",
                scoped.getAsJsonArray("results").get(0).getAsJsonObject().get("file").getAsString());
    }

    @Test public void byteBudgetYieldsContinuationsWithinAFile() throws Exception {
        write("Example/0.yml", "first: target\nsecond: target\nthird: target\n");
        JsonObject args = query("target");
        JsonObject first = TextContentSearch.search(root, new File(root, "Example/0.yml"), TextContentSearch.Request.parse(args), 10L);
        assertEquals("byte_budget", first.get("pause_reason").getAsString());
        assertEquals(1, first.getAsJsonArray("results").size());
        args.add("cursor", first.get("next_cursor"));
        JsonObject next = TextContentSearch.search(root, new File(root, "Example/0.yml"), TextContentSearch.Request.parse(args), 1000L);
        assertEquals(2, next.getAsJsonArray("results").size());
        assertTrue(next.get("complete").getAsBoolean());
    }

    @Test public void fileModeStopsOnMatchingFilesAndOffersAContinuation() throws Exception {
        write("First/a.yml", "label: nothing\n");
        write("First/b.yml", "label: nothing\n");
        write("First/c.yml", "first: target\nsecond: target\n");
        write("First/d.yml", "first: target\n");
        write("Last/items.yml", "first: target\n");
        JsonObject args = query("target");
        args.addProperty("result_mode", "files");
        args.addProperty("limit", 2);
        JsonObject first = search(args);
        assertEquals(4, first.get("scanned_files").getAsInt());
        assertEquals(2, first.get("matched_files").getAsInt());
        assertEquals("result_limit", first.get("pause_reason").getAsString());
        assertFalse(first.get("scan_complete").getAsBoolean());
        args.add("cursor", first.get("next_cursor"));
        JsonObject next = search(args);
        assertTrue(next.get("scan_complete").getAsBoolean());
        assertEquals("Last/items.yml", next.getAsJsonArray("results").get(0).getAsJsonObject().get("file").getAsString());
    }

    @Test public void earlyExitDoesNotParseLaterFilesAndZeroWidthMatchesOncePerLine() throws Exception {
        write("a.yml", "label: target\n"); write("z/config.yml", "label: target\n");
        JsonObject args = query("target"); args.addProperty("limit", 1);
        JsonObject page = search(args);
        assertEquals(1, page.get("scanned_files").getAsInt());
        assertEquals(1, page.get("parsed_files").getAsInt());
        args = query("^"); args.addProperty("regex", true);
        assertEquals(2, hits(args).size());
    }

    @Test public void longLinesAreMatchedBeforeSnippetTruncation() throws Exception {
        StringBuilder text = new StringBuilder("label: ");
        for (int index = 0; index < 10000; index++) text.append('x');
        text.append("target\n"); write("Example/config.yml", text.toString());
        JsonObject hit = hits(query("target")).get(0).getAsJsonObject();
        assertTrue(hit.get("text").getAsString().contains("target"));
        assertTrue(hit.get("text").getAsString().length() <= 160);
        assertTrue(hit.get("truncated").getAsBoolean());
    }

    @Test public void skipsUnsafeCandidateFilesWithoutReturningRawContents() throws Exception {
        write("Example/bad.yml", "password: target-private\nbroken: [\n");
        Files.write(write("Example/binary.yml", ""), new byte[]{'t', 'a', 'r', 'g', 'e', 't', 0});
        Files.write(write("Example/encoding.yml", ""), new byte[]{(byte) 0xc3, (byte) 0x28});
        Path large = write("Example/large.yml", "");
        try (RandomAccessFile file = new RandomAccessFile(large.toFile(), "rw")) { file.setLength(2_000_001); }
        JsonObject page = search(query("target"));
        assertEquals(0, page.getAsJsonArray("results").size());
        assertEquals(4, page.get("skipped_files").getAsInt());
        for (String reason : new String[]{"invalid_yaml", "binary", "invalid_encoding", "too_large"}) assertEquals(1, page.getAsJsonObject("skipped_counts").get(reason).getAsInt());
        assertFalse(page.toString().contains("target-private"));
        assertTrue(page.get("scan_complete").getAsBoolean());
        assertFalse(page.get("complete").getAsBoolean());
    }

    @Test public void directoryScopesAndOutsidePathsAreEnforced() throws Exception {
        write("First/config.yml", "label: target\n"); write("Second/config.yml", "label: target\n");
        assertEquals(1, TextContentSearch.search(root, new File(root, "First"), query("target")).getAsJsonArray("results").size());
        try { TextContentSearch.search(root, temp.getRoot(), query("target")); fail(); }
        catch (SecurityException expected) { }
    }

    @Test public void traversalDoesNotFollowSymbolicLinkAncestors() throws Exception {
        write("Real/config.yml", "label: target\n");
        Path alias = new File(root, "Alias").toPath();
        try { Files.createSymbolicLink(alias, new File(root, "Real").toPath()); }
        catch (UnsupportedOperationException | java.io.IOException | SecurityException error) { org.junit.Assume.assumeNoException(error); }
        JsonObject output = TextContentSearch.search(root, alias.resolve("config.yml").toFile(), query("target"));
        assertEquals(0, output.getAsJsonArray("results").size());
        assertEquals(1, output.getAsJsonObject("skipped_counts").get("symbolic_link").getAsInt());
    }

    @Test public void literalPunctuationAndPathologicalRegexHaveBoundedResults() throws Exception {
        write("Example/config.yml", "first: axb\nsecond: 'a.b'\nthird: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa!\n");
        assertEquals(1, hits(query("a.b")).size());
        JsonObject args = query("(a+)+$"); args.addProperty("regex", true);
        assertEquals(0, hits(args).size());
    }

    @Test public void parseColdAndWarmBenchmarkReportsWorkWithoutTimingAssertions() throws Exception {
        StringBuilder filler = new StringBuilder("label: ");
        for (int index = 0; index < 4000; index++) filler.append('x');
        filler.append('\n');
        for (int index = 0; index < 80; index++) write(String.format("Bench/%03d.yml", index), filler.toString());
        write("Bench/080.yml", "label: benchneedle\n");
        JsonObject args = query("benchneedle");
        long started = System.nanoTime();
        JsonObject cold = search(args);
        long coldMs = (System.nanoTime() - started) / 1_000_000L;
        started = System.nanoTime();
        JsonObject warm = search(args);
        long warmMs = (System.nanoTime() - started) / 1_000_000L;
        assertEquals(1, cold.get("parsed_files").getAsInt());
        assertEquals(0, warm.get("parsed_files").getAsInt());
        assertEquals(cold.get("results"), warm.get("results"));
        System.out.println("Search benchmark (parse-cache cold/warm): raw=" + coldMs + "/" + warmMs
                + "ms, parsed=1/0, bytes=" + cold.get("scanned_bytes").getAsLong());
    }
}
