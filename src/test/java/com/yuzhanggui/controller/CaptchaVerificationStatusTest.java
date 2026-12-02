package com.yuzhanggui.controller;

import com.yuzhanggui.captcha.CaptchaAttemptDiagnostics;
import com.yuzhanggui.service.WebSocketService;
import com.yuzhanggui.service.WebSocketTokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CaptchaVerificationStatusTest {
    private final WebSocketController controller = new WebSocketController();
    private final WebSocketService sockets = mock(WebSocketService.class);
    private final WebSocketTokenService tokens = mock(WebSocketTokenService.class);
    private final WebSocketController.ClearCaptchaWaitReqDTO request =
            new WebSocketController.ClearCaptchaWaitReqDTO();

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(controller, "webSocketService", sockets);
        ReflectionTestUtils.setField(controller, "webSocketTokenService", tokens);
        request.setXianyuAccountId(7L);
    }

    @Test
    void connectedAndNoChallengeIsReportedAsRestored() {
        when(sockets.isConnected(7L)).thenReturn(true);
        var result = controller.completeCaptchaVerification(request);
        assertEquals(200, result.getCode());
        assertTrue(result.getData().getConnected());
        assertFalse(result.getData().getNeedCaptcha());
        verify(tokens, never()).clearCaptchaWait(anyLong());
        verify(tokens, never()).getAccessToken(anyLong());
        verify(sockets, never()).startWebSocket(anyLong());
    }

    @Test
    void pendingChallengeIsNeverReportedAsConnected() {
        when(tokens.isCaptchaPending(7L)).thenReturn(true);
        when(sockets.isConnected(7L)).thenReturn(true);
        var result = controller.completeCaptchaVerification(request);
        assertEquals(1001, result.getCode());
        assertFalse(result.getData().getConnected());
        assertTrue(result.getData().getNeedCaptcha());
        verify(sockets, never()).isConnected(anyLong());
    }

    @Test
    void missingChallengeDoesNotProveAConnection() {
        var result = controller.completeCaptchaVerification(request);
        assertEquals(1001, result.getCode());
        assertFalse(result.getData().getConnected());
        assertFalse(result.getData().getNeedCaptcha());
        assertTrue(result.getData().getMessage().contains("尚未确认"));
    }

    @Test
    void missingAccountDoesNotAccessRuntimeState() {
        request.setXianyuAccountId(null);
        assertEquals(500, controller.completeCaptchaVerification(request).getCode());
        verifyNoInteractions(sockets, tokens);
    }

    @Test
    void diagnosticsEndpointReturnsOnlyTheDiagnosticsSnapshot() {
        var diagnostics = new CaptchaAttemptDiagnostics();
        var endpoint = new CaptchaDiagnosticsController(diagnostics);
        assertEquals(200, endpoint.diagnostics().getCode());
        assertEquals(0L, endpoint.diagnostics().getData().totalRequests());
    }

    @Test
    void historyEndpointReadsDurableRecords(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) {
        var diagnostics = new CaptchaAttemptDiagnostics();
        var store = new com.yuzhanggui.captcha.CaptchaEvidenceStore(directory.toString(), true, 100);
        ReflectionTestUtils.setField(diagnostics, "evidenceStore", store);
        diagnostics.required(7L);
        var endpoint = new CaptchaDiagnosticsController(diagnostics);
        assertEquals(200, endpoint.history().getCode());
        assertEquals(CaptchaAttemptDiagnostics.Outcome.VERIFICATION_REQUIRED,
                endpoint.history().getData().records().getFirst().outcome());
    }
}
