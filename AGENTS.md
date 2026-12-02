# docker-admin

Multi-host container management platform with CI/CD. UI is Chinese.

## Stack

- **Backend:** Spring Boot 4.1.0 + Java 21, Maven → `target/app.jar`（`<finalName>app</finalName>`）
- **Frontend:** Vite 8 + React 19 + Ant Design 6 + TypeScript 7
- **Base framework:** `io.github.jiangood:open-admin` 3.1.13（后端 Maven）/ `@jiangood/open-admin` 3.1.13（前端 npm），提供 CRUD、鉴权、菜单
- **Docker SDK:** docker-java 3.7.1（TCP 传输 httpclient5）
- **SSH 远程 docker:** `com.github.mwiede.dockerjava:docker-java-transport-jsch` 1.4
- **数据库:** 默认内置 H2（文件模式，持久化到 `./data`），也支持外部 MySQL
- **Entrypoint:** `io.github.jiangood.docker.DockerAdminBootApplication`（`src/main/java/.../DockerAdminBootApplication.java`）

## Commands

```sh
# Build
mvn clean package -DskipTests           # backend only, output target/app.jar
cd web && npm install && npm run build   # frontend only, output web/dist/

# Dev
cd web && npm run dev                    # frontend dev server on :8600, proxies to :8601

# Release（推 tag 即发版）
git add pom.xml web/package.json && git commit -m "chore(release): x.y.z"
git tag vx.y.z && git push && git push origin vx.y.z
```

## Releases

发版只有三步，**推 `v*` tag 就算发完**，其余交给 CI：

1. 同步改两处版本号：`pom.xml` 的 `<version>`、`web/package.json` 的 `"version"`。
   （`web/package-lock.json` 根包版本历来不跟随，保持不动。）
2. 提交 `chore(release): x.y.z`，只含上面两个文件。
3. 打 `v*` tag 并推送。

- **推完 tag 不要再手动验证发布结果**：不用去查 ghcr.io / 阿里云的 manifest 或镜像 tag，
  `.github/workflows/publish-docker-image.yml` 会自动构建镜像、推 ghcr.io 与阿里云
  （`:latest` + `:vx.y.z` 双 tag），并创建正文自动生成的 GitHub Release。
  想确认状态就 `gh run list` 看那条 workflow。
- 版本号不严格按 semver 递增，跟随仓库历史习惯（4.7.1 → 4.7.2）即可。
- 本地 `gh` token 缺 `read:packages` scope，`gh api user/packages/...` 会 403，
  这与发布无关，不要误判成发布失败。
- 推 GitHub 偶发 443 超时，重试 `git push` 即可（tag 已在本地建好时只重推 `origin`）。

## Key facts

- **端口：** 后端 `8601`（`application.yml`；`Dockerfile` 内置 `ENV SERVER_PORT=8601`，本地开发与容器同一端口），
  前端 dev `8600`（`web/.env`）。`docker run` 无需再传 `-e SERVER_PORT`。
- **Context path:** 默认 `/dev-background`（`application.yml`，与框架示例一致，仅本地开发用）；
  容器部署由 `Dockerfile` 内置的 `ENV SERVER_SERVLET_CONTEXT_PATH=/` 覆盖为根路径。
  环境变量优先级高于 `application.yml`，因此 `docker run` 与 `docker compose` 行为一致，
  且可用 `-e SERVER_SERVLET_CONTEXT_PATH=/dev-background` 覆盖回带前缀的路径。
  **已无 `prod` profile，也没有 `application-<profile>.yml` 覆盖文件。**
  - 本地开发必须用 `VITE_SERVER_SERVLET_CONTEXT_PATH=/dev-background`（见 `web/.env.development`），
    否则 Vite 代理键为 `/` 会把前端静态资源请求也转发到后端。
- **Profiles:** 只用默认 `default`。
  compose 编排见仓库根目录 `docker-compose.yml`。
- **依赖版本集中管理在 `pom.xml` 的 `<properties>` + `<dependencyManagement>`**，不要在 `<dependencies>` 里硬编码版本。
  - `hutool.version` 必须与 open-admin 传递引入的 hutool 各模块同版本，改动前用
    `mvn dependency:tree -Dincludes=cn.hutool` 核对。
  - `docker-java.version` 核心与传输层共用同一属性，保持同版本。
  - lombok **不显式指定版本**，由 `spring-boot-starter-parent` 管理（当前 1.18.46）。
- **数据库配置**用 `db_path`（H2 文件路径）+ 标准 `spring.datasource.*`，不是框架的 `db_*` 变量
  （open-admin 3.2.0 起 `db_ip` / `db_port` / `db_database` / `db_username` / `db_password` 已移除，
  外部 MySQL 改走 `SPRING_DATASOURCE_URL` / `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD`
  或 `application-mysql.yml`）；默认走 H2 无需配置。
- **菜单配置**在 `src/main/resources/menu-docker.yml`，可用 `menu-override.yml` 覆盖
  （open-admin 3.2.0 起只扫描 `menu.yml` / `menu-*.yml`，旧的 `application-menu*.yml` 不再识别）。
  顶层为「项目」`/project`、「应用」`/app`、「镜像」`/image`、「主机」`/host`，以及「设置」（注册中心、代码源、代理管理）
  与「工具」（主机 Agent、构建测试、镜像下载、网站监控、任务中心）两个分组。
- **领域模型：** `Project`(项目，构建定义) → `Image`(镜像，`imageUrl` 唯一) → `ImageTag`(镜像标签，`imageUrl`+`tag`)。
  项目与镜像按 `imageUrl` 相等关联；`App` 只存 `imageUrl` + `imageTag`，与项目/镜像均无 id 外键。
  菜单为「项目」(`/project`) 与「镜像」(`/image`)，权限码为 `image:*`，表名为 `t_image`。
