package com.yuzhanggui.service.impl;

import com.yuzhanggui.entity.XianyuGoodsAutoDeliveryConfig;
import com.yuzhanggui.entity.XianyuGoodsOrder;
import com.yuzhanggui.entity.XianyuGoodsAutoReplyRecord;
import com.yuzhanggui.entity.XianyuGoodsConfig;
import com.yuzhanggui.mapper.XianyuGoodsAutoDeliveryConfigMapper;
import com.yuzhanggui.mapper.XianyuGoodsConfigMapper;
import com.yuzhanggui.mapper.XianyuGoodsOrderMapper;
import com.yuzhanggui.mapper.OrderAutomationRecordMapper;
import com.yuzhanggui.mapper.XianyuGoodsAutoReplyRecordMapper;
import com.yuzhanggui.service.AutoDeliveryService;
import com.yuzhanggui.service.EmailNotifyService;
import com.yuzhanggui.service.KamiConfigService;
import com.yuzhanggui.service.BuyerBlacklistService;
import com.yuzhanggui.service.ZeroBridgeService;
import com.yuzhanggui.service.DeliveryAttemptResult;
import com.yuzhanggui.service.OrderService;
import com.yuzhanggui.service.RedFlowerService;
import com.yuzhanggui.service.NotificationChannelService;
import com.yuzhanggui.service.GoodsSkuService;
import com.yuzhanggui.mapper.XianyuGoodsInfoMapper;
import com.yuzhanggui.entity.XianyuGoodsInfo;
import com.yuzhanggui.entity.XianyuAccount;
import com.yuzhanggui.mapper.XianyuAccountMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yuzhanggui.service.WebSocketService;
import com.yuzhanggui.service.ImageDimensionService;
import com.yuzhanggui.service.delivery.DeliveryContext;
import com.yuzhanggui.service.delivery.DeliveryStrategyResolver;
import com.yuzhanggui.service.delivery.DeliveryMessageTemplateRenderer;
import com.yuzhanggui.service.delivery.OrderDetailFetcher;
import com.yuzhanggui.utils.HumanLikeDelayUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * 自动发货服务实现类（编排层）
 *
 * <p>负责发货流程的编排，具体逻辑委托给 delivery 包下的组件：</p>
 * <ul>
 *   <li>{@link OrderDetailFetcher} - 订单详情获取与解析</li>
 *   <li>{@link DeliveryStrategyResolver} - 发货内容策略解析（文本/卡密/自定义）</li>
 * </ul>
 */
@Slf4j
@Service
public class AutoDeliveryServiceImpl implements AutoDeliveryService {

    /** A retry could duplicate text that has already reached the buyer. */
    public static final String PARTIAL_DELIVERY_REVIEW_PREFIX = "PARTIAL_DELIVERY_REVIEW: ";
    public static final String PRE_SEND_REVIEW_PREFIX = "发货前需要核对：";
    public static final String BUYER_VERIFICATION_PENDING_PREFIX = "BUYER_VERIFICATION_PENDING: ";

    @Autowired
    private com.yuzhanggui.service.delivery.OrderLookupHealth orderLookupHealth =
            new com.yuzhanggui.service.delivery.OrderLookupHealth();
    private static final long IMAGE_TO_TEXT_DELAY_MS = 1500L;
    private static final long TEXT_TO_TEXT_DELAY_MS = 1000L;
    private final Set<String> activeManualRedeliveries = ConcurrentHashMap.newKeySet();
    
    @Autowired
    private XianyuGoodsConfigMapper goodsConfigMapper;

    @Autowired
    private NotificationChannelService notificationChannelService;

    @Autowired
    private XianyuGoodsInfoMapper goodsInfoMapper;
    
    @Autowired
    private XianyuGoodsAutoDeliveryConfigMapper autoDeliveryConfigMapper;

    @Autowired
    private GoodsSkuService goodsSkuService;
    
    @Autowired
    private XianyuGoodsOrderMapper orderMapper;

    @Autowired
    private OrderAutomationRecordMapper automationRecordMapper;
    
    @Autowired
    private XianyuGoodsAutoReplyRecordMapper autoReplyRecordMapper;
    
    @Lazy
    @Autowired
    private WebSocketService webSocketService;

    @Autowired
    private ImageDimensionService imageDimensionService;
    
    @Autowired
    private com.yuzhanggui.service.SentMessageSaveService sentMessageSaveService;

    @Autowired
    private EmailNotifyService emailNotifyService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private RedFlowerService redFlowerService;

    @Autowired
    private OrderDetailFetcher orderDetailFetcher;

    @Autowired
    private DeliveryStrategyResolver deliveryStrategyResolver;

    @Autowired
    private KamiConfigService kamiConfigService;

    @Autowired
    private BuyerBlacklistService blacklistService;

    @Autowired
    private ZeroBridgeService zeroBridgeService;

    @Autowired
    private XianyuAccountMapper accountMapper;

    @Autowired
    private DeliveryMessageTemplateRenderer messageTemplateRenderer;

    @Autowired
    @Qualifier("taskExecutor")
    private Executor taskExecutor;
    
    @Override
    public XianyuGoodsConfig getGoodsConfig(Long accountId, String xyGoodsId) {
        return goodsConfigMapper.selectByAccountAndGoodsId(accountId, xyGoodsId);
    }
    
    @Override
    public XianyuGoodsAutoDeliveryConfig getAutoDeliveryConfig(Long accountId, String xyGoodsId) {
        return autoDeliveryConfigMapper.findByAccountIdAndGoodsIdNoSku(accountId, xyGoodsId);
    }
    
    @Override
    public void saveOrUpdateGoodsConfig(XianyuGoodsConfig config) {
        XianyuGoodsConfig existing = goodsConfigMapper.selectByAccountAndGoodsId(
                config.getXianyuAccountId(), config.getXyGoodsId());
        
        if (existing == null) {
            goodsConfigMapper.insert(config);
        } else {
            config.setId(existing.getId());
            goodsConfigMapper.update(config);
        }
    }
    
    @Override
    public void saveOrUpdateAutoDeliveryConfig(XianyuGoodsAutoDeliveryConfig config) {
        String skuId = config.getSkuId();
        if (skuId != null && skuId.isEmpty()) {
            skuId = null;
            config.setSkuId(null);
        }
        XianyuGoodsAutoDeliveryConfig existingConfig;
        if (skuId != null) {
            existingConfig = autoDeliveryConfigMapper.findByAccountIdAndGoodsIdAndSkuId(
                    config.getXianyuAccountId(), config.getXyGoodsId(), skuId);
        } else {
            existingConfig = autoDeliveryConfigMapper.findByAccountIdAndGoodsIdNoSku(
                    config.getXianyuAccountId(), config.getXyGoodsId());
        }
        
        if (existingConfig == null) {
            autoDeliveryConfigMapper.insert(config);
        } else {
            config.setId(existingConfig.getId());
            autoDeliveryConfigMapper.updateById(config);
        }
    }
    
    @Override
    public void recordAutoDelivery(Long accountId, String xyGoodsId, String buyerUserId, String buyerUserName, String content, Integer state) {
        recordAutoDelivery(accountId, xyGoodsId, buyerUserId, buyerUserName, content, state, null, null);
    }
    
    public void recordAutoDelivery(Long accountId, String xyGoodsId, String buyerUserId, String buyerUserName, 
                                   String content, Integer state, String pnmId, String orderId) {
        XianyuGoodsOrder record = new XianyuGoodsOrder();
        record.setXianyuAccountId(accountId);
        record.setXyGoodsId(xyGoodsId);
        record.setBuyerUserId(buyerUserId);
        record.setBuyerUserName(buyerUserName);
        record.setContent(content);
        record.setState(state);
        record.setPnmId(pnmId != null ? pnmId : "");
        record.setOrderId(orderId != null ? orderId : "");
        record.setConfirmState(0);
        
        orderMapper.insert(record);
    }
    
    @Override
    public void handleAutoDelivery(Long accountId, String xyGoodsId, String sId, String buyerUserId, String buyerUserName) {
        handleAutoDelivery(accountId, xyGoodsId, sId, buyerUserId, buyerUserName, null);
    }
    
