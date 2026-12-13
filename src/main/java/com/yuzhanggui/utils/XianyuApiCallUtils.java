package com.yuzhanggui.utils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhanggui.entity.XianyuAccount;
import com.yuzhanggui.mapper.XianyuAccountMapper;
import com.yuzhanggui.service.WebSocketTokenService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 闲鱼API调用工具类（带自动刷新机制）
 * 参考Python Demo的被动刷新策略
 */
@Slf4j
@Component
public class XianyuApiCallUtils {
    @org.springframework.beans.factory.annotation.Autowired
    private com.yuzhanggui.service.impl.CredentialUpdateCoordinator credentialUpdateCoordinator = new com.yuzhanggui.service.impl.CredentialUpdateCoordinator();

    
    @Autowired
    private com.yuzhanggui.service.CookieRefreshService cookieRefreshService;
    
    @Autowired
    private com.yuzhanggui.service.AccountService accountService;

    @Autowired
    private XianyuAccountMapper accountMapper;

    @Autowired
    private WebSocketTokenService webSocketTokenService;
    
    private final ObjectMapper objectMapper = new ObjectMapper();
    
    /**
     * 最大重试次数
     */
    private static final int MAX_RETRY_COUNT = 2;
    
    /**
     * 重试间隔（毫秒）
     */
    private static final long RETRY_INTERVAL = 500;
    
    /**
     * 调用闲鱼API（带自动刷新机制）
     * 
     * @param accountId 账号ID
     * @param apiName API名称
     * @param dataMap 数据Map
     * @param cookiesStr Cookie字符串
     * @return API响应结果
     */
    public ApiCallResult callApiWithRetry(Long accountId, String apiName, 
                                          Map<String, Object> dataMap, String cookiesStr) {
        return callApiWithRetry(accountId, apiName, dataMap, cookiesStr, "1.0", null, null, 0);
    }

    public ApiCallResult callApiWithRetry(Long accountId, String apiName,
                                          Map<String, Object> dataMap, String cookiesStr,
                                          Map<String, String> extraHeaders) {
        return callApiWithRetry(accountId, apiName, dataMap, cookiesStr, "1.0", extraHeaders, null, 0);
    }

    public ApiCallResult callApiWithRetry(Long accountId, String apiName,
                                          Map<String, Object> dataMap, String cookiesStr,
                                          Map<String, String> extraHeaders,
                                          Map<String, String> extraQueryParams) {
        return callApiWithRetry(accountId, apiName, dataMap, cookiesStr, "1.0", extraHeaders, extraQueryParams, 0);
    }

    /**
     * 调用指定版本路径的闲鱼接口。
     *
     * <p>评价接口需要请求 {@code /4.0/}，而部分接口仍使用 {@code /1.0/}，
     * 因此不能让调用方被通用默认路径限制。</p>
     */
    public ApiCallResult callApiWithRetry(Long accountId, String apiName,
                                          Map<String, Object> dataMap, String cookiesStr,
                                          String endpointVersion,
                                          Map<String, String> extraHeaders,
                                          Map<String, String> extraQueryParams) {
        return callApiWithRetry(accountId, apiName, dataMap, cookiesStr, endpointVersion,
                extraHeaders, extraQueryParams, 0);
    }

    private ApiCallResult callApiWithRetry(Long accountId, String apiName,
                                           Map<String, Object> dataMap, String cookiesStr,
                                           String endpointVersion,
                                           Map<String, String> extraHeaders,
                                           Map<String, String> extraQueryParams,
                                           int retryCount) {
        return callApiWithRetry(accountId, apiName, dataMap, cookiesStr, endpointVersion, extraHeaders,
                extraQueryParams, retryCount, credentialUpdateCoordinator.generation(accountId));
    }

