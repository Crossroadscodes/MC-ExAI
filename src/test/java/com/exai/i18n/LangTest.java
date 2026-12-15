package com.exai.i18n;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.Test;

import java.io.File;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

public class LangTest {
    private static YamlConfiguration read(String locale) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(new File("src/main/resources/lang/" + locale + ".yml"));
        return yaml;
    }

    private static Set<String> placeholders(String text) {
        Matcher matcher = Pattern.compile("\\{[0-9]+\\}").matcher(text);
        Set<String> tokens = new TreeSet<>();
        while (matcher.find()) tokens.add(matcher.group());
        return tokens;
    }

    @Test public void translationsHaveMatchingKeysAndPlaceholders() throws Exception {
        YamlConfiguration zh = read("zh_CN");
        YamlConfiguration en = read("en_US");
        assertEquals(zh.getKeys(true), en.getKeys(true));
        for (String key : zh.getKeys(true)) {
            if (zh.isConfigurationSection(key)) continue;
            assertTrue(key, en.isString(key));
            assertFalse(key, en.getString(key).trim().isEmpty());
            assertFalse(key, zh.getString(key).trim().isEmpty());
            assertEquals(key, placeholders(zh.getString(key)), placeholders(en.getString(key)));
        }
    }

    @Test public void customOverridesBundledWhichOverridesChinese() throws Exception {
        YamlConfiguration custom = new YamlConfiguration();
        custom.set("defaults.chat-suffix", "");
        YamlConfiguration zh = read("zh_CN");
        zh.set("defaults.fallback", "中文");
        YamlConfiguration merged = Lang.withDefaults(custom, read("en_US"), zh);
        assertEquals("", merged.getString("defaults.chat-suffix"));
        assertEquals("Coins", merged.getString("defaults.currency-name"));
        assertEquals("中文", merged.getString("defaults.fallback"));
        assertNull(merged.getString("unknown"));
    }
}