    public void handleAutoDelivery(Long accountId, String xyGoodsId, String sId, String buyerUserId, String buyerUserName, String orderId) {
        try {
            log.info("【账号{}】处理自动发货: xyGoodsId={}, sId={}, buyerUserId={}, buyerUserName={}, orderId={}", 
                    accountId, xyGoodsId, sId, buyerUserId, buyerUserName, orderId);

            String blacklistReason = blacklistService.blockedMessage(accountId, buyerUserId);
            if (blacklistReason != null) {
                log.warn("【账号{}】旧发货入口命中黑名单并停止: buyerUserId={}, orderId={}",
                        accountId, buyerUserId, orderId);
                return;
            }
            
            XianyuGoodsConfig goodsConfig = getGoodsConfig(accountId, xyGoodsId);
            if (goodsConfig == null || goodsConfig.getXianyuAutoDeliveryOn() != 1) {
                log.info("【账号{}】商品未开启自动发货: xyGoodsId={}", accountId, xyGoodsId);
                return;
            }
            
            OrderDetailFetcher.OrderDetailInfo orderDetail = orderDetailFetcher.fetch(accountId, xyGoodsId, orderId);
            XianyuGoodsAutoDeliveryConfig deliveryConfig;
            try {
                deliveryConfig = resolveDeliveryConfig(accountId, xyGoodsId,
                        orderDetail == null ? null : orderDetail.skuId);
            } catch (IllegalStateException e) {
                log.warn("【账号{}】旧发货入口规格校验失败: xyGoodsId={}, reason={}",
                        accountId, xyGoodsId, e.getMessage());
                recordAutoDelivery(accountId, xyGoodsId, buyerUserId, buyerUserName, null, 0, null, orderId);
                return;
            }
            if (deliveryConfig == null || deliveryConfig.getAutoDeliveryContent() == null || 
                    deliveryConfig.getAutoDeliveryContent().isEmpty()) {
                log.warn("【账号{}】商品未配置自动发货内容: xyGoodsId={}", accountId, xyGoodsId);
                recordAutoDelivery(accountId, xyGoodsId, buyerUserId, buyerUserName, null, 0, null, orderId);
                return;
            }
            
            String content = deliveryConfig.getAutoDeliveryContent();
            log.info("【账号{}】准备发送自动发货消息: contentLength={}", accountId, content.length());

            HumanLikeDelayUtils.mediumDelay();
            HumanLikeDelayUtils.thinkingDelay();
            HumanLikeDelayUtils.typingDelay(content.length());
            
            String cid = sId.replace("@goofish", "");
            String verifiedBuyerId = requireVerifiedBuyerRecipientId(buyerUserId,
                    orderDetail == null ? null : orderDetail.buyerUserId);
            String toId = requireExternalBuyerRecipientId(accountId, verifiedBuyerId);

            if (blacklistService.isBlacklisted(accountId, buyerUserId)) {
                log.warn("【账号{}】旧发货入口发送前再次命中黑名单: buyerUserId={}", accountId, buyerUserId);
                return;
            }
            
            boolean success = webSocketService.sendMessage(accountId, cid, toId, content);
            
            recordAutoDelivery(accountId, xyGoodsId, buyerUserId, buyerUserName, content, success ? 1 : 0, null, orderId);
            
            if (success) {
                log.info("【账号{}】自动发货成功: xyGoodsId={}, contentLength={}",
                        accountId, xyGoodsId, content.length());
                sentMessageSaveService.saveAiAssistantReply(accountId, cid, toId, content, xyGoodsId);
            } else {
                log.error("【账号{}】自动发货失败: xyGoodsId={}", accountId, xyGoodsId);
            }
            
        } catch (Exception e) {
            log.error("【账号{}】自动发货异常: xyGoodsId={}", accountId, xyGoodsId, e);
            recordAutoDelivery(accountId, xyGoodsId, buyerUserId, buyerUserName, null, 0, null, orderId);
        }
    }
    
    @Override
    public void handleAutoReply(Long accountId, String xyGoodsId, String sId, String buyerMessage) {
        log.info("【账号{}】自动回复功能已移除: xyGoodsId={}", accountId, xyGoodsId);
    }
    
    private void recordAutoReply(Long accountId, String xyGoodsId, String buyerMessage, 
                                  String replyContent, String matchedKeyword, Integer state) {
        try {
            XianyuGoodsAutoReplyRecord record = new XianyuGoodsAutoReplyRecord();
            record.setXianyuAccountId(accountId);
            record.setXyGoodsId(xyGoodsId);
            record.setBuyerMessage(buyerMessage);
            record.setReplyContent(replyContent);
            record.setMatchedKeyword(matchedKeyword);
            record.setState(state);
            
            autoReplyRecordMapper.insert(record);
        } catch (Exception e) {
            log.error("【账号{}】记录自动回复失败", accountId, e);
        }
    }
    