- **任务中心（通用长任务框架，8 条链路全部接入）：** 后台长任务统一登记到
  `t_task_log`（`TaskLog`，`ddl-auto: update` 自动建表）：`logId`（即日志文件名）唯一，
  `type` / `title` / `status`（RUNNING/SUCCESS/FAILED）/ `permission`（查看该任务日志所需权限码）/
  `error` / `progress`（JSON 快照，可选）/ `triggerUser` / `endTime` / `timeSpend`。
  **唯一的日志 WS 端点**是 `/admin/ws/task-log/{logId}`（handler 复用 `SyncLogWebSocketHandler`），
  配唯一的 `TaskLogHandshakeInterceptor`：logId 格式白名单 + 必须存在对应任务记录 +
  按该记录的 `permission` 字段鉴权（可挡掉「猜日志文件名」的访问）；旧的 7 个业务日志端点
  （sync-log / build-log / deploy-log / build-test-log / image-export-log / image-import-log /
  image-download-log / host-image-export-log）与其拦截器**已删除**，前端 `LogView` 一律连 task-log。
  各类型的 logId 与 permission 约定（见 `TaskLog` 的 TYPE_* 常量）：
  <ul>
    <li>`build`：logId = 构建记录 id，permission `project:view`（ProjectService）</li>
    <li>`deploy`：logId = 部署记录 id，permission `app:view`（AppService#doDeploy；**通用端点不做
        组织数据权限校验**，部署日志的组织隔离由应用页入口承担）</li>
    <li>`build-test`：`build-test-<rand>`，permission `build-test:view`（BuildTestService，不落库，
        平台重启任务丢失但有 t_task_log 记录兜底）</li>
    <li>`image-export` / `image-import` / `image-download` / `host-image-export` / `agent-deploy`：
        `类型-<rand>`，permission 分别为 `image:export` / `image:import` /
        `image-download:download` / `host:image` / `host:list`</li>
  </ul>
  接入模式统一「先校验、后登记、异步收尾」：请求线程同步完成参数校验与业务占位
  （如构建测试的 runningLogId.compareAndSet）后调 `TaskLogService.start(logId, type, title,
  permission, triggerUser)`（LongTaskRunner#start 生成随机 logId 的走 `LongTaskRunner.start`），
  `@Async` 方法体里 `FileLog.bind` → 工作 → finally 里
  **先 `taskLogService.finish(logId, success, error)` 写库，再 `FileLog.unbind()`、
  `taskLogRegistry.finish(logId)`**（顺序不能反：WS 检测到任务结束关闭连接后，
  前端刷新任务列表必须能拿到终态）。取消走 `TaskLogRegistry#cancel`（关登记的可中断资源，
  如 docker 拉取/构建流），任务线程在下一个检查点失败退出、按取消原因收尾。
  前端通用组件 `web/src/components/TaskLogDrawer.jsx`（包 `LogView`）；「工具 - 任务中心」页
  （`/task`，权限 `task:view` 与 `task:cancel`）ProTable 列出全部任务，运行中的任务页面可见时
  每 10 秒轮询刷新，行内可看日志（抽屉）、可取消。`TaskLogStartupSweeper`（ApplicationRunner）
  启动时把遗留 RUNNING 行标记为 FAILED「平台重启，任务中断」。Agent 部署/更新/切换挂载目录
  已异步化：`admin/host/agent/deploy` 与 `admin/host/agent/root` 同步校验参数后立即返回 logId，
  弹窗（`HostAgentAlert`）原地切换为实时日志，任务结束（WS 关闭）自动刷新状态与配置；
  首次拉 260 MB agent 镜像不再阻塞 HTTP 请求。**新增长任务必须接这套框架**：登记 TaskLog、
  日志走 FileLog、实时输出连 task-log 端点，不要再新开 WS 端点 / 拦截器。
  `PlatformVersion` 只认带本项目 `Start-Class` 的 manifest——classpath 上依赖 jar 的
  `META-INF/MANIFEST.MF`（如 open-admin 3.2.0）会被跳过，未打包运行时不做 agent 版本比较。