    private ApiCallResult callApiWithRetry(Long accountId, String apiName, Map<String, Object> dataMap,
                                           String cookiesStr, String endpointVersion, Map<String, String> extraHeaders,
                                           Map<String, String> extraQueryParams, int retryCount, long generation) {
        if (credentialUpdateCoordinator.generation(accountId) != generation) return staleCredential();
        var blocked = requestBlockReason(accountId);
        if (blocked != null) {
            if (blocked == ApiFailure.VERIFICATION_REQUIRED) {
                return new ApiCallResult(false, null, "账号正在等待安全验证，自动请求已暂停", false, blocked);
            }
            return new ApiCallResult(false, null, "账号状态暂时无法确认，平台请求已暂停", false, blocked);
        }
        try {
            XianyuApiUtils.ApiCallResultWithHeaders result = XianyuApiUtils.callApiWithHeaders(
                    apiName, dataMap, cookiesStr, endpointVersion, null, null,
                    extraHeaders, extraQueryParams);

            if (result.getFailure() != null) {
                return switch (result.getFailure()) {
                    case HTTP_ERROR -> new ApiCallResult(false, null, "平台 HTTP 请求失败", false, ApiFailure.HTTP_ERROR);
                    case NETWORK_TIMEOUT -> new ApiCallResult(false, null, "平台请求超时", false, ApiFailure.NETWORK_TIMEOUT);
                    case NETWORK_FAILURE -> new ApiCallResult(false, null, "平台网络请求失败", false, ApiFailure.NETWORK_FAILURE);
                    case UNKNOWN -> new ApiCallResult(false, null, "平台请求失败", false, ApiFailure.UNKNOWN);
                };
            }
            String response = result.getBody();
            if (response == null || response.isEmpty()) {
                log.error("【账号{}】API调用失败：响应为空", accountId);
                return new ApiCallResult(false, null, "响应为空", false, ApiFailure.INCOMPLETE_RESPONSE);
            }

            // 2. 【关键】处理响应中的Set-Cookie（参考Python: session自动处理 + clear_duplicate_cookies）
            List<String> setCookieHeaders = result.getSetCookieHeaders();
            String cookieFromResponse = cookiesStr;
            if (!setCookieHeaders.isEmpty()) {
                log.info("【账号{}】检测到响应中的Set-Cookie，数量: {}", accountId, setCookieHeaders.size());
                // 更新Cookie到数据库
                cookieFromResponse = updateCookiesFromResponse(accountId, cookiesStr, setCookieHeaders, generation);
            }

            // 3. 解析响应
            @SuppressWarnings("unchecked")
            Map<String, Object> responseMap = objectMapper.readValue(response, Map.class);

            @SuppressWarnings("unchecked")
            List<String> ret = (List<String>) responseMap.get("ret");

            if (ret == null || ret.isEmpty()) {
                log.error("【账号{}】API响应格式错误：缺少ret字段", accountId);
                return new ApiCallResult(false, response, "响应格式错误", false, ApiFailure.INCOMPLETE_RESPONSE);
            }

            String retCode = ret.get(0);

            // 4. 检查是否成功
            if (retCode.contains("SUCCESS")) {
                log.info("【账号{}】API调用成功: {}", accountId, apiName);
                return new ApiCallResult(true, response, null, false);
            }

            String responseCredential = cookieFromResponse;
            // 5. 检查是否需要刷新Cookie（令牌过期）
            if (isTokenExpired(retCode)) {
                if (!credentialUpdateCoordinator.withAccountLock(accountId,
                        () -> isCurrentCredential(accountId, responseCredential, generation))) {
                    return staleCredential();
                }
                log.warn("【账号{}】检测到令牌过期，尝试自动刷新... (重试次数: {}/{})",
                        accountId, retryCount, MAX_RETRY_COUNT);

                // 检查是否超过最大重试次数
                if (retryCount >= MAX_RETRY_COUNT) {
                    log.error("【账号{}】令牌刷新重试次数已达上限，停止重试", accountId);
                    return new ApiCallResult(false, response, "令牌过期且自动刷新失败", true);
                }

                // 响应已给出可用的新 Cookie 时，直接使用它重试一次，避免多余的浏览器刷新。
                if (cookieFromResponse != null && !cookieFromResponse.equals(cookiesStr)) {
                    log.info("【账号{}】使用响应 Set-Cookie 重试 API 调用", accountId);
                    return callApiWithRetry(accountId, apiName, dataMap, cookieFromResponse, endpointVersion,
                            extraHeaders, extraQueryParams, retryCount + 1, generation);
                }

                // 尝试刷新Cookie
                boolean refreshSuccess = credentialUpdateCoordinator.withAccountLock(accountId, () ->
                        isCurrentCredential(accountId, responseCredential, generation)
                                && cookieRefreshService.refreshCookie(accountId));
                if (credentialUpdateCoordinator.generation(accountId) != generation) return staleCredential();

                if (refreshSuccess) {
                    log.info("【账号{}】Cookie刷新成功，准备重试API调用...", accountId);

                    // 等待一小段时间
                    Thread.sleep(RETRY_INTERVAL);

                    // 获取新的Cookie
                    String newCookieStr = accountService.getCookieByAccountId(accountId);
                    if (newCookieStr != null && !newCookieStr.isEmpty()) {
                        // 递归调用，重试API
                        return callApiWithRetry(accountId, apiName, dataMap, newCookieStr, endpointVersion,
                                extraHeaders, extraQueryParams, retryCount + 1, generation);
                    } else {
                        log.error("【账号{}】获取新Cookie失败", accountId);
                    }
                } else {
                    log.warn("【账号{}】Cookie自动刷新失败", accountId);
                }

                return new ApiCallResult(false, response, "令牌过期，自动刷新失败", true);
            }

            // 6. 检查是否触发风控
            if (isRiskControl(retCode)) {
                return credentialUpdateCoordinator.withAccountLock(accountId, () -> {
                    if (!isCurrentCredential(accountId, responseCredential, generation)) return staleCredential();
                    webSocketTokenService.pauseForVerification(accountId, null, "平台API返回风控验证：" + apiName);
                    return new ApiCallResult(false, null, "触发风控，需要人工处理", false, ApiFailure.VERIFICATION_REQUIRED);
                });
            }

            // 7. 其他错误
            log.error("【账号{}】API调用失败: {}", accountId, retCode);
            return new ApiCallResult(false, response, retCode, false, ApiFailure.PLATFORM_ERROR);

        } catch (Exception e) {
            log.error("【账号{}】API调用异常: apiName={}", accountId, apiName, e);
            return new ApiCallResult(false, null, "调用异常: " + e.getMessage(), false);
        }
    }

