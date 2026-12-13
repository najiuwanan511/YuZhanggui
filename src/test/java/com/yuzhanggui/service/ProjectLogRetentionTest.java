package com.yuzhanggui.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ProjectLogRetentionTest {
    @Test
    void cleansOnlyExpiredSegmentsAndKeepsRecentAndUnrelatedFiles(@TempDir Path root) throws Exception {
        Instant cutoff = Instant.parse("2026-12-12T03:30:00Z");
        Path day = Files.createDirectories(root.resolve("2026-12-12"));
        Path old = log(day.resolve("10/all.0.log"), cutoff.minusSeconds(1));
        Path boundary = log(day.resolve("11/all.0.log"), cutoff);
        Path recent = log(day.resolve("11/all.1.log"), cutoff.plusSeconds(1));
        Path legacy = log(root.resolve("2026-12-11/all.log"), cutoff.minusSeconds(7200));
        Path unrelated = log(day.resolve("10/example.txt"), cutoff.minusSeconds(7200));
        Path outsideManagedFolders = log(root.resolve("unrelated/all.0.log"), cutoff.minusSeconds(7200));

        assertEquals(2, LogRetentionService.deleteExpiredLogs(root, cutoff));
        assertFalse(Files.exists(old));
        assertFalse(Files.exists(legacy));
        assertTrue(Files.exists(boundary));
        assertTrue(Files.exists(recent));
        assertTrue(Files.exists(unrelated));
        assertTrue(Files.exists(outsideManagedFolders));
        assertEquals(List.of(boundary, recent), ProjectLogFiles.filesForDay(day));
    }

    private Path log(Path file, Instant time) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "fixture");
        Files.setLastModifiedTime(file, FileTime.from(time));
        return file;
    }
}
