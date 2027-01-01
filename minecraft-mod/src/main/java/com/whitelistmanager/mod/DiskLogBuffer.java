package com.whitelistmanager.mod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.List;

public final class DiskLogBuffer {
    private final Path file;

    public DiskLogBuffer(Path file) {
        this.file = file;
    }

    public synchronized void append(String jsonLine) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.writeString(file, jsonLine + System.lineSeparator(),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
    }

    public synchronized List<String> readAll() throws IOException {
        if (!Files.exists(file)) {
            return Collections.emptyList();
        }
        return Files.readAllLines(file, StandardCharsets.UTF_8);
    }

    public synchronized void clear() throws IOException {
        Files.deleteIfExists(file);
    }
}
