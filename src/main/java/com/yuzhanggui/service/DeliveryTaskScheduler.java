package com.yuzhanggui.service;

import com.yuzhanggui.entity.XianyuAccount;
import com.yuzhanggui.entity.XianyuGoodsOrder;
import com.yuzhanggui.enums.KamiStatus;
import com.yuzhanggui.mapper.XianyuAccountMapper;
import com.yuzhanggui.mapper.XianyuGoodsOrderMapper;
import com.yuzhanggui.mapper.XianyuKamiItemMapper;
import com.yuzhanggui.service.impl.AutoDeliveryServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import org.springframework.scheduling.TaskScheduler;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Duration;

@Slf4j
@Component
public class DeliveryTaskScheduler {

    private final DeliveryTaskService deliveryTaskService;
    private final AutoDeliveryService autoDeliveryService;
    private final XianyuGoodsOrderMapper orderMapper;
    private final XianyuKamiItemMapper kamiItemMapper;
    private final XianyuAccountMapper accountMapper;
    private final OrderService orderService;
    private final PendingOrderPollService pendingOrderPollService;
    private final WebSocketService webSocketService;
    private final Executor taskExecutor;
    private final TaskScheduler taskScheduler;
    private final AutomationScheduleService automationScheduleService;
    private final BuyerBlacklistService blacklistService;
    private final Set<Long> discoveringOrders = ConcurrentHashMap.newKeySet();
    private final Set<Long> deliveringOrders = ConcurrentHashMap.newKeySet();
    private final Map<Long, Long> lastStatusReconcileAt = new ConcurrentHashMap<>();

    /** Buyer receipt/refund changes do not always arrive as chat events, so keep a low-frequency reconciliation. */
    private static final long STATUS_RECONCILE_INTERVAL_MS = Duration.ofMinutes(15).toMillis();

    @Autowired(required = false)
    private OnlineUpdateMaintenanceService onlineUpdateMaintenanceService;

    @Autowired(required = false)
    private AutomationRiskGuardService automationRiskGuardService;

    @Value("${app.delivery.claim-batch-size:20}")
    private int claimBatchSize;

    @Value("${app.delivery.lease-seconds:120}")
    private int leaseSeconds;

    public DeliveryTaskScheduler(DeliveryTaskService deliveryTaskService,
                                 AutoDeliveryService autoDeliveryService,
                                 XianyuGoodsOrderMapper orderMapper,
                                 XianyuKamiItemMapper kamiItemMapper,
                                 XianyuAccountMapper accountMapper,
                                 OrderService orderService,
                                 PendingOrderPollService pendingOrderPollService,
                                 WebSocketService webSocketService,
                                 @Qualifier("deliveryExecutor") Executor taskExecutor,
                                 @Qualifier("taskScheduler") TaskScheduler taskScheduler,
                                 AutomationScheduleService automationScheduleService,
                                 BuyerBlacklistService blacklistService) {
        this.deliveryTaskService = deliveryTaskService;
        this.autoDeliveryService = autoDeliveryService;
        this.orderMapper = orderMapper;
        this.kamiItemMapper = kamiItemMapper;
        this.accountMapper = accountMapper;
        this.orderService = orderService;
        this.pendingOrderPollService = pendingOrderPollService;
        this.webSocketService = webSocketService;
        this.taskExecutor = taskExecutor;
        this.taskScheduler = taskScheduler;
        this.automationScheduleService = automationScheduleService;
        this.blacklistService = blacklistService;
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 5000)
    public void dispatchDueTasks() {
        if (onlineUpdateMaintenanceService != null && onlineUpdateMaintenanceService.isActive()) return;
        if (!automationScheduleService.tryAcquire(AutomationScheduleService.DELIVERY_DISPATCH)) {
            return;
        }
        int remaining = Math.max(1, Math.min(claimBatchSize, 100));
        for (Long accountId : deliveryTaskService.findDueDeliveryAccounts()) {
            if (submitOnce(deliveringOrders, accountId, () -> {
                // No lease or attempt is consumed while the account is waiting for an executor.
                var task = deliveryTaskService.claimDueTask(accountId, UUID.randomUUID().toString());
                if (task != null) executeTask(task);
            }) && --remaining == 0) break;
        }
    }

