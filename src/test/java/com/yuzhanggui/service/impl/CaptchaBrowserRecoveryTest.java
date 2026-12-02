package com.yuzhanggui.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.Cookie;
import com.yuzhanggui.captcha.CaptchaAttemptDiagnostics;
import com.yuzhanggui.captcha.CaptchaEvidenceStore;
import com.yuzhanggui.captcha.CaptchaComponentObserver;
import com.yuzhanggui.config.PlaywrightManager;
import com.yuzhanggui.entity.XianyuCookie;
import com.yuzhanggui.mapper.XianyuCookieMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.yuzhanggui.captcha.CaptchaAttemptDiagnostics.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings({"unchecked", "rawtypes"})
class CaptchaBrowserRecoveryTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path evidenceDirectory;
    private static final String URL = "https://h5api.m.goofish.com/punish?token=fixture-secret";
    private final CookieRefreshServiceImpl service = spy(new CookieRefreshServiceImpl());
    private final XianyuCookieMapper mapper = mock(XianyuCookieMapper.class);
    private final PlaywrightManager manager = mock(PlaywrightManager.class);
    private final BrowserContext context = mock(BrowserContext.class);
    private final Page page = mock(Page.class);
    private final CaptchaAttemptDiagnostics diagnostics = new CaptchaAttemptDiagnostics();
    private XianyuCookie original;

    @Test
    void headlessModeAutomaticallyCapturesButDoesNotSaveCredentialsOrDrag() {
        var store = new CaptchaEvidenceStore(evidenceDirectory.toString(), true, 100);
        var observer = mock(CaptchaComponentObserver.class);
        ReflectionTestUtils.setField(diagnostics, "evidenceStore", store);
        ReflectionTestUtils.setField(diagnostics, "componentObserver", observer);
        ReflectionTestUtils.setField(service, "captchaBrowserHeadless", true);
        when(observer.observe(eq(page), eq(store), anyString(), anyLong())).thenReturn(
                new CaptchaEvidenceStore.Observation(CaptchaEvidenceStore.ComponentType.NC_TRACK, 1, 1,
                        CaptchaEvidenceStore.CaptureStatus.CAPTURED, "fixture.png"));
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(HEADLESS_WITHOUT_REMOTE);
        verify(observer).observe(eq(page), eq(store), anyString(), anyLong());
        verify(page).navigate(eq(URL), any(Page.NavigateOptions.class));
        verify(context, never()).cookies(anyList());
        verify(manager, never()).saveContext(anyLong(), any());
        verify(mapper, never()).update(isNull(), any(Wrapper.class));
        assertEquals(CaptchaEvidenceStore.CaptureStatus.CAPTURED,
                store.history().records().getFirst().observation().status());
    }

    @Test
    void headlessUnknownComponentStopsWithinBudgetAndKeepsMetadata() {
        var store = new CaptchaEvidenceStore(evidenceDirectory.toString(), true, 100);
        var observer = mock(CaptchaComponentObserver.class);
        ReflectionTestUtils.setField(diagnostics, "evidenceStore", store);
        ReflectionTestUtils.setField(diagnostics, "componentObserver", observer);
        ReflectionTestUtils.setField(service, "captchaBrowserHeadless", true);
        when(observer.observe(eq(page), eq(store), anyString(), anyLong())).thenReturn(
                new CaptchaEvidenceStore.Observation(CaptchaEvidenceStore.ComponentType.UNKNOWN, 1, 0,
                        CaptchaEvidenceStore.CaptureStatus.NOT_FOUND, null));
        AtomicLong clock = new AtomicLong();
        doAnswer(call -> clock.getAndAdd(TimeUnit.MILLISECONDS.toNanos(100))).when(service).captchaNowNanos();
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(HEADLESS_WITHOUT_REMOTE);
        verify(observer, atMost(12)).observe(eq(page), eq(store), anyString(), anyLong());
        verify(observer, atLeastOnce()).observe(eq(page), eq(store), anyString(), anyLong());
        verify(context).close();
        assertEquals(1, store.history().records().size());
        assertEquals(CaptchaEvidenceStore.CaptureStatus.NOT_FOUND,
                store.history().records().getFirst().observation().status());
    }

    @BeforeAll
    static void initMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), XianyuCookie.class);
    }

    @BeforeEach
    void setup() {
        original = cookie(1L, "unb=fixture; x5sec=old; _m_h5_tk=fixture_expiry");
        ReflectionTestUtils.setField(service, "cookieMapper", mapper);
        ReflectionTestUtils.setField(service, "playwrightManager", manager);
        ReflectionTestUtils.setField(service, "captchaDiagnostics", diagnostics);
        ReflectionTestUtils.setField(service, "credentialUpdateCoordinator", new CredentialUpdateCoordinator());
        ReflectionTestUtils.setField(service, "captchaBrowserHeadless", false);
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(original);
        when(mapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        when(manager.createContext(7L)).thenReturn(context);
        when(context.newPage()).thenReturn(page);
        when(context.cookies(anyList())).thenReturn(List.of(new Cookie("x5sec", "new")));
    }

    @AfterEach
    void clearInterrupt() { Thread.interrupted(); }

    private XianyuCookie cookie(long id, String value) {
        var cookie = new XianyuCookie();
        cookie.setId(id);
        cookie.setXianyuAccountId(7L);
        cookie.setCookieText(value);
        return cookie;
    }

    private void assertOutcome(CaptchaAttemptDiagnostics.Outcome outcome) {
        assertEquals(outcome, diagnostics.snapshot().recentAttempts().getLast().outcome());
        assertEquals(0L, diagnostics.snapshot().inProgress());
    }

    private void advanceClockBySeconds(long seconds) {
        AtomicLong clock = new AtomicLong();
        doAnswer(call -> clock.getAndAdd(TimeUnit.SECONDS.toNanos(seconds))).when(service).captchaNowNanos();
        ReflectionTestUtils.setField(service, "captchaTimeoutSeconds", 10);
    }

    @Test
    void capturedCredentialIsPersistedButNotMarkedPlatformVerified() {
        assertTrue(service.completeCaptcha(7L, URL));
        assertOutcome(CREDENTIAL_CAPTURED);
        ArgumentCaptor<LambdaUpdateWrapper> update = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(mapper).update(isNull(), update.capture());
        var wrapper = update.getValue();
        assertTrue(wrapper.getSqlSegment().contains("id"));
        assertTrue(wrapper.getSqlSegment().contains("cookie_text"));
        assertTrue(wrapper.getParamNameValuePairs().containsValue(1L));
        assertTrue(wrapper.getParamNameValuePairs().containsValue(original.getCookieText()));
        assertFalse(wrapper.getSqlSet().contains("cookie_status"));
        assertTrue(wrapper.getSqlSet().contains("websocket_token"));
        assertTrue(wrapper.getSqlSet().contains("token_expire_time"));
        verify(manager).saveContext(7L, context);
        verify(context).close();
    }

    @Test
    void concurrentNewLoginCannotBeOverwritten() {
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(original, cookie(2L, "unb=fixture; x5sec=new-login"));
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(SUPERSEDED);
        verify(mapper, never()).update(isNull(), any(Wrapper.class));
        verify(manager, never()).saveContext(anyLong(), any());
        verify(context).close();
    }

    @Test
    void changedCredentialsOnSameRowAreAlsoProtected() {
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(original, cookie(1L, "unb=fixture; x5sec=new-login"));
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(SUPERSEDED);
        verify(mapper, never()).update(isNull(), any(Wrapper.class));
    }

    @Test
    void zeroRowUpdateIsNotReportedAsCaptured() {
        when(mapper.update(isNull(), any(Wrapper.class))).thenReturn(0);
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(SUPERSEDED);
        verify(manager, never()).saveContext(anyLong(), any());
    }

    @Test
    void anUnchangedCookieTimesOutAndPumpsThePlaywrightEventLoop() {
        advanceClockBySeconds(1);
        when(context.cookies(anyList())).thenReturn(List.of(new Cookie("x5sec", "old")));
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(TIMED_OUT);
        verify(page, atLeastOnce()).waitForTimeout(doubleThat(value -> value > 0 && value <= 250));
        verify(mapper, never()).update(isNull(), any(Wrapper.class));
        verify(context).close();
    }

    @Test
    void navigationAndPollingShareOneDeadline() {
        advanceClockBySeconds(5);
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(TIMED_OUT);
        var options = ArgumentCaptor.forClass(Page.NavigateOptions.class);
        verify(page).navigate(eq(URL), options.capture());
        assertEquals(5_000D, options.getValue().timeout);
        verify(context, never()).cookies(anyList());
    }

    @Test
    void closingThePageStopsWithoutWaitingForTheWholeTimeout() {
        when(page.isClosed()).thenReturn(true);
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(PAGE_CLOSED);
        verify(context, never()).cookies(anyList());
    }

    @Test
    void navigationAbortMayStillDeliverACredential() {
        when(page.navigate(anyString(), any(Page.NavigateOptions.class)))
                .thenThrow(new RuntimeException("fixture navigation aborted"));
        assertTrue(service.completeCaptcha(7L, URL));
        assertOutcome(CREDENTIAL_CAPTURED);
    }

    @Test
    void interruptedWorkerReleasesItsSlotAndAccountGuard() {
        Thread.currentThread().interrupt();
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(INTERRUPTED);
        assertTrue(Thread.currentThread().isInterrupted());
        Thread.interrupted();
        assertTrue(service.completeCaptcha(7L, URL));
        assertOutcome(CREDENTIAL_CAPTURED);
    }

    @Test
    void browserErrorReleasesResourcesAndDoesNotLeakSecretsIntoDiagnostics() throws Exception {
        when(manager.createContext(7L)).thenThrow(new RuntimeException("secret-cookie=" + URL)).thenReturn(context);
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(ERROR);
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(diagnostics.snapshot());
        assertFalse(json.contains("secret-cookie"));
        assertFalse(json.contains("fixture-secret"));
        assertTrue(service.completeCaptcha(7L, URL));
    }

    @Test
    void missingCookieDoesNotCreateABrowser() {
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(null);
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(NO_COOKIE);
        verifyNoInteractions(manager);
    }

    @Test
    void disabledModeIsCountedExplicitly() {
        ReflectionTestUtils.setField(service, "captchaBrowserEnabled", false);
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(DISABLED);
        verifyNoInteractions(manager, mapper);
    }

    @Test
    void headlessWithoutRemoteIsNotSilentlyTreatedAsSuccess() {
        ReflectionTestUtils.setField(service, "captchaBrowserHeadless", true);
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(HEADLESS_WITHOUT_REMOTE);
        verifyNoInteractions(manager, mapper);
    }

    @Test
    void remoteModeCanCollectCookiesWithHeadlessSetting() {
        ReflectionTestUtils.setField(service, "captchaBrowserHeadless", true);
        ReflectionTestUtils.setField(service, "captchaRemoteEnabled", true);
        assertTrue(service.completeCaptcha(7L, URL));
        assertOutcome(CREDENTIAL_CAPTURED);
    }

    @Test
    void capacityRejectionDoesNotLeakTheAccountGuard() {
        ReflectionTestUtils.setField(service, "captchaSlots", new Semaphore(0));
        assertFalse(service.completeCaptcha(7L, URL));
        assertOutcome(CAPACITY_EXCEEDED);
        ReflectionTestUtils.setField(service, "captchaSlots", new Semaphore(1));
        assertTrue(service.completeCaptcha(7L, URL));
    }

    @Test
    void duplicateAccountRequestsAreCoalesced() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> service.completeCaptcha(7L, URL));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertFalse(service.completeCaptcha(7L, URL));
                assertEquals(1L, diagnostics.snapshot().outcomeCounts().get(ACCOUNT_BUSY));
            } finally {
                release.countDown();
            }
            assertTrue(first.get(5, TimeUnit.SECONDS));
        }
        verify(manager, times(1)).createContext(7L);
        assertEquals(0L, diagnostics.snapshot().inProgress());
    }

    @Test
    void caseVariantsAreMergedWithoutChangingOtherCredentials() {
        Map<String, String> original = Map.of("X5SEC", "old", "x5secdata", "challenge", "unb", "original");
        Map<String, String> browser = Map.of("x5sec", "new", "X5STEP", "2", "unb", "other-account");
        var merged = CookieRefreshServiceImpl.mergeCaptchaCookies(original, browser);
        assertEquals("new", merged.get("x5sec"));
        assertEquals("original", merged.get("unb"));
        assertFalse(merged.containsKey("X5SEC"));
        assertFalse(merged.containsKey("x5secdata"));
        assertFalse(merged.containsKey("x5step"));
        assertEquals("old", original.get("X5SEC"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "http://goofish.com/punish", "https://goofish.com.evil.example/", "https://evilgoofish.com/",
            "https://goofish.com@evil.example/", "https://user:secret@goofish.com/", "file:///tmp/test",
            "https://goofish.com:8443/", "https://[broken"})
    void untrustedOrInvalidUrlsNeverReceiveAccountCookies(String url) {
        assertFalse(service.completeCaptcha(7L, url));
        assertOutcome(INVALID_REQUEST);
        verifyNoInteractions(manager, mapper);
    }

    @Test
    void missingOrInvalidAccountIsRejected() {
        assertFalse(service.completeCaptcha(null, URL));
        assertFalse(service.completeCaptcha(-1L, URL));
        assertOutcome(INVALID_REQUEST);
        verifyNoInteractions(manager, mapper);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://h5api.m.goofish.com/punish", "https://taobao.com/", "https://captcha.alibaba.com/",
            " https://WWW.GOOFISH.COM:443/punish "})
    void officialHttpsUrlsAreAccepted(String url) {
        assertTrue(CookieRefreshServiceImpl.isTrustedCaptchaUrl(url));
    }
}
