package com.yuzhanggui.controller;

import com.yuzhanggui.captcha.CaptchaAttemptDiagnostics;
import com.yuzhanggui.common.ResultObject;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Protected by the existing /api/** authentication interceptor. */
@RestController
@RequestMapping("/api/websocket/captcha")
public class CaptchaDiagnosticsController {
    private final CaptchaAttemptDiagnostics diagnostics;

    public CaptchaDiagnosticsController(CaptchaAttemptDiagnostics diagnostics) {
        this.diagnostics = diagnostics;
    }

    @GetMapping("/diagnostics")
    public ResultObject<CaptchaAttemptDiagnostics.Snapshot> diagnostics() {
        return ResultObject.success(diagnostics.snapshot());
    }

    @GetMapping("/history")
    public ResultObject<com.yuzhanggui.captcha.CaptchaEvidenceStore.History> history() {
        return ResultObject.success(diagnostics.history());
    }
}
