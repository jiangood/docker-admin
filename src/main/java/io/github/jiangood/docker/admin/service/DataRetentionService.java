package io.github.jiangood.docker.admin.service;

import cn.hutool.core.util.StrUtil;
import io.github.jiangood.docker.admin.config.DockerSettings;
import io.github.jiangood.openadmin.modules.task.registry.TaskLogRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 平台数据目录的存储治理：按保留天数 / 总容量上限自动清理任务日志与镜像归档，
 * 并在数据盘使用率达到阈值时写入告警日志。
 * <p>
 * 清理在后台守护线程中按小时执行，不影响在线请求；运行中的任务日志与正在
 * 下载的镜像归档由各自的服务判断并跳过。
 */
@Slf4j
@Component
public class DataRetentionService {

    private static final long RUN_INTERVAL_SECONDS = 60 * 60;

    @Resource
    private DockerSettings dockerSettings;

    @Resource
    private TaskLogRegistry taskLogRegistry;

    @Resource
    private ImageDownloadService imageDownloadService;

    @Value("${logging.file.path:}")
    private String logPath;

    private ScheduledExecutorService scheduler;

    @PostConstruct
    void init() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "data-retention-cleaner");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::runCycle, 60, RUN_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /**
     * 执行一轮清理与水位检查；各步骤互相隔离，单步失败不影响其他步骤。
     */
    void runCycle() {
        try {
            int removedLogs = cleanTaskLogs();
            if (removedLogs > 0) {
                log.info("存储治理：清理过期/超量任务日志 {} 个", removedLogs);
            }
        } catch (Exception e) {
            log.warn("清理任务日志失败: {}", e.getMessage());
        }
        try {
            int removedArchives = imageDownloadService.autoCleanExpired(dockerSettings.imageArchiveRetentionDays());
            long maxBytes = dockerSettings.imageArchiveMaxGb() * 1024L * 1024L * 1024L;
            removedArchives += imageDownloadService.enforceArchiveQuota(maxBytes);
            if (removedArchives > 0) {
                log.info("存储治理：清理过期/超量镜像归档 {} 个", removedArchives);
            }
        } catch (Exception e) {
            log.warn("清理镜像归档失败: {}", e.getMessage());
        }
        checkDiskWatermark();
    }

    private int cleanTaskLogs() throws IOException {
        File taskDir = taskLogDir();
        if (!taskDir.isDirectory()) {
            return 0;
        }
        File[] files = taskDir.listFiles(f -> f.isFile()
                && !Files.isSymbolicLink(f.toPath())
                && f.getName().endsWith(".log"));
        if (files == null || files.length == 0) {
            return 0;
        }
        long deadline = System.currentTimeMillis() - dockerSettings.taskLogRetentionDays() * 24L * 60 * 60 * 1000;
        List<File> candidates = new ArrayList<>();
        for (File file : files) {
            candidates.add(file);
        }
        candidates.sort(Comparator.comparingLong(File::lastModified));

        int removed = 0;
        long totalBytes = 0L;
        List<File> remaining = new ArrayList<>();
        for (File file : candidates) {
            String logId = file.getName().substring(0, file.getName().length() - 4);
            boolean running = taskLogRegistry.isRunning(logId);
            if (!running && file.lastModified() < deadline) {
                if (file.delete()) {
                    removed++;
                    continue;
                }
            }
            remaining.add(file);
            totalBytes += file.length();
        }

        long maxBytes = dockerSettings.taskLogMaxMb() * 1024L * 1024L;
        for (File file : remaining) {
            if (totalBytes <= maxBytes) {
                break;
            }
            String logId = file.getName().substring(0, file.getName().length() - 4);
            if (taskLogRegistry.isRunning(logId)) {
                continue;
            }
            long length = file.length();
            if (file.delete()) {
                totalBytes -= length;
                removed++;
            }
        }
        return removed;
    }

    private void checkDiskWatermark() {
        try {
            Path dataDir = dataDirPath();
            if (!Files.exists(dataDir)) {
                return;
            }
            FileStore store = Files.getFileStore(dataDir);
            long total = store.getTotalSpace();
            long usable = store.getUsableSpace();
            if (total <= 0) {
                return;
            }
            long used = total - usable;
            long percent = Math.round(used * 100.0 / total);
            int threshold = dockerSettings.diskWatermarkPercent();
            if (percent >= threshold) {
                log.warn("磁盘水位告警：数据目录 {} 所在分区已使用 {}%（阈值 {}%），剩余 {}",
                        dataDir, percent, threshold, formatSize(usable));
            }
        } catch (Exception e) {
            log.debug("检查磁盘水位失败: {}", e.getMessage());
        }
    }

    private File taskLogDir() {
        if (StrUtil.isBlank(logPath)) {
            return new File("/data/logs/task");
        }
        return new File(logPath, "task");
    }

    private Path dataDirPath() {
        if (StrUtil.isBlank(logPath)) {
            return Path.of("/data");
        }
        File logDir = new File(logPath).getAbsoluteFile();
        File parent = logDir.getParentFile();
        return (parent == null ? logDir : parent).toPath();
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format("%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return String.format("%.1f KB", bytes / 1024.0);
    }
}