    @Override
    public com.yuzhanggui.controller.dto.AutoDeliveryRecordRespDTO getAutoDeliveryRecords(
            com.yuzhanggui.controller.dto.AutoDeliveryRecordReqDTO reqDTO) {
        
        Long accountId = reqDTO.getXianyuAccountId();
        String xyGoodsId = reqDTO.getXyGoodsId();
        Integer orderStatus = reqDTO.getOrderStatus();
        String keyword = reqDTO.getKeyword();
        int pageNum = reqDTO.getPageNum() != null ? reqDTO.getPageNum() : 1;
        int pageSize = reqDTO.getPageSize() != null ? reqDTO.getPageSize() : 20;
        
        int offset = (pageNum - 1) * pageSize;

        // 历史记录可能在买家确认收货前被旧逻辑标记为“评价失败”。
        // 订单管理加载时同步归类为等待状态，真实完成交易后的失败不受影响。
        automationRecordMapper.resolveWaitingRateFailures(accountId);
        automationRecordMapper.resolveShippedRateFailures(accountId);

        List<XianyuGoodsOrder> records = orderMapper.selectByAccountIdWithPage(
                accountId, xyGoodsId, orderStatus, keyword, pageSize, offset);

        long total = orderMapper.countByAccountId(accountId, xyGoodsId, orderStatus, keyword);
        
        List<com.yuzhanggui.controller.dto.AutoDeliveryRecordDTO> recordDTOs = new ArrayList<>();
        for (XianyuGoodsOrder record : records) {
            com.yuzhanggui.controller.dto.AutoDeliveryRecordDTO dto = 
                    new com.yuzhanggui.controller.dto.AutoDeliveryRecordDTO();
            dto.setId(record.getId());
            dto.setXianyuAccountId(record.getXianyuAccountId());
            dto.setXyGoodsId(record.getXyGoodsId());
            dto.setGoodsTitle(record.getGoodsTitle());
            dto.setBuyerUserName(record.getBuyerUserName());
            dto.setBuyerUserId(record.getBuyerUserId());
            String blacklistReason = blacklistService.blockedMessage(record.getXianyuAccountId(), record.getBuyerUserId());
            dto.setBlacklisted(blacklistReason != null);
            dto.setBlacklistReason(blacklistReason);
            dto.setContent(record.getContent());
            dto.setState(record.getState());
            dto.setConfirmState(record.getConfirmState());
            dto.setOrderId(record.getOrderId());
            dto.setSkuName(record.getSkuName());
            dto.setOrderCreateTime(record.getOrderCreateTime());
            dto.setPaySuccessTime(record.getPaySuccessTime());
            dto.setConsignTime(record.getConsignTime());
            dto.setTotalPrice(record.getTotalPrice());
            dto.setBuyNum(record.getBuyNum());
            dto.setDeliveryStatus(record.getDeliveryStatus());
            dto.setDeliveryChannel(record.getDeliveryChannel());
            dto.setFailReason(record.getFailReason());
            dto.setLastErrorMessage(record.getLastErrorMessage());
            dto.setLastErrorCode(record.getLastErrorCode());
            dto.setNextRetryTime(record.getNextRetryTime() == null ? null
                    : record.getNextRetryTime().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            dto.setTradeStatus(record.getTradeStatus());
            dto.setTradeStatusText(record.getTradeStatusText());
            dto.setRateEnabled(record.getRateEnabled());
            dto.setRateStatus(record.getRateStatus());
            dto.setRateError(record.getRateError());
            dto.setRedFlowerEnabled(record.getRedFlowerEnabled());
            dto.setRedFlowerStatus(record.getRedFlowerStatus());
            dto.setRedFlowerError(record.getRedFlowerError());
            dto.setCreateTime(record.getCreateTime());
            recordDTOs.add(dto);
        }
        
        com.yuzhanggui.controller.dto.AutoDeliveryRecordRespDTO respDTO = 
                new com.yuzhanggui.controller.dto.AutoDeliveryRecordRespDTO();
        respDTO.setRecords(recordDTOs);
        respDTO.setTotal(total);
        respDTO.setPageNum(pageNum);
        respDTO.setPageSize(pageSize);
        
        return respDTO;
    }

    @Override
    public com.yuzhanggui.common.ResultObject<String> triggerAutoDelivery(
            com.yuzhanggui.controller.dto.TriggerAutoDeliveryReqDTO reqDTO) {
        try {
            Long accountId = reqDTO.getXianyuAccountId();
            String xyGoodsId = reqDTO.getXyGoodsId();
            String orderId = reqDTO.getOrderId();
            Boolean needHumanLikeDelay = reqDTO.getNeedHumanLikeDelay() != null ? reqDTO.getNeedHumanLikeDelay() : false;
            boolean freshKami = Boolean.TRUE.equals(reqDTO.getFreshKami());

            log.info("【账号{}】触发自动发货: xyGoodsId={}, orderId={}, needHumanLikeDelay={}", 
                    accountId, xyGoodsId, orderId, needHumanLikeDelay);

            XianyuGoodsOrder record = xyGoodsId == null || xyGoodsId.isBlank()
                    ? null : orderMapper.selectByOrderId(accountId, xyGoodsId, orderId);
            if (record == null) {
                record = orderMapper.selectByAccountIdAndOrderId(accountId, orderId);
            }
            if (record == null) {
                log.warn("【账号{}】发货记录不存在: orderId={}", accountId, orderId);
                return com.yuzhanggui.common.ResultObject.failed("发货记录不存在");
            }
            xyGoodsId = firstNonBlank(xyGoodsId, record.getXyGoodsId());
            if ("PICKUP".equalsIgnoreCase(record.getDeliveryChannel())) {
                return com.yuzhanggui.common.ResultObject.failed("自提订单不需要物流或虚拟发货");
            }
            String blacklistReason = blacklistService.blockedMessage(accountId, record.getBuyerUserId());
            if (blacklistReason != null) {
                return com.yuzhanggui.common.ResultObject.failed(blacklistReason + "，禁止自动或手动发货");
            }

            Long recordId = record.getId();
            String sId = record.getSid();
            if ((sId == null || sId.isBlank()) && record.getBuyerUserId() != null && !record.getBuyerUserId().isBlank()) {
                sId = record.getBuyerUserId() + "@goofish";
            }
            String buyerUserName = record.getBuyerUserName();

            if (freshKami) {
                String tradeStatus = record.getTradeStatus() == null ? "" : record.getTradeStatus().toUpperCase();
                if (List.of("REFUNDING", "REFUNDED", "CLOSED").contains(tradeStatus)) {
                    return com.yuzhanggui.common.ResultObject.failed("退款中、已退款或已关闭的订单不能重新发货");
                }
                String activeKey = accountId + ":" + orderId;
                if (!activeManualRedeliveries.add(activeKey)) {
                    return com.yuzhanggui.common.ResultObject.failed("该订单正在重新发货，请勿重复操作");
                }
                try {
                    return executeManualRedelivery(record, accountId, xyGoodsId, sId, orderId, buyerUserName);
                } finally {
                    activeManualRedeliveries.remove(activeKey);
                }
            }

            String pnmId = record.getPnmId();
            if (pnmId == null || pnmId.isEmpty()) {
                log.warn("【账号{}】发货记录没有pnmId: orderId={}", accountId, orderId);
                return com.yuzhanggui.common.ResultObject.failed("发货记录没有pnmId");
            }

            XianyuGoodsConfig goodsConfig = goodsConfigMapper.selectByAccountAndGoodsId(accountId, xyGoodsId);
            if (goodsConfig == null || goodsConfig.getXianyuAutoDeliveryOn() != 1) {
                log.info("【账号{}】商品未开启自动发货: xyGoodsId={}", accountId, xyGoodsId);
                return com.yuzhanggui.common.ResultObject.failed("商品未开启自动发货");
            }

            executeDelivery(recordId, accountId, xyGoodsId, sId, orderId, buyerUserName, needHumanLikeDelay);

            XianyuGoodsOrder updatedRecord = orderMapper.selectByOrderId(accountId, xyGoodsId, orderId);
            if (updatedRecord != null && updatedRecord.getState() == 1) {
                return com.yuzhanggui.common.ResultObject.success("触发自动发货成功");
            } else {
                String failReason = updatedRecord != null ? updatedRecord.getFailReason() : "未知错误";
                return com.yuzhanggui.common.ResultObject.failed(failReason != null ? failReason : "发货失败");
            }

        } catch (Exception e) {
            log.error("【账号{}】触发自动发货失败: xyGoodsId={}, orderId={}", 
                    reqDTO.getXianyuAccountId(), reqDTO.getXyGoodsId(), reqDTO.getOrderId(), e);
            return com.yuzhanggui.common.ResultObject.failed("触发自动发货失败: " + e.getMessage());
        }
    }

    /**
     * 人工主动补发。对于本地卡密库使用独立预占标识，确保领取新的未使用卡密；
     * 发送失败则释放新预占，不改变原订单已经成功的发货状态。
     */
    private com.yuzhanggui.common.ResultObject<String> executeManualRedelivery(
            XianyuGoodsOrder record, Long accountId, String xyGoodsId, String sId,
            String orderId, String buyerUserName) {
        if (!webSocketService.isConnected(accountId)) {
            return com.yuzhanggui.common.ResultObject.failed("账号当前未在线，无法向买家发送补发内容");
        }

        String reservationOrderId = orderId + "#R#" + UUID.randomUUID().toString().replace("-", "");
        boolean cardDelivery = false;
        boolean messageSent = false;
        try {
            OrderDetailFetcher.OrderDetailInfo orderDetail = orderDetailFetcher.fetch(accountId, xyGoodsId, orderId);
            String verifiedBuyerId = verifyRecordedBuyer(accountId, record.getBuyerUserId(), orderDetail);
            String toId = requireExternalBuyerRecipientId(accountId, verifiedBuyerId);
            record = persistOrderDetailAndReload(record, xyGoodsId, orderDetail);
            xyGoodsId = firstNonBlank(record.getXyGoodsId(),
                    orderDetail == null ? null : orderDetail.xyGoodsId, xyGoodsId);
            buyerUserName = firstNonBlank(orderDetail == null ? null : orderDetail.buyerUserName,
                    buyerUserName, record.getBuyerUserName());
            String orderSkuId = firstNonBlank(orderDetail == null ? null : orderDetail.skuId, record.getSkuId());
            int buyNum = orderDetail != null && orderDetail.buyNum != null && orderDetail.buyNum > 0
                    ? orderDetail.buyNum : (record.getBuyNum() != null && record.getBuyNum() > 0 ? record.getBuyNum() : 1);

            XianyuGoodsAutoDeliveryConfig deliveryConfig;
            try {
                deliveryConfig = resolveDeliveryConfig(accountId, xyGoodsId, orderSkuId);
                if (deliveryConfig == null) throw new IllegalStateException("该商品未配置发货内容");
            } catch (IllegalStateException e) {
                return com.yuzhanggui.common.ResultObject.failed(e.getMessage());
            }

            int deliveryMode = deliveryConfig.getDeliveryMode() == null ? 1 : deliveryConfig.getDeliveryMode();
            if (deliveryMode == 4) {
                return com.yuzhanggui.common.ResultObject.failed("Zero 异步订单请等待买家提交内容，不能按普通发货方式补发");
            }
            cardDelivery = deliveryMode == 2;
            String finalBlacklistReason = blacklistService.blockedMessage(accountId, verifiedBuyerId);
            if (finalBlacklistReason != null) {
                return com.yuzhanggui.common.ResultObject.failed(finalBlacklistReason);
            }
            String deliverySid = firstNonBlank(sId, verifiedBuyerId + "@goofish");
            String cid = deliverySid.replace("@goofish", "");
            DeliveryContext context = DeliveryContext.builder()
                    .recordId(record.getId())
                    .accountId(accountId)
                    .xyGoodsId(xyGoodsId)
                    .sId(deliverySid)
                    .orderId(orderId)
                    .reservationOrderId(reservationOrderId)
                    .freshKami(true)
                    .buyerUserName(buyerUserName)
                    .buyerUserId(verifiedBuyerId)
                    .goodsTitle(record.getGoodsTitle())
                    .skuName(record.getSkuName())
                    .sellerName(resolveSellerName(accountId))
                    .quantity(buyNum)
                    .deliveryConfig(deliveryConfig)
                    .build();
            String content = deliveryStrategyResolver.resolve(deliveryMode, context);
            if (content == null || content.isBlank()) {
                if (cardDelivery) kamiConfigService.releaseReservation(reservationOrderId);
                return com.yuzhanggui.common.ResultObject.failed("没有可发送的内容，请检查商品发货配置或卡密库存");
            }

            ImageDeliveryResult imageResult = sendDeliveryImages(
                    accountId, xyGoodsId, cid, toId, deliveryConfig, false);
            if (!imageResult.success()) {
                if (cardDelivery) {
                    kamiConfigService.releaseReservation(reservationOrderId);
                }
                String reason = PARTIAL_DELIVERY_REVIEW_PREFIX + "发货图片仅成功 "
                        + imageResult.sent() + "/" + imageResult.configured() + "，文字内容未发送，请人工核对。";
                updateRecordState(record.getId(), -1, null, reason);
                return com.yuzhanggui.common.ResultObject.failed(reason);
            }
            pauseBeforeDeliveryText(false, imageResult.configured());

            List<String> messages = messageTemplateRenderer.splitMessages(content);
            int sentCount = 0;
            for (String message : messages) {
                if (sentCount > 0) {
                    pauseBetweenDeliveryTexts(false);
                }
                String messageBlacklistReason = blacklistService.blockedMessage(accountId, verifiedBuyerId);
                if (messageBlacklistReason != null || !webSocketService.sendMessage(accountId, cid, toId, message)) {
                    if (cardDelivery) {
                            kamiConfigService.markReservationReviewRequired(reservationOrderId);
                    }
                    return com.yuzhanggui.common.ResultObject.failed(sentCount == 0
                            ? "补发内容未取得平台送达确认，新卡密已转为待核对"
                            : "部分发货消息已发送，剩余消息失败，请人工核对");
                }
                sentCount++;
                messageSent = true;
                sentMessageSaveService.saveAiAssistantReply(accountId, cid, toId, message, xyGoodsId);
            }

            if (cardDelivery) {
                kamiConfigService.commitReservation(
                        reservationOrderId, orderId, accountId, xyGoodsId, toId, buyerUserName);
            }
            updateRecordState(record.getId(), 1, String.join("\n", messages), null);
            return com.yuzhanggui.common.ResultObject.success(
                    cardDelivery ? "已领取新的未使用卡密并发送给买家" : "已按当前商品规则重新发送给买家");
        } catch (Exception e) {
            if (cardDelivery) {
                if (messageSent) kamiConfigService.markReservationReviewRequired(reservationOrderId);
                else kamiConfigService.releaseReservation(reservationOrderId);
            }
            log.error("【账号{}】人工重新发货失败: orderId={}", accountId, orderId, e);
            return com.yuzhanggui.common.ResultObject.failed("人工重新发货失败: " + e.getMessage());
        }
    }

    @Override
    public void executeDelivery(Long recordId, Long accountId, String xyGoodsId, String sId, String orderId, String buyerUserName, boolean needHumanLikeDelay) {
        executeDelivery(recordId, accountId, xyGoodsId, sId, orderId, buyerUserName, needHumanLikeDelay, () -> true);
    }

    @Override
    public void executeDelivery(Long recordId, Long accountId, String xyGoodsId, String sId,
                                String orderId, String buyerUserName, boolean needHumanLikeDelay,
                                java.util.function.BooleanSupplier executionAllowed) {
        executeDelivery(recordId, accountId, xyGoodsId, sId, orderId, buyerUserName,
                needHumanLikeDelay, executionAllowed, executionAllowed);
    }

    @Override
    public void executeDelivery(Long recordId, Long accountId, String xyGoodsId, String sId,
                                String orderId, String buyerUserName, boolean needHumanLikeDelay,
                                java.util.function.BooleanSupplier executionAllowed,
                                java.util.function.BooleanSupplier externalAttemptAllowed) {
        String expectedLeaseOwner = null;
        java.util.concurrent.atomic.AtomicBoolean externalSendStarted = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.function.BooleanSupplier originalExternalGuard = externalAttemptAllowed;
        externalAttemptAllowed = () -> {
            boolean allowed = originalExternalGuard.getAsBoolean();
            if (allowed) externalSendStarted.set(true);
            return allowed;
        };
        boolean cardDelivery = false;
        boolean cardDeliveryAttempted = false;
        boolean anySuccess = false;
        StringBuilder allContent = new StringBuilder();
        try {
            ensureExecutionAllowed(executionAllowed);
            log.info("【账号{}】开始执行自动发货: recordId={}, xyGoodsId={}, orderId={}", accountId, recordId, xyGoodsId, orderId);

            XianyuGoodsOrder currentOrder = orderMapper.selectById(recordId);
            expectedLeaseOwner = currentOrder == null ? null : currentOrder.getLeaseOwner();
            if (currentOrder == null) {
                updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, "Order record was not found");
                return;
            }
            if (java.util.Set.of("PENDING_PAYMENT", "REFUNDING", "REFUNDED", "CLOSED", "SHIPPED", "COMPLETED")
                    .contains(currentOrder.getTradeStatus() == null ? "" : currentOrder.getTradeStatus())) {
                updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, "订单非待发货状态，自动发货已停止");
                return;
            }
            String blacklistReason = currentOrder == null ? null
                    : blacklistService.blockedMessage(accountId, currentOrder.getBuyerUserId());
            if (blacklistReason != null) {
                updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, blacklistReason);
                log.warn("【账号{}】黑名单买家禁止发货: recordId={}, buyerUserId={}",
                        accountId, recordId, currentOrder.getBuyerUserId());
                return;
            }

