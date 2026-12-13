package com.yuzhanggui.websocket;

import com.yuzhanggui.service.WebSocketService;
import com.yuzhanggui.service.impl.WebSocketServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.mockito.Mockito.*;

class WebSocketMessageRouterTest {
    @Test
    void deliversAcknowledgmentToTheMatchingAccountThroughAJdkProxy() {
        var target = new WebSocketServiceImpl();
        var client = mock(XianyuWebSocketClient.class);
        var otherClient = mock(XianyuWebSocketClient.class);
        @SuppressWarnings("unchecked")
        var clients = (Map<Long, XianyuWebSocketClient>) ReflectionTestUtils.getField(target, "webSocketClients");
        clients.put(7L, client);
        clients.put(8L, otherClient);
        var factory = new ProxyFactory(target);
        factory.setInterfaces(WebSocketService.class);
        factory.setProxyTargetClass(false);
        var router = new WebSocketMessageRouter();
        ReflectionTestUtils.setField(router, "webSocketService", factory.getProxy());

        router.route("7", Map.of("code", "200.0", "headers", Map.of("mid", "test-ack")));

        verify(client).completePendingResponse("test-ack", 200);
        verifyNoInteractions(otherClient);
    }
}
