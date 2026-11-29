package com.exai.web;

import com.google.gson.JsonObject;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;

import static org.junit.Assert.*;

public class ConfigPathsTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private File root;

    @Before public void setup() throws IOException {
        root = temp.newFolder("plugins").getCanonicalFile();
    }

    private JsonObject failure(String directory, String file) throws IOException {
        try {
            ConfigPaths.searchScope(root, directory, file);
            fail("Expected a path violation");
            return null;
        } catch (ConfigPaths.Violation violation) {
            return PluginConfigTool.executionError(violation);
        }
    }

    @Test public void basenameOutsideRequestedScopeIsAnArgumentMismatch() throws Exception {
        JsonObject result = failure("CMI", "config.yml");
        assertFalse(result.get("ok").getAsBoolean());
        assertEquals("SCOPE_MISMATCH", result.get("error_code").getAsString());
        assertEquals("path_arguments", result.get("category").getAsString());
        assertTrue(result.get("hint").getAsString().contains("CMI/config.yml"));
        assertFalse(result.toString().contains(root.toString()));
    }

    @Test public void correctRootRelativePathsWorkWithOrWithoutDirectory() throws Exception {
        File expected = new File(root, "CMI/config.yml");
        assertEquals(expected, ConfigPaths.searchScope(root, "CMI", "CMI/config.yml"));
        assertEquals(expected, ConfigPaths.searchScope(root, "", "CMI/config.yml"));
        assertEquals(expected, ConfigPaths.searchScope(root, "CMI", "CMI\\config.yml"));
        assertEquals(new File(root, "CMI"), ConfigPaths.searchScope(root, "CMI", ""));
    }

    @Test public void rootEscapesAreDistinguishedFromScopeMismatch() throws Exception {
        String[][] arguments = {{"CMI", "../outside.yml"}, {"../outside", ""}, {"CMI", "CMI/../../outside.yml"}};
        for (String[] argument : arguments) {
            JsonObject result = failure(argument[0], argument[1]);
            assertEquals("OUTSIDE_PLUGINS", result.get("error_code").getAsString());
            assertEquals("path_boundary", result.get("category").getAsString());
            assertFalse(result.has("hint"));
        }
    }

    @Test public void siblingPrefixDoesNotCountAsBeingInsideScope() throws Exception {
        assertEquals("SCOPE_MISMATCH", failure("CMI", "CMI-other/config.yml").get("error_code").getAsString());
    }

    @Test public void accessFailuresHaveTheirOwnCodeWithoutEchoingPaths() {
        Exception[] failures = {new AccessDeniedException("private-path"),
                new SecurityException("private-message"), new SafeYamlSource.Unavailable("access_denied")};
        for (Exception failure : failures) {
            JsonObject result = PluginConfigTool.executionError(failure);
            assertEquals("ACCESS_DENIED", result.get("error_code").getAsString());
            assertFalse(result.toString().contains("private-"));
        }
        assertEquals("NOT_FOUND", PluginConfigTool.executionError(new NoSuchFileException("private-path"))
                .get("error_code").getAsString());
        assertEquals("SOURCE_UNAVAILABLE", PluginConfigTool.executionError(new SafeYamlSource.Unavailable("invalid_yaml"))
                .get("error_code").getAsString());
    }

    @Test public void symbolicTargetsOutsideRootAreBoundaryFailures() throws Exception {
        File outside = temp.newFile("outside.yml");
        try {
            Files.createSymbolicLink(new File(root, "linked.yml").toPath(), outside.toPath());
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assume.assumeNoException(unavailable);
        }
        assertEquals("OUTSIDE_PLUGINS", failure("", "linked.yml").get("error_code").getAsString());
    }
}
