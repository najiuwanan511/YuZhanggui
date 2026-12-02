package com.yuzhanggui.captcha;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.file.*;
import java.util.*;
import static com.yuzhanggui.captcha.CaptchaEvidenceStore.*;
import static com.yuzhanggui.captcha.CaptchaAttemptDiagnostics.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class CaptchaEvidenceStoreTest {
    @TempDir Path directory;
    private final byte[] png = {(byte)137,80,78,71,13,10,26,10,0};

    private Evidence record(String id, long time) {
        return new Evidence(id, time, 7L, Stage.COMPONENT_CAPTURE, Outcome.HEADLESS_WITHOUT_REMOTE,
                12, 1, new Observation(ComponentType.NC_TRACK, 1, 1, CaptureStatus.CAPTURED, id + ".png"));
    }

    @Test void survivesRestartAndKeepsScreenshotReference() throws Exception {
        var store = new CaptchaEvidenceStore(directory.toString(), true, 100);
        String id = UUID.randomUUID().toString();
        assertTrue(store.saveImage(id, png));
        store.save(record(id, 10));
        var restarted = new CaptchaEvidenceStore(directory.toString(), true, 100);
        assertEquals(List.of(record(id, 10)), restarted.history().records());
        assertArrayEquals(png, Files.readAllBytes(directory.resolve(id + ".png")));
    }

    @Test void prunesOldRecordAndItsImageTogether() throws Exception {
        var store = new CaptchaEvidenceStore(directory.toString(), true, 2);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String id = UUID.randomUUID().toString(); ids.add(id);
            assertTrue(store.saveImage(id, png)); store.save(record(id, i));
        }
        assertEquals(2, store.history().records().size());
        assertEquals(ids.getLast(), store.history().records().getFirst().id());
        assertFalse(Files.exists(directory.resolve(ids.getFirst() + ".json")));
        assertFalse(Files.exists(directory.resolve(ids.getFirst() + ".png")));
    }

    @Test void disabledCreatesNoDirectory() {
        Path absent = directory.resolve("disabled");
        var store = new CaptchaEvidenceStore(absent.toString(), false, 100);
        store.save(record(UUID.randomUUID().toString(), 0));
        assertFalse(store.saveImage(UUID.randomUUID().toString(), png));
        assertFalse(store.history().enabled());
        assertFalse(Files.exists(absent));
    }

    @Test void sinkFailureIsVisibleAndDoesNotThrow() throws Exception {
        Path file = directory.resolve("not-directory"); Files.writeString(file, "fixture");
        var store = new CaptchaEvidenceStore(file.toString(), true, 100);
        assertDoesNotThrow(() -> store.save(record(UUID.randomUUID().toString(), 0)));
        assertFalse(store.saveImage(UUID.randomUUID().toString(), png));
        assertEquals(2, store.history().writeFailures());
        assertEquals("fixture", Files.readString(file));
    }

    @Test void traversalAndOversizedImageAreRejected() {
        var store = new CaptchaEvidenceStore(directory.toString(), true, 100);
        store.save(record("../escape", 0));
        assertFalse(store.saveImage("../escape", png));
        assertFalse(store.saveImage(UUID.randomUUID().toString(), new byte[1_048_577]));
        assertFalse(store.saveImage(UUID.randomUUID().toString(), new byte[32]));
        assertEquals(4, store.history().writeFailures());
        assertTrue(store.history().records().isEmpty());
    }

    @Test void malformedAndUnrelatedFilesDoNotHideValidHistory() throws Exception {
        var store = new CaptchaEvidenceStore(directory.toString(), true, 100);
        var valid = record(UUID.randomUUID().toString(), 1); store.save(valid);
        Files.writeString(directory.resolve(UUID.randomUUID() + ".json"), "broken");
        Files.writeString(directory.resolve("unrelated.json"), "{\"cookie\":\"secret\"}");
        assertEquals(List.of(valid), store.history().records());
        assertTrue(Files.exists(directory.resolve("unrelated.json")));
    }

    @Test void completedAttemptUpdatesSameRecordAndClosesOnce() throws Exception {
        var store = new CaptchaEvidenceStore(directory.toString(), true, 100);
        var diagnostics = new CaptchaAttemptDiagnostics();
        ReflectionTestUtils.setField(diagnostics, "evidenceStore", store);
        var attempt = diagnostics.start(7L);
        assertNull(store.history().records().getFirst().outcome());
        attempt.stage(Stage.COOKIE_POLL); attempt.result(Outcome.TIMED_OUT); attempt.close(); attempt.close();
        var records = store.history().records();
        assertEquals(1, records.size());
        assertEquals(Outcome.TIMED_OUT, records.getFirst().outcome());
        assertEquals(Stage.COOKIE_POLL, records.getFirst().stage());
        String json = Files.readString(directory.resolve(records.getFirst().id() + ".json"));
        for (String forbidden : List.of("cookieText", "verificationUrl", "token=", "password", "passRate"))
            assertFalse(json.contains(forbidden));
    }

    @Test void observationAttemptsAreBoundedAndNoDragIsPerformed() {
        var store = new CaptchaEvidenceStore(directory.toString(), true, 100);
        var observer = mock(CaptchaComponentObserver.class);
        var diagnostics = new CaptchaAttemptDiagnostics();
        ReflectionTestUtils.setField(diagnostics, "evidenceStore", store);
        ReflectionTestUtils.setField(diagnostics, "componentObserver", observer);
        when(observer.observe(any(), eq(store), anyString(), anyLong())).thenReturn(
                new Observation(ComponentType.UNKNOWN, 1, 0, CaptureStatus.NOT_FOUND, null));
        try (var attempt = diagnostics.start(7L)) {
            for (int i = 0; i < 30; i++) assertFalse(attempt.observe(null, 500));
        }
        verify(observer, times(12)).observe(any(), eq(store), anyString(), anyLong());
        assertEquals(12, store.history().records().getFirst().observationAttempts());
    }

    @Test void requirementWithoutUrlIsPersisted() {
        var store = new CaptchaEvidenceStore(directory.toString(), true, 100);
        var diagnostics = new CaptchaAttemptDiagnostics();
        ReflectionTestUtils.setField(diagnostics, "evidenceStore", store);
        diagnostics.required(7L);
        assertEquals(Outcome.VERIFICATION_REQUIRED, diagnostics.history().records().getFirst().outcome());
    }
}
