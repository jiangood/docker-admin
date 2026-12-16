package io.github.jiangood.docker.admin.service;

import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import io.github.jiangood.openadmin.modules.task.registry.TaskLogRegistry;
import io.github.jiangood.openadmin.modules.task.service.SysTaskExecutor;
import io.github.jiangood.openadmin.modules.task.service.SysTaskLogService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 统一长任务提交入口：把长任务交给框架 {@link SysTaskExecutor} 的有界线程池执行，
 * 由其负责 t_task_log 持久化、TaskLogRegistry 登记、日志文件绑定与异常收尾；
 * 本类额外维护 {@link TaskLeaseService} 的数据库租约心跳。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskRunner {

    private final SysTaskExecutor sysTaskExecutor;
    private final SysTaskLogService taskLogService;
    private final TaskLogRegistry taskLogRegistry;
    private final TaskLeaseService taskLeaseService;

    /**
     * 提交一个长任务并立即返回 logId。任务在框架的有界线程池中异步执行。
     *
     * @param logId 期望的任务标识；为空时按 {@code type-随机串} 生成
     */
    public String submit(String logId, String type, String title, String permission, SysTaskExecutor.TaskWork work) {
        String id = StrUtil.isBlank(logId) ? type + "-" + RandomUtil.randomString(16) : logId;
        taskLeaseService.begin(id, type);
        try {
            sysTaskExecutor.submit(id, type, title, permission, () -> {
                boolean success = false;
                String error = null;
                try {
                    work.run();
                    success = true;
                } catch (Exception e) {
                    error = StrUtil.blankToDefault(e.getMessage(), e.getClass().getSimpleName());
                    throw e;
                } finally {
                    taskLeaseService.finish(id, success, error);
                }
            });
            return id;
        } catch (RuntimeException e) {
            // 例如线程池队列已满 / 任务记录已存在：把租约与框架任务登记都收尾到失败状态
            taskLeaseService.finish(id, false, e.getMessage());
            try {
                taskLogRegistry.finish(id);
            } catch (Exception ignored) {
                // ignore
            }
            try {
                taskLogService.finish(id, false, e.getMessage());
            } catch (Exception ignored) {
                // ignore
            }
            throw e;
        }
    }
}
