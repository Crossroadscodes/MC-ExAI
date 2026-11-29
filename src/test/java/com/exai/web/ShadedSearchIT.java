package com.exai.web;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.configuration.ConfigurationSection;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class ShadedSearchIT {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void packagedSearchWorksWithoutServerYamlLibraries() throws Exception {
        String artifact = System.getProperty("exai.test.jar");
        assertNotNull("Run mvn verify to test the packaged artifact", artifact);
        File jar = new File(artifact);
        assertTrue(jar.isFile());
        URL[] dependencies = {jar.toURI().toURL(), JsonObject.class.getProtectionDomain().getCodeSource().getLocation(),
                ConfigurationSection.class.getProtectionDomain().getCodeSource().getLocation()};
        try (URLClassLoader loader = new URLClassLoader(dependencies, ClassLoader.getSystemClassLoader().getParent())) {
            try { loader.loadClass("org.yaml.snakeyaml.Yaml"); fail("Server YAML must not be visible"); }
            catch (ClassNotFoundException expected) { }
            Class<?> registry = loader.loadClass("com.exai.web.PluginConfigTool");
            @SuppressWarnings("unchecked") java.util.List<String> names = (java.util.List<String>) registry.getMethod("toolNames").invoke(null);
            assertTrue(names.contains("search_config"));
            for (String legacy : new String[]{"list_yaml_keys", "search_yaml_keys", "search_yaml_values",
                    "search_file_content", "read_yaml_snippet", "read_yaml_lines", "get_yaml_value"}) {
                assertFalse(names.contains(legacy));
                assertEquals(Boolean.TRUE, registry.getMethod("hasTool", String.class).invoke(null, legacy));
            }
            Class<?> jsonType = loader.loadClass("com.google.gson.JsonObject");
            Object query = jsonType.getConstructor().newInstance();
            jsonType.getMethod("addProperty", String.class, String.class).invoke(query, "keyword", "command|alias|permission|enable|disable");
            jsonType.getMethod("addProperty", String.class, Boolean.class).invoke(query, "regex", true);
            File file = temp.newFile("config.yml");
            Files.write(file.toPath(), "command: enabled\npassword: secret-value\n".getBytes(StandardCharsets.UTF_8));
            Class<?> searchType = loader.loadClass("com.exai.web.TextContentSearch");
            Method search = searchType.getDeclaredMethod("search", File.class, File.class, jsonType);
            search.setAccessible(true);
            JsonObject result = JsonParser.parseString(search.invoke(null, temp.getRoot(), temp.getRoot(), query).toString()).getAsJsonObject();
            assertTrue(result.get("complete").getAsBoolean());
            assertEquals(1, result.getAsJsonArray("results").size());
            assertEquals(1, result.get("parsed_files").getAsInt());
            assertFalse(result.toString().contains("secret-value"));
        }
    }
}
