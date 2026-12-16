package io.github.jiangood.docker.admin.config;

import io.github.jiangood.docker.admin.dao.HostRepository;
import io.github.jiangood.docker.admin.dao.RegistryRepository;
import io.github.jiangood.docker.admin.entity.Host;
import io.github.jiangood.docker.admin.entity.Registry;
import io.github.jiangood.docker.admin.util.AgentImageUtils;
import io.github.jiangood.openadmin.framework.config.dynamic.ConfigGroup;
import io.github.jiangood.openadmin.framework.config.dynamic.Configs;
import io.github.jiangood.openadmin.framework.spi.ConfigProvider;
import io.github.jiangood.openadmin.util.dto.Option;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 「系统管理 - 系统参数」里的容器相关分组：默认资源、容器运行、主机辅助容器、容器日志。
 * <p>
 * 框架的 {@code ConfigRegistry} 会注入所有 {@link ConfigProvider} Bean，
 * 所以加 {@code @Component} 就会自动出现在系统参数页，无需前端改动。
 * <p>
 * 注意：这里只做声明，不能注入 {@code SysConfigService}（它会反向依赖 ConfigRegistry，
 * 构成构造器循环依赖）；读取逻辑在 {@link DockerSettings}。
 * <p>
 * 默认注册中心 / 默认构建主机原来是项目自己的「设置 - 全局设置」页面，现在用
 * {@link Configs#select(String, String, java.util.function.Supplier)} 动态列出业务表里的选项：
 * 声明阶段不查库，每次打开参数页 / 保存时才求值，所以注入 Repository 是安全的。
 */
@Component
@RequiredArgsConstructor
public class DockerConfigProvider implements ConfigProvider {

    private final RegistryRepository registryRepository;
    private final HostRepository hostRepository;

    @Override
    public List<ConfigGroup> define() {
        return List.of(
                Configs.group("docker-defaults", "默认资源", 45)
                        .description("未显式指定时使用的平台默认注册中心与构建主机")
                        .add(Configs.select(DockerConfigKeys.DEFAULT_REGISTRY_ID, "默认镜像注册中心",
                                        () -> registryRepository.findAll(Sort.by(Sort.Direction.ASC, Registry.Fields.url))
                                                .stream()
                                                .map(r -> new Option(r.getId(), r.getFullUrl()))
                                                .toList())
                                .allowEmpty()
                                .hint("未指定注册中心的镜像操作使用此默认值。选项来自「设置 - 注册中心」，"
                                        + "新增后重新进入本页即可看到；留空表示不设置默认注册中心"))
                        .add(Configs.select(DockerConfigKeys.DEFAULT_BUILD_HOST_ID, "默认构建主机",
                                        () -> hostRepository.findAll(Sort.by(Sort.Direction.ASC, Host.Fields.name))
                                                .stream()
                                                .map(h -> new Option(h.getId(), h.getName()))
                                                .toList())
                                .allowEmpty()
                                .hint("未指定构建主机时使用此主机。选项来自主机列表；"
                                        + "留空表示不设置默认构建主机")),
                Configs.group("docker", "容器运行", 50)
                        .description("容器运行与平台交互的全局默认值，对所有主机上的应用容器生效")
                        .add(Configs.integer(DockerConfigKeys.STOP_TIMEOUT_SECONDS, "停止容器宽限期（秒）")
                                .defaultValue(DockerConfigKeys.DEFAULT_STOP_TIMEOUT_SECONDS)
                                .min(DockerConfigKeys.MIN_STOP_TIMEOUT_SECONDS)
                                .max(DockerConfigKeys.MAX_STOP_TIMEOUT_SECONDS)
                                .hint("部署、停止、重启时先发送 SIGTERM，等待该秒数后仍未退出才 SIGKILL，"
                                        + "等价 docker compose 的 stop_grace_period。"
                                        + "只作用于平台发起的停止；在宿主机上手工执行 docker stop 仍按容器自身配置"
                                        + "（Docker 默认 10 秒）。")),
                Configs.group("docker-agent", "主机辅助容器", 55)
                        .description("主机文件管理 / Docker CLI 使用的辅助容器（docker-admin-agent）")
                        .add(Configs.string(DockerConfigKeys.AGENT_REPOSITORY, "Agent 镜像地址")
                                .defaultValue("")
                                .hint("只填镜像仓库地址，不要带 tag 或 digest，例如 "
                                        + AgentImageUtils.DEFAULT_REPOSITORY
                                        + "；tag 在每台主机部署时选择。留空使用 application.yml 的默认地址。")),
                Configs.group("docker-cli", "主机终端", 57)
                        .description("「工具 - 主机 Agent」终端的会话保持策略；shell 在辅助容器内运行")
                        .add(Configs.integer(DockerConfigKeys.CLI_SESSION_IDLE_MINUTES,
                                        "断开后保留（无输出，分钟）")
                                .defaultValue(DockerConfigKeys.DEFAULT_CLI_SESSION_IDLE_MINUTES)
                                .min(DockerConfigKeys.MIN_CLI_SESSION_IDLE_MINUTES)
                                .max(DockerConfigKeys.MAX_CLI_SESSION_IDLE_MINUTES)
                                .hint("浏览器断开后，终端会话保留多久。计时基准是最后一次输出或输入，"
                                        + "所以 docker pull 这类持续刷进度的长任务会一直保活；"
                                        + "命令彻底安静下来后才开始计时。"))
                        .add(Configs.integer(DockerConfigKeys.CLI_SESSION_MAX_DETACHED_HOURS,
                                        "断开最长保留（小时）")
                                .defaultValue(DockerConfigKeys.DEFAULT_CLI_SESSION_MAX_DETACHED_HOURS)
                                .min(DockerConfigKeys.MIN_CLI_SESSION_MAX_DETACHED_HOURS)
                                .max(DockerConfigKeys.MAX_CLI_SESSION_MAX_DETACHED_HOURS)
                                .hint("不管有没有输出，浏览器断开超过这个时间就强制回收会话，"
                                        + "避免 tail -f 之类的会话无限占用。")),
                Configs.group("docker-logs", "容器日志", 60)
                        .description("容器日志时间段查询、下载与回看窗口的全局限制")
                        .add(Configs.integer(DockerConfigKeys.LOG_RANGE_TAIL, "最大行数")
                                .defaultValue(DockerConfigKeys.DEFAULT_LOG_RANGE_TAIL)
                                .min(1)
                                .max(DockerConfigKeys.MAX_LOG_RANGE_TAIL)
                                .hint("按时间段查询和下载时最多返回的行数。"))
                        .add(Configs.integer(DockerConfigKeys.LOG_DOWNLOAD_DAYS, "下载最多天数")
                                .defaultValue(DockerConfigKeys.DEFAULT_LOG_DOWNLOAD_DAYS)
                                .min(1)
                                .max(DockerConfigKeys.MAX_LOG_DOWNLOAD_DAYS)
                                .hint("日志下载最多回溯的天数；未选择时间范围时下载最近 N 天。")),
                Configs.group("docker-retention", "存储治理", 65)
                        .description("任务日志、镜像归档的自动清理策略与磁盘水位阈值")
                        .add(Configs.integer(DockerConfigKeys.TASK_LOG_RETENTION_DAYS, "任务日志保留天数")
                                .defaultValue(DockerConfigKeys.DEFAULT_TASK_LOG_RETENTION_DAYS)
                                .min(DockerConfigKeys.MIN_TASK_LOG_RETENTION_DAYS)
                                .max(DockerConfigKeys.MAX_TASK_LOG_RETENTION_DAYS)
                                .hint("超过该天数且当前未在运行的任务日志会被自动删除。"))
                        .add(Configs.integer(DockerConfigKeys.TASK_LOG_MAX_MB, "任务日志总量上限（MB）")
                                .defaultValue(DockerConfigKeys.DEFAULT_TASK_LOG_MAX_MB)
                                .min(DockerConfigKeys.MIN_TASK_LOG_MAX_MB)
                                .max(DockerConfigKeys.MAX_TASK_LOG_MAX_MB)
                                .hint("任务日志目录总大小超过该值时，从最旧的非运行任务日志开始清理。"))
                        .add(Configs.integer(DockerConfigKeys.IMAGE_ARCHIVE_RETENTION_DAYS, "镜像归档保留天数")
                                .defaultValue(DockerConfigKeys.DEFAULT_IMAGE_ARCHIVE_RETENTION_DAYS)
                                .min(DockerConfigKeys.MIN_IMAGE_ARCHIVE_RETENTION_DAYS)
                                .max(DockerConfigKeys.MAX_IMAGE_ARCHIVE_RETENTION_DAYS)
                                .hint("镜像下载页的 tar 归档超过该天数后自动清理并标记为已清理。"))
                        .add(Configs.integer(DockerConfigKeys.IMAGE_ARCHIVE_MAX_GB, "镜像归档总量上限（GB）")
                                .defaultValue(DockerConfigKeys.DEFAULT_IMAGE_ARCHIVE_MAX_GB)
                                .min(DockerConfigKeys.MIN_IMAGE_ARCHIVE_MAX_GB)
                                .max(DockerConfigKeys.MAX_IMAGE_ARCHIVE_MAX_GB)
                                .hint("镜像归档占用超过该容量时，从最旧的记录开始清理。"))
                        .add(Configs.integer(DockerConfigKeys.DISK_WATERMARK_PERCENT, "磁盘水位告警（%）")
                                .defaultValue(DockerConfigKeys.DEFAULT_DISK_WATERMARK_PERCENT)
                                .min(DockerConfigKeys.MIN_DISK_WATERMARK_PERCENT)
                                .max(DockerConfigKeys.MAX_DISK_WATERMARK_PERCENT)
                                .hint("平台数据目录所在磁盘使用率达到该百分比时写入告警日志。")));
    }
}
