package com.exai.web;

import org.junit.Test;

import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class WebResourcesIT {
    @Test
    public void packagedPluginContainsMarkdownRenderer() throws Exception {
        String artifact = System.getProperty("exai.test.jar");
        assertNotNull("Run mvn verify to test the packaged artifact", artifact);

        try (JarFile jar = new JarFile(artifact)) {
            String path = "web/vendor/markdown-it/markdown-it.umd.min.js";
            JarEntry script = jar.getJarEntry(path);
            assertNotNull("Missing packaged resource " + path, script);
            assertTrue("Packaged Markdown renderer is empty", script.getSize() > 0);
        }
    }
}
