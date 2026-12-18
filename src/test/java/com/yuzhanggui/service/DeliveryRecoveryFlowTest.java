package com.yuzhanggui.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.yuzhanggui.controller.OrderController;
import com.yuzhanggui.controller.dto.OrderDetailReqDTO;
import com.yuzhanggui.entity.*;
import com.yuzhanggui.event.chatMessageEvent.ChatMessageData;
import com.yuzhanggui.event.chatMessageEvent.ChatMessageReceivedEvent;
import com.yuzhanggui.event.chatMessageEvent.lister.ChatMessageEventAutoDeliveryListener;
import com.yuzhanggui.mapper.*;
import com.yuzhanggui.service.delivery.DeliveryMessageTemplateRenderer;
import com.yuzhanggui.service.delivery.DeliveryStrategyResolver;
import com.yuzhanggui.service.delivery.OrderDetailFetcher;
import com.yuzhanggui.service.delivery.OrderLookupHealth.Outcome;
import com.yuzhanggui.service.impl.AutoDeliveryServiceImpl;
import com.yuzhanggui.service.impl.DeliveryTaskServiceImpl;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.scheduling.TaskScheduler;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** Real event, queue, discovery, verification and delivery services; no live accounts or sends. */
class DeliveryRecoveryFlowTest {
    enum Recovery { SCHEDULED, REQUESTED, STILL_EXPIRED, WRONG_BUYER, REFUND, MISSING_RECEIPT, ACCOUNT_PAUSED }

