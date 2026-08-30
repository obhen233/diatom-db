package com.github.obhen233.common;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ConfigTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testDefaults() {
        Config cfg = new Config();
        assertEquals("abc", cfg.getString("k", "abc"));
        assertEquals(8, cfg.getInt("page_size", 8));
        assertEquals(100L, cfg.getLong("size", 100L));
        assertTrue(cfg.getBoolean("flag", true));
        assertFalse(cfg.contains("missing"));
    }

    @Test
    public void testSaveAndLoad() throws Exception {
        Path file = tmp.newFile("conf.properties").toPath();
        Config cfg = new Config();
        cfg.set("page_size", 8192);
        cfg.set("db_path", "D:/data");
        cfg.set("enabled", true);
        cfg.save(file);

        Config loaded = Config.load(file);
        assertEquals(8192, loaded.getInt("page_size", 0));
        assertEquals("D:/data", loaded.getString("db_path", ""));
        assertTrue(loaded.getBoolean("enabled", false));
    }

    @Test
    public void testLoadMissingFile() throws Exception {
        Path missing = tmp.getRoot().toPath().resolve("nope.properties");
        Config cfg = Config.load(missing);
        assertEquals(0, cfg.getInt("page_size", 0));
    }
}
