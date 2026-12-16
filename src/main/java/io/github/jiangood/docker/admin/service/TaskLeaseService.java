package io.github.jiangood.docker.admin.service;

import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import io.github.jiangood.docker.admin.dao.TaskLeaseRepository;
import io.github.jiangood.docker.admin.entity.TaskLease;
import io.github.jiangood.openadmin.modules.task.registry.TaskLogRegistry;
import io.github.jiangood.openadmin.modules.task.service.SysTaskLogService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.lang.management.ManagementFactory;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 长任务租约与心跳。
 * <p>
 * 任务开始时落一条 RUNNING 租约，后台线程每 15 秒刷新 heartbeatAt；任务结束时写入终态。
 * 平台重启后由 {@link #recoverAfterRestart()} 把遗留 RUNNING 租约标记为失败，
 * 同时调用框架任务记录收尾，避免页面一直显示运行中。
 */
@Slf4j
@Service
public class TaskLeaseService {

    private static final long HEARTBEAT_SECONDS = 15;

    /** 心跳超过该时间且不在本实例活跃集合中，判定为失联租约。 */
    private static final long STALE_MILLIS = 3 * 60 * 1000L;

    private static final int MAX_ERROR_LENGTH = 1000;

    private final String owner = ManagementFactory.getRuntimeMXBean().getName() + "-" + RandomUtil.randomString(6);

    @Resource
    private TaskLeaseRepository repository;

    @Resource
    private SysTaskLogService taskLogService;

    @Resource
    private TaskLogRegistry taskLogRegistry;

    /** 当前实例持有的任务 logId 集合，心跳只续期这些租约。 */
    private final Set<String> activeLogIds = ConcurrentHashMap.newKeySet();

    private ScheduledExecutorService scheduler;

    @PostConstruct
    void init() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "task-lease-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::tick, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    public void begin(String logId, String type) {
        if (StrUtil.isBlank(logId)) {
            return;
        }
        activeLogIds.add(logId);
        try {
            TaskLease lease = repository.findByLogId(logId).orElse(null);
            if (lease == null) {
                lease = new TaskLease();
                lease.setLogId(logId);
            }
            lease.setType(type);
            lease.setStatus(TaskLease.STATUS_RUNNING);
            lease.setOwner(owner);
            lease.setError(null);
            lease.setEndTime(null);
            lease.setHeartbeatAt(LocalDateTime.now());
            repository.save(lease);
        } catch (Exception e) {
            log.warn("登记任务租约失败: logId={} {}", logId, e.getMessage());
        }
    }

    public void finish(String logId, boolean success, String error) {
        if (StrUtil.isBlank(logId)) {
            return;
        }
        activeLogIds.remove(logId);
        try {
            TaskLease lease = repository.findByLogId(logId).orElse(null);
            if (lease == null) {
                return;
            }
            if (!TaskLease.STATUS_RUNNING.equals(lease.getStatus())) {
                return;
            }
            lease.setStatus(success ? TaskLease.STATUS_SUCCESS : TaskLease.STATUS_FAILED);
            lease.setEndTime(LocalDateTime.now());
            lease.setError(success ? null : StrUtil.sub(StrUtil.blankToDefault(error, "任务失败"), 0, MAX_ERROR_LENGTH));
            repository.save(lease);
        } catch (Exception e) {
            log.warn("更新任务租约失败: logId={} {}", logId, e.getMessage());
        }
    }

    /**
     * 平台重启清扫：进程重启后本实例不可能还有运行中的任务，遗留 RUNNING 租约统一按失败处理。
     */
    public int recoverAfterRestart() {
        List<TaskLease> running = repository.findByStatus(TaskLease.STATUS_RUNNING);
        if (running.isEmpty()) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        for (TaskLease lease : running) {
            lease.setStatus(TaskLease.STATUS_EXPIRED);
            lease.setEndTime(now);
            lease.setError("平台重启，任务中断");
        }
        repository.saveAll(running);
        for (TaskLease lease : running) {
            try {
                taskLogRegistry.finish(lease.getLogId());
            } catch (Exception ignored) {
                // 内存登记可能已不存在
            }
            try {
                taskLogService.finish(lease.getLogId(), false, "平台重启，任务中断");
            } catch (Exception e) {
                log.debug("清扫任务记录失败: logId={} {}", lease.getLogId(), e.getMessage());
            }
        }
        return running.size();
    }

    private void tick() {
        try {
            LocalDateTime now = LocalDateTime.now();
            for (String logId : activeLogIds) {
                try {
                    TaskLease lease = repository.findByLogId(logId).orElse(null);
                    if (lease != null && TaskLease.STATUS_RUNNING.equals(lease.getStatus())) {
                        lease.setHeartbeatAt(now);
                        repository.save(lease);
                    }
                } catch (Exception e) {
                    log.debug("续期任务心跳失败: logId={} {}", logId, e.getMessage());
                }
            }
            sweepStale(now);
        } catch (Exception e) {
            log.debug("任务租约心跳执行失败: {}", e.getMessage());
        }
    }

    /**
     * 清扫心跳超时且不属于本实例活跃任务的租约（例如上一次异常退出或跨实例残留）。
     */
    private void sweepStale(LocalDateTime now) {
        LocalDateTime deadline = now.minusNanos(STALE_MILLIS * 1_000_000L);
        List<TaskLease> running = repository.findByStatus(TaskLease.STATUS_RUNNING);
        for (TaskLease lease : running) {
            if (activeLogIds.contains(lease.getLogId())) {
                continue;
            }
            LocalDateTime heartbeat = lease.getHeartbeatAt();
            if (heartbeat != null && heartbeat.isBefore(deadline)) {
                lease.setStatus(TaskLease.STATUS_EXPIRED);
                lease.setEndTime(now);
                lease.setError("任务心跳超时，判定失联");
                repository.save(lease);
                try {
                    taskLogRegistry.finish(lease.getLogId());
                } catch (Exception ignored) {
                    // ignore
                }
                try {
                    taskLogService.finish(lease.getLogId(), false, "任务心跳超时，判定失联");
                } catch (Exception e) {
                    log.debug("写入失联任务终态失败: logId={} {}", lease.getLogId(), e.getMessage());
                }
            }
        }
    }
}
