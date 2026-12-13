package com.yuzhanggui.service.delivery;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Shared restrictions on live order data. The list is only a wake-up signal. */
public final class DeliveryTradeChecks {
    private DeliveryTradeChecks() {}

    private static final List<String> STATUS_KEYS = List.of("orderStatus", "tradeStatus", "statusDesc",
            "orderStatusDesc", "orderStatusText", "tradeStatusText", "orderStatusMsg", "statusMsg", "status");
    private static final Set<String> PENDING = Set.of("待发货", "等待卖家发货", "买家已付款，等待卖家发货",
            "PENDING_SHIPMENT", "WAIT_SELLER_SEND_GOODS", "NOT_SHIP");
    private static final Set<String> BLOCKED = Set.of("PENDING_PAYMENT", "WAIT_BUYER_PAY", "REFUNDING",
            "REFUNDED", "CLOSED", "TRADE_CLOSED", "SHIPPED", "WAIT_BUYER_CONFIRM_GOODS",
            "COMPLETED", "TRADE_SUCCESS", "TRADE_FINISHED");

    public static boolean isPending(Map<String, Object> row, Map<String, Object> common) {
        return !blocksAutomaticDelivery(row, common)
                && STATUS_KEYS.stream().anyMatch(k -> PENDING.contains(text(common.get(k))));
    }

    public static boolean blocksAutomaticDelivery(Map<String, Object> data, Map<?, ?> common) {
        return isSelfPickupOrder(data) || blockedFields(data) || blockedFields(common);
    }

    private static boolean blockedFields(Map<?, ?> fields) {
        if (isTruthy(fields.get("inRefund")) || isTruthy(fields.get("refundInProgress"))) return true;
        String shipped = text(fields.get("consignTime"));
        if (!shipped.isEmpty() && !"0".equals(shipped)) return true;
        for (String key : STATUS_KEYS) {
            String state = text(fields.get(key));
            if (BLOCKED.contains(state) || state.contains("退款") || state.contains("售后")
                    || state.contains("待付款") || state.contains("等待买家付款") || state.contains("未付款")
                    || state.contains("关闭") || state.contains("已发货") || state.contains("待收货")
                    || state.contains("已收货") || state.contains("确认收货") || state.contains("交易成功")
                    || state.contains("已完成") || state.contains("自提") || state.contains("自取")) return true;
        }
        return false;
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString().trim().toUpperCase(Locale.ROOT);
    }

    public static boolean isSelfPickupOrder(Object order) {
        return containsSelfPickupMarker(order, false);
    }

    private static boolean containsSelfPickupMarker(Object value, boolean deliveryContext) {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey()).toLowerCase(Locale.ROOT);
                if (isSelfPickupFlagKey(key) && isTruthy(entry.getValue())) {
                    return true;
                }
                boolean nextDeliveryContext = deliveryContext
                        || key.contains("delivery") || key.contains("logistic") || key.contains("shipping")
                        || key.contains("pickup") || key.contains("fulfill") || key.contains("fee");
                if (containsSelfPickupMarker(entry.getValue(), nextDeliveryContext)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof Iterable<?> values) {
            for (Object item : values) {
                if (containsSelfPickupMarker(item, deliveryContext)) {
                    return true;
                }
            }
            return false;
        }
        if (!deliveryContext || value == null) {
            return false;
        }
        String text = String.valueOf(value).toUpperCase(Locale.ROOT);
        return text.contains("SELF_PICKUP") || text.contains("PICKUP")
                || text.contains("自提") || text.contains("自取");
    }

    private static boolean isSelfPickupFlagKey(String key) {
        return key.contains("onlytakeself") || key.contains("onlyselftake")
                || key.contains("selfpickup") || key.contains("pickuponly");
    }

    private static boolean isTruthy(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        if (value == null) {
            return false;
        }
        String text = String.valueOf(value).trim().toUpperCase(Locale.ROOT);
        return "TRUE".equals(text) || "1".equals(text) || "YES".equals(text)
                || "Y".equals(text) || text.contains("SELF_PICKUP") || text.contains("PICKUP")
                || text.contains("自提") || text.contains("自取");
    }
}
