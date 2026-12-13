package com.yuzhanggui.service.impl;

import com.google.gson.JsonObject;
import com.yuzhanggui.controller.dto.QRLoginSession;
import com.yuzhanggui.service.AccountService;
import com.yuzhanggui.service.WebSocketService;
import okhttp3.HttpUrl;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QRLoginServiceImplTest {

    @Test
    void mergesPassportCookiesAcrossQrRequests() {
        QRLoginSession session = new QRLoginSession("session-1");

        QRLoginServiceImpl.mergeSetCookieHeaders(session, List.of(
                "loginKey=abc; Path=/; HttpOnly",
                "unb=22129504; Domain=.goofish.com; Path=/"));

        assertEquals("abc", session.getCookies().get("loginKey"));
        assertEquals("22129504", session.getUnb());
    }

    @Test
    void acceptsCurrentAndLegacyScannedStatusNames() {
        assertTrue(QRLoginServiceImpl.isScannedStatus("SCANED"));
        assertTrue(QRLoginServiceImpl.isScannedStatus("SCANNED"));
    }

    @Test
    void readsStatusFromCompatibleResponseFields() {
        JsonObject data = new JsonObject();
        data.addProperty("status", "confirmed");

        assertEquals("CONFIRMED", QRLoginServiceImpl.readQRCodeStatus(data));
    }

    @Test
    void treatsCancellationOnlyAsAnExplicitTerminalStatus() {
        assertTrue(QRLoginServiceImpl.isCancelledStatus("CANCELLED"));
        assertTrue(!QRLoginServiceImpl.isCancelledStatus("PROCESSING"));
    }

    @Test
    void verificationSessionCanBeExtendedForHumanCheck() {
        QRLoginSession session = new QRLoginSession("session-2");

        session.setExpireTime(900000);

        assertEquals(900000, session.getExpireTime());
        assertTrue(!session.isExpired());
        assertTrue(!QRLoginServiceImpl.isTerminalSessionStatus("verification_required"));
        assertTrue(QRLoginServiceImpl.isTerminalSessionStatus("success"));
    }

    @Test
    void keepsWaitingWhenConsumedQrBelongsToVerificationSession() {
        assertTrue(QRLoginServiceImpl.shouldKeepWaitingAfterQRCodeExpired("verification_required"));
        assertTrue(!QRLoginServiceImpl.shouldKeepWaitingAfterQRCodeExpired("waiting"));
        assertTrue(!QRLoginServiceImpl.shouldKeepWaitingAfterQRCodeExpired("scanned"));
    }

    @Test
    void verificationWindowCanRestartAfterOriginalQrLifetime() {
        QRLoginSession session = new QRLoginSession("session-3");
        session.setCreatedTime(System.currentTimeMillis() - 20 * 60 * 1000L);
        assertTrue(session.isExpired());

        session.setCreatedTime(System.currentTimeMillis());
        session.setExpireTime(15 * 60 * 1000L);

        assertTrue(!session.isExpired());
    }

    @Test
    void extractsFaceVerificationProtocolValues() {
        String normalHtml = """
                <script>
                window.location.href="https:\\/\\/passport.goofish.com\\/iv\\/mini\\/verify_modes.htm?htoken=token_1&amp;_umidfg=";
                </script>
                """;
        HttpUrl pageUrl = HttpUrl.get("https://passport.goofish.com/iv/mini/normal_validate.htm?htoken=token_1");

        assertEquals("token_1", QRLoginServiceImpl.extractFaceToken(normalHtml, pageUrl.toString()));
        assertEquals(
                "https://passport.goofish.com/iv/mini/verify_modes.htm?htoken=token_1&_umidfg=1",
                QRLoginServiceImpl.extractVerificationModesUrl(normalHtml, pageUrl));
        assertEquals(
                "https://passport.goofish.com/iv/face?foo=1&bar=2",
                QRLoginServiceImpl.extractFaceQRCodeContent(
                        "new Qrcode({ text: \"https:\\/\\/passport.goofish.com\\/iv\\/face?foo=1&amp;bar=2\" });"));
    }

    @Test
    void readsSuccessfulFaceVerificationCallback() {
        JsonObject content = new JsonObject();
        content.addProperty("code", 3);
        content.addProperty("url", "https://passport.goofish.com/iv/mini/ivCheckLogin.htm?token=done");
        JsonObject response = new JsonObject();
        response.add("content", content);

        QRLoginServiceImpl.FaceCheckResult result = QRLoginServiceImpl.readFaceCheckResult(response);

        assertEquals("3", result.code());
        assertEquals("https://passport.goofish.com/iv/mini/ivCheckLogin.htm?token=done", result.completionUrl());
    }

    @Test
    void onlyAllowsTrustedVerificationHosts() {
        assertTrue(QRLoginServiceImpl.isTrustedVerificationHost("passport.goofish.com"));
        assertTrue(QRLoginServiceImpl.isTrustedVerificationHost("login.taobao.com"));
        assertTrue(!QRLoginServiceImpl.isTrustedVerificationHost("goofish.com.attacker.example"));
    }

    @Test
    void qrLoginRestartsWebSocketAfterPersistingFreshCookie() {
        QRLoginServiceImpl service = new QRLoginServiceImpl();
        AccountService accountService = mock(AccountService.class);
        WebSocketService webSocketService = mock(WebSocketService.class);
        when(accountService.saveAccountAndCookie(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("22129504"),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("fresh_1")))
                .thenReturn(7L);
        when(webSocketService.restartAfterCredentialUpdate(7L)).thenReturn(true);

        ReflectionTestUtils.setField(service, "accountService", accountService);
        ReflectionTestUtils.setField(service, "accountMapper", mock(com.yuzhanggui.mapper.XianyuAccountMapper.class));
        ReflectionTestUtils.setField(service, "credentialUpdateCoordinator", new CredentialUpdateCoordinator());
        ReflectionTestUtils.setField(service, "webSocketService", webSocketService);

        QRLoginSession session = new QRLoginSession("session-recovery");
        session.setUnb("22129504");
        LinkedHashMap<String, String> cookies = new LinkedHashMap<>();
        cookies.put("unb", "22129504");
        cookies.put("_m_h5_tk", "fresh_1");
        session.getCookies().putAll(cookies);

        ReflectionTestUtils.invokeMethod(service, "completeLogin", session);
        assertEquals("success", session.getStatus());

        verify(webSocketService).restartAfterCredentialUpdate(7L);
    }

    @Test
    void targetedQrRejectsAnotherAccountWithoutWritingCredentials() {
        var fixture = new TargetedFixture();
        var session = fixture.session("other-account");
        fixture.complete(session);
        assertEquals("error", session.getStatus());
        assertTrue(session.getCompletionError().contains("不一致"));
        org.mockito.Mockito.verifyNoInteractions(fixture.accounts, fixture.socket);
    }

    @Test
    void matchingQrOnlyWritesTheTargetBeforeRestartingItsConnection() {
        var fixture = new TargetedFixture();
        var session = fixture.session("target-account");
        when(fixture.accounts.updateAccountCookie(7L, "target-account", "unb=target-account")).thenReturn(true);
        fixture.complete(session);
        assertEquals("success", session.getStatus());
        var order = org.mockito.Mockito.inOrder(fixture.accounts, fixture.socket);
        order.verify(fixture.accounts).updateAccountCookie(7L, "target-account", "unb=target-account");
        order.verify(fixture.socket).restartAfterCredentialUpdate(7L);
        order.verifyNoMoreInteractions();
    }

    @Test
    void olderQrCannotOverwriteANewerAuthorization() {
        var fixture = new TargetedFixture();
        var session = fixture.session("target-account");
        fixture.coordinator.withAccountLock(7L, () -> fixture.coordinator.invalidate(7L));
        fixture.complete(session);
        assertEquals("error", session.getStatus());
        assertTrue(session.getCompletionError().contains("已被更新"));
        org.mockito.Mockito.verifyNoInteractions(fixture.accounts, fixture.socket);
    }

    @Test
    void failedSaveDoesNotReportConfirmationOrRestart() {
        var fixture = new TargetedFixture();
        var session = fixture.session("target-account");
        fixture.complete(session);
        assertEquals("error", session.getStatus());
        assertTrue(session.getCompletionError().contains("保存失败"));
        org.mockito.Mockito.verifyNoInteractions(fixture.socket);
    }

    private static class TargetedFixture {
        final QRLoginServiceImpl service = new QRLoginServiceImpl();
        final AccountService accounts = mock(AccountService.class);
        final WebSocketService socket = mock(WebSocketService.class);
        final CredentialUpdateCoordinator coordinator = new CredentialUpdateCoordinator();

        TargetedFixture() {
            var mapper = mock(com.yuzhanggui.mapper.XianyuAccountMapper.class);
            var account = new com.yuzhanggui.entity.XianyuAccount();
            account.setUnb("target-account");
            when(mapper.selectById(7L)).thenReturn(account);
            ReflectionTestUtils.setField(service, "accountMapper", mapper);
            ReflectionTestUtils.setField(service, "accountService", accounts);
            ReflectionTestUtils.setField(service, "webSocketService", socket);
            ReflectionTestUtils.setField(service, "credentialUpdateCoordinator", coordinator);
        }

        QRLoginSession session(String unb) {
            var session = new QRLoginSession("targeted-fixture");
            session.setUnb(unb);
            session.getCookies().put("unb", unb);
            session.setTargetAccountId(7L);
            session.setCredentialGeneration(coordinator.currentRevision());
            return session;
        }

        void complete(QRLoginSession session) {
            ReflectionTestUtils.invokeMethod(service, "completeLogin", session);
        }
    }
}
