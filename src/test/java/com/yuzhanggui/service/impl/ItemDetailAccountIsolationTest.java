package com.yuzhanggui.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhanggui.controller.dto.ItemDTO;
import com.yuzhanggui.mapper.XianyuAccountMapper;
import com.yuzhanggui.service.AccountService;
import com.yuzhanggui.service.ItemDetailSyncService;
import com.yuzhanggui.service.WebSocketTokenService;
import com.yuzhanggui.utils.XianyuApiUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ItemDetailAccountIsolationTest {
    @Mock AccountService accountService;
    @Mock WebSocketTokenService webSocketTokenService;
    @Mock XianyuAccountMapper accountMapper;
    @Mock ItemDetailSyncService self;
    @Spy ObjectMapper objectMapper = new ObjectMapper();
    @InjectMocks ItemDetailSyncServiceImpl service;

    private static ItemDTO item(String id) {
        var item = new ItemDTO();
        item.setId(id);
        return item;
    }

    @Test
    void twoConcurrentStartsShareOneJobAndOtherAccountGetsItsOwn() throws Exception {
        when(accountService.getCookieByAccountId(1L)).thenReturn("fixture-a");
        when(accountService.getCookieByAccountId(2L)).thenReturn("fixture-b");
        var products = List.of(item("one"));
        var go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var one = executor.submit(() -> { go.await(); return service.startSync(1L, products); });
            var two = executor.submit(() -> { go.await(); return service.startSync(1L, products); });
            go.countDown();
            var id = one.get(5, TimeUnit.SECONDS);
            assertEquals(id, two.get(5, TimeUnit.SECONDS));
            assertNotEquals(id, service.startSync(2L, products));
            assertFalse(service.syncSingleItem(1L, "one").isSuccess());
            verify(self, times(1)).executeSync(eq(id), eq(1L), eq(products), eq("fixture-a"));
            verify(self, times(1)).executeSync(anyString(), eq(2L), eq(products), eq("fixture-b"));
        }
    }

    @Test
    void verificationStopsOnlyTheAffectedBatch() {
        when(accountService.getCookieByAccountId(1L)).thenReturn("fixture-a");
        when(accountService.getCookieByAccountId(2L)).thenReturn("fixture-b");
        var aProducts = List.of(item("one"), item("two"));
        var a = service.startSync(1L, aProducts);
        var b = service.startSync(2L, List.of(item("three")));
        try (var api = mockStatic(XianyuApiUtils.class)) {
            api.when(() -> XianyuApiUtils.callApi(anyString(), eq(Map.of("itemId", "one")), eq("fixture-a")))
                    .thenReturn("{\"ret\":[\"FAIL_SYS_USER_VALIDATE\"]}");
            service.executeSync(a, 1L, aProducts, "fixture-a");
            api.verify(() -> XianyuApiUtils.callApi(anyString(), eq(Map.of("itemId", "one")), eq("fixture-a")));
            api.verifyNoMoreInteractions();
        }
        assertTrue(service.getProgress(a).getVerificationRequired());
        assertTrue(service.getProgress(a).getIsCompleted());
        assertFalse(service.isSyncing(1L));
        assertTrue(service.isSyncing(2L));
        assertTrue(service.getProgress(b).getIsRunning());
        verify(webSocketTokenService).pauseForVerification(eq(1L), anyString(), anyString());
        verify(webSocketTokenService, never()).pauseForVerification(eq(2L), any(), anyString());
    }
}
