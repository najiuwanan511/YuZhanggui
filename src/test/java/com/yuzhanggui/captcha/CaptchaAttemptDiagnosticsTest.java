package com.yuzhanggui.captcha;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.yuzhanggui.captcha.CaptchaAttemptDiagnostics.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;

class CaptchaAttemptDiagnosticsTest {
    @Test
    void completionIsCountedExactlyOnce() {
        var diagnostics = new CaptchaAttemptDiagnostics();
        var attempt = diagnostics.start(7L);
        assertEquals(1L, diagnostics.snapshot().inProgress());
        attempt.stage(CaptchaAttemptDiagnostics.Stage.COOKIE_SAVE);
        assertTrue(attempt.result(CREDENTIAL_CAPTURED));
        attempt.close();
        attempt.close();
        var snapshot = diagnostics.snapshot();
        assertEquals(1L, snapshot.totalRequests());
        assertEquals(0L, snapshot.inProgress());
        assertEquals(1L, snapshot.outcomeCounts().get(CREDENTIAL_CAPTURED));
        assertEquals(1, snapshot.recentAttempts().size());
        assertTrue(snapshot.recentAttempts().getFirst().durationMs() >= 0);
    }

    @Test
    void anUnfinishedAttemptIsAnErrorNotSuccess() {
        var diagnostics = new CaptchaAttemptDiagnostics();
        try (var ignored = diagnostics.start(null)) { }
        assertEquals(1L, diagnostics.snapshot().outcomeCounts().get(ERROR));
        assertNull(diagnostics.snapshot().recentAttempts().getFirst().accountId());
    }

    @Test
    void recentWindowIsBoundedButCountersKeepEveryResult() {
        var diagnostics = new CaptchaAttemptDiagnostics();
        for (int i = 0; i < 110; i++) {
            try (var attempt = diagnostics.start(7L)) { attempt.result(TIMED_OUT); }
        }
        var snapshot = diagnostics.snapshot();
        assertEquals(110L, snapshot.totalRequests());
        assertEquals(110L, snapshot.outcomeCounts().get(TIMED_OUT));
        assertEquals(100, snapshot.windowCapacity());
        assertEquals(100, snapshot.recentAttempts().size());
        assertEquals(11L, snapshot.recentAttempts().getFirst().attemptId());
    }

    @Test
    void snapshotsAreImmutableAndDetached() {
        var diagnostics = new CaptchaAttemptDiagnostics();
        var empty = diagnostics.snapshot();
        try (var attempt = diagnostics.start(8L)) { attempt.result(NO_COOKIE); }
        assertTrue(empty.recentAttempts().isEmpty());
        assertTrue(empty.outcomeCounts().isEmpty());
        var snapshot = diagnostics.snapshot();
        assertThrows(UnsupportedOperationException.class, () -> snapshot.recentAttempts().clear());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.outcomeCounts().clear());
    }

    @Test
    void concurrentAttemptsHaveUniqueIdsAndConsistentTotals() throws Exception {
        var diagnostics = new CaptchaAttemptDiagnostics();
        try (var executor = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 100; i++) {
                executor.submit(() -> {
                    try (var attempt = diagnostics.start(9L)) { attempt.result(ACCOUNT_BUSY); }
                });
            }
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        var snapshot = diagnostics.snapshot();
        assertEquals(100L, snapshot.totalRequests());
        assertEquals(0L, snapshot.inProgress());
        assertEquals(100L, snapshot.outcomeCounts().get(ACCOUNT_BUSY));
        var ids = new HashSet<Long>();
        snapshot.recentAttempts().forEach(entry -> assertTrue(ids.add(entry.attemptId())));
    }

    @Test
    void serializationDoesNotInventPlatformSuccessOrPassRate() throws Exception {
        var diagnostics = new CaptchaAttemptDiagnostics();
        try (var attempt = diagnostics.start(7L)) { attempt.result(CREDENTIAL_CAPTURED); }
        String json = new ObjectMapper().writeValueAsString(diagnostics.snapshot());
        assertTrue(json.contains("CREDENTIAL_CAPTURED"));
        assertFalse(json.contains("passRate"));
        assertFalse(json.contains("connected"));
        assertFalse(json.contains("verificationUrl"));
        assertFalse(json.contains("cookieText"));
    }
}
