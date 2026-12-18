package com.yuzhanggui.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class DeliveryReceiptTest {
    private static final class Connection extends XianyuWebSocketClient {
        String code;
        boolean failWrite;
        Connection() {
            super(URI.create("ws://localhost"), Map.of(), "1", null, mock(ExecutorService.class));
            ReflectionTestUtils.setField(this, "isConnected", true);
        }
        @Override public void send(String frame) {
            if (failWrite) throw new IllegalStateException("fixture write error");
            if (code == null) return;
            try {
                String mid = new ObjectMapper().readTree(frame).at("/headers/mid").asText();
                onMessage("{\"headers\":{\"mid\":\"" + mid + "\"},\"code\":" + code + "}");
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        }
    }

    @Test
    void noAcknowledgementIsNotSuccessForTextOrImages() {
        var client = new Connection();
        assertFalse(client.sendMessageWithResult("c", "b", "fixture", 0, true));
        assertFalse(client.sendImageMessageWithResult("c", "b", "fixture", 5, 5, 0, true));
    }

    @Test
    void receiptIsHandledEvenWhenBusinessExecutorIsStalled() {
        var client = new Connection();
        client.code = "\"200.0\"";
        assertTrue(client.sendMessageWithResult("c", "b", "fixture", 0, true));
        client.code = "200";
        assertTrue(client.sendImageMessageWithResult("c", "b", "fixture", 5, 5, 0, true));
        client.code = "403";
        assertFalse(client.sendImageMessageWithResult("c", "b", "fixture", 5, 5, 0, true));
    }

    @Test
    void chatRetainsItsCompatibilityBehavior() {
        var client = new Connection();
        assertTrue(client.sendMessageWithResult("c", "b", "fixture", 0));
        assertTrue(client.sendImageMessageWithResult("c", "b", "fixture", 5, 5, 0));
    }

    @Test
    void writeFailureDoesNotLeakWaiters() {
        var client = new Connection();
        client.failWrite = true;
        assertFalse(client.sendMessageWithResult("c", "b", "fixture", 0, true));
        assertTrue(((Map<?, ?>) ReflectionTestUtils.getField(client, "pendingResponses")).isEmpty());
    }
}
