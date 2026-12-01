package com.yuzhanggui.captcha;

import com.microsoft.playwright.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.*;

/**
 * 滑块验证码自动识别器
 * 支持阿里云盾等常见滑块验证码
 */
@Slf4j
@Component
public class SliderCaptchaSolver {

    private static final int MAX_RETRIES = 3;
    private static final int GAP_THRESHOLD = 5000;
    private static final int SLIDER_WIDTH_OFFSET = 40;

    /**
     * 自动识别并滑动滑块
     * @param page Playwright页面对象
     * @param maxRetries 最大重试次数
     * @return 是否成功通过验证
     */
    public boolean solveSlider(Page page, int maxRetries) {
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            log.info("第{}次尝试识别滑块", attempt);
            try {
                if (!waitForSlider(page)) {
                    log.warn("未检测到滑块元素");
                    return false;
                }

                int distance = detectGap(page);
                if (distance <= 0) {
                    log.warn("未识别到缺口位置，尝试重新截图");
                    Thread.sleep(1000);
                    continue;
                }

                log.info("识别到缺口距离: {}px", distance);

                boolean success = dragSlider(page, distance);
                if (success) {
                    log.info("滑块验证通过");
                    return true;
                }

                Thread.sleep(2000 + new Random().nextInt(1000));

            } catch (Exception e) {
                log.error("第{}次滑块识别失败", attempt, e);
            }
        }

        log.error("滑块验证失败，已重试{}次", maxRetries);
        return false;
    }

    /**
     * 等待滑块元素出现
     */
    private boolean waitForSlider(Page page) {
        try {
            String[] selectors = {
                "#nc_1_n1z",
                ".nc_wrapper .btn_slide",
                ".nc-lang-cnt",
                ".slider-button",
                ".nc_scale span"
            };

            for (String selector : selectors) {
                try {
                    page.waitForSelector(selector, new Page.WaitForSelectorOptions().setTimeout(3000));
                    log.debug("检测到滑块: {}", selector);
                    return true;
                } catch (Exception ignored) {
                }
            }
            return false;
        } catch (Exception e) {
            log.error("等待滑块元素失败", e);
            return false;
        }
    }

    /**
     * 图像识别缺口位置
     */
    private int detectGap(Page page) {
        try {
            byte[] screenshot = page.screenshot(new Page.ScreenshotOptions()
                    .setFullPage(false));

            BufferedImage image = ImageIO.read(new ByteArrayInputStream(screenshot));
            if (image == null) {
                log.error("截图解析失败");
                return -1;
            }

            return findGapByEdgeDetection(image);

        } catch (Exception e) {
            log.error("图像识别失败", e);
            return -1;
        }
    }

    /**
     * 边缘检测找缺口（Sobel算子）
     */
    private int findGapByEdgeDetection(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();

        // 转灰度图
        int[][] grayPixels = new int[height][width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                grayPixels[y][x] = (r + g + b) / 3;
            }
        }

        // Sobel边缘检测
        int[][] edges = new int[height][width];
        for (int y = 1; y < height - 1; y++) {
            for (int x = 1; x < width - 1; x++) {
                int gx = -grayPixels[y-1][x-1] + grayPixels[y-1][x+1]
                       - 2*grayPixels[y][x-1] + 2*grayPixels[y][x+1]
                       - grayPixels[y+1][x-1] + grayPixels[y+1][x+1];

                int gy = -grayPixels[y-1][x-1] - 2*grayPixels[y-1][x] - grayPixels[y-1][x+1]
                       + grayPixels[y+1][x-1] + 2*grayPixels[y+1][x] + grayPixels[y+1][x+1];

                edges[y][x] = (int) Math.sqrt(gx * gx + gy * gy);
            }
        }

        // 找左侧边缘最强的x坐标
        int maxEdgeSum = 0;
        int gapX = 0;

        for (int x = 60; x < width - 60; x++) {
            int edgeSum = 0;
            for (int y = 0; y < height; y++) {
                edgeSum += edges[y][x];
            }

            if (edgeSum > maxEdgeSum && edgeSum > GAP_THRESHOLD) {
                maxEdgeSum = edgeSum;
                gapX = x;
            }
        }

        return gapX > 0 ? gapX - SLIDER_WIDTH_OFFSET : -1;
    }

    /**
     * 模拟真人轨迹拖动
     */
    private boolean dragSlider(Page page, int distance) {
        try {
            Locator slider = page.locator("#nc_1_n1z").first();
            if (slider.count() == 0) {
                slider = page.locator(".btn_slide").first();
            }
            if (slider.count() == 0) {
                slider = page.locator(".nc_scale span").first();
            }

            BoundingBox box = slider.boundingBox();
            if (box == null) {
                log.warn("无法获取滑块位置");
                return false;
            }

            double startX = box.x + box.width / 2;
            double startY = box.y + box.height / 2;

            List<TrackPoint> track = generateHumanTrack(distance);

            page.mouse().move(startX, startY);
            Thread.sleep(100 + new Random().nextInt(50));
            page.mouse().down();
            Thread.sleep(100 + new Random().nextInt(50));

            for (TrackPoint point : track) {
                page.mouse().move(startX + point.x, startY + point.y);
                Thread.sleep(point.delay);
            }

            Thread.sleep(50 + new Random().nextInt(30));
            page.mouse().up();

            Thread.sleep(1500);

            // 检查是否成功
            try {
                boolean sliderGone = !page.locator("#nc_1_n1z").isVisible();
                boolean hasSuccessText = page.locator(".nc-lang-cnt").count() > 0 &&
                        page.locator(".nc-lang-cnt").textContent().contains("成功");
                return sliderGone || hasSuccessText;
            } catch (Exception e) {
                return false;
            }

        } catch (Exception e) {
            log.error("拖动滑块失败", e);
            return false;
        }
    }

    /**
     * 生成真人拖动轨迹（三段式：加速→匀速→减速）
     */
    private List<TrackPoint> generateHumanTrack(int distance) {
        List<TrackPoint> track = new ArrayList<>();
        Random random = new Random();

        int current = 0;
        int mid = distance * 4 / 5;

        // 加速阶段
        while (current < mid) {
            int step = random.nextInt(5) + 5;
            current += step;
            int yOffset = random.nextInt(3) - 1;
            track.add(new TrackPoint(Math.min(current, mid), yOffset, 10 + random.nextInt(5)));
        }

        // 减速阶段
        while (current < distance) {
            int step = random.nextInt(3) + 1;
            current += step;
            int yOffset = random.nextInt(2) - 1;
            track.add(new TrackPoint(Math.min(current, distance), yOffset, 15 + random.nextInt(10)));
        }

        // 轻微回弹
        if (random.nextBoolean()) {
            int bounce = random.nextInt(3) + 1;
            track.add(new TrackPoint(distance - bounce, 0, 20));
            track.add(new TrackPoint(distance, 0, 10));
        }

        return track;
    }

    /**
     * 轨迹点
     */
    private static class TrackPoint {
        int x;
        int y;
        int delay;

        TrackPoint(int x, int y, int delay) {
            this.x = x;
            this.y = y;
            this.delay = delay;
        }
    }
}