    private ApiCallResult staleCredential() {
        return new ApiCallResult(false, null, "请求使用的账号凭证已更新，请重新操作", false, ApiFailure.CREDENTIAL_CHANGED);
    }

    private boolean isCurrentCredential(Long accountId, String snapshot, long generation) {
        return credentialUpdateCoordinator.generation(accountId) == generation
                && matchingCredential(snapshot, accountService.getCookieByAccountId(accountId));
    }

    private static boolean matchingCredential(String snapshot, String latest) {
        if (snapshot == null || latest == null || latest.isBlank()) return false;
        Map<String, String> sent = XianyuSignUtils.parseCookies(snapshot);
        Map<String, String> stored = XianyuSignUtils.parseCookies(latest);
        for (String key : List.of("_m_h5_tk", "_m_h5_tk_enc", "cookie2", "unb")) {
            if (!java.util.Objects.equals(sent.get(key), stored.get(key))) return false;
        }
        return true;
    }

    /**
     * 从响应的Set-Cookie中更新Cookie
     * 参考Python: requests.Session自动处理Set-Cookie + clear_duplicate_cookies
     *
     * @param accountId 账号ID
     * @param currentCookieStr 当前Cookie字符串
     * @param setCookieHeaders 响应中的Set-Cookie列表
     */
    private String updateCookiesFromResponse(Long accountId, String currentCookieStr,
                                             List<String> setCookieHeaders, long generation) {
        return credentialUpdateCoordinator.withAccountLock(accountId, () -> {
            try {
                String latest = accountService.getCookieByAccountId(accountId);
                if (credentialUpdateCoordinator.generation(accountId) != generation
                        || !matchingCredential(currentCookieStr, latest)) return null;
                String merged = cookieRefreshService.clearDuplicateCookies(mergeCookies(latest, setCookieHeaders));
                if (!merged.equals(latest) && !accountService.updateCookie(accountId, merged)) return currentCookieStr;
                return merged;
            } catch (Exception e) {
                log.warn("【账号{}】响应Cookie未能保存，保留原凭证", accountId);
                return currentCookieStr;
            }
        });
    }

