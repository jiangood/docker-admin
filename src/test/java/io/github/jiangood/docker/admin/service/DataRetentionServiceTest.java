package io.github.jiangood.docker.admin.service;

import io.github.jiangood.docker.admin.config.DockerSettings;
import io.github.jiangood.openadmin.modules.task.registry.TaskLogRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

class DataRetentionServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void removesExpiredTaskLogsButKeepsRunningOnes() throws Exception {
        Path taskDir = tempDir.resolve("logs").resolve("task");
        Files.createDirectories(taskDir);
        Path old = taskDir.resolve("old-build.log");
        Path oldRunning = taskDir.resolve("old-running.log");
        Path fresh = taskDir.resolve("fresh.log");
        Files.writeString(old, "old");
        Files.writeString(oldRunning, "running");
        Files.writeString(fresh, "fresh");
        Instant tenDaysAgo = Instant.now().minusSeconds(10L * 24 * 3600);
        Files.setLastModifiedTime(old, FileTime.from(tenDaysAgo));
        Files.setLastModifiedTime(oldRunning, FileTime.from(tenDaysAgo));

        DockerSettings settings = Mockito.mock(DockerSettings.class);
        when(settings.taskLogRetentionDays()).thenReturn(7);
        when(settings.taskLogMaxMb()).thenReturn(100);
        when(settings.imageArchiveRetentionDays()).thenReturn(30);
        when(settings.imageArchiveMaxGb()).thenReturn(50);
        when(settings.diskWatermarkPercent()).thenReturn(99);

        TaskLogRegistry registry = Mockito.mock(TaskLogRegistry.class);
        when(registry.isRunning("old-build")).thenReturn(false);
        when(registry.isRunning("old-running")).thenReturn(true);
        when(registry.isRunning("fresh")).thenReturn(false);

        ImageDownloadService imageDownloadService = Mockito.mock(ImageDownloadService.class);
        when(imageDownloadService.autoCleanExpired(anyInt())).thenReturn(0);
        when(imageDownloadService.enforceArchiveQuota(anyLong())).thenReturn(0);

        DataRetentionService service = new DataRetentionService();
        ReflectionTestUtils.setField(service, "dockerSettings", settings);
        ReflectionTestUtils.setField(service, "taskLogRegistry", registry);
        ReflectionTestUtils.setField(service, "imageDownloadService", imageDownloadService);
        ReflectionTestUtils.setField(service, "logPath", taskDir.getParent().toString());

        service.runCycle();

        assertFalse(Files.exists(old));
        assertTrue(Files.exists(oldRunning));
        assertTrue(Files.exists(fresh));
    }
}
