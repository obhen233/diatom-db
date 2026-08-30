package com.github.obhen233.storage.wal;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Checkpoint 单测：保存/读取 round-trip、缺失/损坏返回 -1、覆盖写。
 */
public class CheckpointTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void testSaveAndLoad() throws IOException {
        Path dir = temp.getRoot().toPath();
        assertFalse(Checkpoint.exists(dir));
        assertEquals(-1, Checkpoint.load(dir));
        Checkpoint.save(dir, 12345L);
        assertTrue(Checkpoint.exists(dir));
        assertEquals(12345L, Checkpoint.load(dir));
    }

    @Test
    public void testOverwrite() throws IOException {
        Path dir = temp.getRoot().toPath();
        Checkpoint.save(dir, 100L);
        Checkpoint.save(dir, 200L);
        assertEquals(200L, Checkpoint.load(dir));
    }

    @Test
    public void testInvalidMagicReturnsMinusOne() throws IOException {
        Path dir = temp.getRoot().toPath();
        Files.write(Checkpoint.file(dir), new byte[16]); // 全 0 → magic 不匹配
        assertEquals(-1, Checkpoint.load(dir));
    }

    @Test
    public void testTooShortReturnsMinusOne() throws IOException {
        Path dir = temp.getRoot().toPath();
        Files.write(Checkpoint.file(dir), new byte[]{1, 2, 3});
        assertEquals(-1, Checkpoint.load(dir));
    }
}