    @ParameterizedTest
    @EnumSource(Recovery.class)
    void paidOrderWaitsForFreshDetailAndCanSendOnceOnly(Recovery recovery) {
        var orders = mock(XianyuGoodsOrderMapper.class);
        var tasks = new DeliveryTaskServiceImpl(orders);
        var delivery = new AutoDeliveryServiceImpl();
        var poll = new PendingOrderPollService();
        var platform = mock(OrderService.class);
        var blacklist = mock(BuyerBlacklistService.class);
        var socket = mock(WebSocketService.class);
        var accounts = mock(XianyuAccountMapper.class);
        var timer = mock(TaskScheduler.class);
        var schedule = mock(AutomationScheduleService.class);
        var scheduler = new DeliveryTaskScheduler(tasks, delivery, orders, mock(XianyuKamiItemMapper.class),
                accounts, platform, poll, socket, Runnable::run, timer, schedule, blacklist);
        setField(scheduler, "leaseSeconds", 120);
        setField(scheduler, "claimBatchSize", 10);
        doReturn(mock(ScheduledFuture.class)).when(timer).scheduleAtFixedRate(any(Runnable.class), any(Duration.class));
        when(schedule.tryAcquire(anyString())).thenReturn(true);
        var seller = new XianyuAccount();
        seller.setId(7L);
        seller.setStatus(1);
        seller.setUnb("seller");
        when(accounts.selectById(7L)).thenReturn(seller);
        when(accounts.selectList(any())).thenReturn(List.of(seller));
        when(socket.isConnected(7L)).thenReturn(true);
        when(socket.sendDeliveryMessage(7L, "chat", "buyer", "test-card"))
                .thenReturn(recovery != Recovery.MISSING_RECEIPT);

        var record = new AtomicReference<XianyuGoodsOrder>();
        when(orders.insert(any())).thenAnswer(call -> {
            XianyuGoodsOrder row = call.getArgument(0);
            row.setId(40L);
            record.set(row);
            return 1;
        });
        when(orders.selectByAccountIdAndOrderId(7L, "9923")).thenAnswer(call -> record.get());
        when(orders.selectById(40L)).thenAnswer(call -> record.get());
        when(orders.findDueDeliveryAccounts()).thenAnswer(call ->
                "PENDING".equals(record.get().getDeliveryStatus()) ? List.of(7L) : List.of());
        when(orders.lockDueTask(7L)).thenAnswer(call -> record.get());
        when(orders.claimTasks(eq(List.of(40L)), anyString(), anyInt())).thenAnswer(call -> {
            record.get().setLeaseOwner(call.getArgument(1));
            return 1;
        });
        when(orders.countActiveLease(eq(40L), anyString())).thenReturn(1);
        when(orders.markExternalAttemptStarted(eq(40L), anyString())).thenAnswer(call -> {
            if (recovery == Recovery.ACCOUNT_PAUSED) {
                seller.setStatus(-2);
                return 0;
            }
            record.get().setLastErrorCode("EXTERNAL_SEND_STARTED");
            return 1;
        });
        when(orders.markTaskReviewRequired(eq(40L), anyString(), anyString())).thenAnswer(call -> {
            record.get().setDeliveryStatus("REVIEW_REQUIRED");
            return 1;
        });
        when(orders.deferForAccountRecovery(eq(40L), anyString())).thenAnswer(call -> {
            record.get().setDeliveryStatus("RETRY_WAIT");
            return 1;
        });
        when(orders.updateLeasedDeliveryResult(eq(40L), anyString(), anyInt(), any(), any())).thenAnswer(call -> {
            record.get().setState(call.getArgument(2));
            record.get().setContent(call.getArgument(3));
            record.get().setFailReason(call.getArgument(4));
            return 1;
        });
        when(orders.deferBuyerVerificationTask(eq(40L), anyString(), anyString())).thenAnswer(call -> {
            record.get().setDeliveryStatus("RETRY_WAIT");
            record.get().setLeaseOwner(null);
            record.get().setLastErrorCode("BUYER_VERIFICATION_PENDING");
            return 1;
        });
        when(orders.hasWaitingVerification(7L)).thenAnswer(call -> "RETRY_WAIT".equals(record.get().getDeliveryStatus()));
        when(orders.advanceVerification(7L, "9923", "item", "buyer")).thenAnswer(call -> {
            if (!"RETRY_WAIT".equals(record.get().getDeliveryStatus())) return 0;
            record.get().setDeliveryStatus("PENDING");
            return 1;
        });
        when(orders.completeTask(eq(40L), anyString())).thenAnswer(call -> {
            record.get().setDeliveryStatus("COMPLETED");
            return 1;
        });
        setField(poll, "orderMapper", orders);
        setField(poll, "orderService", platform);
        when(platform.queryPendingOrders(7L)).thenReturn(List.of(Map.of(
                "commonData", Map.of("orderId", "9923", "itemId", "item", "orderStatus", "待发货"),
                "buyerInfoVO", Map.of("userId", "buyer"))));

        var goodsMapper = mock(XianyuGoodsInfoMapper.class);
        var item = new XianyuGoodsInfo();
        item.setId(27L);
        when(goodsMapper.selectOne(any(QueryWrapper.class))).thenReturn(item);
        var goods = mock(XianyuGoodsConfigMapper.class);
        var enabled = new XianyuGoodsConfig();
        enabled.setXianyuAutoDeliveryOn(1);
        when(goods.selectByAccountAndGoodsId(7L, "item")).thenReturn(enabled);
        var configMapper = mock(XianyuGoodsAutoDeliveryConfigMapper.class);
        var config = new XianyuGoodsAutoDeliveryConfig();
        config.setDeliveryMode(2);
        when(configMapper.findByAccountIdAndGoodsIdNoSku(7L, "item")).thenReturn(config);
        var details = mock(OrderDetailFetcher.class);
        var unavailable = new OrderDetailFetcher.Lookup(null, Outcome.TOKEN_EXPIRED);
        var fresh = new OrderDetailFetcher.OrderDetailInfo();
        fresh.buyerUserId = recovery == Recovery.WRONG_BUYER ? "other" : "buyer";
        fresh.xyGoodsId = "item";
        fresh.automaticDeliveryBlocked = recovery == Recovery.REFUND;
        when(details.lookup(7L, "item", "9923")).thenReturn(unavailable,
                recovery == Recovery.STILL_EXPIRED ? unavailable : new OrderDetailFetcher.Lookup(fresh, Outcome.AVAILABLE));
        var resolver = mock(DeliveryStrategyResolver.class);
        when(resolver.resolve(eq(2), any())).thenReturn("test-card");
        var cards = mock(KamiConfigService.class);
        setField(delivery, "orderMapper", orders);
        setField(delivery, "accountMapper", accounts);
        setField(delivery, "goodsConfigMapper", goods);
        setField(delivery, "goodsSkuService", mock(GoodsSkuService.class));
        setField(delivery, "autoDeliveryConfigMapper", configMapper);
        setField(delivery, "orderDetailFetcher", details);
        setField(delivery, "blacklistService", blacklist);
        setField(delivery, "webSocketService", socket);
        setField(delivery, "kamiConfigService", cards);
        setField(delivery, "deliveryStrategyResolver", resolver);
        setField(delivery, "messageTemplateRenderer", new DeliveryMessageTemplateRenderer());
        setField(delivery, "sentMessageSaveService", mock(SentMessageSaveService.class));
        setField(delivery, "emailNotifyService", mock(EmailNotifyService.class));

        var listener = new ChatMessageEventAutoDeliveryListener();
        setField(listener, "orderMapper", orders);
        setField(listener, "goodsInfoMapper", goodsMapper);
        setField(listener, "goodsConfigMapper", goods);
        setField(listener, "blacklistService", blacklist);
        setField(listener, "deliveryTaskService", tasks);
        var payment = new ChatMessageData();
        payment.setXianyuAccountId(7L);
        payment.setContentType(26);
        payment.setMsgContent("[已付款，待发货]");
        payment.setOrderId("9923");
        payment.setPnmId("payment");
        payment.setXyGoodsId("item");
        payment.setSenderUserId("buyer");
        payment.setSId("chat@goofish");
        var event = new ChatMessageReceivedEvent(this, payment);
        listener.handleChatMessageReceived(event);
        scheduler.dispatchDueTasks();
        assertEquals("RETRY_WAIT", record.get().getDeliveryStatus());
        verifyNoInteractions(resolver, cards);
        listener.handleChatMessageReceived(event);
        verify(orders).insert(any());
        if (recovery == Recovery.REQUESTED) {
            var controller = new OrderController();
            setField(controller, "orderMapper", orders);
            var request = new OrderDetailReqDTO();
            request.setXianyuAccountId(7L);
            request.setOrderId("9923");
            assertEquals(200, controller.recheckDelivery(request).getCode());
            assertNotEquals(200, controller.recheckDelivery(request).getCode());
        } else {
            scheduler.discoverOrdersFromApi();
            verify(platform).queryPendingOrders(7L);
        }
        assertEquals("PENDING", record.get().getDeliveryStatus());
        verifyNoInteractions(resolver, cards);
        scheduler.dispatchDueTasks();
        scheduler.dispatchDueTasks();
        verify(details, times(2)).lookup(7L, "item", "9923");
        if (recovery == Recovery.MISSING_RECEIPT) {
            assertEquals("REVIEW_REQUIRED", record.get().getDeliveryStatus());
            verify(socket, times(1)).sendDeliveryMessage(7L, "chat", "buyer", "test-card");
            verify(cards).markReservationReviewRequired("9923");
            verifyNoMoreInteractions(cards);
            verify(orders, never()).completeTask(anyLong(), anyString());
        } else if (recovery == Recovery.ACCOUNT_PAUSED) {
            assertEquals("RETRY_WAIT", record.get().getDeliveryStatus());
            verify(cards).releaseReservation("9923");
            verifyNoMoreInteractions(cards);
            verify(orders).deferForAccountRecovery(eq(40L), anyString());
            verify(socket, never()).sendDeliveryMessage(anyLong(), anyString(), anyString(), anyString());
        } else if (recovery == Recovery.SCHEDULED || recovery == Recovery.REQUESTED) {
            assertEquals("COMPLETED", record.get().getDeliveryStatus());
            verify(socket).sendDeliveryMessage(7L, "chat", "buyer", "test-card");
            verify(cards).commitReservation("9923", "9923", 7L, "item", "buyer", null);
        } else {
            verifyNoInteractions(resolver, cards);
            verify(socket, never()).sendDeliveryMessage(anyLong(), anyString(), anyString(), anyString());
            if (recovery == Recovery.REFUND) verify(orders).markTaskReviewRequired(eq(40L), anyString(), anyString());
            else assertEquals("RETRY_WAIT", record.get().getDeliveryStatus());
        }
    }
}
