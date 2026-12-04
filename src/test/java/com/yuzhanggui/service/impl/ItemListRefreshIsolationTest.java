package com.yuzhanggui.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhanggui.controller.dto.AllItemsReqDTO;
import com.yuzhanggui.mapper.XianyuAccountMapper;
import com.yuzhanggui.service.AccountService;
import com.yuzhanggui.service.GoodsInfoService;
import com.yuzhanggui.service.ItemDetailSyncService;
import com.yuzhanggui.service.WebSocketTokenService;
import com.yuzhanggui.utils.HumanLikeDelayUtils;
import com.yuzhanggui.utils.XianyuApiUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ItemListRefreshIsolationTest {
    private static final String COOKIE = "_m_h5_tk=fixture; unb=fixture";
    private static final String API = "mtop.idle.web.xyh.item.list";
    private static final String FIRST = """
            {"ret":["SUCCESS"],"data":{"nextPage":true,"cardList":[
              {"cardData":{"id":"one","detailParams":{"itemId":"one"}}}]}}
            """;
    private static final String LAST = """
            {"ret":["SUCCESS"],"data":{"nextPage":false,"cardList":[
              {"cardData":{"id":"two","detailParams":{"itemId":"two"}}}]}}
            """;

    @Mock AccountService accountService;
    @Mock XianyuAccountMapper accountMapper;
    @Mock WebSocketTokenService webSocketTokenService;
    @Mock GoodsInfoService goodsInfoService;
    @Mock ItemDetailSyncService itemDetailSyncService;
    @Spy ObjectMapper objectMapper = new ObjectMapper();
    @InjectMocks ItemServiceImpl service;

    @BeforeEach
    void session() {
        when(accountService.getCookieByAccountId(1L)).thenReturn(COOKIE);
    }

    private AllItemsReqDTO request() {
        var request = new AllItemsReqDTO();
        request.setXianyuAccountId(1L);
        return request;
    }

    private void stubPage(MockedStatic<XianyuApiUtils> api, int page, String response) {
        api.when(() -> XianyuApiUtils.callApi(eq(API), argThat(map -> matchesPage(map, page)),
                eq(COOKIE), anyString(), anyString())).thenReturn(response);
    }

    private boolean matchesPage(Map<String, Object> params, int page) {
        return params != null && Integer.valueOf(page).equals(params.get("pageNumber"));
    }

    @Test
    void followsNextPageEvenOnAShortPageAndDefaultsToListOnly() {
        when(goodsInfoService.saveOrUpdateGoodsInfo(any(), eq(1L))).thenReturn(true);
        try (var api = mockStatic(XianyuApiUtils.class); var delays = mockStatic(HumanLikeDelayUtils.class)) {
            stubPage(api, 1, FIRST);
            stubPage(api, 2, LAST);
            var data = service.refreshItems(request()).getData();
            assertTrue(data.getComplete());
            assertEquals(2, data.getSuccessCount());
            assertNull(data.getSyncId());
            verify(goodsInfoService).markOfflineIfNotInRemote(1L, Set.of("one", "two"));
            verifyNoInteractions(itemDetailSyncService);
        }
    }

    @Test
    void failedSecondPageSavesFirstWithoutMarkingAnythingOffline() {
        when(goodsInfoService.saveOrUpdateGoodsInfo(any(), eq(1L))).thenReturn(true);
        try (var api = mockStatic(XianyuApiUtils.class); var delays = mockStatic(HumanLikeDelayUtils.class)) {
            stubPage(api, 1, FIRST);
            stubPage(api, 2, null);
            var request = request();
            request.setSyncDetails(true);
            var data = service.refreshItems(request).getData();
            assertTrue(data.getSuccess());
            assertFalse(data.getComplete());
            assertEquals(1, data.getSuccessCount());
            verify(goodsInfoService, never()).markOfflineIfNotInRemote(anyLong(), anySet());
            verifyNoInteractions(itemDetailSyncService);
        }
    }

    @Test
    void maxPagesDoesNotTreatTruncatedListAsComplete() {
        when(goodsInfoService.saveOrUpdateGoodsInfo(any(), eq(1L))).thenReturn(true);
        try (var api = mockStatic(XianyuApiUtils.class)) {
            stubPage(api, 1, FIRST);
            var request = request();
            request.setMaxPages(1);
            var data = service.refreshItems(request).getData();
            assertFalse(data.getComplete());
            verify(goodsInfoService, never()).markOfflineIfNotInRemote(anyLong(), anySet());
        }
    }
}
