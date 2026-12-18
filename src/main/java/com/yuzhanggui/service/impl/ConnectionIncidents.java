package com.yuzhanggui.service.impl;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/** The current process keeps one incident per account; the application log keeps its history. */
@Slf4j
@Component
public class ConnectionIncidents {
    public enum Stage { COOKIE_CHECK, COOKIE_RENEWAL, TOKEN_REFRESH, RECONNECT, ITEM_DETAIL, PLATFORM_API }
    public enum Reason { COOKIE_MISSING, COOKIE_EXPIRED, VERIFICATION_REQUIRED, NETWORK_TIMEOUT,
        NETWORK_FAILURE, PLATFORM_HTTP_ERROR, LOGIN_NOT_CONFIRMED, TOKEN_UNAVAILABLE, RECONNECT_FAILED, UNKNOWN }

    public record Incident(Stage stage, Reason reason, long at) {}

    private final ConcurrentHashMap<Long, Incident> last = new ConcurrentHashMap<>();

    public void record(Long accountId, Stage stage, Reason reason) {
        if (accountId == null) return;
        Incident incident = new Incident(stage, reason, System.currentTimeMillis());
        last.put(accountId, incident);
        log.info("account_connection_incident accountId={} stage={} reason={} at={}",
                accountId, stage, reason, incident.at());
    }

    public void clear(Long accountId) {
        if (accountId != null) last.remove(accountId);
    }

    public void recordIfUnchanged(Long accountId, Incident before, Stage stage, Reason reason) {
        if (get(accountId) == before) record(accountId, stage, reason);
    }

    static Reason failureReason(Exception exception) {
        if (exception instanceof java.net.SocketTimeoutException || exception instanceof java.net.http.HttpTimeoutException) {
            return Reason.NETWORK_TIMEOUT;
        }
        if (exception instanceof java.io.IOException
                && !(exception instanceof com.fasterxml.jackson.core.JsonProcessingException)) {
            return Reason.NETWORK_FAILURE;
        }
        return Reason.UNKNOWN;
    }

    public Incident get(Long accountId) {
        return accountId == null ? null : last.get(accountId);
    }
}
