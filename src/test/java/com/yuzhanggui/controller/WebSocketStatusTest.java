package com.yuzhanggui.controller;

import com.yuzhanggui.entity.XianyuAccount;
import com.yuzhanggui.mapper.XianyuAccountMapper;
import com.yuzhanggui.mapper.XianyuCookieMapper;
import com.yuzhanggui.mapper.XianyuGoodsConfigMapper;
import com.yuzhanggui.service.WebSocketService;
import com.yuzhanggui.service.WebSocketTokenService;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WebSocketStatusTest {
    @Test
    void reportsOnlyThePersistedAccountOnVerificationHoldAfterRestart() {
        WebSocketController controller = new WebSocketController();
        ApplicationContext context = mock(ApplicationContext.class);
        WebSocketService socket = mock(WebSocketService.class);
        WebSocketTokenService token = mock(WebSocketTokenService.class);
        XianyuAccountMapper accounts = mock(XianyuAccountMapper.class);
        ReflectionTestUtils.setField(controller, "applicationContext", context);
        ReflectionTestUtils.setField(controller, "webSocketService", socket);
        ReflectionTestUtils.setField(controller, "webSocketTokenService", token);
        when(context.getBean(XianyuAccountMapper.class)).thenReturn(accounts);
        when(context.getBean(XianyuCookieMapper.class)).thenReturn(mock(XianyuCookieMapper.class));
        when(context.getBean(XianyuGoodsConfigMapper.class)).thenReturn(mock(XianyuGoodsConfigMapper.class));
        XianyuAccount held = new XianyuAccount();
        held.setStatus(-2);
        XianyuAccount healthy = new XianyuAccount();
        healthy.setStatus(1);
        when(accounts.selectById(7L)).thenReturn(held);
        when(accounts.selectById(8L)).thenReturn(healthy);
        when(token.getRenewalStatus(7L)).thenReturn(WebSocketTokenService.RenewalStatus.idle());
        when(token.getRenewalStatus(8L)).thenReturn(WebSocketTokenService.RenewalStatus.idle());
        when(socket.isConnected(8L)).thenReturn(true);

        WebSocketController.GetWebSocketStatusReqDTO request = new WebSocketController.GetWebSocketStatusReqDTO();
        request.setXianyuAccountId(7L);
        var heldStatus = controller.getWebSocketStatus(request).getData();
        request.setXianyuAccountId(8L);
        var healthyStatus = controller.getWebSocketStatus(request).getData();

        assertTrue(heldStatus.getCaptchaRequired());
        assertFalse(heldStatus.getConnected());
        assertNull(heldStatus.getCaptchaUrl());
        assertFalse(healthyStatus.getCaptchaRequired());
        assertTrue(healthyStatus.getConnected());
        assertNull(healthyStatus.getLastFailureReason());

        var incidents = new com.yuzhanggui.service.impl.ConnectionIncidents();
        ReflectionTestUtils.setField(controller, "connectionIncidents", incidents);
        incidents.record(7L, com.yuzhanggui.service.impl.ConnectionIncidents.Stage.COOKIE_CHECK,
                com.yuzhanggui.service.impl.ConnectionIncidents.Reason.NETWORK_TIMEOUT);
        request.setXianyuAccountId(7L);
        var failed = controller.getWebSocketStatus(request).getData();
        assertFalse(failed.getCaptchaRequired());
        org.junit.jupiter.api.Assertions.assertEquals("COOKIE_CHECK", failed.getLastFailureStage());
        org.junit.jupiter.api.Assertions.assertEquals("NETWORK_TIMEOUT", failed.getLastFailureReason());
        assertTrue(failed.getLastFailureAt() > 0);
        request.setXianyuAccountId(8L);
        assertNull(controller.getWebSocketStatus(request).getData().getLastFailureReason());

        var lookup = new com.yuzhanggui.service.delivery.OrderLookupHealth();
        ReflectionTestUtils.setField(controller, "orderLookupHealth", lookup);
        lookup.record(8L, com.yuzhanggui.service.delivery.OrderLookupHealth.Outcome.NETWORK_TIMEOUT);
        var healthySocket = controller.getWebSocketStatus(request).getData();
        assertTrue(healthySocket.getConnected());
        org.junit.jupiter.api.Assertions.assertEquals("NETWORK_TIMEOUT", healthySocket.getOrderLookupOutcome());
        request.setXianyuAccountId(7L);
        assertNull(controller.getWebSocketStatus(request).getData().getOrderLookupOutcome());
    }
}
