package com.yuzhanggui.service;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.ArrayDeque;
import java.util.List;

/**
 * Provides a small, read-only window into the application's current runtime log.
 *
 * <p>Reads recent aggregate chunks, including across an hourly rollover.
 * The total byte and line budgets are fixed so polling stays bounded.</p>
 */
@Service
public class RuntimeLogService {

    private static final int DEFAULT_LINE_LIMIT = 200;
    private static final int MIN_LINE_LIMIT = 20;
    private static final int MAX_LINE_LIMIT = 500;
    private static final int MAX_READ_BYTES = 512 * 1024;

    public RuntimeLogTail tail(Integer requestedLines) {
        int lineLimit = normalizeLineLimit(requestedLines);
        Path logHome = ProjectLogFiles.root();
        var recent = new ArrayDeque<String>();
        int remainingBytes = MAX_READ_BYTES;
        boolean found = false;
        try {
            Comparator<Path> byTime = Comparator.comparingLong(this::lastModifiedMillis)
                    .thenComparing(file -> file.getParent().toString())
                    .thenComparingLong(RuntimeLogService::partNumber).reversed();
            for (String date : ProjectLogFiles.dates()) {
                var chunks = ProjectLogFiles.filesForDay(logHome.resolve(date)).stream()
                        .filter(file -> file.getFileName().toString().startsWith("all."))
                        .sorted(byTime).toList();
                for (Path chunk : chunks) {
                    if (remainingBytes <= 0 || recent.size() >= lineLimit) break;
                    try {
                        var tail = readLastLines(chunk, lineLimit - recent.size(), remainingBytes);
                        found = true;
                        remainingBytes -= tail.bytes();
                        for (String line : tail.lines().reversed()) recent.addFirst(line);
                    } catch (java.nio.file.NoSuchFileException ignored) {
                        // Retention can remove an old segment between listing and opening it.
                    }
                }
                if (remainingBytes <= 0 || recent.size() >= lineLimit) break;
            }
        } catch (IOException exception) {
            if (!found) return new RuntimeLogTail(List.of(), false, "暂时无法读取运行日志，请稍后刷新重试。");
        }
        if (!found) {
            return new RuntimeLogTail(List.of(), false, "当前暂无运行日志，应用产生运行记录后会显示在这里。");
        }
        return new RuntimeLogTail(List.copyOf(recent), true, recent.isEmpty() ? "当前暂无运行日志。" : "");
    }

    private static long partNumber(Path path) {
        String[] parts = path.getFileName().toString().split("[.]");
        try {
            return parts.length == 3 ? Long.parseLong(parts[1]) : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException exception) {
            return Long.MIN_VALUE;
        }
    }

    private record ChunkTail(List<String> lines, int bytes) {}

    private ChunkTail readLastLines(Path logFile, int lineLimit, int byteBudget) throws IOException {
        try (FileChannel channel = FileChannel.open(logFile, StandardOpenOption.READ, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            long fileSize = channel.size();
            if (fileSize == 0) {
                return new ChunkTail(List.of(), 0);
            }

            long startPosition = Math.max(0, fileSize - byteBudget);
            ByteBuffer buffer = ByteBuffer.allocate((int) (fileSize - startPosition));
            channel.position(startPosition);
            while (buffer.hasRemaining() && channel.read(buffer) != -1) {
                // Continue reading until the selected tail window is complete.
            }

            buffer.flip();
            String content = StandardCharsets.UTF_8.decode(buffer).toString();
            if (startPosition > 0) {
                int firstNewLine = content.indexOf('\n');
                content = firstNewLine >= 0 ? content.substring(firstNewLine + 1) : "";
            }

            List<String> allLines = content.lines().toList();
            int fromIndex = Math.max(0, allLines.size() - lineLimit);
            return new ChunkTail(List.copyOf(allLines.subList(fromIndex, allLines.size())), buffer.capacity());
        }
    }

    private int normalizeLineLimit(Integer requestedLines) {
        if (requestedLines == null) {
            return DEFAULT_LINE_LIMIT;
        }
        return Math.max(MIN_LINE_LIMIT, Math.min(MAX_LINE_LIMIT, requestedLines));
    }

    public record RuntimeLogTail(List<String> lines, boolean available, String message) {
    }
}
