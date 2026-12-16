package io.github.jiangood.docker.admin.service;

import io.github.jiangood.docker.admin.dao.BuildLogRepository;
import io.github.jiangood.docker.admin.dao.DeployLogRepository;
import io.github.jiangood.docker.admin.entity.BuildLog;
import io.github.jiangood.docker.admin.entity.DeployLog;
import io.github.jiangood.openadmin.framework.data.specification.Spec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 平台重启后，进程内正在执行的构建 / 部署任务已经消失：把遗留的「处理中」记录
 * （success 为空）补成失败终态，避免页面永远显示构建中 / 部署中。
 * <p>
 * 与任务中心 t_task_log 的启动清扫互补：那边负责通用任务记录，这里负责业务历史表。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Order(5)
public class WorkloadTaskStartupSweeper implements ApplicationRunner {

    private final BuildLogRepository buildLogRepository;
    private final DeployLogRepository deployLogRepository;
    private final TaskLeaseService taskLeaseService;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        LocalDateTime now = LocalDateTime.now();
        try {
            int expiredLeases = taskLeaseService.recoverAfterRestart();
            if (expiredLeases > 0) {
                log.info("清扫平台重启遗留的任务租约 {} 条", expiredLeases);
            }
            Spec<BuildLog> buildQuery = Spec.of();
            buildQuery.isNull(BuildLog.Fields.success);
            List<BuildLog> builds = buildLogRepository.findAll(buildQuery);
            for (BuildLog item : builds) {
                item.setSuccess(false);
                item.setCompleteTime(now);
                if (item.getCreateTime() != null) {
                    item.setTimeSpend(Duration.between(item.getCreateTime(), now).toMillis());
                }
            }
            if (!builds.isEmpty()) {
                buildLogRepository.saveAll(builds);
            }

            Spec<DeployLog> deployQuery = Spec.of();
            deployQuery.isNull(DeployLog.Fields.success);
            List<DeployLog> deploys = deployLogRepository.findAll(deployQuery);
            for (DeployLog item : deploys) {
                item.setSuccess(false);
                item.setCompleteTime(now);
            }
            if (!deploys.isEmpty()) {
                deployLogRepository.saveAll(deploys);
            }

            if (!builds.isEmpty() || !deploys.isEmpty()) {
                log.info("清扫平台重启遗留的处理中任务：构建 {} 条，部署 {} 条", builds.size(), deploys.size());
            }
        } catch (Exception e) {
            // 清扫失败不能阻止平台启动，遗留记录留待下次启动再次处理
            log.warn("清扫遗留构建/部署记录失败: {}", e.getMessage());
        }
    }
}
