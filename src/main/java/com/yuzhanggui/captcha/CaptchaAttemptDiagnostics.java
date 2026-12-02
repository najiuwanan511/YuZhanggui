package com.yuzhanggui.captcha;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import com.microsoft.playwright.Page;
import java.util.UUID;

import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded, process-local browser diagnostics. A captured Cookie is NOT a passed challenge. */
@Slf4j
@Component
public class CaptchaAttemptDiagnostics {
    private static final int WINDOW_SIZE = 100;

    public enum Stage { VALIDATION, CAPACITY, COOKIE_LOAD, NAVIGATION, COMPONENT_CAPTURE, COOKIE_POLL, COOKIE_SAVE }

    public enum Outcome {
        CREDENTIAL_CAPTURED, INVALID_REQUEST, DISABLED, HEADLESS_WITHOUT_REMOTE,
        ACCOUNT_BUSY, CAPACITY_EXCEEDED, NO_COOKIE, PAGE_CLOSED, TIMED_OUT,
        SUPERSEDED, INTERRUPTED, ERROR, VERIFICATION_REQUIRED
    }

    public record Entry(long attemptId, Long accountId, Stage stage, Outcome outcome, long durationMs) {}

    public record Snapshot(long totalRequests, long inProgress, int windowCapacity,
                           Map<Outcome, Long> outcomeCounts, List<Entry> recentAttempts) {}

    private final ArrayDeque<Entry> recent = new ArrayDeque<>();
    private final EnumMap<Outcome, Long> outcomeCounts = new EnumMap<>(Outcome.class);
    private long totalRequests;
    private long inProgress;

    @Autowired(required = false)
    private CaptchaEvidenceStore evidenceStore;
    @Autowired(required = false)
    private CaptchaComponentObserver componentObserver;

    public CaptchaEvidenceStore.History history() {
        return evidenceStore == null ? new CaptchaEvidenceStore.History(false, 0, List.of()) : evidenceStore.history();
    }

    public void required(Long accountId) {
        try (Attempt attempt = start(accountId)) { attempt.result(Outcome.VERIFICATION_REQUIRED); }
    }

    public synchronized Attempt start(Long accountId) {
        inProgress++;
        Attempt attempt = new Attempt(++totalRequests, accountId);
        attempt.persist();
        return attempt;
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(totalRequests, inProgress, WINDOW_SIZE,
                Map.copyOf(outcomeCounts), List.copyOf(recent));
    }

    private synchronized void finish(Attempt attempt) {
        long duration = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - attempt.started));
        Entry entry = new Entry(attempt.id, attempt.accountId, attempt.stage, attempt.outcome, duration);
        if (recent.size() == WINDOW_SIZE) recent.removeFirst();
        recent.addLast(entry);
        outcomeCounts.merge(attempt.outcome, 1L, Long::sum);
        inProgress--;
        attempt.persist();
        // No URL, response body, Cookie, token, screenshot or exception message is accepted here.
        log.info("captcha_attempt id={} accountId={} stage={} outcome={} durationMs={}",
                entry.attemptId(), entry.accountId(), entry.stage(), entry.outcome(), entry.durationMs());
    }

    public final class Attempt implements AutoCloseable {
        private final long id;
        private final Long accountId;
        private final long started = System.nanoTime();
        private final String evidenceId = UUID.randomUUID().toString();
        private final long startedAtMs = System.currentTimeMillis();
        private CaptchaEvidenceStore.Observation observation = CaptchaEvidenceStore.Observation.empty();
        private int observationCount;
        private final AtomicBoolean closed = new AtomicBoolean();
        private Stage stage = Stage.VALIDATION;
        private Outcome outcome = Outcome.ERROR;

        private Attempt(long id, Long accountId) {
            this.id = id;
            this.accountId = accountId;
        }

        public void stage(Stage value) { stage = value; }

        public boolean canCapture() {
            return evidenceStore != null && evidenceStore.isEnabled() && componentObserver != null;
        }

        public boolean observe(Page page, long remainingMs) {
            if (!canCapture() || remainingMs <= 0) return false;
            if (observation.status() == CaptchaEvidenceStore.CaptureStatus.CAPTURED || observationCount >= 12)
                return observation.status() == CaptchaEvidenceStore.CaptureStatus.CAPTURED;
            observationCount++;
            observation = componentObserver.observe(page, evidenceStore, evidenceId, remainingMs);
            persist();
            return observation.status() == CaptchaEvidenceStore.CaptureStatus.CAPTURED;
        }

        private void persist() {
            if (evidenceStore != null) evidenceStore.save(new CaptchaEvidenceStore.Evidence(evidenceId,
                    startedAtMs, accountId, stage, closed.get() ? outcome : null,
                    TimeUnit.NANOSECONDS.toMillis(Math.max(0, System.nanoTime() - started)), observationCount, observation));
        }

        public boolean result(Outcome value) {
            outcome = value;
            return value == Outcome.CREDENTIAL_CAPTURED;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) finish(this);
        }
    }
}
