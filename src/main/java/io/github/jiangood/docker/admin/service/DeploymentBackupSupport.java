package io.github.jiangood.docker.admin.service;

import cn.hutool.core.util.StrUtil;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Container;
import io.github.jiangood.docker.admin.config.DockerSettings;
import io.github.jiangood.docker.sdk.engine.DockerClientManager;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * 应用部署时的容器备份 / 回滚支持：
 * 先停止旧容器并改名为备份（释放名称与端口），新容器启动成功后再删除；
 * 新容器失败时删除新容器并把旧容器改名、恢复运行。
 * <p>
 * 从 AppService 抽离，避免部署主流程继续膨胀，也便于单独测试。
 */
@Component
@RequiredArgsConstructor
public class DeploymentBackupSupport {

    private static final Duration START_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration REMOVE_TIMEOUT = Duration.ofSeconds(60);

    private final DockerClientManager dockerManager;
    private final DockerSettings dockerSettings;

    /**
     * 旧容器备份信息。列表由调用方持有，备份过程中逐步填充，失败时据此回滚。
     */
    public static final class Backup {
        final String id;
        final String originalName;
        final boolean wasRunning;
        String backupName;
        boolean renamed;

        Backup(String id, String originalName, boolean wasRunning) {
            this.id = id;
            this.originalName = originalName;
            this.wasRunning = wasRunning;
        }
    }

    static String buildBackupContainerName(String originalName, String appId) {
        String base = StrUtil.blankToDefault(originalName, "app");
        if (base.length() > 120) {
            base = base.substring(0, 120);
        }
        String appPart = StrUtil.subPre(StrUtil.nullToEmpty(appId), 8);
        String random = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return base + "-bak-" + appPart + "-" + random;
    }

    /**
     * 记录旧容器并停止、改名为备份。异常向上抛，调用方用同一个 backups 列表执行回滚。
     */
    public void backup(DockerClient client, List<Container> containers, String appId,
                       List<Backup> backups, Logger fileLog) {
        for (Container container : containers) {
            String originalName = firstName(container.getNames());
            if (StrUtil.isBlank(originalName)) {
                originalName = "container-" + StrUtil.subPre(container.getId(), 12);
            }
            backups.add(new Backup(container.getId(), originalName,
                    "running".equals(container.getState())));
        }
        for (Backup backup : backups) {
            fileLog.info("旧容器 {} 当前状态 {}", backup.originalName, backup.wasRunning ? "running" : "stopped");
            if (backup.wasRunning) {
                fileLog.info("停止旧容器 {}", backup.originalName);
                int stopGraceSeconds = dockerSettings.graceSeconds();
                dockerManager.callWithTimeout(dockerSettings.budget(), "停止容器 " + backup.id, () -> {
                    client.stopContainerCmd(backup.id).withTimeout(stopGraceSeconds).exec();
                    return null;
                });
            }
            String backupName = buildBackupContainerName(backup.originalName, appId);
            fileLog.info("暂存旧容器 {} -> {}", backup.originalName, backupName);
            dockerManager.callWithTimeout(REMOVE_TIMEOUT, "重命名旧容器 " + backup.id, () -> {
                client.renameContainerCmd(backup.id).withName(backupName).exec();
                return null;
            });
            backup.backupName = backupName;
            backup.renamed = true;
        }
    }

    /**
     * 部署成功后删除旧容器备份。尽力而为：失败只记录告警（旧容器已停止运行，不会争抢端口）。
     */
    public void removeBackups(DockerClient client, List<Backup> backups, Logger fileLog) {
        for (Backup backup : backups) {
            try {
                dockerManager.callWithTimeout(REMOVE_TIMEOUT, "清理旧容器 " + backup.originalName, () -> {
                    client.removeContainerCmd(backup.id).withForce(true).exec();
                    return null;
                });
                fileLog.info("已清理旧容器 {}", backup.originalName);
            } catch (Exception e) {
                fileLog.warn("清理旧容器 {} 失败（已保留为 {}）：{}",
                        backup.originalName, backup.backupName, e.getMessage());
            }
        }
    }

    /**
     * 部署失败回滚：把已改名的旧容器改回原名，并把原本在运行的容器重新启动。
     */
    public void restore(DockerClient client, List<Backup> backups, Logger fileLog) {
        for (Backup backup : backups) {
            try {
                if (backup.renamed) {
                    dockerManager.callWithTimeout(REMOVE_TIMEOUT, "恢复旧容器名称 " + backup.originalName, () -> {
                        client.renameContainerCmd(backup.id).withName(backup.originalName).exec();
                        return null;
                    });
                    backup.renamed = false;
                    fileLog.info("已恢复旧容器名称 {}", backup.originalName);
                }
                if (backup.wasRunning) {
                    InspectContainerResponse inspect = client.inspectContainerCmd(backup.id).exec();
                    boolean running = inspect.getState() != null && Boolean.TRUE.equals(inspect.getState().getRunning());
                    if (!running) {
                        try {
                            dockerManager.callWithTimeout(START_TIMEOUT, "恢复旧容器运行 " + backup.originalName, () -> {
                                client.startContainerCmd(backup.id).exec();
                                return null;
                            });
                            fileLog.info("已重新启动旧容器 {}", backup.originalName);
                        } catch (Exception e) {
                            fileLog.error("旧容器 {} 已改名但重新启动失败，请手工处理：{}",
                                    backup.originalName, e.getMessage());
                        }
                    }
                }
            } catch (Exception e) {
                fileLog.error("恢复旧容器 {} 失败，旧容器 id={}，当前备份名={}：{}",
                        backup.originalName, backup.id, backup.backupName, e.getMessage());
            }
        }
    }

    /**
     * 强制删除容器，失败只记录日志（用于清理失败的新容器或原主机旧容器）。
     */
    public void removeQuietly(DockerClient client, String containerId, String action, Logger fileLog) {
        try {
            dockerManager.callWithTimeout(REMOVE_TIMEOUT, action + " " + containerId, () -> {
                client.removeContainerCmd(containerId).withForce(true).exec();
                return null;
            });
            fileLog.info("已清理{} {}", action, containerId);
        } catch (Exception e) {
            fileLog.error("清理{} {} 失败：{}", action, containerId, e.getMessage());
        }
    }

    private static String firstName(String[] names) {
        if (names == null || names.length == 0) {
            return null;
        }
        String name = names[0];
        return name != null && name.startsWith("/") ? name.substring(1) : name;
    }
}
