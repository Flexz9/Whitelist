package com.whitelistmanager.mod;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiskLogBufferTest {
    @TempDir
    Path tempDir;

    @Test
    void appendsReadsAndClearsLogLines() throws Exception {
        Path file = tempDir.resolve("interaction.log");
        DiskLogBuffer buffer = new DiskLogBuffer(file);

        buffer.append("{\"action\":\"place\"}");
        buffer.append("{\"action\":\"break\"}");

        List<String> lines = buffer.readAll();
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).contains("place"));

        buffer.clear();
        assertTrue(buffer.readAll().isEmpty());
    }
}
