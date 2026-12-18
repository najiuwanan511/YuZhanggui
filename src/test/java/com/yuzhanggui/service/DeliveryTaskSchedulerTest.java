package com.yuzhanggui.service;

import com.yuzhanggui.entity.XianyuAccount;
import com.yuzhanggui.entity.XianyuGoodsOrder;
import com.yuzhanggui.mapper.XianyuAccountMapper;
import com.yuzhanggui.mapper.XianyuGoodsOrderMapper;
import com.yuzhanggui.mapper.XianyuKamiItemMapper;
import com.yuzhanggui.service.impl.AutoDeliveryServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DeliveryTaskSchedulerTest {

    private enum TimeoutAt { BEFORE_SEND, AFTER_SEND_EXCEPTION, UNCERTAIN_RESULT }

    @ParameterizedTest
    @EnumSource(TimeoutAt.class)
    void timesOutWithoutResendingOnceExternalDeliveryMayHaveStarted(TimeoutAt timeoutAt) {
        long taskId = 23L;
        long accountId = 8L;
        DeliveryTaskService tasks = mock(DeliveryTaskService.class);
        AutoDeliveryService delivery = mock(AutoDeliveryService.class);
        XianyuGoodsOrderMapper orders = mock(XianyuGoodsOrderMapper.class);
        XianyuAccountMapper accounts = mock(XianyuAccountMapper.class);
        TaskScheduler timer = mock(TaskScheduler.class);
        ScheduledFuture<?> renewal = mock(ScheduledFuture.class);
        DeliveryTaskScheduler scheduler = new DeliveryTaskScheduler(
                tasks, delivery, orders, mock(XianyuKamiItemMapper.class), accounts,
                mock(OrderService.class), mock(PendingOrderPollService.class), mock(WebSocketService.class),
                Runnable::run, timer, mock(AutomationScheduleService.class), mock(BuyerBlacklistService.class));
        ReflectionTestUtils.setField(scheduler, "leaseSeconds", 120);
        String workerId = "fixture-lease";

        XianyuAccount account = new XianyuAccount();
        account.setStatus(1);
        when(accounts.selectById(accountId)).thenReturn(account);
        doReturn(renewal).when(timer).scheduleAtFixedRate(any(Runnable.class), any(Duration.class));
        XianyuGoodsOrder task = new XianyuGoodsOrder();
        task.setLeaseOwner("fixture-lease");
        task.setId(taskId);
        task.setXianyuAccountId(accountId);
        task.setOrderId("order-timeout");
        task.setSid("buyer@goofish");
        task.setXyGoodsId("goods-timeout");
        XianyuGoodsOrder stored = new XianyuGoodsOrder();
        when(orders.selectById(taskId)).thenReturn(stored);
        if (timeoutAt != TimeoutAt.BEFORE_SEND) {
            when(tasks.isLeaseActive(taskId, workerId)).thenReturn(true);
            when(tasks.beginExternalAttempt(taskId, workerId)).thenAnswer(invocation -> {
                stored.setLastErrorCode("EXTERNAL_SEND_STARTED");
                return true;
            });
        }

        String uncertainReason = AutoDeliveryServiceImpl.PARTIAL_DELIVERY_REVIEW_PREFIX + "等待平台回执超时";
        doAnswer(invocation -> {
            if (timeoutAt != TimeoutAt.BEFORE_SEND) {
                BooleanSupplier beginExternalAttempt = invocation.getArgument(8);
                assertTrue(beginExternalAttempt.getAsBoolean());
            }
            if (timeoutAt == TimeoutAt.UNCERTAIN_RESULT) {
                stored.setState(-1);
                stored.setFailReason(uncertainReason);
                return null;
            }
            throw new TimeoutException("等待超时");
        }).when(delivery).executeDelivery(eq(taskId), eq(accountId), eq("goods-timeout"),
                eq("buyer@goofish"), eq("order-timeout"), eq(null), eq(false),
                any(BooleanSupplier.class), any(BooleanSupplier.class));

        ReflectionTestUtils.invokeMethod(scheduler, "executeTask", task);

        verify(tasks, never()).complete(taskId, workerId);
        if (timeoutAt == TimeoutAt.BEFORE_SEND) {
            verify(tasks, never()).beginExternalAttempt(taskId, workerId);
            verify(tasks, never()).markReviewRequired(eq(taskId), eq(workerId), any());
            verify(tasks).retryOrFail(taskId, workerId, "等待超时");
        } else {
            verify(tasks).beginExternalAttempt(taskId, workerId);
            verify(tasks, never()).retryOrFail(eq(taskId), eq(workerId), any());
            verify(tasks).markReviewRequired(taskId, workerId, timeoutAt == TimeoutAt.UNCERTAIN_RESULT
                    ? uncertainReason : "外部发送开始后本地状态提交失败，结果需要人工核对");
        }
        verify(renewal).cancel(false);
    }

    @Test
    void routesBuyerVerificationFailuresToTheDeferredQueue() {
        DeliveryTaskService deliveryTaskService = mock(DeliveryTaskService.class);
        AutoDeliveryService autoDeliveryService = mock(AutoDeliveryService.class);
        XianyuGoodsOrderMapper orderMapper = mock(XianyuGoodsOrderMapper.class);
        XianyuKamiItemMapper kamiItemMapper = mock(XianyuKamiItemMapper.class);
        XianyuAccountMapper accountMapper = mock(XianyuAccountMapper.class);
        OrderService orderService = mock(OrderService.class);
        PendingOrderPollService pendingOrderPollService = mock(PendingOrderPollService.class);
        WebSocketService webSocketService = mock(WebSocketService.class);
        TaskScheduler taskScheduler = mock(TaskScheduler.class);
        AutomationScheduleService scheduleService = mock(AutomationScheduleService.class);
        BuyerBlacklistService blacklistService = mock(BuyerBlacklistService.class);
        ScheduledFuture<?> renewal = mock(ScheduledFuture.class);
        Executor directExecutor = Runnable::run;

        DeliveryTaskScheduler scheduler = new DeliveryTaskScheduler(
                deliveryTaskService, autoDeliveryService, orderMapper, kamiItemMapper,
                accountMapper, orderService, pendingOrderPollService, webSocketService,
                directExecutor, taskScheduler, scheduleService, blacklistService);
        ReflectionTestUtils.setField(scheduler, "leaseSeconds", 120);

        XianyuGoodsOrder task = new XianyuGoodsOrder();
        task.setLeaseOwner("fixture-lease");
        task.setId(21L);
        task.setXianyuAccountId(7L);
        task.setXyGoodsId("goods-1");
        task.setOrderId("order-1");
        task.setBuyerUserId("buyer-42");
        task.setSid("buyer-42@goofish");

        XianyuAccount account = new XianyuAccount();
        account.setStatus(1);
        String reason = AutoDeliveryServiceImpl.BUYER_VERIFICATION_PENDING_PREFIX + "recipient not verified";
        XianyuGoodsOrder result = new XianyuGoodsOrder();
        result.setState(0);
        result.setFailReason(reason);

        when(blacklistService.isBlacklisted(7L, "buyer-42")).thenReturn(false);
        when(accountMapper.selectById(7L)).thenReturn(account);
        doReturn(renewal).when(taskScheduler)
                .scheduleAtFixedRate(any(Runnable.class), any(Duration.class));
        when(orderMapper.selectById(21L)).thenReturn(result);

        ReflectionTestUtils.invokeMethod(scheduler, "executeTask", task);

        String workerId = "fixture-lease";
        verify(deliveryTaskService).deferBuyerVerification(21L, workerId, reason);
        verify(deliveryTaskService, never()).retryOrFail(eq(21L), eq(workerId), any(String.class));
        verify(renewal).cancel(false);
    }
    @Test
    void renewalFailureInvalidatesTheExecutionGuardAndStopsResultCommit() {
        DeliveryTaskService deliveryTaskService = mock(DeliveryTaskService.class);
        AutoDeliveryService autoDeliveryService = mock(AutoDeliveryService.class);
        XianyuGoodsOrderMapper orderMapper = mock(XianyuGoodsOrderMapper.class);
        XianyuKamiItemMapper kamiItemMapper = mock(XianyuKamiItemMapper.class);
        XianyuAccountMapper accountMapper = mock(XianyuAccountMapper.class);
        OrderService orderService = mock(OrderService.class);
        PendingOrderPollService pendingOrderPollService = mock(PendingOrderPollService.class);
        WebSocketService webSocketService = mock(WebSocketService.class);
        TaskScheduler taskScheduler = mock(TaskScheduler.class);
        AutomationScheduleService scheduleService = mock(AutomationScheduleService.class);
        BuyerBlacklistService blacklistService = mock(BuyerBlacklistService.class);
        ScheduledFuture<?> renewal = mock(ScheduledFuture.class);
        java.util.concurrent.atomic.AtomicReference<Runnable> renewalAction =
                new java.util.concurrent.atomic.AtomicReference<>();

        DeliveryTaskScheduler scheduler = new DeliveryTaskScheduler(
                deliveryTaskService, autoDeliveryService, orderMapper, kamiItemMapper,
                accountMapper, orderService, pendingOrderPollService, webSocketService,
                Runnable::run, taskScheduler, scheduleService, blacklistService);
        ReflectionTestUtils.setField(scheduler, "leaseSeconds", 120);

        XianyuGoodsOrder task = new XianyuGoodsOrder();
        task.setLeaseOwner("fixture-lease");
        task.setId(22L);
        task.setXianyuAccountId(7L);
        task.setXyGoodsId("goods-1");
        task.setOrderId("order-2");
        task.setBuyerUserId("buyer-42");
        task.setSid("buyer-42@goofish");

        XianyuAccount account = new XianyuAccount();
        account.setStatus(1);
        when(accountMapper.selectById(7L)).thenReturn(account);
        when(blacklistService.isBlacklisted(7L, "buyer-42")).thenReturn(false);
        org.mockito.Mockito.doAnswer(invocation -> {
            renewalAction.set(invocation.getArgument(0));
            return renewal;
        }).when(taskScheduler).scheduleAtFixedRate(any(Runnable.class), any(Duration.class));

        org.mockito.Mockito.doAnswer(invocation -> {
            renewalAction.get().run();
            java.util.function.BooleanSupplier guard = invocation.getArgument(7);
            org.junit.jupiter.api.Assertions.assertFalse(guard.getAsBoolean());
            return null;
        }).when(autoDeliveryService).executeDelivery(
                eq(22L), eq(7L), eq("goods-1"), eq("buyer-42@goofish"),
                eq("order-2"), eq(null), eq(false), any(java.util.function.BooleanSupplier.class),
                any(java.util.function.BooleanSupplier.class));

        ReflectionTestUtils.invokeMethod(scheduler, "executeTask", task);

        verify(deliveryTaskService).renewLease(eq(22L), any(String.class));
        verify(orderMapper, never()).selectById(22L);
        verify(renewal).cancel(false);
    }

    @Test
    void onlineAccountSkipsPendingOrderPollingAndThrottlesStatusReconciliation() {
        DeliveryTaskService deliveryTaskService = mock(DeliveryTaskService.class);
        AutoDeliveryService autoDeliveryService = mock(AutoDeliveryService.class);
        XianyuGoodsOrderMapper orderMapper = mock(XianyuGoodsOrderMapper.class);
        XianyuKamiItemMapper kamiItemMapper = mock(XianyuKamiItemMapper.class);
        XianyuAccountMapper accountMapper = mock(XianyuAccountMapper.class);
        OrderService orderService = mock(OrderService.class);
        PendingOrderPollService pendingOrderPollService = mock(PendingOrderPollService.class);
        WebSocketService webSocketService = mock(WebSocketService.class);
        TaskScheduler taskScheduler = mock(TaskScheduler.class);
        AutomationScheduleService scheduleService = mock(AutomationScheduleService.class);
        BuyerBlacklistService blacklistService = mock(BuyerBlacklistService.class);

        DeliveryTaskScheduler scheduler = new DeliveryTaskScheduler(
                deliveryTaskService, autoDeliveryService, orderMapper, kamiItemMapper,
                accountMapper, orderService, pendingOrderPollService, webSocketService,
                Runnable::run, taskScheduler, scheduleService, blacklistService);
        XianyuAccount account = new XianyuAccount();
        account.setId(7L);
        account.setStatus(1);
        when(accountMapper.selectList(any())).thenReturn(java.util.List.of(account));
        when(accountMapper.selectById(account.getId())).thenReturn(account);
        when(webSocketService.isConnected(7L)).thenReturn(true);

        ReflectionTestUtils.invokeMethod(scheduler, "discoverOrders");
        ReflectionTestUtils.invokeMethod(scheduler, "discoverOrders");

        verify(orderService, never()).queryPendingOrders(7L);
        verify(pendingOrderPollService, org.mockito.Mockito.times(1)).refreshRecentSoldOrderHistory(7L);
    }

    @Test
    void offlineAccountUsesPendingOrderFallback() {
        DeliveryTaskService deliveryTaskService = mock(DeliveryTaskService.class);
        AutoDeliveryService autoDeliveryService = mock(AutoDeliveryService.class);
        XianyuGoodsOrderMapper orderMapper = mock(XianyuGoodsOrderMapper.class);
        XianyuKamiItemMapper kamiItemMapper = mock(XianyuKamiItemMapper.class);
        XianyuAccountMapper accountMapper = mock(XianyuAccountMapper.class);
        OrderService orderService = mock(OrderService.class);
        PendingOrderPollService pendingOrderPollService = mock(PendingOrderPollService.class);
        WebSocketService webSocketService = mock(WebSocketService.class);
        TaskScheduler taskScheduler = mock(TaskScheduler.class);
        AutomationScheduleService scheduleService = mock(AutomationScheduleService.class);
        BuyerBlacklistService blacklistService = mock(BuyerBlacklistService.class);

        DeliveryTaskScheduler scheduler = new DeliveryTaskScheduler(
                deliveryTaskService, autoDeliveryService, orderMapper, kamiItemMapper,
                accountMapper, orderService, pendingOrderPollService, webSocketService,
                Runnable::run, taskScheduler, scheduleService, blacklistService);
        XianyuAccount account = new XianyuAccount();
        account.setId(8L);
        account.setStatus(1);
        java.util.List<java.util.Map<String, Object>> pending =
                java.util.List.of(java.util.Map.of("orderId", "order-8"));
        when(accountMapper.selectList(any())).thenReturn(java.util.List.of(account));
        when(accountMapper.selectById(account.getId())).thenReturn(account);
        when(webSocketService.isConnected(8L)).thenReturn(false);
        when(orderService.queryPendingOrders(8L)).thenReturn(pending);

        ReflectionTestUtils.invokeMethod(scheduler, "discoverOrders");

        verify(orderService).queryPendingOrders(8L);
        verify(pendingOrderPollService).syncOrdersToDb(8L, pending);
        verify(pendingOrderPollService).refreshRecentSoldOrderHistory(8L);
    }
}