    private boolean submitOnce(Set<Long> running, Long accountId, Runnable action) {
        if (accountId == null || !running.add(accountId)) return false;
        try {
            taskExecutor.execute(() -> {
                try {
                    if (onlineUpdateMaintenanceService == null || !onlineUpdateMaintenanceService.isActive()) {
                        action.run();
                    }
                } catch (Exception e) {
                    log.warn("【账号{}】订单后台任务异常: type={}", accountId, e.getClass().getSimpleName());
                } finally {
                    running.remove(accountId);
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            running.remove(accountId);
            log.warn("【账号{}】订单线程池忙，等待下次调度", accountId);
            return false;
        }
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 60000)
    public void discoverOrdersFromApi() {
        if (onlineUpdateMaintenanceService != null && onlineUpdateMaintenanceService.isActive()) return;
        if (automationScheduleService.tryAcquire(AutomationScheduleService.ORDER_DISCOVERY)) discoverOrders();
    }

    private void discoverOrders() {
        List<XianyuAccount> accounts = accountMapper.selectList(new LambdaQueryWrapper<XianyuAccount>()
                .eq(XianyuAccount::getStatus, 1));
        if (accounts == null) return;
        for (XianyuAccount account : accounts) {
            Long accountId = account.getId();
            submitOnce(discoveringOrders, accountId, () -> discoverAccount(accountId));
        }
    }

    private boolean active(Long accountId) {
        XianyuAccount account = accountMapper.selectById(accountId);
        return account != null && Integer.valueOf(1).equals(account.getStatus())
                && (automationRiskGuardService == null || !automationRiskGuardService.isPaused(accountId));
    }

    private void discoverAccount(Long accountId) {
        if (!active(accountId)) return;
        boolean connected = webSocketService.isConnected(accountId);
        boolean waiting = orderMapper.hasWaitingVerification(accountId);
        if (!connected || waiting) {
            List<Map<String, Object>> pendingOrders = orderService.queryPendingOrders(accountId);
            if (!active(accountId)) return;
            if (pendingOrders != null && !pendingOrders.isEmpty()) {
                // Online accounts receive new orders via chat. Only wake existing tasks.
                if (!connected) pendingOrderPollService.syncOrdersToDb(accountId, pendingOrders);
                if (waiting) pendingOrderPollService.advanceWaitingVerifications(accountId, pendingOrders);
            }
        }
        if (active(accountId) && shouldReconcileOrderStatus(accountId)) {
            pendingOrderPollService.refreshRecentSoldOrderHistory(accountId);
        }
    }

    private boolean shouldReconcileOrderStatus(Long accountId) {
        long now = System.currentTimeMillis();
        Long previous = lastStatusReconcileAt.putIfAbsent(accountId, now);
        if (previous == null) {
            return true;
        }
        if (now - previous < STATUS_RECONCILE_INTERVAL_MS) {
            return false;
        }
        return lastStatusReconcileAt.replace(accountId, previous, now);
    }

    private void executeTask(XianyuGoodsOrder task) {
        String workerId = task.getLeaseOwner();
        if (workerId == null) throw new IllegalStateException("发货任务缺少租约");
        if (blacklistService.isBlacklisted(task.getXianyuAccountId(), task.getBuyerUserId())) {
            String reason = blacklistService.blockedMessage(task.getXianyuAccountId(), task.getBuyerUserId());
            orderMapper.blockClaimedTaskByBlacklist(task.getId(), workerId, reason);
            log.warn("【账号{}】黑名单买家发货任务已终止: taskId={}, buyerUserId={}",
                    task.getXianyuAccountId(), task.getId(), task.getBuyerUserId());
            return;
        }
        XianyuAccount account = accountMapper.selectById(task.getXianyuAccountId());
        if (waitingForAccount(account)) {
            deferUntilRecovery(task, workerId);
            return;
        }
        if (account == null || !Integer.valueOf(1).equals(account.getStatus())) {
            deliveryTaskService.pauseClaimedTask(task.getId(), workerId);
            log.info("【账号{}】已禁用或不可用，跳过自动发货任务 taskId={}", task.getXianyuAccountId(), task.getId());
            return;
        }
        if (automationRiskGuardService != null && automationRiskGuardService.isPaused(task.getXianyuAccountId())) {
            automationRiskGuardService.pauseClaimedDeliveryTask(task.getId(), workerId, task.getXianyuAccountId());
            log.warn("【账号{}】自动化保护已暂停，跳过自动发货任务 taskId={}", task.getXianyuAccountId(), task.getId());
            return;
        }
        AtomicBoolean leaseActive = new AtomicBoolean(true);
        long renewalSeconds = Math.max(10, leaseSeconds / 2L);
        ScheduledFuture<?> renewal = taskScheduler.scheduleAtFixedRate(
                () -> {
                    if (!deliveryTaskService.renewLease(task.getId(), workerId)) {
                        leaseActive.set(false);
                        log.warn("发货任务续租失败，旧任务将立即停止发送: taskId={}", task.getId());
                    }
                }, Duration.ofSeconds(renewalSeconds));
        try {
            String sId = task.getSid();
            if (sId == null || sId.isBlank()) {
                String receiverId = task.getBuyerUserId() != null ? task.getBuyerUserId() : task.getOrderId();
                sId = receiverId + "@goofish";
            }
            java.util.function.BooleanSupplier executionAllowed = () -> leaseActive.get()
                    && deliveryTaskService.isLeaseActive(task.getId(), workerId);
            java.util.function.BooleanSupplier externalAttemptAllowed = () -> {
                if (!executionAllowed.getAsBoolean()) return false;
                // Recheck the persisted trade state immediately before every external send.
                return deliveryTaskService.beginExternalAttempt(task.getId(), workerId);
            };

            autoDeliveryService.executeDelivery(
                    task.getId(), task.getXianyuAccountId(), task.getXyGoodsId(), sId,
                    task.getOrderId(), task.getBuyerUserName(), false, executionAllowed,
                    externalAttemptAllowed);

            if (!leaseActive.get()) {
                return;
            }
            XianyuGoodsOrder result = orderMapper.selectById(task.getId());
            if (result != null && result.getDeliveryStatus() != null
                    && result.getDeliveryStatus().startsWith("ZERO_")) {
                log.info("Zero 异步订单已转入独立状态机: taskId={}, status={}", task.getId(), result.getDeliveryStatus());
            } else if (requiresManualReview(task, result)) {
                deliveryTaskService.markReviewRequired(task.getId(), workerId, result != null ? result.getFailReason() : null);
            } else if (result != null && Integer.valueOf(1).equals(result.getState())) {
                deliveryTaskService.complete(task.getId(), workerId);
            } else if (result != null && !"EXTERNAL_SEND_STARTED".equals(result.getLastErrorCode())
                    && waitingForAccount(accountMapper.selectById(task.getXianyuAccountId()))) {
                deferUntilRecovery(task, workerId);
            } else if (requiresBuyerVerification(result)) {
                deliveryTaskService.deferBuyerVerification(task.getId(), workerId, result.getFailReason());
            } else {
                deliveryTaskService.retryOrFail(task.getId(), workerId, result != null ? result.getFailReason() : null);
            }
        } catch (Exception e) {
            log.error("订单任务执行异常: taskId={}, orderId={}", task.getId(), task.getOrderId(), e);
            XianyuGoodsOrder current = orderMapper.selectById(task.getId());
            if (current != null && "EXTERNAL_SEND_STARTED".equals(current.getLastErrorCode())) {
                deliveryTaskService.markReviewRequired(task.getId(), workerId,
                        "外部发送开始后本地状态提交失败，结果需要人工核对");
            } else if (waitingForAccount(accountMapper.selectById(task.getXianyuAccountId()))) {
                deferUntilRecovery(task, workerId);
            } else {
                deliveryTaskService.retryOrFail(task.getId(), workerId, e.getMessage());
            }
        } finally {
            renewal.cancel(false);
        }
    }

    private boolean requiresBuyerVerification(XianyuGoodsOrder result) {
        return result != null && result.getFailReason() != null
                && result.getFailReason().startsWith(AutoDeliveryServiceImpl.BUYER_VERIFICATION_PENDING_PREFIX);
    }
    private boolean requiresManualReview(XianyuGoodsOrder task, XianyuGoodsOrder result) {
        return kamiItemMapper.countByOrderAndStatus(task.getOrderId(), KamiStatus.REVIEW_REQUIRED.getCode()) > 0
                || (result != null && result.getFailReason() != null
                && (result.getFailReason().startsWith(AutoDeliveryServiceImpl.PARTIAL_DELIVERY_REVIEW_PREFIX)
                    || result.getFailReason().startsWith(AutoDeliveryServiceImpl.PRE_SEND_REVIEW_PREFIX)));
    }

    private boolean waitingForAccount(XianyuAccount account) {
        return account != null && (Integer.valueOf(-2).equals(account.getStatus())
                || Integer.valueOf(-1).equals(account.getStatus()));
    }

    private void deferUntilRecovery(XianyuGoodsOrder task, String workerId) {
        if (orderMapper.deferForAccountRecovery(task.getId(), workerId) == 1) {
            log.info("delivery_wait accountId={} taskId={} reason=ACCOUNT_RECOVERY_PENDING",
                    task.getXianyuAccountId(), task.getId());
        }
    }
}
