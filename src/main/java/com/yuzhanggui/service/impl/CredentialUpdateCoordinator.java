package com.yuzhanggui.service.impl;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Serializes every Cookie, H5 token and WebSocket token update for one account. */
@Component
public class CredentialUpdateCoordinator {

    private final ConcurrentHashMap<Long, ReentrantLock> accountLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> generations = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong revision = new java.util.concurrent.atomic.AtomicLong();

    public long currentRevision() {
        return revision.get();
    }

    public long generation(Long accountId) {
        return accountId == null ? 0 : generations.getOrDefault(accountId, 0L);
    }

    // Call while holding the account lock, before replacing explicit login credentials.
    public void invalidate(Long accountId) {
        generations.put(accountId, revision.incrementAndGet());
    }

    public <T> T withAccountLock(Long accountId, Supplier<T> action) {
        if (accountId == null) {
            return action.get();
        }
        ReentrantLock lock = accountLocks.computeIfAbsent(accountId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    public void withAccountLock(Long accountId, Runnable action) {
        withAccountLock(accountId, () -> {
            action.run();
            return null;
        });
    }
}