- **主机文件管理 / Docker CLI：** Agent 是「工具」菜单下的独立工具（`/host-agent`，
  ProTable 页面 `web/src/pages/host-agent/index.jsx`），配置存 `t_host_agent_config`
  （`HostAgentConfig`，表由 `ddl-auto: update` 自动创建）：一条配置绑定一台主机
  （`hostId` 唯一），保存期望的镜像 tag 与挂载目录，支持新增 / 修改 / 删除；
  行操作「终端」打开 `/host-agent/view?id=<配置id>`（`web/src/pages/host-agent/view.jsx`），
  终端占满页面，统一通过 Docker API 在该主机上运行辅助容器 `docker-admin-agent`。
  主机列表与主机详情都不再有 Agent 入口。部署 / 切换目录成功后会把实际 tag 与目录回写到配置
  （`HostAgentService` 部署完成后按 hostId 定位配置，必要时自动补一条）；状态接口支持
  `tag` / `root` 覆写，用于按配置显示「需要重新部署」。删除配置只删记录，不会删除目标主机上的容器。
  镜像分两层配置：系统参数只保存镜像地址
  （`docker.agent.repository`，默认 `ghcr.io/jiangood/docker-admin-agent`，不含 tag），
  每条配置选择 tag（默认 `latest`），实际镜像 = 地址 + `:` + tag。
  agent 镜像内置 `docker-cli` 和 `docker compose`，另装了一批常用运维工具
  （bash / curl / wget / ping / nc / ss / netstat / dig / ssh / git / rsync / jq / yq /
  vim / less / htop / ps / top / free / lsof / tree / file / zip / unzip 等，见 `agent/Dockerfile`），
  便于直接在终端里排查；代价是镜像约 260 MB，目标主机首次部署要拉一次。由
  `.github/workflows/publish-docker-image.yml`
  在 `v*` tag 上同时发布到 ghcr 与阿里云（`:latest` + `:vX.Y.Z`），目标主机可预加载后离线使用。
  **部署时不再选择宿主机目录**：容器只挂 Agent 配置里的目录（`HostAgentConfig.fileRoot`，首次默认 `/home`）与
  `/var/run/docker.sock`；同一目录既挂到容器内 `/host` 供文件管理，也挂到原始绝对路径供 CLI 使用，
  因此 `docker compose` 的相对 bind 路径与宿主机一致。目录在 Agent 面板右上角「切换挂载目录」按需切换，
  切换会用新目录**重建容器**（`admin/host/agent/root`，需 `host:save`；终端会断开并自动重连）；
  目录只在容器成功起来后才落库，失败时保留旧值，方便重新部署恢复。
  **`Host` 实体不再有 `fileRoot` / `agentImageTag` 字段**：配置以 Agent 表为准，
  无配置时按 `/home` + `latest` 兜底。
  CLI 是辅助容器内的交互式 shell，权限等同于宿主机 root。
  目录只接受 Docker daemon 可见的 Linux 绝对路径，禁止 `/`、`/host`、`/tmp` 与系统目录；Windows 主机需填
  Docker Desktop（WSL 2 后端）的 `/run/desktop/mnt/host/d/...`、Docker VMM 后端的 `/host_mnt/d/...`，
  或 WSL2 原生 docker 的 `/mnt/d/...`；Docker VMM 必须在 Settings → Resources → File sharing 显式共享目录
  （不支持 bind mount 自动共享），不支持 Windows 容器主机。
  辅助容器由 `host:save` 显式部署（`admin/host/agent/deploy`；界面不提供删除容器的按钮：
  工具页的「删除」只删配置记录，需要删除容器时走主机详情「容器」Tab，因为辅助容器就是普通容器），CLI WebSocket 用 `host:cli`；
  **界面提供「上传文件」按钮**（右上角图标，需 `host:file` 权限且辅助容器运行中）：`AgentUpload`
  弹窗里经 `admin/host/file/list` 逐级浏览挂载目录、选择目标路径后经 `upload` 上传，
  路径相对于当前挂载目录、空串表示挂载目录本身；同名文件 / 目录已存在时后端拒绝（不允许覆盖）。
  下载等其余文件操作统一在终端里做（`admin/host/file` 的 `download` 接口仍保留，权限码 `host:file`）；
  容器常驻，删除容器不会删除宿主机文件。重建 `latest` 会先尝试拉取，拉取失败但本地已有镜像时继续使用本地镜像。
  Agent 面板用一块 `Card` 承载：标题只有「主机名 · Agent」，
  右上角 `extra` 依次是状态徽标（运行中 / 已停止 / 未部署，读取中显示转圈）、
  新建会话（换一个干净 shell，关闭会话后也用它再次开始）、关闭会话（Popconfirm 二次确认）、上传文件（`host:file` 且辅助容器运行中才出现）、
  「更多」下拉（deployed 时是切换挂载目录、检查更新（配置一致时出现，先读注册中心里该 tag 当前的
  manifest 摘要与实际镜像比较：已是最新只做提示；有新镜像才弹确认框，按当前 tag 重新拉取镜像并重建容器，
  无论 latest 还是固定 tag 都先尝试拉取；摘要一致但版本落后于平台版本时提示先改 tag）、帮助；未部署时只有帮助），
  再往后是 primary 的主操作：未部署时「部署辅助容器」、配置与容器不一致时「重新部署」。
  常用按钮保持明面、低频操作收进「更多」以控制工具栏长度；以上按钮均为图标 + 文字，
  长说明收进各自的 Tooltip / 问号弹窗。
  **常用命令**：deployed 时 extra 里在「关闭会话」后多一个「常用命令」下拉（`AgentCommands`，
  点按钮直接弹菜单，点菜单项即敲进终端，`mask` 不挡终端）。命令**非全局、按主机各存一份**，
  存在 `t_host_agent_config` 的 `commands` 字段（JSON text 列，`AgentCommandListConverter` 与
  `HostAgentConfig.AgentCommand` 嵌套类承载，不单独建表），**最多 10 条**。点击命令把命令原样
  敲进终端（`ContainerTerminal#input` 发 `{"type":"input"}` 帧，**不带回车**，人工确认后才执行，
  换行命令前后端都拒绝）；菜单底部「管理命令」打开弹窗做增删改，整体覆盖保存。
  接口 `admin/host-agent-config/commands`（读）与 `commands/save`（整体覆盖保存，
  校验 ≤10 条、命令 ≤500 字符），权限复用 `host:cli`，不新增权限码。
  **agent 镜像自我记录版本号**：CI 发版时经 build-args 把 tag 写进镜像三处
  （OCI label `org.opencontainers.image.version`、ENV `AGENT_VERSION`、
  `/etc/docker-admin-agent-release` 文件，本地构建回落为 `dev`，见 `agent/Dockerfile`）。
  平台 `HostAgentService.status` 读实际镜像的 label 回显 `agentVersion`（「更多」菜单顶部展示、
  不可点，落后于平台版本时附「最新版本 v…」行 + 帮助弹窗），
  并与平台自身版本（fat jar manifest 的 `Implementation-Version`，`PlatformVersion` 读取）
  比较——agent 与平台同 tag 发版，版本不同即提示「更新」（`updateAvailable`，Info Alert +
  「更多」菜单里「当前版本 / 最新版本」两行，比较时去掉前导 `v`）。仅默认官方镜像参与比较：自定义
  `docker.agent.repository`、旧镜像无 label、本地 dev 构建、未打包运行时都跳过判定，避免误报。
  正文只有终端（`styles={{body: {padding: 12}}}`）；异常 / 待处理提示（状态读取失败、
  配置与容器不一致、无 `host:save` 权限）以 Alert 形式出现在终端上方，正常状态不占空间；
  容器状态、提示与按钮由 `HostAgentAlert` 通过 render prop 交给 `HostAgentTab` 组装，
  弹窗仍由 `HostAgentAlert` 自己渲染（避免重复请求 agent 状态）。当前目录不在标题重复展示（只在「切换挂载目录」弹窗里），
  终端区没有工具条（`HostCli` 只渲染 xterm，
  新建会话由 `HostAgentTab` 通过 ref 调 `HostCli.newSession`，
  关闭会话调 `HostCli.endSession`）；
  文件的下载与查看 / 编辑 / 删除 / 重命名 / 新建目录都在终端里完成（上传走右上角「上传文件」按钮）；
  权限、目录、文件操作等长说明收进问号弹窗（`HostAgentAlert`），页面上不再堆 Alert；
  终端连接成功后不弹通知、也不往终端回滚区写 banner，进入终端即可直接使用。
  **终端会话默认保持到浏览器之外**：`HostCliSessionRegistry` 持有 `docker exec` 出来的 shell，
  WebSocket 只是订阅者，断开（切走页面 / 刷新 / 断网 / 代理空闲超时）不会杀命令，
  输出继续写进 256 KB 的 `ByteRingBuffer`，重连时先回放再实时转发；
  会话按 `userId + hostId + tabToken` 隔离，tabToken 存在 `sessionStorage`（`HostCli` 生成，
  URL 为 `/admin/ws/host-cli/{hostId}?session=...`），因此刷新或返回页面能接回同一个 shell。
  **回收判定看「是否还在干活」**：断开后以「最后一次输出 / 输入」为基准，
  静默超过 `docker.cli.session-idle-minutes`（默认 30 分钟）才回收，
  因此 `docker pull` 十几 G 镜像这类持续刷进度的长任务不会因为浏览器关掉而被杀；
  另有断开硬上限 `docker.cli.session-max-detached-hours`（默认 24 小时），
  不管有没有输出都回收，避免 `tail -f` 之类无限占用。
  两个参数在「系统管理 - 系统参数 - 主机终端」维护（`SysConfigService` 30 秒缓存，改完最多一分钟生效）；
  完全没有输出、但仍在运行的长命令（如 `sleep 3600`）仍按静默窗口回收。
  `HostCliSessionRegistry` 自带 60 秒一轮的回收线程（不走 Quartz），停机时 `@PreDestroy` 全部关闭；
  用户敲 `exit` 立即回收。每用户最多 3 个会话，超出时淘汰最久未用的已断开会话。
  **「关闭会话」是会话保持的主动出口**：Agent 面板按钮（Popconfirm 确认，会中断运行中的命令）
  走 `admin/host/cli/close`（`HostCliSessionRegistry#closeFor`，权限 `host:cli`），
  按 `userId + hostId + tabToken` 定位会话立即结束 shell——走 HTTP 而不是 WS 帧，
  是因为浏览器临时断开（会话还在服务端但 WS 未挂接）时帧发不出去；已挂接的 WS 按
  `4002` 关闭码断开，前端 `ContainerTerminal` 收到 4002 或用户已主动关闭时停止自动重连
  （`closeAndStop` 置位关闭标记、清掉退避重连与心跳，`reconnect` 时复位），
  之后点「新建会话」再次使用。没有活跃会话时接口也返回成功（提示语区分）。
  同一会话只允许一个窗口：后连上的接管，旧连接按
  `4001` 关闭，前端收到该关闭码后停止自动重连。
  前端 `ContainerTerminal` 在 `autoReconnect` 模式下按 0.5→1→2→4→8→10 秒退避重连（最多 10 次，
  保留终端内容），并每 25 秒发 `{"type":"ping"}` 心跳，避免 nginx / 隧道按空闲连接断开。
  **容器控制台不参与持久化**（`ContainerConsole` 不传 `autoReconnect`），行为与以前一致；
  平台重启或辅助容器重建 / 切换目录后主机终端会话也会丢失（shell 运行在辅助容器内）。
