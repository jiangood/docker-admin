# 系统架构与模块边界

本文记录 docker-admin 的模块边界、关键基础设施和后续演进方向，便于在修改代码时保持职责清晰。

## 模块边界

| 边界 | 主要代码位置 | 职责 | 对外依赖 |
|---|---|---|---|
| 应用编排 | `admin/service/AppService.*`、`DeploymentBackupSupport`、`AppConfigVersion`、`AppController` | 应用配置、部署编排、滚动/回滚、配置版本快照、健康检查 | 通过 `DockerClientManager` 操作容器，通过 `TaskRunner` 执行部署任务 |
| 容器执行 | `admin/service/ContainerService.*`、`ContainerController`、`websocket/Container*` | 容器列表 / inspect / stats / 日志 / 终端 / 文件 / 启停删 | 只依赖主机连接与容器 ID，不感知应用编排状态 |
| 构建流水线 | `admin/service/ProjectService.*`、`BuildTestService`、`BuildLogService`、`ProjectController`、`BuildLogController` | Git 克隆、Docker 构建、推送、构建测试、构建历史 | 通过 `TaskRunner` 执行构建任务，失败/成功事件通知应用编排 |
| 镜像传输 | `admin/service/ImageDownloadService.*`、`ImageExportService`、`ImageImportService`、`HostImageExportService`、`DataRetentionService` | 镜像拉取/保存/导入/导出、归档存取与存储治理 | 通过 `TaskRunner` 执行传输任务，归档目录位于 `/data/image-tar` |
| 主机接入 | `admin/service/HostService.*`、`HostAgentService`、`HostFileService`、`HostUsageService`、`HostSummaryService`、`sdk/engine/*` | 主机登记、TCP/SSH/代理连接、主机 Agent、文件与用量 | `DockerClientManager` 统一创建短生命周期 Docker 客户端 |
| 平台基础设施 | `admin/service/TaskRunner`、`TaskLogRegistry`、`TaskTypes`、`TaskLeaseService`、`TaskLease`、`WorkloadTaskStartupSweeper`、`OperationAuditService`、`admin/config/*` | 长任务执行/租约心跳/重启恢复、配置项、操作审计 | 依赖 open-admin 的 `TaskLog` 日志写入与 `LogKeyPermissionProvider` 扩展点 |

## 长任务模型

1. 所有后台长任务统一走 `TaskRunner.submit(...)`：
   - 有界线程池（`docker-task-` 前缀，队列上限 200），避免任务无限堆积；
   - 统一做 `TaskLogRegistry` 运行登记、`TaskLog` 日志绑定与异常收尾，并维护 `t_task_lease` 租约；
   - 提交失败时补齐失败终态，不会留下永久 RUNNING 记录。
2. `TaskLeaseService` 在 `t_task_lease` 表记录任务类型、租约心跳与终态，每 15 秒续期；启动时把遗留 RUNNING 租约标记为 EXPIRED，并配合 `WorkloadTaskStartupSweeper` 把构建/部署业务表中的处理中记录标记失败。
3. 业务表（`BuildLog` / `DeployLog` / `ImageDownloadRecord`）记录业务结果；任务日志仍写入 `${logging.file.path}/task/{logId}.log`。日志查看经 `/admin/ws/task-log/{logId}` 或 `/admin/sys/log/raw/task/{logId}`，由 `TaskLease` 记录 + `TaskTypes.permissionOf(type)` 鉴权（WS 见 `TaskLogHandshakeInterceptor`，HTTP 见 `TaskLogPermissionProvider`）。

## 应用部署流程

1. 请求线程同步获取应用级部署锁（`deployingList`），同一应用并发部署直接拒绝。
2. 先拉取镜像、解析并校验全部容器配置（端口 / 挂载 / 环境变量 / 设备 / bind 探测），再操作旧容器。
3. **无公网端口映射的 bridge 应用**：采用滚动方式先启动带临时名称的新容器 → 可选健康检查 → 停止并备份旧容器 → 新容器改回正式名称。
   有公网端口映射的应用由于宿主端口互斥，仍采用「停止并备份旧容器 → 启动新容器 → 健康检查」。
4. 健康检查通过且（迁移场景）数据库主机归属切换成功后，才清理旧容器备份并记录配置版本快照；
   任意失败步骤都会删除新容器，并把旧容器改回原名、恢复原运行状态。
5. 主机迁移先在目标主机完成部署与启动，成功后才切换 `app.host` 并清理原主机旧容器。
6. 每次成功部署保存一份 `AppConfigVersion` 快照，可通过 `admin/app/configVersions` 查看、
   `admin/app/rollbackConfig` 回滚到历史版本并重新部署。

## 资源与存储治理

- `DockerClientManager.CALL_EXECUTOR`、`HostSummaryService`、`HostUsageService`、WebSocket 日志处理器均使用有界/固定大小的命名线程池，并在停机时关闭。
- `DataRetentionService` 每小时按配置清理任务日志与镜像归档，并在数据盘使用率达到阈值时写告警日志；
  配置项位于「系统管理 - 系统参数 - 存储治理」。

## 数据权限

- 组织数据范围统一由 `OrgAccessTool` 的 `applyScope(Spec)` / `assertAccess(SysOrg)` 承担；
  列表查询与单条数据校验下沉到 `AppService` / `ProjectService` / `ImageService` / `BuildLogService`，
  Controller 不再手写组织过滤条件。

## 操作审计

- HTTP 高风险操作使用框架 `@Log` 切面写入操作日志表；
- WebSocket 握手类高危操作（主机 Docker CLI、容器控制台）通过 `OperationAuditService` 写入同一操作日志表。

## 后续演进方向

- 若需要多实例部署，应把 `deployingList` 等进程内锁迁到数据库/分布式锁，并让 `TaskRunner` 的任务租约承担实例心跳；
- 进一步按上述边界拆分子包（例如 `app/`、`container/`、`build/`、`image/`、`host/`），当前已先抽取
  `DeploymentBackupSupport`、`TaskRunner`、`TaskLeaseService`、`DataRetentionService`、`OperationAuditService` 等职责单一组件。
