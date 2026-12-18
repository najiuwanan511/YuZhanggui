package com.yuzhanggui.service.impl;

import com.yuzhanggui.entity.XianyuAccount;
import com.yuzhanggui.mapper.XianyuAccountMapper;
import com.yuzhanggui.mapper.XianyuCookieMapper;
import com.yuzhanggui.service.CookieRefreshService;
import com.yuzhanggui.service.OperationLogService;
import com.yuzhanggui.service.WebSocketService;
import com.yuzhanggui.service.WebSocketTokenService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebSocketTokenServiceImplRenewalTest {

    @Test
    void productDetailVerificationPausesOnlyItsOwnerAndRecordsTheActualSource() {
        var service = new WebSocketTokenServiceImpl();
        var sockets = mock(WebSocketService.class);
        var events = new ConnectionIncidents();
        ReflectionTestUtils.setField(service, "connectionIncidents", events);
        ReflectionTestUtils.setField(service, "xianyuAccountMapper", mock(XianyuAccountMapper.class));
        ReflectionTestUtils.setField(service, "webSocketService", sockets);
        service.pauseForItemDetailVerification(1L, null);
        assertEquals(ConnectionIncidents.Stage.ITEM_DETAIL, events.get(1L).stage());
        assertEquals(ConnectionIncidents.Reason.VERIFICATION_REQUIRED, events.get(1L).reason());
        assertTrue(service.isCaptchaPending(1L));
        org.junit.jupiter.api.Assertions.assertFalse(service.isCaptchaPending(2L));
        verify(sockets).stopWebSocket(1L);
        org.mockito.Mockito.verifyNoMoreInteractions(sockets);
    }

    @Test
    void newVerificationEpisodeWithoutUrlIsAutomaticallyRecordedOnce(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var service = new WebSocketTokenServiceImpl();
        var diagnostics = new com.yuzhanggui.captcha.CaptchaAttemptDiagnostics();
        var store = new com.yuzhanggui.captcha.CaptchaEvidenceStore(directory.toString(), true, 100);
        ReflectionTestUtils.setField(diagnostics, "evidenceStore", store);
        ReflectionTestUtils.setField(service, "captchaDiagnostics", diagnostics);
        ReflectionTestUtils.setField(service, "xianyuAccountMapper", mock(XianyuAccountMapper.class));
        ReflectionTestUtils.setField(service, "webSocketService", mock(WebSocketService.class));
        service.pauseForVerification(7L, null, "PRIVATE_FIXTURE_REASON");
        service.pauseForVerification(7L, null, "PRIVATE_FIXTURE_REASON");
        assertEquals(1, store.history().records().size());
        assertEquals(com.yuzhanggui.captcha.CaptchaAttemptDiagnostics.Outcome.VERIFICATION_REQUIRED,
                store.history().records().getFirst().outcome());
        try (var files = java.nio.file.Files.list(directory)) {
            for (var file : files.toList())
                org.junit.jupiter.api.Assertions.assertFalse(java.nio.file.Files.readString(file).contains("PRIVATE_FIXTURE_REASON"));
        }
    }

    @Test
    void queuedOldOrCancelledRenewalCannotRunOrRemoveItsReplacement() {
        var service = new WebSocketTokenServiceImpl();
        var coordinator = new CredentialUpdateCoordinator();
        var scheduler = mock(ScheduledExecutorService.class);
        var operations = mock(OperationLogService.class);
        var cookies = mock(CookieRefreshService.class);
        var callbacks = new java.util.ArrayList<Runnable>();
        doAnswer(call -> {
            callbacks.add(call.getArgument(0));
            return mock(ScheduledFuture.class);
        }).when(scheduler).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.SECONDS));
        ReflectionTestUtils.setField(service, "credentialUpdateCoordinator", coordinator);
        ReflectionTestUtils.setField(service, "webSocketScheduler", scheduler);
        ReflectionTestUtils.setField(service, "operationLogService", operations);
        ReflectionTestUtils.setField(service, "cookieRefreshService", cookies);
        ReflectionTestUtils.invokeMethod(service, "scheduleSessionExpiryRenewal", 7L);
        coordinator.withAccountLock(7L, () -> coordinator.invalidate(7L));
        ReflectionTestUtils.invokeMethod(service, "scheduleSessionExpiryRenewal", 7L);
        callbacks.get(0).run();
        assertTrue(service.isSessionRenewalPending(7L));
        service.clearAccountRuntimeState(7L);
        ReflectionTestUtils.invokeMethod(service, "scheduleSessionExpiryRenewal", 7L);
        callbacks.get(1).run();
        assertTrue(service.isSessionRenewalPending(7L));
        org.mockito.Mockito.verifyNoInteractions(cookies);
    }

    @Test
    void timeoutGetsASecondRenewalAttemptButPlatformVerificationStopsIt() {
        var service = new WebSocketTokenServiceImpl();
        var scheduler = mock(ScheduledExecutorService.class);
        var cookies = mock(CookieRefreshService.class);
        var sockets = mock(WebSocketService.class);
        var accounts = mock(XianyuAccountMapper.class);
        var incidents = new ConnectionIncidents();
        var callbacks = new java.util.ArrayDeque<Runnable>();
        var delays = new java.util.ArrayList<Long>();
        var account = new XianyuAccount();
        account.setId(7L);
        account.setStatus(1);
        when(accounts.selectById(7L)).thenReturn(account);
        ReflectionTestUtils.setField(service, "connectionIncidents", incidents);
        ReflectionTestUtils.setField(service, "webSocketScheduler", scheduler);
        ReflectionTestUtils.setField(service, "operationLogService", mock(OperationLogService.class));
        ReflectionTestUtils.setField(service, "cookieRefreshService", cookies);
        ReflectionTestUtils.setField(service, "xianyuAccountMapper", accounts);
        ReflectionTestUtils.setField(service, "webSocketService", sockets);
        doAnswer(call -> {
            callbacks.add(call.getArgument(0));
            delays.add(call.getArgument(1));
            return mock(ScheduledFuture.class);
        }).when(scheduler).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.SECONDS));
        when(cookies.refreshCookie(7L)).thenAnswer(call -> {
            incidents.record(7L, ConnectionIncidents.Stage.COOKIE_RENEWAL, ConnectionIncidents.Reason.NETWORK_TIMEOUT);
            return false;
        }).thenAnswer(call -> {
            incidents.record(7L, ConnectionIncidents.Stage.COOKIE_RENEWAL, ConnectionIncidents.Reason.VERIFICATION_REQUIRED);
            return false;
        });

        ReflectionTestUtils.invokeMethod(service, "scheduleSessionExpiryRenewal", 7L);
        callbacks.remove().run();
        assertEquals(1, account.getStatus());
        assertEquals("RETRY_WAIT", service.getRenewalStatus(7L).state());
        assertEquals(300L, delays.get(1));
        callbacks.remove().run();
        assertEquals("VERIFICATION_REQUIRED", service.getRenewalStatus(7L).state());
        assertTrue(callbacks.isEmpty());
        verify(cookies, org.mockito.Mockito.times(2)).refreshCookie(7L);
        org.mockito.Mockito.verifyNoInteractions(sockets);
    }

    @Test
    void sessionExpiryStartsPromptCoalescedRenewalAndReconnects() {
        WebSocketTokenServiceImpl service = new WebSocketTokenServiceImpl();
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> future = mock(ScheduledFuture.class);
        CookieRefreshService cookieRefreshService = mock(CookieRefreshService.class);
        WebSocketService webSocketService = mock(WebSocketService.class);
        XianyuCookieMapper cookieMapper = mock(XianyuCookieMapper.class);
        XianyuAccountMapper accountMapper = mock(XianyuAccountMapper.class);
        XianyuAccount account = new XianyuAccount();
        account.setId(7L);
        account.setStatus(1);
        when(accountMapper.selectById(7L)).thenReturn(account);
        OperationLogService operationLogService = mock(OperationLogService.class);
        AtomicReference<Runnable> renewalAction = new AtomicReference<>();
        AtomicLong delaySeconds = new AtomicLong(-1);

        ReflectionTestUtils.setField(service, "webSocketScheduler", scheduler);
        ReflectionTestUtils.setField(service, "cookieRefreshService", cookieRefreshService);
        ReflectionTestUtils.setField(service, "webSocketService", webSocketService);
        ReflectionTestUtils.setField(service, "xianyuCookieMapper", cookieMapper);
        ReflectionTestUtils.setField(service, "xianyuAccountMapper", accountMapper);
        ReflectionTestUtils.setField(service, "operationLogService", operationLogService);

        doAnswer(invocation -> {
            renewalAction.set(invocation.getArgument(0));
            delaySeconds.set(invocation.getArgument(1));
            return future;
        }).when(scheduler).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.SECONDS));
        when(cookieRefreshService.refreshCookie(7L)).thenReturn(true);
        when(webSocketService.startWebSocket(7L)).thenReturn(true);

        ReflectionTestUtils.invokeMethod(service, "scheduleSessionExpiryRenewal", 7L);

        assertTrue(delaySeconds.get() >= 3 && delaySeconds.get() <= 8);
        assertEquals("REFRESH_PENDING", service.getRenewalStatus(7L).state());

        renewalAction.get().run();

        WebSocketTokenService.RenewalStatus status = service.getRenewalStatus(7L);
        assertEquals("SUCCESS", status.state());
        verify(cookieRefreshService).refreshCookie(7L);
        verify(webSocketService).startWebSocket(7L);
    }
}