- **容器转为应用（容器数据还在、应用记录丢失时的恢复入口）：** 入口在容器详情页顶部的
  「转为应用」按钮（权限 `app:save`，重建容器额外要求 `app:deploy`）；主机详情的容器列表只保留
  名称列跳转，不再有操作列。
  弹窗组件是 `web/src/components/ConvertToAppModal.jsx`：后端按容器 inspect 生成应用草稿
  （`admin/container/appDraft`：名称 / 镜像 / 端口 / 目录挂载 / 环境变量 / 标签 / 启动命令 /
  设备请求，命名卷、自定义 entrypoint、Compose 标签等无法完整还原的项以 warnings 提示），
  用户修改后提交 `admin/container/convertToApp`。
  默认**只登记应用、不重启当前容器**：新应用通过 `App.adoptedContainerId` 关联旧容器，
  `AppService#getContainer` 按「接管 id → 平台标签 → 容器名」查找，因此状态 / 启停 / 日志 /
  删除立即可用；下一次成功部署会写入 `app.name` 标签并清空 `adoptedContainerId`。
  勾选「重建容器」时按应用配置重新部署（`DeployTrigger.ADOPT`），由部署流程停掉旧容器后创建新容器。
- **容器详情页：** 容器不再用弹窗 / 内嵌页签展示，统一走独立页面 `/container/view`
  （`web/src/pages/container/view.jsx`，pageMeta「容器详情」）。参数为 `hostId` + `containerId`（主机维度）
  或 `appId`（应用维度，走 `admin/app/containerDetail` 与 `/admin/ws/log/{appId}`），
  页签默认停在日志。页面上方是基本信息与启动 / 停止 / 重启 / 删除，
  下方是横向页签（日志 / 监控 / 文件 / 终端 / 详情）；主机详情的容器列表、监控表跳到这里（应用详情「容器日志」只保留日志，不再提供跳转入口）。
  页签内容区统一用公共组件 `FillSpace`（`web/src/components/FillSpace.jsx`）占满剩余区域：
  日志 / 终端用渲染函数拿 `height`，监控 / 文件 / 详情用普通子节点（内容短时撑满、长时由页面统一滚动）；
  「监控」页签只采当前容器，等价于 `docker stats <容器>`：前端 `web/src/components/container/ContainerStats.jsx`
  每 5 秒调 `admin/container/stats`（`HostUsageService#containerUsage`，与主机监控同一套 stats 换算口径，
  单次请求现采 `stream=0`、不缓存不落库），页面不可见时暂停轮询；容器未运行时直接提示无用量，
  采集失败只在页签里就地展示原因。`ContainerUsageVo` 复用主机监控的 DTO。
  **监控页签不要再套固定高度 + `overflowY: auto` 的内滚动容器**：指标卡片是 `Row gutter` 的负边距
  （左右各 -12px），配两轴滚动容器会多出一条「只能滚动 12px 空白」的横向滚动条；
  高度交给外层 `FillSpace`，内容长时跟随页面滚动。
  文件页签的上传不允许覆盖：前端先按当前目录列表预检同名条目，后端 `admin/container/upload`
  再用 `ContainerService#fileKind`（容器内 sh test 优先、distroless 回退 Docker archive 接口）兜底，
  已存在同名文件 / 目录一律拒绝。
  容器日志页签上方的「停止 / 继续滚动」控制是否跟随新日志，「下载日志」下载最近 N 天（系统参数，默认 7 天）
  的 .log 文件（应用维度走 `admin/app/containerLogDownload`，主机维度走 `admin/container/logDownload`）；
  请求范围早于下载窗口会被拒绝，未选时间范围时按最近 N 天。
  时间范围选择器按 `since`/`until`（秒级时间戳）查询历史日志，走 `admin/app/containerLogs` /
  `admin/container/logs`，返回末尾最多「最大行数」（默认 10000 行）并带 Docker 时间戳（前端转本地时区展示）；
  筛选后切为静态展示、不再自动滚动，下载按钮也带上同一时间段；「返回实时日志」恢复 WebSocket tail。
  最大行数与下载天数在「系统管理 - 系统参数 - 容器日志」维护，对应 `sys_config` 的
  `docker.logs.range-tail`（默认 10000）与 `docker.logs.download-days`（默认 7）。
  删除前需二次确认，运行 / 暂停 / 重启中的容器必须勾选「强制删除」。**删除是同步的**：弹窗保持打开、
  显示「正在删除」且不可关闭，等接口返回（`docker rm` 返回即容器已不存在）后再提示「容器已删除」并关闭当前页签；
  失败时留在弹窗里内联展示原因（不再弹全局错误），方便处理后重试。
  页面页签开启 `destroyOnHidden`，切走即断开日志 / 终端
  WebSocket；主机 / 应用详情页实现 `onShow()`，从容器页切回时刷新容器状态（首次 onShow 与 mount 重叠，需跳过）。
