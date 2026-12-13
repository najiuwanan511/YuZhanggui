package com.yuzhanggui.service;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.TimeBasedRollingPolicy;
import com.yuzhanggui.controller.DataBackupController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

class ProjectLogIntegrationTest {
    @Test
    void actualLogbackWritesASeparateChunkAfterAnHour(@TempDir Path home) throws Exception {
        String config;
        try (var input = getClass().getResourceAsStream("/logback-spring.xml")) {
            assertNotNull(input);
            config = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        String escapedHome = home.toString().replace('\\', '/').replace("&", "&amp;").replace("\"", "&quot;")
                .replace("<", "&lt;");
        config = config.replace("value=\"./logs\"", "value=\"" + escapedHome + "\"");

        LoggerContext context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());
        try {
            var configurator = new JoranConfigurator();
            configurator.setContext(context);
            configurator.doConfigure(new ByteArrayInputStream(config.getBytes(StandardCharsets.UTF_8)));
            var root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            root.info("before-rollover-fixture");
            var appender = (RollingFileAppender<ILoggingEvent>) root.getAppender("ALL_FILE");
            assertTrue(appender.isStarted());
            Path first = Path.of(appender.getFile());
            var rollingPolicy = (TimeBasedRollingPolicy<?>) appender.getRollingPolicy();
            rollingPolicy.getTimeBasedFileNamingAndTriggeringPolicy()
                    .setCurrentTime(System.currentTimeMillis() + 3_600_000L);
            root.info("after-rollover-fixture");
            Path second = Path.of(appender.getFile());

            assertNotEquals(first, second);
            for (Path chunk : new Path[]{first, second}) {
                assertTrue(home.relativize(chunk).toString().replace('\\', '/')
                        .matches("[0-9]{4}-[0-9]{2}-[0-9]{2}/[0-9]{2}/all[.]0[.]log"));
            }
            assertTrue(Files.readString(first).contains("before-rollover-fixture"));
            assertTrue(Files.readString(second).contains("after-rollover-fixture"));
        } finally {
            context.stop();
        }
    }

    @Test
    @ResourceLock("java.lang.System.properties")
    void liveTailCrossesHoursAndDailyZipIncludesBothFormats(@TempDir Path work) throws Exception {
        String previous = System.getProperty("user.dir");
        try {
            System.setProperty("user.dir", work.toString());
            String date = "2026-12-12";
            Path day = work.resolve("logs").resolve(date);
            var paths = java.util.List.of("all.log", "10/all.0.log", "11/all.0.log");
            var lines = java.util.List.of("legacy-line", "previous-hour", "current-hour");
            for (int i = 0; i < paths.size(); i++) {
                Path file = day.resolve(paths.get(i));
                Files.createDirectories(file.getParent());
                Files.writeString(file, lines.get(i) + "\n");
                Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-12-12T00:00:00Z").plusSeconds(i)));
            }
            var tail = new RuntimeLogService().tail(20);
            assertTrue(tail.available());
            assertEquals(lines, tail.lines());

            var response = new DataBackupController().downloadLog(date);
            assertEquals(200, response.getStatusCode().value());
            assertNotNull(response.getBody());
            var output = new ByteArrayOutputStream();
            response.getBody().writeTo(output);
            var entries = new ArrayList<String>();
            try (var input = new ZipInputStream(new ByteArrayInputStream(output.toByteArray()))) {
                for (var entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
                    entries.add(entry.getName());
                    assertEquals(lines.get(paths.indexOf(entry.getName())) + "\n",
                            new String(input.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            assertEquals(paths.stream().sorted().toList(), entries.stream().sorted().toList());
            assertFalse(Files.exists(day.resolveSibling(date + ".zip")));
        } finally {
            System.setProperty("user.dir", previous);
        }
    }
}