    /**
     * 合并Cookie（新Cookie覆盖旧Cookie）
     * 模拟Python requests.Session自动处理Set-Cookie的行为
     */
    private String mergeCookies(String oldCookieStr, List<String> newCookies) {
        Map<String, String> cookies = new java.util.LinkedHashMap<>();

        // 解析旧Cookie
        if (oldCookieStr != null && !oldCookieStr.isEmpty()) {
            String[] parts = oldCookieStr.split(";\\s*");
            for (String part : parts) {
                int idx = part.indexOf('=');
                if (idx > 0) {
                    String key = part.substring(0, idx);
                    String value = part.substring(idx + 1);
                    cookies.put(key, value);
                }
            }
        }

        // 解析新Cookie（Set-Cookie格式: name=value; Path=/; Domain=.goofish.com; ...）
        for (String newCookie : newCookies) {
            // 只提取第一个name=value对
            java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("^\\s*([^=;\\s]+)=([^;]*)");
            java.util.regex.Matcher matcher = pattern.matcher(newCookie);
            if (matcher.find()) {
                String key = matcher.group(1).trim();
                String value = matcher.group(2).trim();
                // 跳过删除Cookie（值为空）
                if (!value.isEmpty()) {
                    cookies.put(key, value);
                } else {
                    cookies.remove(key);
                }
            }
        }

        // 重新构建Cookie字符串
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : cookies.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(entry.getKey()).append("=").append(entry.getValue());
        }

        return sb.toString();
    }
    
    /**
     * 判断是否为令牌过期错误
     */
    private boolean isTokenExpired(String retCode) {
        return retCode.contains("FAIL_SYS_TOKEN_EXOIRED") ||  // 注意：API返回的拼写错误
               retCode.contains("FAIL_SYS_TOKEN_EXPIRED") ||
               retCode.contains("FAIL_SYS_SESSION_EXPIRED") ||
               retCode.contains("令牌过期");
    }
    
    /**
     * 判断是否为风控错误
     */
    private boolean isRiskControl(String retCode) {
        return retCode.contains("RGV587_ERROR") ||
               retCode.contains("被挤爆啦") ||
               retCode.contains("FAIL_SYS_USER_VALIDATE");
    }

    private ApiFailure requestBlockReason(Long accountId) {
        if (accountId == null) return null;
        try {
            if (webSocketTokenService.isCaptchaPending(accountId)) return ApiFailure.VERIFICATION_REQUIRED;
            XianyuAccount account = accountMapper.selectById(accountId);
            return account != null && Integer.valueOf(-2).equals(account.getStatus())
                    ? ApiFailure.VERIFICATION_REQUIRED : null;
        } catch (Exception exception) {
            log.warn("【账号{}】读取账号状态失败，本次暂停平台请求", accountId);
            return ApiFailure.UNKNOWN;
        }
    }
    
    /**
     * API调用结果封装类
     */
    public enum ApiFailure { HTTP_ERROR, NETWORK_TIMEOUT, NETWORK_FAILURE, INCOMPLETE_RESPONSE,
        VERIFICATION_REQUIRED, CREDENTIAL_CHANGED, PLATFORM_ERROR, TOKEN_EXPIRED, UNKNOWN }

    public static class ApiCallResult {
        private final boolean success;
        private final String response;
        private final String errorMessage;
        private final boolean tokenExpired;
        private final ApiFailure failure;

        public ApiCallResult(boolean success, String response, String errorMessage, boolean tokenExpired) {
            this(success, response, errorMessage, tokenExpired, tokenExpired ? ApiFailure.TOKEN_EXPIRED : ApiFailure.UNKNOWN);
        }

        public ApiCallResult(boolean success, String response, String errorMessage, boolean tokenExpired, ApiFailure failure) {
            this.success = success;
            this.response = response;
            this.errorMessage = errorMessage;
            this.tokenExpired = tokenExpired;
            this.failure = failure;
        }

        public ApiFailure getFailure() { return failure; }
        
        public boolean isSuccess() {
            return success;
        }
        
        public String getResponse() {
            return response;
        }
        
        public String getErrorMessage() {
            return errorMessage;
        }
        
        public boolean isTokenExpired() {
            return tokenExpired;
        }
        
        /**
         * 从响应中提取data字段
         */
        public Map<String, Object> extractData() {
            if (response == null || response.isEmpty()) {
                return null;
            }
            
            try {
                ObjectMapper mapper = new ObjectMapper();
                Map<String, Object> responseMap = mapper.readValue(response, Map.class);
                Object rawData = responseMap.get("data");
                if (rawData instanceof Map<?, ?> rawMap) {
                    Map<String, Object> data = new HashMap<>();
                    for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                        if (entry.getKey() != null) {
                            data.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                    }
                    return data;
                }
                if (rawData instanceof String dataText && !dataText.isBlank()) {
                    return mapper.readValue(dataText, Map.class);
                }
                return null;
            } catch (Exception e) {
                log.error("提取data字段失败", e);
                return null;
            }
        }
    }
}