- **主机详情镜像导出：** 镜像 Tab 的「导出」打开弹窗，后台在该主机上执行 `docker save`，
  tar 统一保存到平台服务器的 `image-tar/{logId}/`（不区分 SSH / TCP / 本机）。
  弹窗展示实时日志、已写入大小与速度（每秒 / 每分钟）、保存路径与下载按钮，下载从平台读盘流式转发。
  **下载完成后立即删除 tar 并结束任务登记**（取消下载时保留文件）；
  多个浏览器并发下载使用租约，最后一个下载者结束才删除；下一次导出开始前只清理 `host-export-` 前缀的旧目录，
  并跳过运行中或正在下载的任务，删除不跟随符号链接，也不影响镜像下载页的持久化归档。任务状态只存内存（`HostImageExportService`）。
- **工具 - 镜像下载页可直接下载 tar：** `/image-download` 拉取镜像后执行 `docker save`，
  读取 save 流并统一保存到平台服务器的 `image-tar/{logId}/{镜像名}.tar`（**不再区分连接方式、也不再依赖主机辅助容器**）。
  完成后页面表格与日志抽屉都会出现「下载 tar」，下载直接读平台文件流式转发。
  **记录与归档持久化**：每条任务在 `t_image_download_record` 落一条记录（`logId` 唯一），
  状态为 `RUNNING` / `SUCCESS` / `FAILED` / `CLEANING` / `CLEANED`；新任务不会清理其他用户的文件，下载完成后也不自动删除。
  页面使用 ProTable 展示历史记录（`rowKey='logId'`），用户勾选后调用 `admin/image-download/clean` 批量清理；
  运行中、正在下载、已清理或删除失败的记录会跳过，记录保留并标记为 `CLEANED`（含清理人和时间）。
  每条记录独立按短事务经历 `CLEANING → 删文件 → CLEANED`，锁顺序固定；文件删除与本机下载占位互斥，
  删除统一不跟随符号链接，避免多人并发或脏路径误删目录外文件。
  平台重启由 `ImageDownloadRecordStartupSweeper` 将遗留 `RUNNING` 标记失败、继续收尾 `CLEANING`、清理失败任务残留，
  并把升级前没有数据库记录的 `image-download-*` 目录导入为历史记录；只有任务中心确认成功的旧归档才提供下载，
  未确认成功的保留为 `FAILED` 供用户清理。
  **代价：平台磁盘要能容纳整个 tar**（大镜像 10~30 GB，且是一次从主机拉回、再一次发给浏览器），
  需要用户在页面定期批量清理。页面查询/下载权限为 `image-download:view`，触发任务/下载/清理复用 `image-download:download`。
- **容器启停删的兜底超时与超时后回查：** 主机详情 / 应用详情的容器操作都走
  `DockerClientManager#callWithTimeout`（启动 / 删除 120 秒，停止 / 重启 = 宽限期 + 30 秒响应预算），
  不让请求挂满 docker-java 的 1 小时 `responseTimeout`。
  **stop / remove 超时后会再用 10 秒预算 inspect 回查真实状态**：容器已经停掉 / 删掉就按成功返回
  （`ContainerService#isStopped` / `#isGone`），否则错误消息里写明「仍然运行 / 仍然存在 / 无法确认」
  并给出宿主机侧下一步（`docker rm -f <id>`、`docker ps -a`）；删除遇到 404 视为成功（幂等）。
  前端删除后无论成败都刷新容器列表，容器确实不在了才关弹窗。
  典型卡死原因：容器内进程卡在不可中断（D）状态（如 bind 挂载的 NFS 失联），SIGKILL 也要等内核返回，
  此时 stop 与 rm 会一起超时，需在宿主机上看 `ps` 的 D 状态、`dmesg` 的 hung task 与 `mount`。
- **清理构建临时容器：** 主机详情「容器」Tab 的按钮走 `admin/container/pruneBuildLeftovers`
  （权限 `container:operate`，`ContainerService#pruneBuildLeftovers`），删除经典构建器
  （`POST /build`）在构建失败 / 取消后残留的中间容器。
  这些容器没有专用标签、名字随机，只能按特征识别：已停止（created / exited）、
  **日志驱动为 `none`**（构建器创建中间容器时固定写 `LogConfig=none`）、
  不带 `app.name` / Agent / `com.docker.compose.project` 标签。
  因此按钮始终带 Popconfirm 二次确认；单个容器删除失败只记日志，不影响整轮清理。
- **系统参数里的容器分组：** 「系统管理 - 系统参数」有四组，全部由
  `DockerConfigProvider` 用 `Configs.group(...)` 声明（框架 `ConfigRegistry` 自动收集所有
  `ConfigProvider` Bean）：
  - 「默认资源」`docker.default.registry-id` 与 `docker.default.build-host-id`——动态下拉，
    选项在每次打开页面 / 保存时由 `Supplier` 查 `t_registry` / `t_host`（`Configs.select(...)`），
    留空表示不设置；未配置时仍按「唯一注册中心 / 构建节点」旧规则回退；
  - 「容器运行」`docker.container.stop-timeout-seconds`（默认 60，范围 1~600）——停止容器的宽限期，
    决定 SIGTERM 到 SIGKILL 之间的等待时间，等价 compose 的 `stop_grace_period`；
  - 「主机辅助容器」`docker.agent.repository`——只填镜像地址（不含 tag），留空用 yml 默认值；
  - 「容器日志」`docker.logs.range-tail`（默认 10000）与 `docker.logs.download-days`（默认 7）。
  
  读取集中在 `DockerSettings`（宽限期用 `#graceSeconds()`，配置缺失 / 越界回落默认值；
  平台调用预算用 `#budget()` = 宽限期 + 30 秒；默认资源用 `#defaultRegistryId()` / `#defaultBuildHostId()`）。
  **「设置 - 全局设置」页面与 `admin/system-config/*` 接口已删除**，权限码从
  `system-config:view/save` 换成框架的 `sys-config:read/update`——只授过旧权限码的角色需要补授。
  `SysConfigService` 有 30 秒覆盖值缓存，改完默认资源后部署 / 构建最多 30 秒才生效。
  **docker-java 的 `stopContainerCmd` 默认写死 `t=10`**（不是不传参），所以部署（`AppService#deploy`）、
  应用停止 / 删除、主机维度的停止与重启都必须显式 `.withTimeout(graceSeconds)`；
  宿主机上手工 `docker stop` 仍按容器自身配置（docker-java 3.7.1 不支持写 `HostConfig.StopTimeout`），
  Agent 辅助容器的停止保持默认 10 秒（它不需要优雅退出）。
