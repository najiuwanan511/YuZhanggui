package com.yuzhanggui.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** The project owns dated legacy files and hourly chunks, not arbitrary files below logs. */
public final class ProjectLogFiles {
    private ProjectLogFiles() {}

    public static Path root() { return Path.of(System.getProperty("user.dir"), "logs").toAbsolutePath().normalize(); }

    static boolean dayFolder(Path path) {
        return Files.isDirectory(path, NOFOLLOW_LINKS) && path.getFileName().toString().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    }

    static boolean hourFolder(Path path) {
        return Files.isDirectory(path, NOFOLLOW_LINKS) && path.getFileName().toString().matches("(?:[01][0-9]|2[0-3])");
    }

    static List<Path> children(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return List.of();
        try (var stream = Files.list(directory)) {
            return stream.toList();
        }
    }

    static boolean managedLog(Path path) {
        return Files.isRegularFile(path, NOFOLLOW_LINKS)
                && path.getFileName().toString().matches("(?:all|info|error)(?:[.][0-9]+)?[.]log");
    }

    public static List<Path> filesForDay(Path day) throws IOException {
        if (!dayFolder(day)) return List.of();
        var files = new java.util.ArrayList<Path>();
        for (Path child : children(day)) {
            if (managedLog(child)) files.add(child);
            else if (hourFolder(child)) {
                for (Path chunk : children(child)) if (managedLog(chunk)) files.add(chunk);
            }
        }
        return files.stream().sorted().toList();
    }

    public static List<String> dates() throws IOException {
        return children(root()).stream().filter(ProjectLogFiles::dayFolder)
                .map(path -> path.getFileName().toString()).sorted(java.util.Comparator.reverseOrder()).toList();
    }
}
