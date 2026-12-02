package com.yuzhanggui.captcha;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** One atomically replaced JSON record and at most one cropped PNG per attempt. */
@Slf4j
@Component
public class CaptchaEvidenceStore {
    public enum CaptureStatus { NOT_OBSERVED, NOT_FOUND, CAPTURED, TOO_LARGE, ERROR }
    public enum ComponentType { UNKNOWN, NC_TRACK, GEETEST_IMAGE, YIDUN_IMAGE }
    public record Observation(ComponentType component, int frameCount, int candidateCount,
                              CaptureStatus status, String imageFile) {
        public static Observation empty() {
            return new Observation(ComponentType.UNKNOWN, 0, 0, CaptureStatus.NOT_OBSERVED, null);
        }
    }
    public record Evidence(String id, long startedAtMs, Long accountId,
                           CaptchaAttemptDiagnostics.Stage stage, CaptchaAttemptDiagnostics.Outcome outcome,
                           long durationMs, int observationAttempts, Observation observation) {}
    public record History(boolean enabled, long writeFailures, List<Evidence> records) {}

    private static final String ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong writeFailures = new AtomicLong();
    private final Path directory;
    private final boolean enabled;
    private final int retention;

    public CaptchaEvidenceStore(@Value("${app.captcha.evidence-dir:./data/captcha-evidence}") String directory,
                                @Value("${app.captcha.evidence-enabled:true}") boolean enabled,
                                @Value("${app.captcha.evidence-max-records:100}") int retention) {
        this.directory = Path.of(directory).toAbsolutePath().normalize();
        this.enabled = enabled;
        this.retention = Math.clamp(retention, 1, 1000);
    }

    public boolean isEnabled() { return enabled; }

    public synchronized void save(Evidence record) {
        if (!enabled) return;
        Path temporary = null;
        try {
            validateId(record.id());
            Files.createDirectories(directory);
            temporary = Files.createTempFile(directory, record.id(), ".tmp");
            Files.write(temporary, mapper.writeValueAsBytes(record));
            move(temporary, directory.resolve(record.id() + ".json"));
            prune();
        } catch (Exception failure) {
            failed();
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
        }
    }

    /** Only accepts an internal UUID and a bounded PNG produced by the component observer. */
    synchronized boolean saveImage(String id, byte[] png) {
        if (!enabled) return false;
        Path temporary = null;
        try {
            validateId(id);
            if (png == null || png.length < 8 || png.length > 1_048_576
                    || !Arrays.equals(Arrays.copyOf(png, 8), new byte[]{(byte)137,80,78,71,13,10,26,10})) {
                throw new IllegalArgumentException("Invalid PNG");
            }
            Files.createDirectories(directory);
            temporary = Files.createTempFile(directory, id, ".tmp");
            Files.write(temporary, png);
            move(temporary, directory.resolve(id + ".png"));
            return true;
        } catch (Exception failure) {
            failed();
            return false;
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
        }
    }

    public synchronized History history() {
        if (!enabled) return new History(false, writeFailures.get(), List.of());
        try {
            return new History(true, writeFailures.get(), readRecords().stream().limit(retention).toList());
        } catch (Exception failure) {
            failed();
            return new History(true, writeFailures.get(), List.of());
        }
    }

    private List<Evidence> readRecords() throws IOException {
        if (!Files.isDirectory(directory)) return List.of();
        List<Evidence> records = new ArrayList<>();
        try (var paths = Files.newDirectoryStream(directory, "*.json")) {
            for (Path path : paths) {
                if (!path.getFileName().toString().matches(ID + "\\.json")
                        || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 16_384) continue;
                try {
                    Evidence record = mapper.readValue(Files.readAllBytes(path), Evidence.class);
                    if ((record.id() + ".json").equals(path.getFileName().toString())) records.add(record);
                } catch (IOException ignored) { /* A malformed record must not hide valid records. */ }
            }
        }
        records.sort(Comparator.comparingLong(Evidence::startedAtMs).reversed().thenComparing(Evidence::id));
        return records;
    }

    private void prune() throws IOException {
        List<Evidence> records = readRecords();
        for (int i = retention; i < records.size(); i++) {
            String id = records.get(i).id();
            validateId(id);
            Files.deleteIfExists(directory.resolve(id + ".json"));
            Files.deleteIfExists(directory.resolve(id + ".png"));
        }
        // Clean orphan images after a crash/failed metadata write, without touching unrelated files.
        try (var paths = Files.newDirectoryStream(directory, "*.png")) {
            for (Path path : paths) {
                String name = path.getFileName().toString();
                if (name.matches(ID + "\\.png") && !Files.exists(directory.resolve(name.replace(".png", ".json"))))
                    Files.deleteIfExists(path);
            }
        }
    }

    private static void validateId(String id) {
        if (id == null || !id.matches(ID)) throw new IllegalArgumentException("Invalid evidence id");
    }

    private static void move(Path source, Path target) throws IOException {
        try { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException ignored) { Files.move(source, target, StandardCopyOption.REPLACE_EXISTING); }
    }

    private void failed() {
        writeFailures.incrementAndGet();
        log.warn("captcha_evidence write_failed count={}", writeFailures.get());
    }
}