- **首页资源概览只读静态容量：** `admin/home/hostSummary`（`docker info`，30 秒缓存）下发主机数、
  CPU 核数、内存容量、容器与镜像数，首屏即出；首页不再做任何 `docker stats` 采集，也没有内存 Top5。
  **主机详情「监控」Tab 是唯一的实时用量入口：** 页面每 5 秒调 `admin/host/usage`，后端每次都现采一轮
  docker stats（`HostUsageService#usage(id)`），只在该 Tab 激活且页面可见时轮询，上一次请求未返回时跳过。
  探测开销与直接在宿主机跑 `docker stats` 类似：
  逐运行中容器 `statsCmd(...).withNoStream(true)`——docker-java 只把它映射成 `?stream=0`，dockerd 内部要采两次样本（约 1 秒）
  才有 CPU%，所以容器级并发 12、单机预算 6 秒、整体 8 秒兜底，并合并同一主机的并发采集。
  每轮采集都新建 DockerClient（`DockerClientManager` 有意不缓存客户端，SSH 主机每轮一次握手）。
  口径对齐 docker CLI：CPU% = `(cpuDelta/systemDelta)×onlineCpus×100`，内存扣 `inactive_file`
  （cgroup v1 `total_inactive_file` / v2 `inactive_file`），网络取各接口 rx/tx 求和，块 I/O 取
  `io_service_bytes_recursive` 读写之和（无条目按 0 计，与 docker stats 一致）；主机级只汇总运行中容器，是「容器合计」。
  **升级 docker-java 时需要回归这条链路。**
- **用量采集 / 历史已整体删除：** 原「主机用量采集」定时任务（`HostUsageCollectJob`）、
  `t_docker_stats` 最新快照与 `t_docker_stats_his` 历史、`admin/docker-stats/*` 接口、「工具 - 资源统计」页面，
  以及首页内存 Top5、应用详情 / 容器详情的「资源占用」展示全部移除。
- **应用定时更新已整体删除：** 原应用详情「部署」页的「定时更新」开关、`admin/app/scheduledUpdate` 接口、
  `AppScheduledUpdateJob` 定时任务与 `App` 上的 `scheduledUpdate*` 字段全部移除；
  升级后 `sys_job` 里可能留着 `job_class=io.github.jiangood.docker.admin.job.AppScheduledUpdateJob`
  的遗留记录，表现为每次启动都报「定时任务记录的执行类不存在」/ `ClassNotFoundException`。
  **不再有自动清理代码，需手工删**，且必须先删子表日志再删任务（`sys_job_log` 有指向 `sys_job` 的外键）：
  `DELETE FROM sys_job_log WHERE sys_job_id = (SELECT id FROM sys_job WHERE job_class = '...AppScheduledUpdateJob');`
  再 `DELETE FROM sys_job WHERE job_class = '...AppScheduledUpdateJob';`。
  不要直接删 `sys_job`，否则 H2 会抛外键 `23503`。
  `DeployTrigger.SCHEDULE` 只作为历史枚举值保留，保证旧部署记录仍能反序列化，不再产生新数据。
  **两个内建任务（网站可达性检查、数据库备份）统一由 `BuiltinJobRegistrar` 幂等登记**：
  框架 `JobAutoRegistrar` 会先把带 `@JobDescription` 的类补建成「无 cron、默认禁用」的空壳行，
  且顺序早于 `ApplicationRunner`，所以只判断「jobClass 是否存在」会让任务永远不触发；
  有 cron 的行（用户配置过）一律不碰，没有 cron 的空壳行补上默认 cron 并启用。
- **主机接入代理：** 远程连接（TCP 与 SSH）都支持 HTTP / SOCKS5 连接代理，代理在「设置 - 代理管理」统一维护
  （`t_proxy`：名称 / 协议 / 地址 / 端口 / 用户名 / 密码 / 备注 / `sortNo`，权限
  `proxy:view` / `proxy:save` / `proxy:delete` / `proxy:test`；列表可上下移动排序，支持填写目标做
  CONNECT 隧道测试）。主机表单的「代理」只选择一个 `proxyId`，保存时 `HostService` 把代理的地址与
  账号密码复制到 `Host.proxyType/host/port/username/password` 五列快照（连接逻辑只读五列），并记下
  `Host.proxyId`；代理修改后 `ProxyService` 同步到引用它的主机，仍被主机引用时不允许删除。
  前端不再提交单行 `proxyUrl`（`@Transient`，仅保留列表展示），不兼容旧版代理输入与旧数据自动迁移。
  用于平台与目标 docker 网络不通、但另有一台主机两边都能访问的场景：TCP 的 HTTP 代理走 CONNECT（Basic 认证），
  SSH 的 HTTP / SOCKS5 代理分别由 JSch 的 `ProxyHTTP` / `ProxySOCKS5` 建连（外部会话 + `SshSessionDockerHttpClient`
  负责断开），SOCKS5 支持用户名密码（RFC 1929）。目标主机名交给代理解析，`https://` 的 TLS 仍是平台到目标端到端。
  docker-java 3.7.1 的 Apache 传输层没有代理入口，`ProxyAwareApacheDockerHttpClient` 同步了其
  `ApacheDockerHttpClientImpl` 并改用 `ProxyTunnelSocket` 建连；**升级 docker-java 时需对照上游同步这两个类**。
  只有启用代理的远程主机走它，直连主机仍用官方传输层。
