package com.yuzhanggui.service.delivery;

import com.yuzhanggui.service.AccountService;
import com.yuzhanggui.service.delivery.OrderLookupHealth.Outcome;
import com.yuzhanggui.service.Mh5tkRefreshResult;
import com.yuzhanggui.service.TokenRefreshService;
import com.yuzhanggui.utils.XianyuApiCallUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 订单详情获取器
 *
 * <p>调用闲鱼订单详情API（mtop.taobao.idle.trade.merchant.full.info），
 * 解析买家昵称、下单时间、付款时间、发货时间、商品标题、总价、购买数量、SKU信息。</p>
 */
@Slf4j
@Component
public class OrderDetailFetcher {

    @Autowired
    private AccountService accountService;

    @Autowired
    private XianyuApiCallUtils xianyuApiCallUtils;

    @Autowired
    private TokenRefreshService tokenRefreshService;

    @Autowired
    private SkuResolver skuResolver;

    @Autowired
    private OrderLookupHealth orderLookupHealth = new OrderLookupHealth();

    public record Lookup(OrderDetailInfo detail, Outcome outcome) {}

    /**
     * 订单详情信息
     */
    public static class OrderDetailInfo {
        public String skuId;
        public String xyGoodsId;
        public String skuName;
        public String buyerUserName;
        public String buyerUserId;
        public String orderCreateTime;
        public String paySuccessTime;
        public String consignTime;
        public String goodsTitle;
        public String totalPrice;
        public Integer buyNum;
        public boolean automaticDeliveryBlocked;
    }

    /**
     * 获取订单详情
     *
     * @param accountId 闲鱼账号ID
     * @param xyGoodsId 闲鱼商品ID
     * @param orderId   订单ID
     * @return 订单详情，null表示获取失败
     */
    public OrderDetailInfo fetch(Long accountId, String xyGoodsId, String orderId) {
        return lookup(accountId, xyGoodsId, orderId).detail();
    }

