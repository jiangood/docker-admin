package io.github.jiangood.docker.admin.service;

import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import io.github.jiangood.openadmin.modules.logviewer.util.TaskLog;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;

import java.util.regex.Pattern;

/**
 * 统一长任务提交入口：有界线程池执行、租约心跳、运行登记、日志文件绑定与异常收尾。
 */
@Slf4j
@Service
public class TaskRunner {

    private static final Pattern LOG_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    @FunctionalInterface
    public interface TaskWork {
        void run() throws Exception;
    }

    private final TaskLeaseService taskLeaseService;

    private final TaskLogRegistry taskLogRegistry;

    private final ThreadPoolTaskExecutor executor;

    public TaskRunner(TaskLeaseService taskLeaseService, TaskLogRegistry taskLogRegistry) {
        Assert.notNull(taskLeaseService, "taskLeaseService 不能为空");
        Assert.notNull(taskLogRegistry, "taskLogRegistry 不能为空");
        this.taskLeaseService = taskLeaseService;
        this.taskLogRegistry = taskLogRegistry;

        ThreadPoolTaskExecutor tp = new ThreadPoolTaskExecutor();
        tp.setCorePoolSize(4);
        tp.setMaxPoolSize(16);
        tp.setQueueCapacity(200);
        tp.setThreadNamePrefix("docker-task-");
        tp.setWaitForTasksToCompleteOnShutdown(true);
        tp.setAwaitTerminationSeconds(30);
        tp.initialize();
        this.executor = tp;
    }

    /**
     * 提交一个长任务并立即返回 logId。
     *
     * @param logId 期望的任务标识；为空时按 {@code type-随机串} 生成
     */
    public String submit(String logId, String type, TaskWork work) {
        Assert.hasText(type, "任务类型不能为空");
        Assert.notNull(work, "任务体不能为空");

        String id = StrUtil.isBlank(logId)
                ? type + "-" + RandomUtil.randomString(16)
                : logId.trim();
        Assert.isTrue(LOG_ID_PATTERN.matcher(id).matches(),
                "logId 不合法（仅允许字母、数字、-、_，长度 1-64）: " + logId);

        taskLeaseService.begin(id, type);
        taskLogRegistry.start(id);
        try {
            executor.execute(() -> execute(id, work));
            return id;
        } catch (RuntimeException e) {
            taskLeaseService.finish(id, false, e.getMessage());
            taskLogRegistry.finish(id);
            throw e;
        }
    }

    private void execute(String logId, TaskWork work) {
        taskLogRegistry.start(logId);
        TaskLog.bind(taskLogKey(logId));
        boolean success = false;
        String error = null;
        try {
            work.run();
            success = true;
        } catch (Exception e) {
            error = e.getMessage();
            TaskLog.error("任务失败: {}", error, e);
        } catch (Throwable t) {
            error = t.getMessage();
            try {
                TaskLog.error("任务失败: {}", error, t);
            } catch (Throwable ignore) {
                log.error("任务失败且写日志异常: logId={}", logId, t);
            }
        } finally {
            try {
                taskLeaseService.finish(logId, success, error);
            } catch (Exception e) {
                log.warn("更新任务租约失败: logId={} {}", logId, e.getMessage());
            }
            TaskLog.unbind();
            taskLogRegistry.finish(logId);
        }
    }

    public static String taskLogKey(String logId) {
        return "task/" + logId;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
    }
}