- **内网穿透说明页已移除：** 原来的 `/tunnel` 页面（`web/src/pages/tunnel/index.jsx`）与菜单项已删除，
  前端不再有 `tunnel:view` 权限码。http-tunnel 自身的部署与使用以项目文档为准；
  主机「请求头」配置保留（示例用 http-tunnel 的 `X-Auth`，值为 `ht.toml` 的 `token`）。
- **构建上下文：** `Project.context` 相对仓库根目录，留空表示仓库根；填写时不带前导 `/`（后端兼容历史的 `/admin`，保存时归一化）。
  `dockerfile` 同样相对仓库根目录、不带前导 `/`，且必须位于上下文内（如 `context=admin` + `dockerfile=admin/Dockerfile`）。
  前端表格/详情直接原样展示上下文（空即空，不再显示「仓库根目录」），输入框失焦时自动去掉前导 `/`。
  归一化与校验集中在 `BuildContextUtils`（`normalize` / `normalizeDockerfile`），构建测试页也支持同样的上下文参数。
- **Tests** 大多是 `main()` 方法（如 `DockerSdkTest`、`PrintTest`），无法通过 `mvn test` 运行，
  需要在 IDE 里单独执行；`src/test/java` 下另有少量 JUnit 测试（如 `VersionUtilsTest`、
  `BuildContextUtilsTest`），可用 `mvn test -Dtest=<类名>` 单独跑。
- **权限**用 open-admin 的 `@HasPermission("app:view")`，不是标准 Spring Security 注解。
- **WebSocket 必须显式放行来源**：所有端点都走 `WebSocketConfig#register`，其中显式
  `setAllowedOriginPatterns("*")`。**不能省**——Spring 的
  `AbstractWebSocketHandlerRegistration#getInterceptors()` 会**无条件**追加 `OriginHandshakeInterceptor`，
  「不调 setAllowedOriginPatterns」不等于关闭校验；它的白名单默认为空集合，`CorsConfiguration.checkOrigin`
  对空配置返回 null，等价于只允许严格同源。同源判定用 `WebUtils.isSameOrigin`（servlet 请求直接取
  `getScheme()/getServerName()/getServerPort()`，**不看 `X-Forwarded-*`**），平台常经 nginx / http-tunnel
  隧道终止 TLS，后端看到的是 `http` + 内网端口，和浏览器 `Origin: https://域名` 对不上，握手直接
  `403 Unexpected response code`（会话失效是 401，别混淆）。放行所有来源后，跨站防护由①会话 Cookie 显式
  `SameSite=Lax`（`application.yml` 的 `server.servlet.session.cookie.same-site`，**别改成 none**）与
  ②每个端点的鉴权拦截器（登录+权限+数据权限）承担，所以**新增 WS 端点不要漏掉鉴权拦截器**。
- **会话（登录态）超时与重启免登录：** 空闲超时由 `sys.session-idle-time`（分钟）决定，框架
  `application-lib.yml` 里是 `server.servlet.session.timeout: "${sys.session-idle-time:180}m"`，
  **默认 180 分钟（3 小时），本项目不覆盖**。
  **不要直接改 `server.servlet.session.timeout`**——`spring.config.import` 引入的框架文件优先级高于业务 yml，
  同名键会被覆盖；要调只能在 `sys.session-idle-time` 上改，或用环境变量 `SYS_SESSION_IDLE_TIME`
  （env 优先级高于所有配置文件，无需改 `application.yml`）。
  实测：设 1 → Tomcat `sessionTimeout=1`，1 分钟后接口返回 401「身份验证失败，请重新登录」。
  框架默认 `server.servlet.session.persistent: true` + `store-dir: /data/session`，优雅停机时把会话写进
  `/data/session/SESSIONS.ser`，重启后免登录（实测有效）；`kill -9` / OOM / SIGKILL 不保留。
  **容器部署必须保留 compose 里的 `stop_grace_period: 60s`**：会话在停机最后一步才落盘，
  docker 默认只等 10 秒，被 SIGKILL 就一个字节都写不出去，表现为每次部署后都要重新登录
  （`docker inspect <容器> --format '{{.State.ExitCode}}'`：137 = 被 SIGKILL，143 = 正常退出）。
  另注意 `sys.maximum-sessions: 2`：3.2.0 起超过上限会**拒绝新登录**（提示
  `sys.concurrent-login-blocked-message`，旧会话继续有效），与空闲过期的「登录已过期」文案不同，
  排查掉线先看提示语；要恢复「新登录顶掉最早会话」旧行为需设 `sys.max-sessions-prevents-login: false`。
  **同主机多套 open-admin 应用必须区分会话 cookie 名**：浏览器只看 `name + domain + path`，**不看端口**，
  与 workbench(:8906)、cvs(:8900) 共用默认的 `JSESSIONID` 时会互相覆盖、互相顶下线（2026-11 生产实际踩过，
  表现为随机掉线 + 会话累计占满上限）。本项目用 `server.servlet.session.cookie.name: DOCKER_ADMIN_SESSION`，
  新增同域应用时记得取一个不同的名字；更彻底的做法是给每套应用独立域名。
- **构建并发（新的覆盖旧的）：** 同一项目用固定代码目录，不能并行构建。新的触发（手动、重试或 Webhook）
  会先取消正在跑的旧构建（`ProjectService.cancelProcessingBuilds` → `stopBuild`），新任务在 `@Async` 线程里
  等旧构建退出代码目录后再开始，触发接口立即返回。取消靠 `cancelledBuilds` 标记 + 检查点
  （克隆后、docker build 后、推送后），克隆阶段无法中断，只能等克隆结束后放弃。
  超时上限见 `BUILD_SLOT_WAIT_MILLIS`；等待是进程内的，多实例部署下不跨实例生效。
