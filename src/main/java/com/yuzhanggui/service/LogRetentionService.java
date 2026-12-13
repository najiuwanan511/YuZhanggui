package com.yuzhanggui.service;

import com.yuzhanggui.service.bo.SaveSettingReqBO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Retains only a user-selected period of logs created by this project.
 *
 * <p>It deliberately does not touch NAS system logs or logs belonging to other
 * containers. It manages the application's {@code ./logs} folder and database
 * operation logs only.</p>
 */
@Slf4j
@Service
public class LogRetentionService {

    public static final String RETENTION_DAYS_SETTING = "log_retention_days";
    private static final int DEFAULT_RETENTION_DAYS = 7;
    private static final Set<Integer> SUPPORTED_RETENTION_DAYS = Set.of(1, 3, 5, 7, 30);

    private final SysSettingService sysSettingService;
    private final OperationLogService operationLogService;

    public LogRetentionService(SysSettingService sysSettingService,
                               OperationLogService operationLogService) {
        this.sysSettingService = sysSettingService;
        this.operationLogService = operationLogService;
    }

    public LogRetentionConfig getConfig() {
        Integer savedDays = parseSupportedDays(sysSettingService.getSettingValue(RETENTION_DAYS_SETTING));
        return new LogRetentionConfig(
                savedDays != null ? savedDays : DEFAULT_RETENTION_DAYS,
                savedDays != null
        );
    }

    /** Saves the setting and immediately removes project logs that have expired. */
    public LogCleanupResult saveRetentionDays(int days) {
        validateDays(days);

        SaveSettingReqBO setting = new SaveSettingReqBO();
        setting.setSettingKey(RETENTION_DAYS_SETTING);
        setting.setSettingValue(String.valueOf(days));
        setting.setSettingDesc("项目日志保留天数：项目日志超过保留时间后按小时清理");
        sysSettingService.saveSetting(setting);

        return cleanExpiredLogs(days);
    }

    /** Runs every hour after the configured retention policy has been saved. */
    @Scheduled(cron = "${app.log-retention.cron:0 30 * * * *}", zone = "${app.log-retention.zone:Asia/Shanghai}")
    public void cleanExpiredLogsOnSchedule() {
        Integer days = parseSupportedDays(sysSettingService.getSettingValue(RETENTION_DAYS_SETTING));
        if (days == null) {
            return;
        }
        cleanExpiredLogs(days);
    }

    private LogCleanupResult cleanExpiredLogs(int days) {
        Instant cutoff = Instant.now().minus(Duration.ofDays(days));
        int fileLogDirectoriesDeleted = deleteExpiredFileLogDirectories(cutoff);
        int operationLogsDeleted = operationLogService.deleteOldLogs(days);
        log.info("日志清理完成: retentionDays={}, fileLogDirectoriesDeleted={}, operationLogsDeleted={}",
                days, fileLogDirectoriesDeleted, operationLogsDeleted);
        return new LogCleanupResult(days, fileLogDirectoriesDeleted, operationLogsDeleted);
    }

    private int deleteExpiredFileLogDirectories(Instant cutoff) {
        try {
            return deleteExpiredLogs(ProjectLogFiles.root(), cutoff);
        } catch (IOException exception) {
            log.warn("无法枚举项目日志目录，跳过文件日志清理", exception);
            return 0;
        }
    }

    static int deleteExpiredLogs(Path logHome, Instant cutoff) throws IOException {
        int deleted = 0;
        for (Path day : ProjectLogFiles.children(logHome)) {
            if (!ProjectLogFiles.dayFolder(day)) continue;
            for (Path hour : ProjectLogFiles.children(day)) {
                if (ProjectLogFiles.hourFolder(hour) && cleanSegment(hour, cutoff)) deleted++;
            }
            if (cleanSegment(day, cutoff)) deleted++;
        }
        return deleted;
    }

    private static boolean cleanSegment(Path segment, Instant cutoff) throws IOException {
        List<Path> children = ProjectLogFiles.children(segment);
        List<Path> files = children.stream().filter(ProjectLogFiles::managedLog).toList();
        for (Path file : files) {
            try {
                if (!Files.getLastModifiedTime(file, java.nio.file.LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff)) {
                    return false;
                }
            } catch (IOException exception) {
                // A timestamp that could not be read never authorizes deleting the segment.
                return false;
            }
        }
        for (Path file : files) Files.deleteIfExists(file);
        boolean empty = ProjectLogFiles.children(segment).isEmpty();
        if (empty && (!files.isEmpty()
                || Files.getLastModifiedTime(segment, java.nio.file.LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff))) {
            try {
                Files.deleteIfExists(segment);
            } catch (java.nio.file.DirectoryNotEmptyException ignored) {
                // A fresh log file appeared while this directory was being inspected.
            }
        }
        return !files.isEmpty();
    }

    private Integer parseSupportedDays(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            int days = Integer.parseInt(value);
            return SUPPORTED_RETENTION_DAYS.contains(days) ? days : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private void validateDays(int days) {
        if (!SUPPORTED_RETENTION_DAYS.contains(days)) {
            throw new IllegalArgumentException("仅支持保留 1、3、5、7 或 30 天的日志");
        }
    }

    public record LogRetentionConfig(int days, boolean configured) {
    }

    public record LogCleanupResult(int retentionDays, int fileLogDirectoriesDeleted, int operationLogsDeleted) {
    }
}