    public Lookup lookup(Long accountId, String xyGoodsId, String orderId) {
        if (orderId == null || orderId.isBlank()) return new Lookup(null, Outcome.INCOMPLETE_RESPONSE);
        OrderDetailInfo info = new OrderDetailInfo();
        try {
            String cookieStr = accountService.getCookieByAccountId(accountId);
            if (cookieStr == null || cookieStr.isEmpty()) {
                return finish(accountId, orderId, null, Outcome.CREDENTIAL_MISSING);
            }

            Map<String, Object> dataMap = new HashMap<>();
            dataMap.put("tid", orderId);

            XianyuApiCallUtils.ApiCallResult result = fetchOrderDetailApi(accountId, dataMap, cookieStr, orderId);

            if (!result.isSuccess()) {
                return finish(accountId, orderId, null, switch (result.getFailure()) {
                    case VERIFICATION_REQUIRED -> Outcome.VERIFICATION_REQUIRED;
                    case TOKEN_EXPIRED -> Outcome.TOKEN_EXPIRED;
                    case HTTP_ERROR -> Outcome.HTTP_ERROR;
                    case NETWORK_TIMEOUT -> Outcome.NETWORK_TIMEOUT;
                    case NETWORK_FAILURE -> Outcome.NETWORK_FAILURE;
                    case CREDENTIAL_CHANGED -> Outcome.CREDENTIAL_CHANGED;
                    case PLATFORM_ERROR -> Outcome.PLATFORM_ERROR;
                    case INCOMPLETE_RESPONSE -> Outcome.INCOMPLETE_RESPONSE;
                    case UNKNOWN -> Outcome.UNKNOWN;
                });
            }

            Map<String, Object> responseData = result.extractData();
            if (responseData == null) {
                return finish(accountId, orderId, null, Outcome.INCOMPLETE_RESPONSE);
            }

            Object moduleObj = responseData.get("module");
            if (!(moduleObj instanceof Map)) {
                return finish(accountId, orderId, null, Outcome.INCOMPLETE_RESPONSE);
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> module = (Map<String, Object>) moduleObj;

            if (module.get("merchantCommonData") instanceof Map<?, ?> common) {
                Object returnedOrder = common.get("orderId");
                if (returnedOrder != null && !String.valueOf(returnedOrder).isBlank()
                        && !orderId.equals(String.valueOf(returnedOrder).trim())) {
                    return finish(accountId, orderId, null, Outcome.ORDER_MISMATCH);
                }
            }
            if (hasConflictingItem(module, xyGoodsId)) {
                return finish(accountId, orderId, null, Outcome.ITEM_MISMATCH);
            }
            info.automaticDeliveryBlocked = DeliveryTradeChecks.blocksAutomaticDelivery(module,
                    module.get("merchantCommonData") instanceof Map<?, ?> fields ? fields : Map.of());
            parseBuyerInfo(module, info);
            parseCommonData(module, info);
            parseItemInfo(module, info);
            parsePriceInfo(module, info);
            parseSkuInfo(accountId, xyGoodsId, module, info);

            return finish(accountId, orderId, info, info.buyerUserId == null || info.buyerUserId.isBlank()
                    ? Outcome.BUYER_MISSING : Outcome.AVAILABLE);
        } catch (Exception e) {
            return finish(accountId, orderId, null, Outcome.UNKNOWN);
        }
    }

    private static boolean hasConflictingItem(Map<String, Object> module, String expected) {
        if (expected == null || expected.isBlank()) return false;
        for (String section : List.of("merchantCommonData", "merchantItemVO")) {
            if (!(module.get(section) instanceof Map<?, ?> fields)) continue;
            for (String key : List.of("itemId", "itemIdStr", "xyGoodsId", "goodsId")) {
                Object value = fields.get(key);
                if (value != null && !value.toString().isBlank() && !expected.equals(value.toString().trim())) return true;
            }
        }
        return false;
    }

    private Lookup finish(Long accountId, String orderId, OrderDetailInfo detail, Outcome outcome) {
        orderLookupHealth.record(accountId, outcome);
        if (outcome != Outcome.AVAILABLE) {
            log.warn("【账号{}】订单详情未通过核验: orderId={}, outcome={}", accountId, orderId, outcome);
        }
        return new Lookup(detail, outcome);
    }

    /**
     * The generic API retry path keeps the login cookie alive, but an expired
     * _m_h5_tk can still survive that check. Refresh the signing token once
     * before treating the order as unavailable; no delivery content is
     * reserved until this method returns successfully.
     */
    private XianyuApiCallUtils.ApiCallResult fetchOrderDetailApi(Long accountId,
                                                                  Map<String, Object> dataMap,
                                                                  String cookieStr,
                                                                  String orderId) {
        XianyuApiCallUtils.ApiCallResult result = xianyuApiCallUtils.callApiWithRetry(
                accountId, "mtop.taobao.idle.trade.merchant.full.info", dataMap, cookieStr);
        if (result.isSuccess() || !result.isTokenExpired()) {
            return result;
        }

        log.warn("【账号{}】订单详情令牌已过期，主动刷新_m_h5_tk后重试: orderId={}", accountId, orderId);
        try {
            Mh5tkRefreshResult refreshResult = tokenRefreshService.refreshMh5tkTokenDetailed(accountId);
            if (refreshResult != Mh5tkRefreshResult.REFRESHED) {
                // 熔断：没有拿到新 Token，继续用旧 Token 重试只会重复失败。
                // 返回本次结果，由任务层退避等待凭证或平台接口恢复。
                log.warn("【账号{}】订单详情_m_h5_tk刷新未生效(result={})，不再用旧Token重试: orderId={}",
                        accountId, refreshResult, orderId);
                return result;
            }
            String refreshedCookie = accountService.getCookieByAccountId(accountId);
            if (refreshedCookie == null || refreshedCookie.isBlank() || refreshedCookie.equals(cookieStr)) {
                // 纵深防御：即使刷新报告成功，Cookie 没有实际变化也不重试
                log.warn("【账号{}】订单详情令牌刷新后Cookie未变化，不再重试: orderId={}", accountId, orderId);
                return result;
            }
            return xianyuApiCallUtils.callApiWithRetry(
                    accountId, "mtop.taobao.idle.trade.merchant.full.info", dataMap, refreshedCookie);
        } catch (Exception e) {
            log.warn("【账号{}】订单详情令牌刷新重试异常: orderId={}", accountId, orderId, e);
            return result;
        }
    }

    private void parseBuyerInfo(Map<String, Object> module, OrderDetailInfo info) {
        Object merchantBuyerVO = module.get("merchantBuyerVO");
        if (merchantBuyerVO instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> buyer = (Map<String, Object>) merchantBuyerVO;
            Object userNick = buyer.get("userNick");
            if (userNick instanceof String) {
                info.buyerUserName = (String) userNick;
            }
            Object userId = buyer.get("userId");
            if (userId == null || String.valueOf(userId).isBlank()) {
                userId = buyer.get("buyerId");
            }
            if (userId != null && !String.valueOf(userId).isBlank()) {
                info.buyerUserId = String.valueOf(userId);
            }
        }
    }

    private void parseCommonData(Map<String, Object> module, OrderDetailInfo info) {
        Object merchantCommonData = module.get("merchantCommonData");
        if (merchantCommonData instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> commonData = (Map<String, Object>) merchantCommonData;
            if (info.xyGoodsId == null) {
                info.xyGoodsId = firstString(commonData,
                        "itemId", "itemIdStr", "xyGoodsId", "goodsId");
            }
            Object createTime = commonData.get("createTime");
            if (createTime instanceof String) info.orderCreateTime = (String) createTime;
            Object paySuccessTime = commonData.get("paySuccessTime");
            if (paySuccessTime instanceof String) info.paySuccessTime = (String) paySuccessTime;
            Object consignTime = commonData.get("consignTime");
            if (consignTime instanceof String) info.consignTime = (String) consignTime;
        }
    }

    private void parseItemInfo(Map<String, Object> module, OrderDetailInfo info) {
        Object merchantItemVO = module.get("merchantItemVO");
        if (merchantItemVO instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> merchantItem = (Map<String, Object>) merchantItemVO;
            if (info.xyGoodsId == null) {
                info.xyGoodsId = firstString(merchantItem,
                        "itemId", "itemIdStr", "xyGoodsId", "goodsId");
            }
            Object title = merchantItem.get("title");
            if (title instanceof String) info.goodsTitle = (String) title;
        }
    }

    private void parsePriceInfo(Map<String, Object> module, OrderDetailInfo info) {
        Object merchantPriceVO = module.get("merchantPriceVO");
        if (merchantPriceVO instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> priceVO = (Map<String, Object>) merchantPriceVO;
            Object totalPrice = priceVO.get("totalPrice");
            if (totalPrice instanceof String) info.totalPrice = (String) totalPrice;
            Object buyNum = priceVO.get("buyNum");
            if (buyNum instanceof String) {
                try {
                    info.buyNum = Integer.parseInt((String) buyNum);
                } catch (NumberFormatException e) {
                    info.buyNum = 1;
                }
            } else if (buyNum instanceof Number) {
                info.buyNum = ((Number) buyNum).intValue();
            }
        }
    }

    private void parseSkuInfo(Long accountId, String xyGoodsId, Map<String, Object> module, OrderDetailInfo info) {
        // Prefer the exact platform SKU to matching localized display text.
        if (module.get("merchantItemVO") instanceof Map<?, ?> item && item.get("skuId") != null) {
            String skuId = String.valueOf(item.get("skuId")).trim();
            if (!skuId.isBlank() && !"0".equals(skuId)) {
                info.skuId = skuId;
                if (item.get("skuText") instanceof String text) info.skuName = text;
                return;
            }
        }
        // 从orderInfoVO解析SKU
        Object orderInfoVO = module.get("orderInfoVO");
        if (orderInfoVO instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> orderInfo = (Map<String, Object>) orderInfoVO;
            Object itemInfoObj = orderInfo.get("itemInfo");
            if (itemInfoObj instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> itemInfo = (Map<String, Object>) itemInfoObj;
                Object skuInfo = itemInfo.get("skuInfo");
                if (skuInfo instanceof String && !((String) skuInfo).isEmpty()) {
                    String skuInfoStr = (String) skuInfo;
                    log.info("【账号{}】从订单详情获取skuInfo: skuInfo={}", accountId, skuInfoStr);
                    String skuValueText = skuResolver.parseSkuInfoToValueText(skuInfoStr);
                    if (skuValueText != null && !skuValueText.isEmpty()) {
                        info.skuName = skuValueText;
                        String skuId = skuResolver.resolveSkuIdByText(accountId, xyGoodsId, skuValueText);
                        if (skuId != null) info.skuId = skuId;
                    }
                }
            }
        }

        // 兜底从merchantItemVO解析规格
        if (info.skuId == null) {
            Object merchantItemVO = module.get("merchantItemVO");
            if (merchantItemVO instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> merchantItem = (Map<String, Object>) merchantItemVO;
                Object itemInfoLinesObj = merchantItem.get("itemInfoLines");
                if (itemInfoLinesObj instanceof List) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> lines = (List<Map<String, Object>>) itemInfoLinesObj;
                    for (Map<String, Object> line : lines) {
                        Object key = line.get("key");
                        Object value = line.get("value");
                        if ("规格".equals(key) && value instanceof String) {
                            log.info("【账号{}】从merchantItemVO获取规格: value={}", accountId, value);
                            info.skuName = (String) value;
                            String skuId = skuResolver.resolveSkuIdByText(accountId, xyGoodsId, (String) value);
                            if (skuId != null) {
                                info.skuId = skuId;
                                break;
                            }
                        }
                    }
                }
            }
        }
    }

    private static String firstString(Map<String, Object> values, String... keys) {
        for (String key : keys) {
            Object value = values.get(key);
            if (value == null) {
                continue;
            }
            String text = String.valueOf(value).trim();
            if (!text.isEmpty()) {
                return text;
            }
        }
        return null;
    }
}