- **邮件通知：** 发件账号由**框架**「系统管理 - 系统参数 - 邮件发送」维护（`sys_config` 的
  `email.provider/username/password/from.name/proxy`，由框架 `MailConfigProvider` 声明），
  本项目「设置」下只剩注册中心与代码源；默认注册中心 / 默认构建主机与 `docker.*` 同在
  「系统管理 - 系统参数」。
  SMTP 服务器/端口/加密方式由框架的 `MailProvider` 模板决定（QQ、腾讯企业邮、163/126、Outlook/M365、
  Gmail、阿里企业邮），界面只选服务商 + 填发件邮箱与授权码；**代理**同样只填一行地址
  （`http://192.168.1.10:8080`、`http://user:pass@192.168.1.10:8080`、`socks5://192.168.1.10:1080`，
  不写 scheme 按 http，端口必填，留空即不使用；密码回显 `***`）。平台跑在容器里时**不能填 127.0.0.1**，
  要填宿主机网桥网关（如 `172.17.0.1`）或局域网 IP。
  是否发送在**项目详情页「构建历史」页签**工具栏的「邮件通知」开关控制（`Project.notifyEmail`），收件人为项目创建人的
  `sys_user.email`；创建人未配置邮箱时开关不可开启（后端也会校验），页面上不再额外提示。
  `ProjectService` 在构建成功与失败时都发布 `BuildResultEvent`，`admin/mail/BuildMailNotifier` 组装
  `MailMessage`（正文为构建摘要，附件为日志文件 `${logging.file.path}/{logId}.log`）后交给框架
  `MailService.sendAsync`；未配置发件账号时只跳过并记日志，邮件失败不影响构建结果。
  **不要再自己建 `MailService`**：框架的 `modules/mail/service/MailService` 是 `@Service`，
  同名 Bean 会与业务侧冲突。
- **数据库定时备份：** `DatabaseBackupJob`（`@JobDescription("数据库备份")`）
  由 `DatabaseBackupJobInitializer` 经 `BuiltinJobRegistrar` 自动登记，默认 **每周一 03:00**
  （Quartz `0 0 3 ? * MON`），可在「系统 - 定时任务」改 cron / 停用。
  `DatabaseBackupService` 每次现备现发，收件人取系统参数「邮件发送 - 默认收件邮箱」
  （`email.default-to`，必须配置，否则任务失败并提示）。
  **任务参数「发送邮件代理」**由 `DatabaseBackupJobParamProvider` 提供（`proxyId`，
  下拉复用 `admin/proxy/options`）；不选代理时走框架 `MailService`（沿用全局 `email.proxy`），
  选了代理时用框架的邮件账号配置 + `MailProxyProperties.apply` 单独发信，
  **不要改全局 `email.proxy`**（会影响其他并发邮件）。
  **只备份关键表，不备份整库**：默认清单见 `DatabaseBackupService.DEFAULT_TABLES`
  （业务配置 `t_project/t_app/t_image/t_image_tag/t_host/t_host_agent_config/t_registry/`
  `t_code_source/t_proxy/t_site_monitor`，账号权限 `sys_user/sys_org/sys_role/sys_user_role/`
  `sys_user_data_perm`，基础配置 `sys_dict_type/sys_dict_item/sys_job/sys_config`），
  不含日志、任务历史等大表；不存在的表会自动跳过。
  **两种数据库统一输出 SQL**：H2 用 `SCRIPT DROP ... TABLE ...`，过滤脚本里的 `CREATE USER` /
  `ALTER USER` 后 gzip；MySQL / MariaDB 用 `SHOW CREATE TABLE` + 逐行 `INSERT` 后 gzip
  （容器镜像没有 `mysqldump`，不要改成依赖外部命令；MySQL 流式读取用
  `setFetchSize(Integer.MIN_VALUE)`）。附件统一为 `.sql.gz`，恢复时先解压：
  H2 在控制台执行 `RUNSCRIPT FROM '备份.sql'`，MySQL 用 `mysql < 备份.sql`（脚本均含
  `DROP TABLE`，会覆盖同名表）。备份文件写到数据目录的 `db-backup/`（容器里即 `/data/db-backup`）
  **并长期保留**，邮件发送失败也不会删除，任务日志与异常消息里会带上本地路径；
  附件超过 20 MB 仍会尝试发送，但正文与日志会提示可能被邮件服务商拒收。
  本地目录目前不做自动清理，需要时人工删除旧文件。
- **前端**是 `@jiangood/open-admin` 之上的薄层，页面在 `web/src/pages/`，构建配置 `web/vite.config.js`。
- **占满剩余区域一律用 `FillSpace`**（`web/src/components/FillSpace.jsx`），
  **不要再写** `window.innerHeight - N`、`calc(100vh - Npx)` 或写死高度——这些估算遇到头部卡片换行、
  页签条换行、字号 / 主题变化就会算错，表现为底部留大片空白或页面滚动条 + 内层滚动条。
  组件宽度默认 `100%`，高度由「自身顶部到最近可滚动祖先（`.oa-page` / `ant-drawer-body`）底部」实时测量
  （`ResizeObserver` + `window.resize`，差值 >1px 才更新；未激活的页签 / 收起抽屉不测量）。
  需要像素尺寸的子组件用渲染函数 `{({height, width}) => ...}`（LogView / xterm / CodeMirror 等），
  内容不定长的直接放普通子节点（短则撑满、长则自然增高由页面滚动）；一个页面 / 页签只放一个。
  上游 open-admin 提供同名组件后可删除本地文件并改 import（文件头有 TODO）。
- **JSON 里的包装类型 `Long` 是字符串**（open-admin 的 `@JacksonComponent LongToStringSerializer`，
  防 JS 丢精度；`long` / `Integer` / `Double` 仍是数字）。前端做加减乘除前必须 `Number()`
  （统一走 `web/src/components/container/utils.js` 的 `toNumber`），
  否则 `sum + item.memUsed` 会变成字符串拼接——首页内存合计曾因此显示成 `9e+33 TB`。
- **首页资源卡的 CPU 核数与内存容量**直接取自静态概览（`cpus` / `memory`），表格与卡片都展示，
  不再有「已用 / 主机」的实时用量列。
- **静态文件**从 JAR 提供；开发时前端通过 Vite 代理访问后端。
- **CodeMirror 5** 被锁定在 5.x（`codemirror@^5.0.0`）。CM6 是破坏性重写，
  `web/src/components/CodeMirrorEditor.jsx` 依赖 CM5 专有路径与 API，
  升级前必须先完成迁移。原因见 `.github/dependabot.yml` 中的 ignore 规则。
- **`web/package-lock.json` 已纳入版本管理**，构建应可复现，不要再 gitignore 它。
- **CI：** `.github/workflows/` 下只有 `publish-docker-image.yml`，在 `v*` tag 上发布镜像到 ghcr.io 与阿里云。
  **push/PR 上没有构建流水线**，前后端构建需本地跑。
- **No codegen, no migrations** — schema 手工管理或使用 open-admin 默认结构。
