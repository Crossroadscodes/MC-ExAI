package com.exai.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.Test;
import java.io.File;
import static org.junit.Assert.*;

public class LocaleDefaultsTest {
    @Test public void questionKeywordsMatchWordsAndPunctuation() {
        String keywords = YamlConfiguration.loadConfiguration(new File("src/main/resources/lang/en_US.yml"))
                .getString("defaults.chat-keywords");
        assertTrue(Config.containsKeyword("How do I get diamonds", keywords));
        assertTrue(Config.containsKeyword("WHERE'S the store", keywords));
        assertTrue(Config.containsKeyword("help?", keywords));
        assertFalse(Config.containsKeyword("this showcase looks nice", keywords));
        assertTrue(Config.containsKeyword("The showcase, HOW", "how"));
        assertTrue(Config.containsKeyword("回城怎么走", "怎么"));
        assertTrue(Config.containsKeyword("THANKS!", "谢谢,thanks"));
        assertFalse(Config.containsKeyword("thanksgiving", "thanks"));
        assertFalse(Config.containsKeyword("how?", ""));
    }

    @Test public void preserveCustomSettingsIncludingDisabledSuffix() {
        assertEquals("", Config.localizedDefault("", "old", "defaults.chat-suffix"));
        assertEquals("custom", Config.localizedDefault("custom", "old", "defaults.chat-suffix"));
        assertEquals(Config.localizedDefault("@lang", "old", "defaults.chat-suffix"),
                Config.localizedDefault("old", "old", "defaults.chat-suffix"));
    }
}
