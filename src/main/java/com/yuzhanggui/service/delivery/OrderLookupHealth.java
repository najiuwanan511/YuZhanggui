package com.yuzhanggui.service.delivery;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/** Read-only status of the latest lookup used for delivery; unrelated to WebSocket connectivity. */
@Slf4j
@Component
public class OrderLookupHealth {
    public enum Outcome {
        AVAILABLE("订单接口可读取"),
        CREDENTIAL_MISSING("该账号缺少登录凭证，请重新授权"),
        TOKEN_EXPIRED("订单接口令牌已过期，暂未恢复"),
        VERIFICATION_REQUIRED("平台要求人工安全验证"),
        CREDENTIAL_CHANGED("刚更新了登录凭证，等待重新读取"),
        NETWORK_TIMEOUT("订单接口请求超时"),
        NETWORK_FAILURE("订单接口网络异常"),
        HTTP_ERROR("订单接口 HTTP 请求失败"),
        PLATFORM_ERROR("闲鱼未返回可用的订单详情"),
        INCOMPLETE_RESPONSE("订单详情返回不完整"),
        ORDER_MISMATCH("平台返回的订单编号不一致，已停止发送"),
        ITEM_MISMATCH("订单商品与发货任务不一致，已停止发送"),
        BUYER_MISSING("订单缺少可核对的买家身份"),
        BUYER_MISMATCH("订单买家与原发货任务不一致，已停止发送"),
        UNKNOWN("订单详情暂时无法核验");

        private final String description;
        Outcome(String description) { this.description = description; }
        public String description() { return description; }
    }

    public record Snapshot(Outcome outcome, long checkedAt) {}
    private final ConcurrentHashMap<Long, Snapshot> latest = new ConcurrentHashMap<>();

    public void record(Long accountId, Outcome outcome) {
        if (accountId == null) return;
        long at = System.currentTimeMillis();
        Snapshot previous = latest.put(accountId, new Snapshot(outcome, at));
        if (outcome != Outcome.AVAILABLE || (previous != null && previous.outcome() != outcome)) {
            log.info("order_lookup accountId={} outcome={} at={}", accountId, outcome, at);
        }
    }

    public Snapshot get(Long accountId) {
        return accountId == null ? null : latest.get(accountId);
    }
}
