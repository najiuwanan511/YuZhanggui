package com.yuzhanggui.service;

import com.yuzhanggui.entity.XianyuAccount;
import com.yuzhanggui.entity.XianyuGoodsOrder;
import com.yuzhanggui.mapper.XianyuAccountMapper;
import com.yuzhanggui.mapper.XianyuGoodsOrderMapper;
import com.yuzhanggui.mapper.XianyuKamiItemMapper;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DeliveryIsolationTest {
    private final DeliveryTaskService tasks = mock(DeliveryTaskService.class);
    private final XianyuAccountMapper accounts = mock(XianyuAccountMapper.class);
    private final XianyuGoodsOrderMapper orders = mock(XianyuGoodsOrderMapper.class);
    private final OrderService platform = mock(OrderService.class);
    private final AutoDeliveryService delivery = mock(AutoDeliveryService.class);
    private final AutomationScheduleService schedule = mock(AutomationScheduleService.class);
    private final Queue<Runnable> queue = new ArrayDeque<>();
    private final DeliveryTaskScheduler scheduler = new DeliveryTaskScheduler(tasks, delivery, orders,
            mock(XianyuKamiItemMapper.class), accounts, platform, mock(PendingOrderPollService.class),
            mock(WebSocketService.class), queue::add, mock(TaskScheduler.class), schedule, mock(BuyerBlacklistService.class));

    private XianyuAccount account(long id, int state) {
        var result = new XianyuAccount();
        result.setId(id);
        result.setStatus(state);
        when(accounts.selectById(id)).thenReturn(result);
        return result;
    }

    @Test
    void stalledFirstAccountDoesNotBlockSecondOrStackDuplicateScans() {
        var first = account(1L, 1);
        var second = account(2L, 1);
        when(schedule.tryAcquire(anyString())).thenReturn(true);
        when(accounts.selectList(any())).thenReturn(List.of(first, second));
        scheduler.discoverOrdersFromApi();
        scheduler.discoverOrdersFromApi();
        assertEquals(2, queue.size());
        var stalled = queue.remove();
        queue.remove().run();
        scheduler.discoverOrdersFromApi();
        assertEquals(1, queue.size());
        queue.remove().run();
        verify(platform, times(2)).queryPendingOrders(2L);
        first.setStatus(-2);
        stalled.run();
        verify(platform, never()).queryPendingOrders(1L);
    }

    @Test
    void onlyClaimsWhenWorkerStartsAndUsesNewLeaseForEachClaim() {
        when(schedule.tryAcquire(anyString())).thenReturn(true);
        when(tasks.findDueDeliveryAccounts()).thenReturn(List.of(1L, 2L));
        ReflectionTestUtils.setField(scheduler, "claimBatchSize", 20);
        scheduler.dispatchDueTasks();
        scheduler.dispatchDueTasks();
        assertEquals(2, queue.size());
        verify(tasks, never()).claimDueTask(anyLong(), anyString());
        Runnable first = queue.remove();
        queue.remove().run();
        scheduler.dispatchDueTasks();
        queue.remove().run();
        var leases = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(tasks, times(2)).claimDueTask(eq(2L), leases.capture());
        assertNotEquals(leases.getAllValues().getFirst(), leases.getAllValues().getLast());
        first.run();
        verify(tasks).claimDueTask(eq(1L), anyString());
    }

    @Test
    void verificationAfterClaimIsNotADisabledAccountOrFailedAttempt() {
        account(1L, -2);
        var task = new XianyuGoodsOrder();
        task.setId(23L);
        task.setXianyuAccountId(1L);
        task.setLeaseOwner("lease-a");
        ReflectionTestUtils.invokeMethod(scheduler, "executeTask", task);
        verifyNoInteractions(delivery);
        verify(orders).deferForAccountRecovery(23L, "lease-a");
        verify(tasks, never()).pauseClaimedTask(anyLong(), anyString());
        verify(tasks, never()).retryOrFail(anyLong(), anyString(), any());
    }
}
