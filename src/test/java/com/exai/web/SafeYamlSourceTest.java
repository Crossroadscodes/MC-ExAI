package com.exai.web;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.Assert.*;

public class SafeYamlSourceTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private File file;
    @Before public void setup() throws Exception { file = temp.newFile("config.yml"); SafeYamlSource.clearCache(); }
    @After public void teardown() { SafeYamlSource.clearCache(); }
    private SafeYamlSource.Loaded load(String raw) throws Exception {
        Files.write(file.toPath(), raw.getBytes(StandardCharsets.UTF_8));
        SafeYamlSource.invalidate(file);
        return SafeYamlSource.load(file);
    }

    @Test public void masksNestedFlowBlockAndRepeatedSecretsPreservingLineNumbers() throws Exception {
        String raw = "title: visible\npassword: private-word\n# copied private-word\n"
                + "credentials:\n  value: nested-private\nitems: [{name: visible, token: flow-private}]\n"
                + "apiKey: |\n  block-first\n  block-second\nafter: visible\n";
        SafeYamlSource.Snapshot source = load(raw).snapshot;
        String text = source.lines.toString();
        for (String secret : new String[]{"private-word", "nested-private", "flow-private", "block-first", "block-second"}) assertFalse(text.contains(secret));
        assertEquals(10, source.lines.size());
        assertEquals("title: visible", source.lines.get(0));
        assertEquals("after: visible", source.lines.get(9));
        assertTrue(source.masked.get(1));
        assertTrue(source.masked.get(7));
    }

    @Test public void handlesEmojiBomAndCrLfWithoutMaskingTheNextPublicField() throws Exception {
        SafeYamlSource.Snapshot source = load("\uFEFFtitle: 😀\r\npassword: 'emoji-private'\r\nafter: visible\r\n").snapshot;
        assertEquals(3, source.lines.size());
        assertEquals("title: 😀", source.lines.get(0));
        assertFalse(source.lines.toString().contains("emoji-private"));
        assertEquals("after: visible", source.lines.get(2));
    }

    @Test public void masksAnAnchorDefinedBeforeItsSensitiveAliasAndHandlesCycles() throws Exception {
        SafeYamlSource.Snapshot source = load("public: &shared {value: anchor-private}\ncredentials: *shared\n"
                + "cycle: &cycle {self: *cycle, password: cycle-private}\nafter: visible\n").snapshot;
        assertFalse(source.lines.toString().contains("anchor-private"));
        assertFalse(source.lines.toString().contains("cycle-private"));
        assertEquals("after: visible", source.lines.get(3));
    }

    @Test public void invalidYamlNeverReturnsARawSnapshot() throws Exception {
        try { load("password: private-invalid\nbroken: [\n"); fail(); }
        catch (SafeYamlSource.Unavailable error) { assertEquals("invalid_yaml", error.reason); }
    }

    @Test public void deepYamlIsRejectedWithoutReturningContents() throws Exception {
        StringBuilder raw = new StringBuilder();
        for (int index = 0; index < 70; index++) {
            for (int indent = 0; indent < index; indent++) raw.append("  ");
            raw.append("section:\n");
        }
        try { load(raw.toString()); fail(); }
        catch (SafeYamlSource.Unavailable error) { assertEquals("unsafe_yaml", error.reason); }
    }

    @Test public void tagsAreComposedWithoutConstructingTaggedObjects() throws Exception {
        SafeYamlSource.Snapshot source = load("object: !!java.net.URL 'http://unused.invalid/'\n").snapshot;
        assertEquals(1, source.lines.size());
    }

    @Test public void strictDecodingRejectsBinaryAndInvalidUtf8() throws Exception {
        for (byte[] bytes : new byte[][]{{0}, {(byte) 0xc3, (byte) 0x28}}) {
            Files.write(file.toPath(), bytes);
            try { SafeYamlSource.load(file); fail(); }
            catch (SafeYamlSource.Unavailable error) { assertTrue(error.reason.equals("binary") || error.reason.equals("invalid_encoding")); }
        }
    }

    @Test public void cacheAndExplicitInvalidationRespectFileMetadata() throws Exception {
        Path path = file.toPath();
        load("title: alpha\n");
        FileTime modified = Files.getLastModifiedTime(path);
        assertTrue(SafeYamlSource.load(file).cached);
        Files.write(path, "title: bravo\n".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(path, modified);
        SafeYamlSource.invalidate(file);
        assertFalse(SafeYamlSource.load(file).cached);
        assertEquals("title: bravo", SafeYamlSource.load(file).snapshot.lines.get(0));
    }
}
