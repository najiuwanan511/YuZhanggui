package com.yuzhanggui.service.impl;

import com.yuzhanggui.entity.XianyuAccount;
import com.yuzhanggui.mapper.XianyuAccountMapper;
import com.yuzhanggui.service.AccountService;
import com.yuzhanggui.service.WebSocketTokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebSocketCaptchaCredentialHandoffTest {
    private static final String OLD = "unb=fixture; x5sec=old";
    private static final String FRESH = "unb=fixture; x5sec=new";
    private final WebSocketServiceImpl service = spy(new WebSocketServiceImpl());
    private final AccountService accounts = mock(AccountService.class);
    private final WebSocketTokenService tokens = mock(WebSocketTokenService.class);

    @BeforeEach
    void setup() throws Exception {
        XianyuAccountMapper mapper = mock(XianyuAccountMapper.class);
        XianyuAccount account = new XianyuAccount();
        account.setId(7L);
        account.setStatus(1);
        when(mapper.selectById(7L)).thenReturn(account);
        when(accounts.getCookieByAccountId(7L)).thenReturn(OLD, FRESH);
        when(accounts.getOrGenerateDeviceId(7L, "fixture")).thenReturn("fixture-device");
        when(tokens.getAccessToken(7L)).thenReturn("fixture-token");
        doReturn(true).when(service).connectWebSocket(anyLong(), anyString(), anyString(), anyString(), anyString());
        ReflectionTestUtils.setField(service, "xianyuAccountMapper", mapper);
        ReflectionTestUtils.setField(service, "accountService", accounts);
        ReflectionTestUtils.setField(service, "tokenService", tokens);
    }

    @Test
    void connectionUsesTheCookiePersistedDuringTokenRecovery() throws Exception {
        assertTrue(service.startWebSocket(7L));
        var order = inOrder(accounts, tokens, service);
        order.verify(accounts).getCookieByAccountId(7L);
        order.verify(tokens).getAccessToken(7L);
        order.verify(accounts).getCookieByAccountId(7L);
        order.verify(service).connectWebSocket(7L, FRESH, "fixture-device", "fixture-token", "fixture");
        verify(service, never()).connectWebSocket(eq(7L), eq(OLD), anyString(), anyString(), anyString());
    }

    @Test
    void anUnchangedCookieStillConnectsNormally() throws Exception {
        when(accounts.getCookieByAccountId(7L)).thenReturn(OLD);
        assertTrue(service.startWebSocket(7L));
        verify(service).connectWebSocket(7L, OLD, "fixture-device", "fixture-token", "fixture");
    }

    @Test
    void aChangedLoginIdentityCannotBeMixedWithTheOldToken() throws Exception {
        when(accounts.getCookieByAccountId(7L)).thenReturn(OLD, "unb=other-fixture; x5sec=new");
        assertFalse(service.startWebSocket(7L));
        verify(service, never()).connectWebSocket(anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aDeletedCookieCannotFallBackToTheStaleSnapshot() throws Exception {
        when(accounts.getCookieByAccountId(7L)).thenReturn(OLD, "");
        assertFalse(service.startWebSocket(7L));
        verify(service, never()).connectWebSocket(anyLong(), anyString(), anyString(), anyString(), anyString());
    }
}
