package com.yuzhanggui.captcha;

import com.microsoft.playwright.*;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.ScreenshotType;
import com.microsoft.playwright.options.ScreenshotScale;
import org.springframework.stereotype.Component;

import static com.yuzhanggui.captcha.CaptchaEvidenceStore.*;

/** Observes only; never drags a slider or treats an image as proof of acceptance. */
@Component
public class CaptchaComponentObserver {
    private static final String[] SELECTORS = {".nc_scale", ".geetest_canvas_img", ".yidun_bg-img"};
    private static final ComponentType[] TYPES = {
            ComponentType.NC_TRACK, ComponentType.GEETEST_IMAGE, ComponentType.YIDUN_IMAGE};

    public Observation observe(Page page, CaptchaEvidenceStore store, String id, long budgetMs) {
        int frames = 0;
        int candidates = 0;
        long deadline = System.nanoTime() + Math.max(0, Math.min(750, budgetMs)) * 1_000_000L;
        try {
            var allFrames = page.frames();
            frames = allFrames.size();
            for (Frame frame : allFrames.stream().limit(8).toList()) {
                for (int i = 0; i < SELECTORS.length; i++) {
                    if (System.nanoTime() >= deadline) return result(frames, candidates, CaptureStatus.NOT_FOUND);
                    Locator matches = frame.locator(SELECTORS[i]);
                    int count = matches.count();
                    candidates += Math.min(count, 100);
                    for (int index = 0; index < Math.min(count, 2); index++) {
                        Locator region = matches.nth(index);
                        if (!region.isVisible()) continue;
                        // Avoid accidentally capturing a login form even if a selector is reused.
                        if (region.locator("input:not([type=hidden]),textarea,[contenteditable=true]").count() > 0) continue;
                        double remaining = Math.max(1, (deadline - System.nanoTime()) / 1_000_000D);
                        BoundingBox box = region.boundingBox(new Locator.BoundingBoxOptions().setTimeout(remaining));
                        if (box == null) continue;
                        if (!Double.isFinite(box.width) || !Double.isFinite(box.height)
                                || box.width < 10 || box.height < 10 || box.width > 1200 || box.height > 800) {
                            return new Observation(TYPES[i], frames, candidates, CaptureStatus.TOO_LARGE, null);
                        }
                        if (System.nanoTime() >= deadline) return result(frames, candidates, CaptureStatus.NOT_FOUND);
                        byte[] png = region.screenshot(new Locator.ScreenshotOptions().setType(ScreenshotType.PNG)
                                .setScale(ScreenshotScale.CSS)
                                .setTimeout(Math.max(1, (deadline - System.nanoTime()) / 1_000_000D)));
                        if (png.length > 1_048_576) return new Observation(TYPES[i], frames, candidates, CaptureStatus.TOO_LARGE, null);
                        boolean saved = store.saveImage(id, png);
                        return new Observation(TYPES[i], frames, candidates,
                                saved ? CaptureStatus.CAPTURED : CaptureStatus.ERROR, saved ? id + ".png" : null);
                    }
                }
            }
            return result(frames, candidates, CaptureStatus.NOT_FOUND);
        } catch (RuntimeException failure) {
            return result(frames, candidates, CaptureStatus.ERROR);
        }
    }

    private Observation result(int frames, int candidates, CaptureStatus status) {
        return new Observation(ComponentType.UNKNOWN, frames, candidates, status, null);
    }
}
