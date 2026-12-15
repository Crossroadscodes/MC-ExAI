package com.exai.service;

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
import java.util.Map;
import java.util.logging.Logger;

import static org.junit.Assert.*;

public class SkillRegistryTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final SkillRegistry registry = new SkillRegistry();
    private final Logger logger = Logger.getLogger(SkillRegistryTest.class.getName());

    @Test public void reloadIsSortedAndPublishesNewSnapshotsWithoutMutatingOldOnes() throws IOException {
        Path data = temp.newFolder().toPath();
        Path first = write(data, "a-skill", "\uFEFF---\r\nname: a-skill\r\ndescription: 排查配置\r\n"
                + "allowed-tools: Bash(*)\r\n---\r\n# 第一步\r\n");
        Path second = write(data, "z-skill", document("z-skill"));
        registry.reload(data, logger);
        Map<String, SkillRegistry.Skill> old = registry.snapshot();
        assertEquals(Arrays.asList("a-skill", "z-skill"), new ArrayList<>(old.keySet()));
        assertEquals("排查配置", old.get("a-skill").getDescription());
        assertEquals("# 第一步\r\n", old.get("a-skill").getBody());

        Files.delete(second);
        write(data, "new-skill", document("new-skill"));
        registry.reload(data, logger);
        assertEquals(Arrays.asList("a-skill", "new-skill"), new ArrayList<>(registry.snapshot().keySet()));
        assertTrue(old.containsKey("z-skill"));

        Files.delete(first);
        registry.reload(temp.newFolder().toPath(), logger);
        assertTrue(registry.snapshot().isEmpty());
    }

    @Test public void invalidFilesAreIsolatedAndFailedScanKeepsLastCatalog() throws IOException {
        Path data = temp.newFolder().toPath();
        write(data, "valid", document("valid"));
        write(data, "wrong-name", document("different"));
        write(data, "bad--name", document("bad--name"));
        write(data, "bad-header", "---\nname: [\n---\n# body");
        write(data, "missing-description", "---\nname: missing-description\n---\n# body");
        write(data, "empty-body", "---\nname: empty-body\ndescription: example\n---\n\n");
        Files.write(write(data, "bad-utf8", ""), new byte[]{(byte) 0xFF});
        Files.write(write(data, "oversize", ""), new byte[64 * 1024 + 1]);
        registry.reload(data, logger);
        Map<String, SkillRegistry.Skill> old = registry.snapshot();
        assertEquals(Arrays.asList("valid"), new ArrayList<>(old.keySet()));

        Path broken = temp.newFolder().toPath();
        Files.createFile(broken.resolve("skills"));
        registry.reload(broken, logger);
        assertSame(old, registry.snapshot());
    }

    @Test public void reloadRejectsLinkedDirectoriesAndDocuments() throws IOException {
        Path data = temp.newFolder().toPath();
        Path outside = temp.newFolder().toPath();
        Path outsideFile = write(outside, "linked", document("linked"));
        Path real = write(data, "local", document("local"));
        Path linkedFile = real.getParent().getParent().resolve("linked-file/SKILL.md");
        Files.createDirectory(linkedFile.getParent());
        try {
            Files.createSymbolicLink(linkedFile, outsideFile);
            Files.createSymbolicLink(data.resolve("skills/linked"), outsideFile.getParent());
        } catch (UnsupportedOperationException | IOException e) {
            Assume.assumeNoException("Symbolic links unavailable on this host", e);
        }
        registry.reload(data, logger);
        assertEquals(Arrays.asList("local"), new ArrayList<>(registry.snapshot().keySet()));
    }

    private static Path write(Path data, String name, String content) throws IOException {
        Path folder = Files.createDirectories(data.resolve("skills").resolve(name));
        return Files.write(folder.resolve("SKILL.md"), content.getBytes(StandardCharsets.UTF_8));
    }

    private static String document(String name) {
        return "---\nname: " + name + "\ndescription: An example Skill\n---\n# Inspect configuration\n";
    }
}