            XianyuGoodsConfig goodsConfig = goodsConfigMapper.selectByAccountAndGoodsId(accountId, xyGoodsId);
            if (goodsConfig == null || goodsConfig.getXianyuAutoDeliveryOn() == null || goodsConfig.getXianyuAutoDeliveryOn() != 1) {
                log.warn("【账号{}】商品未开启自动发货: xyGoodsId={}", accountId, xyGoodsId);
                updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, "商品未开启自动发货");
                return;
            }

            OrderDetailFetcher.Lookup lookup = orderDetailFetcher.lookup(accountId, xyGoodsId, orderId);
            OrderDetailFetcher.OrderDetailInfo orderDetail = lookup.detail();
            if (orderDetail == null) {
                String reason = BUYER_VERIFICATION_PENDING_PREFIX + lookup.outcome().description();
                updateDeliveryRecordState(recordId, expectedLeaseOwner, 0, null, reason);
                return;
            }
            // Compare against the original recipient before writing platform data into the order.
            String verifiedBuyerId = verifyRecordedBuyer(accountId, currentOrder.getBuyerUserId(), orderDetail);
            String toId = requireExternalBuyerRecipientId(accountId, verifiedBuyerId);
            if (orderDetail.automaticDeliveryBlocked || Integer.valueOf(1).equals(currentOrder.getConfirmState())
                    || "PICKUP".equalsIgnoreCase(currentOrder.getDeliveryChannel())
                    || (currentOrder.getConsignTime() != null && !currentOrder.getConsignTime().isBlank()
                        && !"0".equals(currentOrder.getConsignTime()))) {
                updateDeliveryRecordState(recordId, expectedLeaseOwner, 0, null,
                        PRE_SEND_REVIEW_PREFIX + "订单状态或交付方式不适合自动发货，未发送。请核对平台交易状态。");
                return;
            }
            if (orderDetail.skuId != null && currentOrder.getSkuId() != null && !currentOrder.getSkuId().isBlank()
                    && !orderDetail.skuId.equals(currentOrder.getSkuId())) {
                updateDeliveryRecordState(recordId, expectedLeaseOwner, 0, null,
                        PRE_SEND_REVIEW_PREFIX + "订单规格与原任务不符，未发送。");
                return;
            }
            String orderSkuId = firstNonBlank(orderDetail.skuId, currentOrder.getSkuId());
            int buyNum = (orderDetail != null && orderDetail.buyNum != null && orderDetail.buyNum > 0)
                    ? orderDetail.buyNum
                    : (currentOrder.getBuyNum() != null && currentOrder.getBuyNum() > 0 ? currentOrder.getBuyNum() : 1);
            log.info("【账号{}】订单SKU: orderId={}, skuId={}, buyNum={}", accountId, orderId, orderSkuId, buyNum);

            if (orderDetail != null) {
                currentOrder = persistOrderDetailAndReload(currentOrder, xyGoodsId, orderDetail);
                xyGoodsId = firstNonBlank(currentOrder.getXyGoodsId(),
                        orderDetail.xyGoodsId, xyGoodsId);
            }

            XianyuGoodsAutoDeliveryConfig deliveryConfig;
            try {
                deliveryConfig = resolveDeliveryConfig(accountId, xyGoodsId, orderSkuId);
                if (deliveryConfig == null) throw new IllegalStateException("该商品未配置发货内容");
            } catch (IllegalStateException e) {
                log.warn("【账号{}】商品规格发货配置校验失败: xyGoodsId={}, skuId={}, reason={}",
                        accountId, xyGoodsId, orderSkuId, e.getMessage());
                updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, e.getMessage());
                emailNotifyService.sendAutoDeliveryFailEmail(null, xyGoodsId, orderId, e.getMessage());
                return;
            }

            int deliveryMode = deliveryConfig.getDeliveryMode() != null ? deliveryConfig.getDeliveryMode() : 1;
            cardDelivery = deliveryMode == 2;
            blacklistReason = blacklistService.blockedMessage(accountId, verifiedBuyerId);
            if (blacklistReason != null) {
                updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, blacklistReason);
                log.warn("【账号{}】详情补全后命中黑名单并停止发货: recordId={}, buyerUserId={}",
                        accountId, recordId, verifiedBuyerId);
                return;
            }
            String deliverySid = firstNonBlank(sId, verifiedBuyerId + "@goofish");
            String cid = deliverySid.replace("@goofish", "");
            if (deliveryMode == 4) {
                currentOrder.setBuyerUserId(verifiedBuyerId);
                currentOrder.setBuyerUserName(firstNonBlank(
                        orderDetail == null ? null : orderDetail.buyerUserName,
                        buyerUserName, currentOrder.getBuyerUserName()));
                currentOrder.setSid(deliverySid);
                currentOrder.setSkuId(orderSkuId);
                zeroBridgeService.initializeCollection(currentOrder, deliveryConfig, buyNum);
                return;
            }
            boolean wsConnected = webSocketService.isConnected(accountId);

            DeliveryContext ctx = DeliveryContext.builder()
                    .recordId(recordId)
                    .accountId(accountId)
                    .xyGoodsId(xyGoodsId)
                    .sId(deliverySid)
                    .orderId(orderId)
                    .reservationOrderId(orderId)
                    .freshKami(false)
                    .buyerUserName(buyerUserName)
                    .buyerUserId(currentOrder == null ? null : currentOrder.getBuyerUserId())
                    .goodsTitle(orderDetail != null && orderDetail.goodsTitle != null
                            ? orderDetail.goodsTitle : (currentOrder == null ? null : currentOrder.getGoodsTitle()))
                    .skuName(orderDetail != null && orderDetail.skuName != null
                            ? orderDetail.skuName : (currentOrder == null ? null : currentOrder.getSkuName()))
                    .sellerName(resolveSellerName(accountId))
                    .quantity(buyNum)
                    .deliveryConfig(deliveryConfig)
                    .build();

            if (!wsConnected) {
                log.info("【账号{}】WebSocket未连接，使用虚拟发货API: orderId={}", accountId, orderId);
                String content = deliveryStrategyResolver.resolve(deliveryMode, ctx);
                if (content == null) {
                    String failMsg = deliveryMode == 1 ? "未配置发货内容" : (deliveryMode == 2 ? "卡密库存不足，无可用卡密" : "未知的发货模式: " + deliveryMode);
                    log.warn("【账号{}】发货内容解析失败: {}", accountId, failMsg);
                    updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, failMsg);
                    emailNotifyService.sendAutoDeliveryFailEmail(null, xyGoodsId, orderId, failMsg);
                    return;
                }

                if (cardDelivery && content.length() > 200) {
                    kamiConfigService.releaseReservation(orderId);
                    String failMsg = "卡密内容超过虚拟发货接口200字符限制，请减少单次购买数量或缩短模板";
                    updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, failMsg);
                    emailNotifyService.sendAutoDeliveryFailEmail(null, xyGoodsId, orderId, failMsg);
                    return;
                }

                List<String> imageUrls = new ArrayList<>();
                String imageUrlStr = deliveryConfig.getAutoDeliveryImageUrl();
                if (imageUrlStr != null && !imageUrlStr.trim().isEmpty()) {
                    for (String url : imageUrlStr.split(",")) {
                        String trimmed = url.trim();
                        if (!trimmed.isEmpty()) imageUrls.add(trimmed);
                    }
                }

                cardDeliveryAttempted = cardDelivery;
                String finalBlacklistReason = blacklistService.blockedMessage(accountId, currentOrder.getBuyerUserId());
                if (finalBlacklistReason != null) {
                    if (cardDelivery) kamiConfigService.releaseReservation(orderId);
                    updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, finalBlacklistReason);
                    return;
                }

                content = messageTemplateRenderer.joinForSingleMessageChannel(content);
                ensureExecutionAllowed(executionAllowed);
                ensureExternalAttemptAllowed(externalAttemptAllowed);
                cardDeliveryAttempted = cardDelivery;
                DeliveryAttemptResult deliveryResult = orderService.consignDummyDelivery(
                        accountId, orderId, content, imageUrls);
                ensureExecutionAllowed(executionAllowed);
                if (deliveryResult.status() == DeliveryAttemptResult.Status.CONFIRMED) {
                    anySuccess = true;
                    allContent.append(content);
                    if (cardDelivery) {
                        kamiConfigService.commitReservation(orderId, orderId, accountId, xyGoodsId, toId, buyerUserName);
                    }
                    log.info("【账号{}】✅ 虚拟发货API成功: recordId={}, result={}",
                            accountId, recordId, deliveryResult.message());
                    sentMessageSaveService.saveAiAssistantReply(accountId, cid, toId, content, xyGoodsId);
                } else if (deliveryResult.status() == DeliveryAttemptResult.Status.ALREADY_DELIVERED) {
                    if (cardDelivery) {
                        kamiConfigService.releaseReservation(orderId);
                    }
                    anySuccess = true;
                    log.info("【账号{}】订单此前已发货，本次预占卡密已安全退回: recordId={}", accountId, recordId);
                } else if (deliveryResult.status() == DeliveryAttemptResult.Status.UNCERTAIN) {
                    if (cardDelivery) {
                        kamiConfigService.markReservationReviewRequired(orderId);
                    }
                    String failReason = PARTIAL_DELIVERY_REVIEW_PREFIX + deliveryResult.message();
                    updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, failReason);
                    emailNotifyService.sendAutoDeliveryFailEmail(null, xyGoodsId, orderId, failReason);
                    return;
                } else {
                    if (cardDelivery) {
                        kamiConfigService.releaseReservation(orderId);
                    }
                    String failReason = "虚拟发货API被平台拒绝: " + deliveryResult.message();
                    log.error("【账号{}】❌ {}: recordId={}", accountId, failReason, recordId);
                    updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, failReason);
                    emailNotifyService.sendAutoDeliveryFailEmail(null, xyGoodsId, orderId, failReason);
                    return;
                }
            } else {

            int deliveryCount = cardDelivery ? 1 : buyNum;
            for (int i = 0; i < deliveryCount; i++) {
                log.info("【账号{}】发货第{}/{}次: orderId={}", accountId, i + 1, deliveryCount, orderId);

                ensureExecutionAllowed(executionAllowed);
                String content = deliveryStrategyResolver.resolve(deliveryMode, ctx);

                if (content == null) {
                    String failMsg = deliveryMode == 1 ? "未配置发货内容" : (deliveryMode == 2 ? "卡密库存不足，无可用卡密" : "未知的发货模式: " + deliveryMode);
                    log.warn("【账号{}】发货内容解析失败: {}", accountId, failMsg);
                    updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, null, failMsg);
                    emailNotifyService.sendAutoDeliveryFailEmail(null, xyGoodsId, orderId, failMsg);
                    return;
                }

                ensureExecutionAllowed(executionAllowed);
                cardDeliveryAttempted = cardDelivery;
                ImageDeliveryResult imageResult = sendDeliveryImages(
                        accountId, xyGoodsId, cid, toId, deliveryConfig, needHumanLikeDelay,
                        executionAllowed, externalAttemptAllowed);
                if (!imageResult.success()) {
                    if (cardDelivery) {
                        kamiConfigService.releaseReservation(orderId);
                    }
                    String failReason = PARTIAL_DELIVERY_REVIEW_PREFIX + "发货图片仅成功 "
                            + imageResult.sent() + "/" + imageResult.configured() + "，文字内容未发送，请人工核对后处理。";
                    updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, allContent.toString(), failReason);
                    emailNotifyService.sendAutoDeliveryFailEmail(null, xyGoodsId, orderId, failReason);
                    return;
                }
                pauseBeforeDeliveryText(needHumanLikeDelay, imageResult.configured());

                List<String> messages = messageTemplateRenderer.splitMessages(content);
                int sentInThisDelivery = 0;
                for (String message : messages) {
                    if (needHumanLikeDelay) {
                        if (i > 0 || sentInThisDelivery > 0) HumanLikeDelayUtils.thinkingDelay();
                        HumanLikeDelayUtils.mediumDelay();
                        HumanLikeDelayUtils.thinkingDelay();
                        HumanLikeDelayUtils.typingDelay(message.length());
                    } else if (sentInThisDelivery > 0) {
                        pauseBetweenDeliveryTexts(false);
                    }

                    cardDeliveryAttempted = cardDelivery;
                    String finalBlacklistReason = blacklistService.blockedMessage(accountId, currentOrder.getBuyerUserId());
                    ensureExecutionAllowed(executionAllowed);
                    boolean success = false;
                    if (finalBlacklistReason == null) {
                        ensureExternalAttemptAllowed(externalAttemptAllowed);
                        success = webSocketService.sendMessage(accountId, cid, toId, message);
                    }
                    if (success) anySuccess = true;
                    ensureExecutionAllowed(executionAllowed);
                    if (!success) {
                        if (cardDelivery) {
                            kamiConfigService.markReservationReviewRequired(orderId);
                        }
                        String failReason = finalBlacklistReason != null ? finalBlacklistReason
                                : PARTIAL_DELIVERY_REVIEW_PREFIX + "消息发送未取得平台确认，请核对买家消息后处理。";
                        updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, allContent.toString(), failReason);
                        if (finalBlacklistReason == null) {
                            emailNotifyService.sendAutoDeliveryFailEmail(null, xyGoodsId, orderId, failReason);
                        }
                        return;
                    }

                    anySuccess = true;
                    sentInThisDelivery++;
                    if (allContent.length() > 0) allContent.append("\n");
                    allContent.append(message);
                    sentMessageSaveService.saveAiAssistantReply(accountId, cid, toId, message, xyGoodsId);
                    if (needHumanLikeDelay) HumanLikeDelayUtils.thinkingDelay();
                }

                ensureExecutionAllowed(executionAllowed);
                if (cardDelivery) {
                    kamiConfigService.commitReservation(orderId, orderId, accountId, xyGoodsId, toId, buyerUserName);
                }
                log.info("【账号{}】✅ 发货成功[{}/{}]: recordId={}, deliveryMode={}, messageCount={}",
                        accountId, i + 1, deliveryCount, recordId, deliveryMode, messages.size());
            }

            } // end else (wsConnected)

            ensureExecutionAllowed(executionAllowed);
            if (anySuccess) {
                updateDeliveryRecordState(recordId, expectedLeaseOwner, 1, allContent.toString(), null);
                notifyNewOrderAfterDelivery(accountId, recordId, allContent.toString());

                XianyuGoodsAutoDeliveryConfig baseConfig = autoDeliveryConfigMapper.findByAccountIdAndGoodsIdNoSku(accountId, xyGoodsId);
                boolean autoConfirm = (baseConfig != null && baseConfig.getAutoConfirmShipment() != null && baseConfig.getAutoConfirmShipment() == 1);
                if (autoConfirm) {
                    log.info("【账号{}】检测到自动确认发货开关已开启，准备自动确认发货: orderId={}", accountId, orderId);
                    executeAutoConfirmShipment(accountId, orderId);
                }
                
            }

        } catch (DeliveryLeaseLostException leaseLost) {
            if (cardDelivery) {
                if (anySuccess || cardDeliveryAttempted) kamiConfigService.markReservationReviewRequired(orderId);
                else kamiConfigService.releaseReservation(orderId);
            }
            if (anySuccess || externalSendStarted.get()) {
                updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, allContent.toString(),
                        PARTIAL_DELIVERY_REVIEW_PREFIX + "发货任务租约已失效，发送结果需要人工核对。");
            }
            log.warn("【账号{}】发货任务租约已失效，旧任务已停止: recordId={}", accountId, recordId);
            return;
        } catch (Exception e) {
            if (cardDelivery) {
                if (cardDeliveryAttempted) {
                    kamiConfigService.markReservationReviewRequired(orderId);
                } else {
                    kamiConfigService.releaseReservation(orderId);
                }
            }
            log.error("【账号{}】执行自动发货异常: recordId={}, xyGoodsId={}", accountId, recordId, xyGoodsId, e);
            if (anySuccess || externalSendStarted.get()) {
                updateDeliveryRecordState(recordId, expectedLeaseOwner, -1, allContent.toString(),
                        PARTIAL_DELIVERY_REVIEW_PREFIX + "外部消息发送后本地处理异常，请人工核对卡密与买家消息。" );
                return;
            }
            String errorMessage = e.getMessage() == null ? "未知异常" : e.getMessage();
            boolean verificationPending = errorMessage.startsWith(BUYER_VERIFICATION_PENDING_PREFIX);
            String failReason = verificationPending ? errorMessage : "发货异常: " + errorMessage;
            updateDeliveryRecordState(recordId, expectedLeaseOwner, verificationPending ? 0 : -1, null, failReason);
            if (!verificationPending) {
                emailNotifyService.sendAutoDeliveryFailEmail(null, xyGoodsId, orderId, failReason);
            }
        }
    }

    XianyuGoodsAutoDeliveryConfig resolveDeliveryConfig(Long accountId, String xyGoodsId, String orderSkuId) {
        if (goodsSkuService.countByAccountIdAndXyGoodsId(accountId, xyGoodsId) == 0) {
            return autoDeliveryConfigMapper.findByAccountIdAndGoodsIdNoSku(accountId, xyGoodsId);
        }
        if (orderSkuId == null || orderSkuId.isBlank()) {
            throw new IllegalStateException("订单缺少商品规格，已停止自动发货");
        }

        String normalizedSkuId = orderSkuId.trim();
        boolean skuExists = goodsSkuService.listByAccountIdAndXyGoodsId(accountId, xyGoodsId).stream()
                .anyMatch(sku -> normalizedSkuId.equals(sku.getSkuId()));
        if (!skuExists) {
            throw new IllegalStateException("订单商品规格无效，已停止自动发货");
        }

        XianyuGoodsAutoDeliveryConfig config = autoDeliveryConfigMapper
                .findByAccountIdAndGoodsIdAndSkuId(accountId, xyGoodsId, normalizedSkuId);
        if (config == null) {
            throw new IllegalStateException("当前商品规格未配置自动发货");
        }
        return config;
    }

    private ImageDeliveryResult sendDeliveryImages(Long accountId, String xyGoodsId, String cid, String toId,
                                                   XianyuGoodsAutoDeliveryConfig deliveryConfig,
                                                   boolean needHumanLikeDelay) {
        return sendDeliveryImages(accountId, xyGoodsId, cid, toId, deliveryConfig,
                needHumanLikeDelay, () -> true, () -> true);
    }

    private ImageDeliveryResult sendDeliveryImages(Long accountId, String xyGoodsId, String cid, String toId,
                                                   XianyuGoodsAutoDeliveryConfig deliveryConfig,
                                                   boolean needHumanLikeDelay,
                                                   java.util.function.BooleanSupplier executionAllowed,
                                                   java.util.function.BooleanSupplier externalAttemptAllowed) {
        String imageUrlStr = deliveryConfig.getAutoDeliveryImageUrl();
        if (imageUrlStr == null || imageUrlStr.trim().isEmpty()) {
            return new ImageDeliveryResult(0, 0, 0);
        }
        String[] imageUrls = imageUrlStr.split(",");
        int configured = 0;
        int sent = 0;
        int failed = 0;
        for (int i = 0; i < imageUrls.length; i++) {
            try {
                String url = imageUrls[i].trim();
                if (url.isEmpty()) continue;
                configured++;
                if (blacklistService.isBlacklisted(accountId, toId)) {
                    log.warn("【账号{}】买家在发货图片发送前进入黑名单，停止剩余图片: buyerUserId={}", accountId, toId);
                    failed++;
                    continue;
                }
                if (i > 0) {
                    if (needHumanLikeDelay) {
                        HumanLikeDelayUtils.thinkingDelay();
                    } else {
                        try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                }
                ImageDimensionService.ImageDimensions dimensions = imageDimensionService.resolve(url);
                ensureExecutionAllowed(executionAllowed);
                ensureExternalAttemptAllowed(externalAttemptAllowed);
                boolean imgSuccess = webSocketService.sendImageMessage(
                        accountId, cid, toId, url, dimensions.width(), dimensions.height());
                if (imgSuccess) {
                    sent++;
                    log.info("【账号{}】自动发货图片[{}/{}]发送成功: xyGoodsId={}", accountId, i + 1, imageUrls.length, xyGoodsId);
                    sentMessageSaveService.saveManualImageReply(accountId, cid, toId, url, xyGoodsId);
                } else {
                    failed++;
                    log.warn("【账号{}】自动发货图片[{}/{}]发送失败: xyGoodsId={}", accountId, i + 1, imageUrls.length, xyGoodsId);
                }
            } catch (DeliveryLeaseLostException leaseLost) {
                throw leaseLost;
            } catch (Exception e) {
                failed++;
                log.error("【账号{}】自动发货图片[{}/{}]发送异常: xyGoodsId={}", accountId, i + 1, imageUrls.length, xyGoodsId, e);
            }
        }
        return new ImageDeliveryResult(configured, sent, failed);
    }

    private record ImageDeliveryResult(int configured, int sent, int failed) {
        boolean success() { return failed == 0 && sent == configured; }
    }

    /** Give the platform time to commit an image message before sending the card text. */
    private void pauseBeforeDeliveryText(boolean needHumanLikeDelay, int configuredImageCount) {
        if (configuredImageCount == 0) {
            return;
        }
        if (needHumanLikeDelay) {
            HumanLikeDelayUtils.thinkingDelay();
            return;
        }
        try {
            Thread.sleep(IMAGE_TO_TEXT_DELAY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("图片与卡密消息之间的发送间隔被中断", e);
        }
    }

    /** Keep explicitly separated text messages distinct on the buyer's chat timeline. */
    private void pauseBetweenDeliveryTexts(boolean needHumanLikeDelay) {
        if (needHumanLikeDelay) {
            return;
        }
        try {
            Thread.sleep(TEXT_TO_TEXT_DELAY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("分段发货消息之间的发送间隔被中断", e);
        }
    }

    private void notifyNewOrderAfterDelivery(Long accountId, Long recordId, String content) {
        try {
            XianyuGoodsOrder order = orderMapper.selectById(recordId);
            if (order == null || order.getId() == null || orderMapper.claimOrderNotification(order.getId()) != 1) {
                return;
            }
            String goodsName = order.getGoodsTitle();
            if ((goodsName == null || goodsName.isBlank()) && order.getXyGoodsId() != null) {
                XianyuGoodsInfo goods = goodsInfoMapper.selectOne(new LambdaQueryWrapper<XianyuGoodsInfo>()
                        .eq(XianyuGoodsInfo::getXianyuAccountId, accountId)
                        .eq(XianyuGoodsInfo::getXyGoodId, order.getXyGoodsId()));
                if (goods != null) goodsName = goods.getTitle();
            }
            goodsName = firstNonBlank(goodsName, "商品信息同步中");
            Map<String, Object> params = new HashMap<>();
            params.put("orderId", firstNonBlank(order.getOrderId(), "-"));
            params.put("goodsName", goodsName);
            params.put("buyerName", firstNonBlank(order.getBuyerUserName(), "买家信息同步中"));
            params.put("content", firstNonBlank(content, order.getContent(), "发货内容同步中"));
            boolean success = notificationChannelService != null
                    && notificationChannelService.dispatchMessageSync("AUTO_DELIVERY", accountId, params);
            orderMapper.completeOrderNotification(order.getId(), success ? 2 : 3);
        } catch (Exception exception) {
            log.warn("【账号{}】完整新订单通知发送失败: recordId={}", accountId, recordId, exception);
            if (recordId != null) orderMapper.completeOrderNotification(recordId, 3);
        }
    }

    private void executeAutoConfirmShipment(Long accountId, String orderId) {
        if (orderId == null || orderId.isEmpty()) {
            log.warn("【账号{}】订单ID为空，无法自动确认发货", accountId);
            return;
        }
        XianyuGoodsOrder order = orderMapper.selectByAccountIdAndOrderId(accountId, orderId);
        if (order != null && "PICKUP".equalsIgnoreCase(order.getDeliveryChannel())) {
            log.info("【账号{}】自提订单跳过自动确认发货: orderId={}", accountId, orderId);
            return;
        }
        int queued = orderMapper.enqueueConfirmShipment(accountId, orderId);
        log.info("【账号{}】自动确认发货已进入持久化队列: orderId={}, queued={}", accountId, orderId, queued);
    }

    private void updateDeliveryRecordState(Long recordId, String leaseOwner, Integer state,
                                           String content, String failReason) {
        if (leaseOwner == null) {
            updateRecordState(recordId, state, content, failReason);
        } else if (orderMapper.updateLeasedDeliveryResult(recordId, leaseOwner, state, content, failReason) != 1) {
            throw new DeliveryLeaseLostException();
        }
    }

    private void updateRecordState(Long recordId, Integer state, String content, String failReason) {
        try {
            if (orderMapper.updateStateContentAndFailReason(recordId, state, content, failReason) != 1) {
                throw new IllegalStateException("订单状态更新未命中记录");
            }
        } catch (Exception e) {
            log.error("更新订单状态失败: recordId={}, state={}", recordId, state, e);
            throw new IllegalStateException("订单状态更新失败", e);
        }
    }

    private XianyuGoodsOrder persistOrderDetailAndReload(
            XianyuGoodsOrder order, String fallbackXyGoodsId,
            OrderDetailFetcher.OrderDetailInfo detail) {
        if (order == null || order.getId() == null || detail == null) {
            return order;
        }
        String xyGoodsId = firstNonBlank(detail.xyGoodsId, fallbackXyGoodsId, order.getXyGoodsId());
        orderMapper.updateOrderDetail(order.getId(), xyGoodsId, detail.buyerUserId,
                detail.buyerUserName, detail.orderCreateTime, detail.paySuccessTime,
                detail.consignTime, detail.skuName, detail.skuId, detail.goodsTitle, detail.totalPrice,
                detail.buyNum);
        XianyuGoodsOrder refreshed = orderMapper.selectById(order.getId());
        return refreshed == null ? order : refreshed;
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private void ensureExternalAttemptAllowed(java.util.function.BooleanSupplier externalAttemptAllowed) {
        if (externalAttemptAllowed == null || !externalAttemptAllowed.getAsBoolean()) {
            throw new DeliveryLeaseLostException();
        }
    }

    /** Refuse delivery when a corrupted order points at any locally managed seller account. */
    private String requireExternalBuyerRecipientId(Long accountId, String buyerUserId) {
        List<XianyuAccount> localAccounts = accountMapper.selectList(null);
        return requireExternalBuyerRecipientId(buyerUserId, localAccounts);
    }

    static String requireExternalBuyerRecipientId(String buyerUserId, List<XianyuAccount> localAccounts) {
        String recipientId = requireBuyerRecipientId(buyerUserId);
        if (localAccounts == null) {
            throw new IllegalStateException("Cannot validate the delivery recipient against local accounts");
        }
        for (XianyuAccount localAccount : localAccounts) {
            if (localAccount == null) {
                continue;
            }
            if (recipientId.equals(normalizeRecipientId(localAccount.getUnb()))
                    || recipientId.equals(deviceUserId(localAccount.getDeviceId()))) {
                throw new IllegalStateException("Order buyer recipient matches a local account and delivery is blocked");
            }
        }
        return recipientId;
    }

    /**
     * The chat notification is only a trigger. A delivery recipient must exactly match the buyer
     * returned by the order-detail API; otherwise the task is stopped before any card is reserved.
     */
    private String verifyRecordedBuyer(Long accountId, String recordedBuyerId, OrderDetailFetcher.OrderDetailInfo detail) {
        try {
            return requireVerifiedBuyerRecipientId(recordedBuyerId, detail == null ? null : detail.buyerUserId);
        } catch (BuyerVerificationException e) {
            if (detail != null) orderLookupHealth.record(accountId, e.outcome);
            throw e;
        }
    }

    static String requireVerifiedBuyerRecipientId(String recordedBuyerUserId, String platformBuyerUserId) {
        var recorded = normalizeRecipientId(recordedBuyerUserId);
        var returned = normalizeRecipientId(platformBuyerUserId);
        if (recorded == null || recorded.isBlank() || returned == null || returned.isBlank()) {
            throw new BuyerVerificationException(com.yuzhanggui.service.delivery.OrderLookupHealth.Outcome.BUYER_MISSING);
        }
        if (!recorded.equals(returned)) {
            throw new BuyerVerificationException(com.yuzhanggui.service.delivery.OrderLookupHealth.Outcome.BUYER_MISMATCH);
        }
        return recorded;
    }

    private static final class BuyerVerificationException extends IllegalStateException {
        private final com.yuzhanggui.service.delivery.OrderLookupHealth.Outcome outcome;
        private BuyerVerificationException(com.yuzhanggui.service.delivery.OrderLookupHealth.Outcome outcome) {
            super(BUYER_VERIFICATION_PENDING_PREFIX + outcome.description());
            this.outcome = outcome;
        }
    }
    private static String normalizeRecipientId(String userId) {
        return userId == null ? "" : userId.replace("@goofish", "").trim();
    }

    private static String deviceUserId(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return "";
        }
        int separator = deviceId.lastIndexOf('-');
        return separator < 0 ? "" : normalizeRecipientId(deviceId.substring(separator + 1));
    }

    /** The protocol conversation id is not the buyer id; never route delivery using it. */
    private void ensureExecutionAllowed(java.util.function.BooleanSupplier executionAllowed) {
        if (executionAllowed == null || !executionAllowed.getAsBoolean()) {
            throw new DeliveryLeaseLostException();
        }
    }

    private static class DeliveryLeaseLostException extends RuntimeException {
    }

    static String requireBuyerRecipientId(String buyerUserId) {
        if (buyerUserId == null || buyerUserId.isBlank()) {
            throw new IllegalStateException("Order is missing the buyer recipient id");
        }
        return buyerUserId.replace("@goofish", "");
    }

    private String resolveSellerName(Long accountId) {
        XianyuAccount account = accountMapper.selectById(accountId);
        if (account == null) return String.valueOf(accountId);
        if (account.getAccountNote() != null && !account.getAccountNote().isBlank()) {
            return account.getAccountNote();
        }
        return account.getUnb() == null ? String.valueOf(accountId) : account.getUnb();
    }

    @Override
    public void updateAutoConfirmShipment(Long accountId, String xyGoodsId, Integer autoConfirmShipment) {
        XianyuGoodsAutoDeliveryConfig config = autoDeliveryConfigMapper.findByAccountIdAndGoodsIdNoSku(accountId, xyGoodsId);
        if (config == null) {
            config = new XianyuGoodsAutoDeliveryConfig();
            config.setXianyuAccountId(accountId);
            config.setXyGoodsId(xyGoodsId);
            config.setAutoConfirmShipment(autoConfirmShipment);
            autoDeliveryConfigMapper.insert(config);
        } else {
            config.setAutoConfirmShipment(autoConfirmShipment);
            autoDeliveryConfigMapper.updateById(config);
        }
    }

    @Override
    public com.yuzhanggui.common.ResultObject<String> manualDelivery(Long xianyuAccountId, String orderId, String content) {
        try {
            if (orderId == null || orderId.isEmpty()) {
                return com.yuzhanggui.common.ResultObject.failed("订单ID不能为空");
            }
            if (content == null || content.trim().isEmpty()) {
                return com.yuzhanggui.common.ResultObject.failed("发货内容不能为空");
            }

            XianyuGoodsOrder record = orderMapper.selectByAccountIdAndOrderId(xianyuAccountId, orderId);
            if (record == null) {
                return com.yuzhanggui.common.ResultObject.failed("订单记录不存在");
            }
            if ("PICKUP".equalsIgnoreCase(record.getDeliveryChannel())) {
                return com.yuzhanggui.common.ResultObject.failed("自提订单不需要发送发货内容");
            }

            String blacklistReason = blacklistService.blockedMessage(xianyuAccountId, record.getBuyerUserId());
            if (blacklistReason != null) {
                return com.yuzhanggui.common.ResultObject.failed(blacklistReason + "，禁止发送卡券或自定义发货内容");
            }

            String tradeStatus = record.getTradeStatus() == null ? "" : record.getTradeStatus().toUpperCase();
            if (List.of("REFUNDING", "REFUNDED", "CLOSED").contains(tradeStatus)) {
                return com.yuzhanggui.common.ResultObject.failed("退款中、已退款或已关闭的订单不能手动发货");
            }
            String activeKey = xianyuAccountId + ":" + orderId;
            if (!activeManualRedeliveries.add(activeKey)) {
                return com.yuzhanggui.common.ResultObject.failed("该订单正在手动发货，请勿重复操作");
            }

            try {
                OrderDetailFetcher.OrderDetailInfo orderDetail = orderDetailFetcher.fetch(
                        xianyuAccountId, record.getXyGoodsId(), orderId);
                String verifiedBuyerId = verifyRecordedBuyer(xianyuAccountId, record.getBuyerUserId(), orderDetail);
                String toId = requireExternalBuyerRecipientId(xianyuAccountId, verifiedBuyerId);
                record = persistOrderDetailAndReload(record, record.getXyGoodsId(), orderDetail);
                String xyGoodsId = firstNonBlank(record.getXyGoodsId(), orderDetail.xyGoodsId);
                String sId = firstNonBlank(record.getSid(), verifiedBuyerId + "@goofish");
                String cid = sId.replace("@goofish", "");

                String finalBlacklistReason = blacklistService.blockedMessage(xianyuAccountId, verifiedBuyerId);
                if (finalBlacklistReason != null) {
                    return com.yuzhanggui.common.ResultObject.failed(finalBlacklistReason + "，禁止发送发货内容");
                }

                boolean success = webSocketService.sendMessage(xianyuAccountId, cid, toId, content);
                if (success) {
                    updateRecordState(record.getId(), 1, content, null);
                    sentMessageSaveService.saveAiAssistantReply(xianyuAccountId, cid, toId, content, xyGoodsId);
                    log.info("【账号{}】自定义发货成功: orderId={}", xianyuAccountId, orderId);
                    return com.yuzhanggui.common.ResultObject.success("自定义发货成功");
                } else {
                    log.error("【账号{}】自定义发货失败: orderId={}", xianyuAccountId, orderId);
                    return com.yuzhanggui.common.ResultObject.failed("消息发送失败，原订单发货状态未改变");
                }
            } finally {
                activeManualRedeliveries.remove(activeKey);
            }
        } catch (Exception e) {
            log.error("【账号{}】自定义发货异常: orderId={}", xianyuAccountId, orderId, e);
            return com.yuzhanggui.common.ResultObject.failed("自定义发货异常: " + e.getMessage());
        }
    }
}
