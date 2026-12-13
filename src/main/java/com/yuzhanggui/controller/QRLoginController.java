package com.yuzhanggui.controller;

import com.yuzhanggui.common.ResultObject;
import com.yuzhanggui.controller.dto.QRLoginResponse;
import com.yuzhanggui.controller.dto.QRStatusResponse;
import com.yuzhanggui.service.QRLoginService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 二维码登录控制器
 */
@RestController
@RequestMapping("/api/qrlogin")
public class QRLoginController {
    
    @Autowired
    private QRLoginService qrLoginService;
    
    /**
     * 生成二维码
     */
    @PostMapping("/generate")
    public ResultObject<QRLoginResponse> generateQRCode(@RequestBody(required = false) GenerateRequest request) {
        return ResultObject.success(qrLoginService.generateQRCode(request == null ? null : request.accountId()));
    }

    public record GenerateRequest(Long accountId) {}
    
    /**
     * 获取会话状态
     */
    @PostMapping("/status/{sessionId}")
    public ResultObject<QRStatusResponse> getSessionStatus(@PathVariable String sessionId) {
        return ResultObject.success(qrLoginService.getSessionStatus(sessionId));
    }
    
    /**
     * 获取会话Cookie
     */
    @PostMapping("/cookies/{sessionId}")
    public ResultObject<Map<String, String>> getSessionCookies(@PathVariable String sessionId) {
        return ResultObject.success(qrLoginService.getSessionCookies(sessionId));
    }
    
    /**
     * 清理过期会话
     */
    @PostMapping("/cleanup")
    public ResultObject<Void> cleanupExpiredSessions() {
        qrLoginService.cleanupExpiredSessions();
        return ResultObject.success(null, "清理完成");
    }
}
