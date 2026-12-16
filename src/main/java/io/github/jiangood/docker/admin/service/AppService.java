package io.github.jiangood.docker.admin.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.extra.spring.SpringUtil;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.core.command.ExecStartResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse.Mount;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.*;
import io.github.jiangood.docker.admin.BuildSuccessEvent;
import io.github.jiangood.docker.admin.config.DockerSettings;
import io.github.jiangood.docker.admin.dao.AppConfigVersionRepository;
import io.github.jiangood.docker.admin.dao.AppRepository;
import io.github.jiangood.docker.admin.dao.DeployLogRepository;
import io.github.jiangood.docker.admin.dao.HostRepository;
import io.github.jiangood.docker.admin.dto.ContainerVo;
import io.github.jiangood.docker.admin.dto.ConvertToAppVo;
import io.github.jiangood.docker.admin.dto.ImageConfigMetaVo;
import io.github.jiangood.docker.admin.entity.App;
import io.github.jiangood.docker.admin.entity.AppConfigVersion;
import io.github.jiangood.docker.admin.entity.BuildLog;
import io.github.jiangood.docker.admin.entity.DeployLog;
import io.github.jiangood.docker.admin.entity.DeployTrigger;
import io.github.jiangood.docker.admin.entity.Host;
import io.github.jiangood.docker.admin.entity.ImageTag;
import io.github.jiangood.docker.admin.entity.Project;
import io.github.jiangood.docker.admin.util.ImageUrlUtils;
import io.github.jiangood.openadmin.modules.task.entity.SysTaskLog;
import io.github.jiangood.openadmin.modules.logviewer.util.TaskLog;
import io.github.jiangood.docker.sdk.engine.DefaultCallback;
import io.github.jiangood.docker.sdk.engine.DockerClientManager;
import io.github.jiangood.openadmin.framework.data.BaseService;
import io.github.jiangood.openadmin.framework.data.specification.Spec;
import io.github.jiangood.openadmin.modules.logviewer.config.FileLogConfig;
import io.github.jiangood.openadmin.util.BusinessException;
import io.github.jiangood.openadmin.util.JsonTool;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.IOUtils;
import org.slf4j.Logger;
import org.springframework.beans.BeanUtils;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

import java.io.File;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
@Slf4j
@RequiredArgsConstructor
public class AppService extends BaseService<App> {

    private static final Logger fileLog = TaskLog.logger();

    /** 可变标签：镜像内容会随推送变化，本地同名镜像无法证明与仓库一致 */
    private static final String LATEST_TAG = "latest";

    /**
     * 容器启停删的兜底超时：docker-java 的 responseTimeout 是 1 小时（拉镜像需要），
     * 但这类命令本该秒回，宿主机存储卡死时必须尽快失败，不能让部署线程一直挂着。
     * <p>
     * 停止的预算不在这里：它必须比「系统参数 - 容器运行」里的宽限期更长，
     * 见 {@link DockerSettings#budget()}。
     */
    private static final Duration CONTAINER_START_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration CONTAINER_REMOVE_TIMEOUT = Duration.ofSeconds(60);

    /** 部署前探测 bind 源目录的超时（仅本机部署时探测） */
    private static final Duration BIND_CHECK_TIMEOUT = Duration.ofSeconds(5);

    /** 「转为应用」读取容器 inspect 的兜底超时 */
    private static final Duration CONTAINER_INSPECT_TIMEOUT = Duration.ofSeconds(30);

    Set<String> deployingList = ConcurrentHashMap.newKeySet();

    private final AppRepository appRepository;
    private final HostRepository hostRepository;
    private final DeployLogRepository deployLogRepository;
    private final DockerSettings dockerSettings;

    @Resource
    DockerClientManager dockerManager;

    @Resource
    ImageTagService imageTagService;

    @Resource
    ProjectService projectService;

    @Resource
    private RegistryService registryService;

    @Resource
    FileLogConfig fileLogConfig;

    @Resource
    TaskRunner taskRunner;

    @Resource
    DeploymentBackupSupport deployBackupSupport;

    @Resource
    AppConfigVersionRepository appConfigVersionRepository;

    /**
     * 应用分页查询：组织数据范围条件在服务层统一追加。
     */
    public org.springframework.data.domain.Page<App> pageApps(String searchText, String hostId, String orgId,
            org.springframework.data.domain.Pageable pageable) {
        Spec<App> q = Spec.of();
        if (StrUtil.isNotBlank(searchText)) {
            q.orLike(searchText, "host.name", App.Fields.name, App.Fields.tag, App.Fields.remark);
        }
        if (StrUtil.isNotBlank(hostId)) {
            q.eq("host.id", hostId);
        }
        if (StrUtil.isNotBlank(orgId)) {
            q.eq("sysOrg.id", orgId);
        }
        io.github.jiangood.docker.base.OrgAccessTool.applyScope(q);
        return appRepository.findAll(q, pageable);
    }

    /**
     * 按 id 读取应用并校验组织数据权限。
     */
    public App requireAccessibleApp(String id) {
        App app = appRepository.findById(id).orElse(null);
        Assert.notNull(app, "应用不存在");
        io.github.jiangood.docker.base.OrgAccessTool.assertAccess(app.getSysOrg());
        return app;
    }

    /**
     * 保存应用：新建走 create，编辑走 update。
     */
    @Transactional
    public App saveApp(App input) {
        // 前端未选择组织机构时会提交空对象 {}，此时 id 为空，需归一为 null，
        // 否则 Hibernate 会把空对象当作未保存的瞬态实体而报错
        if (input.getSysOrg() == null || StrUtil.isBlank(input.getSysOrg().getId())) {
            input.setSysOrg(null);
        }
        if (StrUtil.isBlank(input.getId())) {
            return create(input);
        }
        App db = appRepository.findById(input.getId()).orElse(null);
        Assert.notNull(db, "应用不存在");
        db.setName(input.getName());
        db.setSysOrg(input.getSysOrg());
        db.setTag(input.getTag());
        db.setHost(input.getHost());
        db.setImageUrl(input.getImageUrl());
        db.setImageTag(input.getImageTag());
        db.setAutoDeploy(input.getAutoDeploy());
        db.setConfig(input.getConfig());
        db.setRemark(input.getRemark());
        return db;
    }

    // ---------------- 容器转为应用 ----------------

    /**
     * 按容器 inspect 结果生成「转为应用」的预填应用。
     * <p>
     * 只读容器，不改动任何运行状态；端口 / 目录 / 环境变量 / 标签 / 设备请求等尽量还原，
     * 无法还原的配置以 warnings 返回给前端提示。
     */
    public ConvertToAppVo draftFromContainer(Host host, String containerId) {
        Assert.notNull(host, "主机不存在");
        Assert.hasText(containerId, "containerId 不能为空");

        DockerClient client = dockerManager.getClient(host);
        try {
            InspectContainerResponse inspect = dockerManager.callWithTimeout(CONTAINER_INSPECT_TIMEOUT,
                    "读取容器 " + containerId,
                    () -> client.inspectContainerCmd(containerId).exec());
            return buildDraft(host, inspect, client);
        } finally {
            IOUtils.closeQuietly(client);
        }
    }

    /**
     * 把一个已经存在的容器登记为平台应用（不重启容器）。
     * <p>
     * 只接受用户可编辑的字段（名称 / 镜像 / 组织 / 备注 / 容器配置），主机与容器 id
     * 一律以服务端参数为准，避免前端伪造其它主机或容器。新应用通过
     * {@link App#getAdoptedContainerId()} 关联当前容器，下一次部署成功后自动清空。
     */
    @Transactional
    public App convertToApp(App input, Host host, String containerId) {
        Assert.notNull(input, "应用信息不能为空");
        Assert.notNull(host, "主机不存在");
        Assert.hasText(containerId, "containerId 不能为空");

        DockerClient client = dockerManager.getClient(host);
        InspectContainerResponse inspect;
        try {
            inspect = dockerManager.callWithTimeout(CONTAINER_INSPECT_TIMEOUT,
                    "读取容器 " + containerId,
                    () -> client.inspectContainerCmd(containerId).exec());
        } finally {
            IOUtils.closeQuietly(client);
        }

        String containerName = firstNameFromInspect(inspect.getName());
        String name = StrUtil.trim(input.getName());
        if (StrUtil.isBlank(name)) {
            name = deriveAppName(containerName, input.getImageUrl());
        }
        Assert.isTrue(StrUtil.isNotBlank(name) && Character.isLetter(name.charAt(0)),
                "应用名称必须以字母开头");
        Assert.isTrue(!appRepository.existsByName(name), "应用名称已存在：" + name);

        ContainerConfig cfg = inspect.getConfig();
        String managedName = cfg == null || cfg.getLabels() == null ? null : cfg.getLabels().get("app.name");
        if (StrUtil.isNotBlank(managedName) && appRepository.existsByName(managedName)) {
            throw new BusinessException("该容器已由应用「" + managedName + "」管理，无需重复转换");
        }
        if (StrUtil.isNotBlank(containerName) && !containerName.equals(name)
                && appRepository.existsByName(containerName)) {
            throw new BusinessException("容器名「" + containerName
                    + "」已被其它应用占用，转换为其它名称会导致两个应用管理同一容器，请先处理该应用");
        }

        App app = new App();
        app.setName(name);
        app.setHost(host);
        app.setImageUrl(StrUtil.trimToNull(input.getImageUrl()));
        Assert.hasText(app.getImageUrl(), "镜像地址不能为空");
        app.setImageTag(StrUtil.blankToDefault(StrUtil.trimToNull(input.getImageTag()), LATEST_TAG));
        app.setSysOrg(input.getSysOrg());
        app.setRemark(input.getRemark());
        App.AppConfig config = input.getConfig() == null ? new App.AppConfig() : input.getConfig();
        normalizeConfig(config);
        app.setConfig(config);
        // 先按容器 id 关联：旧容器没有 app.name 标签、名称也可能被用户改过
        app.setAdoptedContainerId(inspect.getId());

        return saveApp(app);
    }

    private ConvertToAppVo buildDraft(Host host, InspectContainerResponse inspect, DockerClient client) {
        ConvertToAppVo vo = new ConvertToAppVo();
        vo.setContainerId(inspect.getId());
        String containerName = firstNameFromInspect(inspect.getName());
        vo.setContainerName(containerName);
        if (inspect.getState() != null) {
            vo.setContainerState(inspect.getState().getStatus());
        }

        List<String> warnings = vo.getWarnings();
        ContainerConfig cfg = inspect.getConfig();
        HostConfig hc = inspect.getHostConfig();

        String imageRef = resolveImageRef(client, inspect, cfg, warnings);
        String imageUrl = "";
        String imageTag = LATEST_TAG;
        if (StrUtil.isNotBlank(imageRef)) {
            if (imageRef.contains("@")) {
                imageUrl = StrUtil.subBefore(imageRef, "@", false);
                warnings.add("容器使用 digest 固定镜像，应用只保存 tag，已按 latest 处理");
            } else if (!imageRef.startsWith("sha256:")) {
                imageUrl = ImageUrlUtils.repoOf(imageRef);
                imageTag = StrUtil.blankToDefault(ImageUrlUtils.tagOf(imageRef), LATEST_TAG);
            }
        }

        App app = new App();
        app.setHost(host);
        app.setName(deriveAppName(containerName, imageUrl));
        app.setImageUrl(imageUrl);
        app.setImageTag(imageTag);

        App.AppConfig config = new App.AppConfig();
        if (hc != null) {
            config.setNetworkMode(StrUtil.blankToDefault(hc.getNetworkMode(), "bridge"));
            // extraHosts 在应用里是空格分隔的一行文本
            if (hc.getExtraHosts() != null && hc.getExtraHosts().length > 0) {
                config.setExtraHosts(String.join(" ", hc.getExtraHosts()));
            }
            String networkMode = hc.getNetworkMode();
            if (networkMode != null && networkMode.startsWith("container:")) {
                warnings.add("容器共享了其他容器的网络命名空间（" + networkMode + "），重新部署后需确保目标容器仍存在");
            } else if (StrUtil.isNotBlank(networkMode)
                    && !"bridge".equals(networkMode) && !"host".equals(networkMode)
                    && !"none".equals(networkMode) && !"default".equals(networkMode)) {
                warnings.add("容器使用自定义网络「" + networkMode
                        + "」，应用不会创建网络，重新部署前需确保该网络仍然存在");
            }
            RestartPolicy rp = hc.getRestartPolicy();
            if (rp != null && StrUtil.isNotBlank(rp.getName()) && !"no".equals(rp.getName())) {
                String policy = rp.getName();
                if (rp.getMaximumRetryCount() != null && rp.getMaximumRetryCount() > 0) {
                    policy = policy + ":" + rp.getMaximumRetryCount();
                }
                if (!"on-failure:5".equals(policy)) {
                    warnings.add("容器重启策略为 " + policy + "，平台应用统一使用 on-failure:5，重新部署后会改为该值");
                }
            }
            if (hc.getDeviceRequests() != null && !hc.getDeviceRequests().isEmpty()) {
                for (DeviceRequest dr : hc.getDeviceRequests()) {
                    App.DeviceRequest item = new App.DeviceRequest();
                    item.setDriver(dr.getDriver());
                    item.setCount(dr.getCount());
                    item.setCapabilities(dr.getCapabilities());
                    config.getDeviceRequests().add(item);
                }
            }
        }
        config.setPorts(portsOf(inspect));
        config.setBinds(bindsOf(inspect, warnings));
        config.setEnvs(envsOf(cfg));
        config.setLabels(labelsOf(cfg, warnings));

        if (cfg != null && cfg.getLabels() != null
                && cfg.getLabels().containsKey(HostAgentService.LABEL_AGENT)) {
            warnings.add("该容器是「主机 Agent」辅助容器，转为应用后可能与 Agent 的部署 / 更新功能冲突");
        }

        if (cfg != null) {
            String[] cmd = cfg.getCmd();
            if (cmd != null && cmd.length > 0) {
                boolean spaced = Arrays.stream(cmd).anyMatch(s -> s != null && s.contains(" "));
                if (spaced) {
                    warnings.add("启动命令包含带空格的参数，应用按空格拆分保存，重新部署后可能改变语义");
                }
                config.setCmd(String.join(" ", cmd));
            }
            if (cfg.getEntrypoint() != null && cfg.getEntrypoint().length > 0) {
                warnings.add("容器使用自定义 entrypoint（" + String.join(" ", cfg.getEntrypoint())
                        + "），应用配置不支持 entrypoint，重新部署时以镜像默认值为准");
            }

            List<String> unsupported = new ArrayList<>();
            if (StrUtil.isNotBlank(cfg.getHostName())) {
                unsupported.add("hostname=" + cfg.getHostName());
            }
            if (StrUtil.isNotBlank(cfg.getUser())) {
                unsupported.add("user=" + cfg.getUser());
            }
            if (StrUtil.isNotBlank(cfg.getWorkingDir())) {
                unsupported.add("workingDir=" + cfg.getWorkingDir());
            }
            if (!unsupported.isEmpty()) {
                warnings.add("以下配置不在应用配置中，重新部署时不会保留：" + String.join("，", unsupported));
            }
        }
        app.setConfig(config);
        vo.setApp(app);

        String managedName = cfg == null || cfg.getLabels() == null ? null : cfg.getLabels().get("app.name");
        if (StrUtil.isNotBlank(managedName) && appRepository.existsByName(managedName)) {
            vo.setManagedAppName(managedName);
            warnings.add("该容器已由应用「" + managedName + "」管理，无需重复转换");
        } else {
            if (StrUtil.isNotBlank(managedName)) {
                warnings.add("容器带有平台标签 app.name=" + managedName
                        + "，但应用记录已不存在，转换后可直接恢复管理");
            }
            if (StrUtil.isNotBlank(containerName) && !containerName.equals(app.getName())
                    && appRepository.existsByName(containerName)) {
                // 容器名与应用名不同时，若已有同名应用，两个应用会同时按名称命中这个容器
                vo.setManagedAppName(containerName);
                warnings.add("已存在与容器同名的应用「" + containerName
                        + "」，为避免两个应用管理同一容器，请先处理该应用");
            } else {
                if (StrUtil.isNotBlank(app.getName()) && appRepository.existsByName(app.getName())) {
                    warnings.add("应用名称「" + app.getName() + "」已被占用，请修改名称");
                }
                if (StrUtil.isNotBlank(containerName) && !containerName.equals(app.getName())) {
                    warnings.add("容器名不符合应用名规则（需字母开头），已自动改为「" + app.getName()
                            + "」，平台仍按容器 ID 接管");
                }
            }
        }

        return vo;
    }

    /**
     * 解析容器使用的镜像引用：优先 config.image，容器按镜像 ID 启动时从本地镜像的 RepoTags 兜底。
     */
    private String resolveImageRef(DockerClient client, InspectContainerResponse inspect,
                                   ContainerConfig cfg, List<String> warnings) {
        String ref = cfg == null ? null : StrUtil.trimToNull(cfg.getImage());
        if (StrUtil.isNotBlank(ref) && !ref.startsWith("sha256:")) {
            return ref;
        }
        try {
            var image = client.inspectImageCmd(inspect.getImageId()).exec();
            if (image.getRepoTags() != null) {
                for (String tag : image.getRepoTags()) {
                    if (StrUtil.isNotBlank(tag) && !"<none>:<none>".equals(tag)) {
                        return tag;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("读取容器 {} 的镜像信息失败: {}", inspect.getId(), e.getMessage());
        }
        warnings.add("无法确定容器镜像的仓库与版本（可能是本地构建的镜像），请手动填写镜像地址与版本");
        return ref;
    }

    /** 容器名称去掉 inspect 返回值的前导斜杠。 */
    private static String firstNameFromInspect(String name) {
        if (name == null) {
            return "";
        }
        return name.startsWith("/") ? name.substring(1) : name;
    }

    /**
     * 由容器名推导应用名：平台要求字母开头，容器名以数字等开头时补 {@code app-} 前缀；
     * 容器名没有可用字符时退回镜像名，仍为空则用 app。
     */
    private static String deriveAppName(String containerName, String imageUrl) {
        String name = StrUtil.trim(StrUtil.nullToEmpty(containerName));
        if (StrUtil.isNotBlank(name)) {
            return Character.isLetter(name.charAt(0)) ? name : "app-" + name;
        }
        String last = StrUtil.nullToEmpty(imageUrl).split("@")[0];
        last = last.substring(last.lastIndexOf('/') + 1);
        int colon = last.lastIndexOf(':');
        if (colon >= 0) {
            last = last.substring(0, colon);
        }
        last = StrUtil.trim(last);
        if (StrUtil.isBlank(last)) {
            return "app";
        }
        return Character.isLetter(last.charAt(0)) ? last : "app-" + last;
    }

    /**
     * 端口映射：以 HostConfig.portBindings 为准，未绑定的声明端口也保留（重建时会继续暴露）。
     */
    private static List<App.PortBinding> portsOf(InspectContainerResponse inspect) {
        Map<String, App.PortBinding> ports = new LinkedHashMap<>();

        HostConfig hc = inspect.getHostConfig();
        if (hc != null && hc.getPortBindings() != null && hc.getPortBindings().getBindings() != null) {
            for (Map.Entry<ExposedPort, Ports.Binding[]> entry : hc.getPortBindings().getBindings().entrySet()) {
                ExposedPort ep = entry.getKey();
                Ports.Binding[] bindings = entry.getValue();
                if (bindings == null || bindings.length == 0) {
                    portBinding(ports, ep, null);
                } else {
                    for (Ports.Binding binding : bindings) {
                        portBinding(ports, ep, parsePort(binding.getHostPortSpec()));
                    }
                }
            }
        }
        ContainerConfig cfg = inspect.getConfig();
        if (cfg != null && cfg.getExposedPorts() != null) {
            for (ExposedPort ep : cfg.getExposedPorts()) {
                portBinding(ports, ep, null);
            }
        }
        return new ArrayList<>(ports.values());
    }

    private static void portBinding(Map<String, App.PortBinding> ports, ExposedPort ep, Integer publicPort) {
        if (ep == null) {
            return;
        }
        String protocol = ep.getProtocol() == null ? "tcp" : ep.getProtocol().toString();
        String key = ep.getPort() + "/" + protocol;
        App.PortBinding binding = ports.computeIfAbsent(key, k -> {
            App.PortBinding item = new App.PortBinding();
            item.setPrivatePort(ep.getPort());
            item.setProtocol(protocol);
            return item;
        });
        if (publicPort != null) {
            binding.setPublicPort(publicPort);
        }
    }

    private static Integer parsePort(String spec) {
        if (StrUtil.isBlank(spec)) {
            return null;
        }
        try {
            return Integer.parseInt(spec.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 目录挂载：只保留 bind 类型；命名卷无法用应用的文件映射表达，跳过并提示。
     */
    private static List<App.BindConfig> bindsOf(InspectContainerResponse inspect, List<String> warnings) {
        List<App.BindConfig> binds = new ArrayList<>();
        List<String> namedVolumes = new ArrayList<>();
        if (inspect.getMounts() == null) {
            return binds;
        }
        for (Mount mount : inspect.getMounts()) {
            String destination = mount.getDestination() == null ? null : mount.getDestination().getPath();
            if (StrUtil.isBlank(destination)) {
                continue;
            }
            if (StrUtil.isNotBlank(mount.getName())) {
                namedVolumes.add(mount.getName() + " → " + destination);
                continue;
            }
            if (StrUtil.isBlank(mount.getSource())) {
                continue;
            }
            App.BindConfig bind = new App.BindConfig();
            bind.setPublicVolume(mount.getSource());
            bind.setPrivateVolume(destination);
            bind.setReadOnly(mount.getRW() == null ? null : !mount.getRW());
            binds.add(bind);
        }
        if (!namedVolumes.isEmpty()) {
            warnings.add("容器使用了命名卷（" + String.join("，", namedVolumes)
                    + "），应用配置只支持主机目录挂载，重新部署后不会复用这些卷");
        }
        return binds;
    }

    private static List<App.EnvVar> envsOf(ContainerConfig cfg) {
        List<App.EnvVar> envs = new ArrayList<>();
        if (cfg == null || cfg.getEnv() == null) {
            return envs;
        }
        for (String item : cfg.getEnv()) {
            if (StrUtil.isBlank(item)) {
                continue;
            }
            int eq = item.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            App.EnvVar env = new App.EnvVar();
            env.setName(item.substring(0, eq));
            env.setValue(item.substring(eq + 1));
            envs.add(env);
        }
        return envs;
    }

    /**
     * 容器标签：跳过平台编排标签与 Compose 自身标签，其余按用户标签导入。
     */
    private static List<App.Label> labelsOf(ContainerConfig cfg, List<String> warnings) {
        List<App.Label> labels = new ArrayList<>();
        if (cfg == null || cfg.getLabels() == null) {
            return labels;
        }
        boolean compose = false;
        for (Map.Entry<String, String> entry : cfg.getLabels().entrySet()) {
            String key = entry.getKey();
            if (StrUtil.isBlank(key) || "app.name".equals(key)) {
                continue;
            }
            if (key.startsWith("com.docker.compose.")) {
                compose = true;
                continue;
            }
            App.Label label = new App.Label();
            label.setName(key);
            label.setValue(entry.getValue());
            labels.add(label);
        }
        if (compose) {
            warnings.add("容器由 Docker Compose 创建，Compose 自身标签不会导入；重新部署后该容器将不再属于原 Compose 项目");
        }
        return labels;
    }

    /**
     * 提交部署任务。部署互斥锁在请求线程同步获取：同一应用正在部署时直接拒绝，
     * 避免多个 @Async 部署线程同时操作同一个应用。
     */
    public void deploy(App app) {
        deploy(app, false, DeployTrigger.MANUAL);
    }

    public void deploy(App app, boolean forcePull) {
        deploy(app, forcePull, DeployTrigger.MANUAL);
    }

    public void deploy(App app, boolean forcePull, DeployTrigger trigger) {
        Assert.notNull(app, "应用不存在");
        String appId = app.getId();
        Assert.hasText(appId, "应用不存在");
        if (!tryAcquireDeploy(appId)) {
            throw new BusinessException("应用「" + StrUtil.blankToDefault(app.getName(), appId)
                    + "」正在部署中，请等待本次部署结束");
        }
        try {
            dispatchDeployLocked(app, forcePull, trigger, null);
        } catch (RuntimeException e) {
            releaseDeploy(appId);
            throw e;
        }
    }

    /**
     * 调用方已持有部署锁（deployingList 中已登记该应用 id）。
     * 先在请求线程落盘部署记录，再提交给统一长任务执行器异步执行。
     */
    private void dispatchDeployLocked(App app, boolean forcePull, DeployTrigger trigger, Host migrationTargetHost) {
        Assert.notNull(app, "应用不存在");
        String appId = app.getId();
        Assert.hasText(appId, "应用不存在");

        // 保存应用最新字段（例如自动部署时更新的 imageTag），并重新加载关联对象
        app.setUpdateTime(LocalDateTime.now());
        appRepository.save(app);
        App latest = appRepository.findById(appId)
                .orElseThrow(() -> new BusinessException("应用不存在"));

        DeployLog deployLog = new DeployLog();
        deployLog.setAppId(latest.getId());
        deployLog.setAppName(latest.getName());
        deployLog.setImageTag(latest.getImageTag());
        deployLog.setTriggerType(trigger == null ? DeployTrigger.MANUAL : trigger);
        DeployLog savedLog = deployLogRepository.saveAndFlush(deployLog);

        try {
            taskRunner.submit(savedLog.getId(), SysTaskLog.TYPE_DEPLOY,
                    latest.getName() + " · 部署", "app:view",
                    () -> doDeploy(latest, forcePull, trigger, migrationTargetHost, savedLog));
        } catch (RuntimeException e) {
            // 任务未能进入执行器：部署记录补成失败终态，调用方会释放部署锁
            try {
                savedLog.setSuccess(false);
                savedLog.setCompleteTime(LocalDateTime.now());
                deployLogRepository.save(savedLog);
            } catch (Exception ex) {
                log.warn("保存部署失败记录时出错，deployLogId={} {}", savedLog.getId(), ex.getMessage());
            }
            throw e;
        }
    }

    private boolean tryAcquireDeploy(String appId) {
        return StrUtil.isNotBlank(appId) && deployingList.add(appId);
    }

    private void releaseDeploy(String appId) {
        if (StrUtil.isNotBlank(appId)) {
            deployingList.remove(appId);
        }
    }

    /**
     * 部署应用。
     * <p>
     * 调用方必须先通过 deploy / migrateApp 获取部署锁（{@link #tryAcquireDeploy(String)}），
     * 本方法在 finally 中释放锁。
     *
     * @param forcePull           是否强制从仓库拉取镜像；为 false 时若本地已存在同名镜像则跳过拉取，直接使用本地镜像。
     *                            但 {@code latest} 是可变标签，本地同名镜像无法证明是最新内容，因此总是重新拉取
     * @param trigger             本次部署的触发方式，仅用于写部署记录，便于在「部署日志」里区分来源
     * @param migrationTargetHost 非空表示迁移部署：新容器先部署到目标主机，成功后再切换应用的主机归属并清理原主机容器
     */
    private void doDeploy(App app, boolean forcePull, DeployTrigger trigger, Host migrationTargetHost,
            DeployLog deployLog) throws Exception {
        String appId = app == null ? null : app.getId();
        boolean migration = migrationTargetHost != null;
        DockerClient client = null;
        boolean success = false;
        String error = null;
        // 失败回滚用：已创建的新容器与已停止/改名的旧容器
        String newContainerId = null;
        List<DeploymentBackupSupport.Backup> backups = new ArrayList<>();
        try {
            Assert.notNull(app, "应用不存在");
            Assert.hasText(appId, "应用不存在");

            // 任务线程内重新加载应用，确保拿到最新配置与关联对象
            app = appRepository.findById(appId).orElse(null);
            Assert.notNull(app, "应用不存在");

            Host oldHost = app.getHost();
            // 迁移部署在成功前不修改数据库中的主机归属，这里用目标主机执行所有 docker 操作
            final Host host = migration ? migrationTargetHost : app.getHost();
            Assert.notNull(host, "应用未绑定主机");

            if (migration) {
                fileLog.info("迁移部署阶段开始，原主机：{}，目标主机：{}", oldHost.getName(), host.getName());
            } else {
                fileLog.info("部署阶段开始");
            }

            // 镜像：tag 为空时按 latest 处理
            String tag = StrUtil.blankToDefault(app.getImageTag(), LATEST_TAG);
            String repo = StrUtil.blankToDefault(ImageUrlUtils.repoOf(app.getImageUrl()), app.getImageUrl());
            String image = ImageUrlUtils.full(repo, tag);

            client = getClient(host, app.getImageUrl());
            // 供 lambda 捕获：client 在 try 里赋值，本身不是 effectively final
            final DockerClient dc = client;


            // latest 是可变标签：同样的 tag 可能已经指向新镜像，跳过拉取会继续用旧内容，
            // 构建成功后的自动部署尤其如此，因此无论是否勾选强制拉取都要重新拉取。
            boolean mutableTag = LATEST_TAG.equals(tag);
            boolean localExists = imageExists(client, image);
            if (!forcePull && !mutableTag && localExists) {
                fileLog.info("本地已存在镜像 {}，跳过拉取（如需更新请勾选强制拉取）", image);
            } else {
                if (mutableTag && !forcePull) {
                    fileLog.info("镜像 {} 使用可变标签 latest，强制重新拉取", image);
                } else {
                    fileLog.info("开始拉取镜像 {}", image);
                }
                // 回调的 key 必须是本次部署的日志 key：DefaultCallback 在 docker 流线程上
                // 重新绑定 MDC，传裸 id 会把拉取进度写到 task/ 之外的 {id}.log，部署日志里看不到。
                client.pullImageCmd(image)
                        .exec(new DefaultCallback<PullResponseItem>("task/" + deployLog.getId()))
                        .awaitCompletion();
                fileLog.info("拉取完成 {}", image);
            }


            fileLog.info("开始部署镜像 {}", image);
            App.AppConfig cfg = app.getConfig();

            // 端口 / 卷完全以应用配置为准：镜像声明只在新建应用时作为默认值，用户可以自由增删改
            List<String> portSpecs = portsFromConfig(cfg);
            List<String> volumePaths = volumesFromConfig(cfg);

            // 先把新容器的完整配置准备好（包含端口解析、目录探测），再碰旧容器；
            // 这样配置错误不会导致旧容器已经被停/删。
            HostConfig hostConfig = new HostConfig();

            // 网络、 端口
            List<ExposedPort> exposedPorts = new ArrayList<>();
            boolean hasPublishedPorts = false;
            String configuredNetworkMode = StrUtil.blankToDefault(cfg.getNetworkMode(), "bridge");
            {
                if (StrUtil.isNotBlank(cfg.getNetworkMode())) {
                    hostConfig.withNetworkMode(cfg.getNetworkMode());
                }

                // 仅桥接模式下使用端口映射
                if (StrUtil.isBlank(cfg.getNetworkMode()) || cfg.getNetworkMode().equals("bridge")) {
                    Ports ports = new Ports();

                    for (String spec : portSpecs) {
                        ExposedPort e = ExposedPort.parse(spec);
                        exposedPorts.add(e);

                        App.PortBinding binding = findPortBinding(cfg, e);
                        if (binding != null && binding.getPublicPort() != null) {
                            ports.bind(e, Ports.Binding.bindPort(binding.getPublicPort()));
                            hasPublishedPorts = true;
                        }
                    }

                    hostConfig.withPortBindings(ports);
                }

            }


            // 文件路径绑定：按应用配置挂载
            List<Bind> binds = new ArrayList<>();

            for (String path : volumePaths) {
                App.BindConfig bindConfig = findBindConfig(cfg, path);
                if (bindConfig == null || StrUtil.isBlank(bindConfig.getPublicVolume())) {
                    continue;
                }
                // /host:/container:ro
                AccessMode accessMode = Boolean.TRUE.equals(bindConfig.getReadOnly()) ? AccessMode.ro : AccessMode.rw;
                binds.add(new Bind(bindConfig.getPublicVolume(), new Volume(path), accessMode));
            }
            hostConfig.withBinds(binds);

            // 本机部署时先探测 bind 源目录：目录若位于无响应的网络存储（NFS 等）上，宿主机内核会把
            // stat 阻塞成 D 状态，docker start 也跟着永远不返回。远端主机看不到对方的文件系统，
            // 只能靠下面启动命令的超时兜底。
            if (host == null || host.isLocalDocker()) {
                checkBindSources(binds);
            }


            // 环境变量
            List<String> envs = new ArrayList<>();
            if (cfg.getEnvs() != null) {
                for (App.EnvVar e : cfg.getEnvs()) {
                    if (e == null || StrUtil.isBlank(e.getName())) {
                        continue;
                    }
                    envs.add(e.getName() + "=" + StrUtil.nullToEmpty(e.getValue()));
                }
            }

            // 用户自定义 labels（docker run --label）：先放用户标签，再放平台编排标签，
            // 保证 app.name 等平台标签不被覆盖（应用容器按 app.name 查找/启停/删除）
            Map<String, String> labels = new HashMap<>();
            if (cfg.getLabels() != null) {
                for (App.Label l : cfg.getLabels()) {
                    if (l == null || StrUtil.isBlank(l.getName())) {
                        continue;
                    }
                    labels.put(l.getName(), StrUtil.nullToEmpty(l.getValue()));
                }
                if (!labels.isEmpty()) {
                    fileLog.info("用户自定义 labels={}", labels);
                }
            }
            labels.putAll(dockerManager.getAppLabelFilter(app.getName()));


            // 是否自动启动
            hostConfig.withRestartPolicy(RestartPolicy.onFailureRestart(5));

            hostConfig.withPrivileged(true);


            // 设备请求（GPU 等）：直接透传 HostConfig.DeviceRequests
            if (cfg.getDeviceRequests() != null && !cfg.getDeviceRequests().isEmpty()) {
                List<DeviceRequest> deviceRequests = cfg.getDeviceRequests().stream()
                        .filter(Objects::nonNull)
                        .map(r -> new DeviceRequest()
                                .withDriver(r.getDriver())
                                .withCount(r.getCount())
                                .withCapabilities(r.getCapabilities() != null && !r.getCapabilities().isEmpty()
                                        ? r.getCapabilities() : List.of(List.of("gpu"))))
                        .toList();
                hostConfig.withDeviceRequests(deviceRequests);
                fileLog.info("设备请求 {}", deviceRequests);
            }


            // hosts，ip域名映射, 支持两种格式， 1. ip 域名 2.域名:ip
            String hosts = cfg.getExtraHosts();
            if (StrUtil.isNotBlank(hosts)) {
                List<String> list = StrUtil.splitTrim(hosts, " ");
                fileLog.info("hosts={}", list);
                hostConfig.withExtraHosts(list.toArray(new String[list.size()]));
            }


            // cpu，限制

            // 日志限制
            LogConfig logConfig = new LogConfig(LogConfig.LoggingType.DEFAULT, new HashMap<>());
            logConfig.getConfig().put("max-size", "200m");
            hostConfig.withLogConfig(logConfig);


            fileLog.info("主机配置{}", hostConfig.getBinds());

            // 无公网端口映射（bridge 且未发布端口）时可以先起新容器并做健康检查，再切换旧容器（滚动部署）；
            // 有公网端口时无法同时占用同一宿主端口，仍走「停旧 → 建新」并在失败时回滚旧容器。
            List<Container> containers = getContainer(app, client);
            boolean rollingStart = !hasPublishedPorts
                    && ("bridge".equalsIgnoreCase(configuredNetworkMode) || StrUtil.isBlank(cfg.getNetworkMode()));
            String containerName = app.getName();
            if (rollingStart) {
                containerName = "rollout-" + StrUtil.subPre(appId, 8) + "-"
                        + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
                fileLog.info("未发布公网端口，采用先启动新容器再切换的滚动部署方式");
            } else {
                // 旧容器暂不删除：先停止并改名为备份（释放容器名与端口），新容器启动成功后再清理。
                // 新容器创建/启动失败时，删除新容器并把旧容器改回原名、恢复运行。
                deployBackupSupport.backup(client, containers, appId, backups, fileLog);
            }

            CreateContainerCmd containerCmd = client.createContainerCmd(image);
            containerCmd
                    .withName(containerName)
                    .withLabels(labels)
                    .withHostConfig(hostConfig)
                    .withExposedPorts(exposedPorts) // 使用应用配置中的端口
                    .withEnv(envs);

            String cmd = app.getConfig().getCmd();
            if (StrUtil.isNotEmpty(cmd)) {
                List<String> cmds = StrUtil.splitTrim(cmd, " ");
                containerCmd.withCmd(cmds);
            }


            CreateContainerResponse response = containerCmd.exec();


            fileLog.info("创建容器{}", response);

            String containerId = response.getId();
            newContainerId = containerId;

            // 先打日志再启动：宿主机存储卡住时 start 不会返回，日志停在哪一步就是卡在哪一步
            fileLog.info("开始启动容器 {}", containerId);
            try {
                dockerManager.callWithTimeout(CONTAINER_START_TIMEOUT, "启动容器 " + containerId, () -> {
                    dc.startContainerCmd(containerId).exec();
                    return null;
                });
            } catch (IllegalStateException e) {
                throw new IllegalStateException(e.getMessage()
                        + "。宿主机很可能卡在 bind 挂载（" + hostConfig.getBinds() + "）或 docker 守护进程无响应，"
                        + "请登录宿主机检查该目录所在存储（如 NFS 挂载）与 docker 状态", e);
            }

            fileLog.info("启动容器");

            // 配置了健康检查命令时，新容器启动后先验证，失败会抛出并由 catch 回滚到旧容器
            runHealthCheck(dc, containerId, cfg);

            if (rollingStart) {
                // 新容器已健康：停止并备份旧容器，再把新容器改回应用正式名称
                deployBackupSupport.backup(client, containers, appId, backups, fileLog);
                final String officialName = app.getName();
                fileLog.info("新容器切换为正式名称 {}", officialName);
                dockerManager.callWithTimeout(CONTAINER_REMOVE_TIMEOUT, "重命名新容器 " + containerId, () -> {
                    dc.renameContainerCmd(containerId).withName(officialName).exec();
                    return null;
                });
            }

            // 目标主机新容器已启动后再切换数据库归属，避免未部署成功就改掉 app.host
            if (migration) {
                App latest = appRepository.findById(appId)
                        .orElseThrow(() -> new IllegalStateException("应用不存在"));
                latest.setHost(migrationTargetHost);
                latest.setUpdateTime(LocalDateTime.now());
                appRepository.saveAndFlush(latest);
                app.setHost(migrationTargetHost);
            }

            // 新容器已经启动并完成必要的主机归属切换，本次部署视为成功；后续旧容器清理均为尽力而为。
            success = true;
            recordConfigVersion(app, trigger, tag);

            if (migration) {
                fileLog.info("应用已切换到目标主机：{}", migrationTargetHost.getName());
            }

            // 新容器已运行，清理目标主机上的旧容器备份；清理失败不推翻本次部署，只记录告警。
            deployBackupSupport.removeBackups(client, backups, fileLog);
            backups.clear();

            // 迁移成功后清理原主机上的旧容器（清理失败不影响迁移结果，日志中会保留痕迹）
            if (migration && oldHost != null && !oldHost.getId().equals(migrationTargetHost.getId())) {
                removeContainersOnHostQuietly(oldHost, app);
            }

            fileLog.info("部署阶段结束");
        } catch (Exception e) {
            error = StrUtil.blankToDefault(e.getMessage(), "部署失败");
            fileLog.error("部署失败", e);
            if (!success) {
                // 回滚：先删掉本次创建的新容器，再把旧容器改回原名并恢复运行
                if (StrUtil.isNotBlank(newContainerId) && client != null) {
                    deployBackupSupport.removeQuietly(client, newContainerId, "本次创建的新容器", fileLog);
                }
                if (client != null && !backups.isEmpty()) {
                    deployBackupSupport.restore(client, backups, fileLog);
                }
            }
        } finally {
            // 各收尾步骤互相隔离，保证某一步失败不会导致部署标记永远停在运行中。
            try {
                // 部署成功说明新容器已经写入平台标签，接管容器 id 不再需要
                if (success) {
                    try {
                        App latest = appRepository.findById(appId).orElse(null);
                        if (latest != null && StrUtil.isNotBlank(latest.getAdoptedContainerId())) {
                            latest.setAdoptedContainerId(null);
                            appRepository.save(latest);
                        }
                    } catch (Exception e) {
                        log.warn("清理应用 {} 的接管容器 id 失败", appId, e);
                    }
                }
                if (deployLog != null) {
                    deployLog.setSuccess(success);
                    deployLog.setCompleteTime(LocalDateTime.now());
                    try {
                        deployLogRepository.save(deployLog);
                    } catch (Exception e) {
                        log.error("保存部署记录失败，appId={}，deployLogId={}", appId, deployLog.getId(), e);
                    }
                }
            } finally {
                IOUtils.closeQuietly(client);
                releaseDeploy(appId);
            }
        }
        if (!success) {
            throw new IllegalStateException(error);
        }
    }

    /**
     * 迁移成功后清理原主机上的旧容器。仅记录日志，失败不影响迁移结果。
     */
    private void removeContainersOnHostQuietly(Host host, App app) {
        DockerClient oldClient = null;
        try {
            oldClient = getClient(host, app.getImageUrl());
            List<Container> oldContainers = getContainer(app, oldClient);
            if (oldContainers.isEmpty()) {
                fileLog.info("原主机 {} 未找到旧容器，跳过清理", host.getName());
                return;
            }
            int stopGraceSeconds = dockerSettings.graceSeconds();
            for (Container container : oldContainers) {
                fileLog.info("清理原主机 {} 上的旧容器 {}", host.getName(), container.getNames());
                if ("running".equals(container.getState())) {
                    try {
                        DockerClient finalOldClient = oldClient;
                        dockerManager.callWithTimeout(dockerSettings.budget(), "停止原主机旧容器 " + container.getId(), () -> {
                            finalOldClient.stopContainerCmd(container.getId()).withTimeout(stopGraceSeconds).exec();
                            return null;
                        });
                    } catch (Exception e) {
                        fileLog.warn("停止原主机旧容器 {} 失败：{}", container.getId(), e.getMessage());
                    }
                }
                deployBackupSupport.removeQuietly(oldClient, container.getId(), "原主机旧容器", fileLog);
            }
        } catch (Exception e) {
            fileLog.warn("迁移成功但清理原主机 {} 的旧容器失败，请手工清理：{}", host.getName(), e.getMessage());
        } finally {
            IOUtils.closeQuietly(oldClient);
        }
    }

    /**
     * 容器内健康检查：执行配置的命令，退出码 0 视为健康；
     * 在 timeout 秒内轮询重试，超时或非 0 抛出异常触发部署回滚。
     */
    private void runHealthCheck(DockerClient client, String containerId, App.AppConfig cfg) {
        String healthCmd = StrUtil.trim(cfg.getHealthCheckCmd());
        if (StrUtil.isBlank(healthCmd)) {
            return;
        }
        int timeoutSeconds = cfg.getHealthCheckTimeoutSeconds() == null
                ? 30 : Math.max(1, cfg.getHealthCheckTimeoutSeconds());
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        fileLog.info("开始健康检查（最长 {} 秒）：{}", timeoutSeconds, healthCmd);
        String lastReason = null;
        while (true) {
            try {
                ExecCreateCmdResponse exec = client.execCreateCmd(containerId)
                        .withCmd("sh", "-c", healthCmd)
                        .withAttachStdout(true)
                        .withAttachStderr(true)
                        .exec();
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                ExecStartResultCallback callback = new ExecStartResultCallback(out, out);
                client.execStartCmd(exec.getId()).exec(callback);
                boolean completed = callback.awaitCompletion(Math.min(15, timeoutSeconds), java.util.concurrent.TimeUnit.SECONDS);
                if (!completed) {
                    try {
                        callback.close();
                    } catch (java.io.IOException ignored) {
                        // 忽略关闭流失败，下一轮会重新执行健康检查
                    }
                    lastReason = "健康检查命令执行超时";
                } else {
                    InspectExecResponse inspect = client.inspectExecCmd(exec.getId()).exec();
                    Integer exit = inspect.getExitCode();
                    if (exit != null && exit == 0) {
                        fileLog.info("健康检查通过");
                        return;
                    }
                    lastReason = "exit=" + exit + " output="
                            + StrUtil.trim(out.toString(java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                lastReason = e.getMessage();
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new IllegalStateException("健康检查失败（超过 " + timeoutSeconds + " 秒）："
                        + healthCmd + "；" + StrUtil.blankToDefault(lastReason, ""));
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("健康检查被中断", e);
            }
        }
    }

    /**
     * 部署成功后记录一份配置版本快照，用于查看历史与一键回滚。
     */
    private void recordConfigVersion(App app, DeployTrigger trigger, String imageTag) {
        try {
            List<AppConfigVersion> history =
                    appConfigVersionRepository.findByAppIdOrderByVersionNoAsc(app.getId());
            int nextVersion = history.isEmpty() || history.get(history.size() - 1).getVersionNo() == null
                    ? 1 : history.get(history.size() - 1).getVersionNo() + 1;
            AppConfigVersion version = new AppConfigVersion();
            version.setAppId(app.getId());
            version.setVersionNo(nextVersion);
            version.setAppName(app.getName());
            version.setImageUrl(app.getImageUrl());
            version.setImageTag(StrUtil.isNotBlank(imageTag) ? imageTag : app.getImageTag());
            version.setTriggerType(trigger == null ? DeployTrigger.MANUAL.name() : trigger.name());
            version.setConfigJson(JsonTool.toJson(app.getConfig()));
            appConfigVersionRepository.save(version);
        } catch (Exception e) {
            log.warn("保存应用 {} 配置版本失败: {}", app.getId(), e.getMessage());
        }
    }

    /**
     * 应用配置版本历史，最新在前。
     */
    public List<AppConfigVersion> listConfigVersions(String appId) {
        return appConfigVersionRepository.findByAppIdOrderByVersionNoDesc(appId);
    }

    /**
     * 回滚到指定配置版本：恢复该版本的镜像 tag 与容器配置，并触发一次重新部署。
     */
    public App rollbackToVersion(String appId, String versionId) {
        App app = requireApp(appId);
        AppConfigVersion version = appConfigVersionRepository.findById(versionId).orElse(null);
        Assert.notNull(version, "配置版本不存在");
        Assert.isTrue(appId.equals(version.getAppId()), "配置版本不属于该应用");
        if (!tryAcquireDeploy(appId)) {
            throw new BusinessException("应用「" + app.getName() + "」正在部署中，请等待本次部署结束");
        }
        try {
            if (StrUtil.isNotBlank(version.getImageTag())) {
                app.setImageTag(version.getImageTag());
            }
            if (StrUtil.isNotBlank(version.getConfigJson())) {
                App.AppConfig cfg = JsonTool.jsonToBean(version.getConfigJson(), App.AppConfig.class);
                normalizeConfig(cfg);
                app.setConfig(cfg);
            }
            App saved = appRepository.save(app);
            dispatchDeployLocked(saved, false, DeployTrigger.ROLLBACK, null);
            return saved;
        } catch (RuntimeException e) {
            releaseDeploy(appId);
            throw e;
        }
    }

    /**
     * 某应用的部署记录，最新在前，并标记各自是否已有独立日志文件、耗时。
     * 独立日志写在 {@code task/{id}.log}，与框架 TaskLog 的 key 保持一致。
     */
    public List<DeployLog> listDeployLogs(String appId) {
        List<DeployLog> list = deployLogRepository.findByAppIdOrderByCreateTimeDesc(appId);
        File logDir = new File(fileLogConfig.getLogPath(), "task");
        for (DeployLog log : list) {
            log.setLogExists(new File(logDir, log.getId() + ".log").exists());
            if (log.getCreateTime() != null && log.getCompleteTime() != null) {
                log.setTimeSpend(Duration.between(log.getCreateTime(), log.getCompleteTime()).toMillis());
            }
        }
        return list;
    }

    // ---------------- 部署状态 ----------------

    public boolean isDeploying(String appId) {
        return appId != null && deployingList.contains(appId);
    }

    /**
     * 本地是否已存在指定镜像（含 tag）。镜像不存在或查询失败时按不存在处理，交由后续 pull 兜底。
     */
    private boolean imageExists(DockerClient client, String image) {
        try {
            client.inspectImageCmd(image).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        } catch (Exception e) {
            fileLog.warn("查询本地镜像失败，将执行拉取: {}", image, e);
            return false;
        }
    }

    public void stop(String id) {
        assertNotDeploying(id);
        App app = appRepository.findById(id).orElse(null);
        Assert.notNull(app, "应用不存在");

        DockerClient client = dockerManager.getClient(app.getHost());
        try {
            List<Container> list = getContainer(app, client);
            int stopGraceSeconds = dockerSettings.graceSeconds();

            for (Container container : list) {
                dockerManager.callWithTimeout(dockerSettings.budget(), "停止容器 " + container.getId(), () -> {
                    client.stopContainerCmd(container.getId()).withTimeout(stopGraceSeconds).exec();
                    return null;
                });
            }
        } finally {
            IOUtils.closeQuietly(client);
        }
    }


    public void start(String id) {
        assertNotDeploying(id);
        App app = appRepository.findById(id).orElse(null);
        Assert.notNull(app, "应用不存在");

        DockerClient client = dockerManager.getClient(app.getHost());
        try {
            List<Container> list = getContainer(app, client);

            for (Container container : list) {
                client.startContainerCmd(container.getId()).exec();
            }
        } finally {
            IOUtils.closeQuietly(client);
        }
    }

    public App rename(String appId, String newName) {
        App app = appRepository.findById(appId).orElse(null);
        Assert.notNull(app, "app不存在");
        Assert.hasText(newName, "新名称不能为空");
        newName = newName.trim();
        //判断名字是否相同进行部署
        if (newName.equals(app.getName())) {
            return app;
        }
        if (!tryAcquireDeploy(appId)) {
            throw new BusinessException("应用「" + app.getName() + "」正在部署中，请等待本次部署结束");
        }
        try {
            // 改名会重建容器（旧容器名/标签与新名称不一致，先删除旧容器再按新名称部署）
            this.deleteContainer(app);
            app.setName(newName);
            App saved = appRepository.save(app);
            dispatchDeployLocked(app, false, DeployTrigger.RENAME, null);
            return saved;
        } catch (RuntimeException e) {
            releaseDeploy(appId);
            throw e;
        }
    }

    private void assertNotDeploying(String appId) {
        if (StrUtil.isNotBlank(appId) && deployingList.contains(appId)) {
            throw new BusinessException("应用正在部署中，请等待本次部署结束");
        }
    }

    /**
     * 应用对应的容器。
     * <p>
     * 正常应用按平台标签 {@code app.name} 定位；「转为应用」接管的旧容器没有该标签，
     * 因此再按容器名兜底，最后按接管时记录的容器 id 精确定位。
     */
    private List<Container> getContainer(App app, DockerClient client) {
        String name = app.getName();
        String adoptedId = app.getAdoptedContainerId();
        if (StrUtil.isNotBlank(adoptedId)) {
            List<Container> adopted = client.listContainersCmd()
                    .withIdFilter(List.of(adoptedId))
                    .withShowAll(true).exec();
            if (!adopted.isEmpty()) {
                return adopted;
            }
            // 接管的容器已不在（可能刚被重新部署替换），继续按标签 / 名称查找
        }

        Map<String, String> labels = dockerManager.getAppLabelFilter(name);
        List<Container> byLabel = client.listContainersCmd()
                .withLabelFilter(labels)
                .withShowAll(true).exec();
        if (!byLabel.isEmpty()) {
            return byLabel;
        }

        // 兼容没有平台标签的同名容器（转为应用时、标签写入之前）
        List<Container> all = client.listContainersCmd().withShowAll(true).exec();
        List<Container> matched = new ArrayList<>();
        for (Container c : all) {
            if (name.equals(firstName(c.getNames()))) {
                matched.add(c);
            }
        }
        return matched;
    }

    private static String firstName(String[] names) {
        if (names == null || names.length == 0) {
            return null;
        }
        String name = names[0];
        return name != null && name.startsWith("/") ? name.substring(1) : name;
    }


    public ContainerVo getContainerVo(App app) {
        Container container = getContainer(app);
        ContainerVo data = new ContainerVo(container);

        if (deployingList.contains(app.getId())) {
            data.setState("deploying");
            data.setStatus("部署中...");
        }


        return data;
    }

    public Container getContainer(App app) {
        DockerClient client = dockerManager.getClient(app.getHost());
        try {
            List<Container> list = getContainer(app, client);
            return list.isEmpty() ? null : list.get(0);
        } catch (Exception e) {
            throw new BusinessException("查询容器状态失败", e);
        } finally {
            IOUtils.closeQuietly(client);
        }
    }

    @Transactional
    public void deleteApp(String id) {
        assertNotDeploying(id);
        // 远程删除应用
        App app = appRepository.findById(id).orElse(null);
        Assert.notNull(app, "应用不存在");
        deleteContainer(app);

        appRepository.deleteById(id);
    }

    /**
     * 强制删除应用数据：用于容器已不可达、无法正常删除的兜底场景。
     */
    @Transactional
    public void forceDeleteApp(String id) {
        assertNotDeploying(id);
        deleteById(id);
    }


    /**
     * 该应用镜像可用的版本（来自镜像标签表），倒序。
     */
    public List<String> getImageVersions(String imageUrl) {
        return imageTagService.tags(imageUrl);
    }

    public void updateAppVersion(String id, String tag) {
        updateAppVersion(id, tag, false);
    }

    public void updateAppVersion(String id, String tag, boolean forcePull) {
        Assert.hasLength(tag, "tag不能为空");
        App app = appRepository.findById(id).orElse(null);
        Assert.notNull(app, "应用不存在");
        if (!tryAcquireDeploy(id)) {
            throw new BusinessException("应用「" + app.getName() + "」正在部署中，请等待本次部署结束");
        }
        try {
            app.setImageTag(tag);
            appRepository.save(app);
            dispatchDeployLocked(app, forcePull, DeployTrigger.MANUAL, null);
        } catch (RuntimeException e) {
            releaseDeploy(id);
            throw e;
        }
    }

    private void deleteContainer(App app) {
        DockerClient client = dockerManager.getClient(app.getHost());
        try {
            List<Container> list = getContainer(app, client);
            log.info("已有容器个数 {}", list.size());
            int stopGraceSeconds = dockerSettings.graceSeconds();

            list.forEach(c -> {
                if (c.getState().equals("running")) {
                    log.info("正在停止容器 {}", c);
                    // 与主机维度的容器操作一致：容器卡在不可中断状态时不能让请求挂满一小时
                    dockerManager.callWithTimeout(dockerSettings.budget(), "停止容器 " + c.getId(), () -> {
                        client.stopContainerCmd(c.getId()).withTimeout(stopGraceSeconds).exec();
                        return null;
                    });
                }
                log.info("正在删除容器 {}", c);
                try {
                    dockerManager.callWithTimeout(CONTAINER_REMOVE_TIMEOUT, "删除容器 " + c.getId(), () -> {
                        client.removeContainerCmd(c.getId()).exec();
                        return null;
                    });
                } catch (NotFoundException e) {
                    // 已经被删掉了，按成功处理
                    log.info("容器 {} 已不存在，跳过删除", c.getId());
                }
            });
        } finally {
            IOUtils.closeQuietly(client);
        }
    }

    public App updateConfig(String id, App.AppConfig appConfig) {
        App app = appRepository.findById(id).orElse(null);
        Assert.notNull(app, "应用不存在");
        normalizeConfig(appConfig);
        app.setConfig(appConfig);

        app = appRepository.save(app);
        return app;
    }

    /**
     * 容器配置元数据：镜像表声明的端口/卷。
     * 声明只用于新建应用时预填默认值，用户可自由增删改。
     */
    public ImageConfigMetaVo getConfigMeta(App app) {
        return buildConfigMeta(app.getImageUrl(), app.getImageTag());
    }

    /**
     * 按镜像地址 + 版本构造容器配置元数据，供新建应用 / docker run 等尚无应用记录的场景使用。
     */
    public ImageConfigMetaVo getImageConfigMeta(String imageUrl, String imageTag) {
        return buildConfigMeta(imageUrl, imageTag);
    }

    /**
     * 构造容器配置元数据：仅返回镜像标签表中声明的端口/卷，不含任何已保存的映射值。
     */
    private ImageConfigMetaVo buildConfigMeta(String imageUrl, String imageTag) {
        ImageConfigMetaVo vo = new ImageConfigMetaVo();
        vo.setImageUrl(imageUrl);

        ImageTag iv = imageTagService.find(imageUrl, imageTag).orElse(null);
        if (iv == null) {
            return vo;
        }

        if (iv.getExposedPorts() != null) {
            for (String declared : iv.getExposedPorts()) {
                ExposedPort ep = ExposedPort.parse(declared);
                ImageConfigMetaVo.PortMeta pm = new ImageConfigMetaVo.PortMeta();
                pm.setPrivatePort(ep.getPort());
                pm.setProtocol(ep.getProtocol().toString().toUpperCase());
                vo.getPorts().add(pm);
            }
        }

        if (iv.getVolumes() != null) {
            for (String declared : iv.getVolumes()) {
                ImageConfigMetaVo.VolumeMeta vm = new ImageConfigMetaVo.VolumeMeta();
                vm.setPrivateVolume(declared);
                vo.getVolumes().add(vm);
            }
        }

        return vo;
    }

    /**
     * 创建主机 docker 客户端。
     * <p>
     * 仅当镜像属于某个注册中心时才附带该注册中心的凭据，归属按镜像地址解析
     * （见 {@link RegistryService#forImageUrl}）——多注册中心并存时不能用系统默认值代替，
     * 否则镜像所在注册中心与默认值不一致就会匿名拉取，报 pull access denied。
     * <p>
     * 另一个原因：docker-java 会把客户端级凭据（registry.url/username/password）用于所有 pull，
     * 拉取 ghcr.io / Docker Hub 等公共镜像时带上注册中心账号密码会被直接拒绝（401/403）。
     */
    public DockerClient getClient(Host host, String imageUrl) {
        return dockerManager.getClient(host, registryService.forImageUrl(imageUrl));
    }

    /**
     * 部署前探测 bind 源目录是否可访问。
     * <p>
     * 返回值不参与判断：目录不存在时 docker 会自行创建，这里只借这次 stat 探测「会不会卡住」——
     * 目录位于无响应的网络存储（NFS 等）上时，stat 会阻塞在宿主机内核态，探测超时即为异常。
     */
    private void checkBindSources(List<Bind> binds) {
        for (Bind bind : binds) {
            String source = bind.getPath();
            if (StrUtil.isBlank(source)) {
                continue;
            }
            try {
                dockerManager.callWithTimeout(BIND_CHECK_TIMEOUT, "检查宿主机目录 " + source,
                        () -> new File(source).exists());
            } catch (IllegalStateException e) {
                throw new IllegalStateException(e.getMessage()
                        + "。该目录很可能位于无响应的网络存储（如 NFS）上，请先在宿主机上检查挂载状态", e);
            }
        }
    }

    private void normalizeConfig(App.AppConfig cfg) {
        if (cfg == null) {
            return;
        }
        if (cfg.getPorts() == null) {
            cfg.setPorts(new ArrayList<>());
        }
        if (cfg.getBinds() == null) {
            cfg.setBinds(new ArrayList<>());
        }
        if (cfg.getEnvs() == null) {
            cfg.setEnvs(new ArrayList<>());
        }
    }

    /**
     * 从应用配置中取出要暴露的端口（去重，格式 80/tcp）。
     */
    private static List<String> portsFromConfig(App.AppConfig cfg) {
        if (cfg == null || cfg.getPorts() == null) {
            return List.of();
        }
        return cfg.getPorts().stream()
                .filter(p -> p != null && p.getPrivatePort() != null)
                .map(p -> portKey(p.getPrivatePort(), p.getProtocol()))
                .distinct()
                .toList();
    }

    /**
     * 从应用配置中取出要挂载的容器路径（去重）。
     */
    private static List<String> volumesFromConfig(App.AppConfig cfg) {
        if (cfg == null || cfg.getBinds() == null) {
            return List.of();
        }
        return cfg.getBinds().stream()
                .filter(b -> b != null && StrUtil.isNotBlank(b.getPrivateVolume()))
                .map(App.BindConfig::getPrivateVolume)
                .distinct()
                .toList();
    }

    private App.PortBinding findPortBinding(App.AppConfig cfg, ExposedPort exposedPort) {
        if (cfg == null || cfg.getPorts() == null) {
            return null;
        }
        String key = portKey(exposedPort.getPort(), exposedPort.getProtocol().toString());
        return cfg.getPorts().stream()
                .filter(p -> p.getPrivatePort() != null && portKey(p.getPrivatePort(), p.getProtocol()).equals(key))
                .findFirst().orElse(null);
    }

    private App.BindConfig findBindConfig(App.AppConfig cfg, String privateVolume) {
        if (cfg == null || cfg.getBinds() == null) {
            return null;
        }
        String path = normalizeVolumePath(privateVolume);
        return cfg.getBinds().stream()
                .filter(b -> StrUtil.isNotBlank(b.getPrivateVolume())
                        && normalizeVolumePath(b.getPrivateVolume()).equals(path))
                .findFirst().orElse(null);
    }

    private static String portKey(Integer port, String protocol) {
        String p = StrUtil.isBlank(protocol) ? "tcp" : protocol.toLowerCase();
        return port + "/" + p;
    }

    private static String normalizeVolumePath(String path) {
        if (StrUtil.isBlank(path)) {
            return path;
        }
        String s = path.trim();
        if (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    @EventListener
    public void onBuildSuccess(BuildSuccessEvent event) {
        fileLog.info("构建成功，开始检测关联应用");
        BuildLog buildLog = event.getBuildLog();

        Project project = projectService.findById(buildLog.getProjectId()).orElse(null);
        if (project == null) {
            return;
        }
        String imageUrl = projectService.getFullImageUrl(project);
        if (StrUtil.isBlank(imageUrl)) {
            return;
        }

        List<App> list = appRepository.findAllByImageUrl(imageUrl);
        // 让注解生效
        AppService $this = SpringUtil.getBean(getClass());

        for (App app : list) {
            boolean auto = app.getAutoDeploy() != null && app.getAutoDeploy();
            if (!auto) {
                continue;
            }
            app.setImageTag(event.getTag());
            try {
                $this.deploy(app, false, DeployTrigger.BUILD);
            } catch (Exception e) {
                // 某个应用正在部署中时跳过它，不影响同一镜像关联的其他应用
                log.warn("构建成功后的自动部署跳过应用 {}：{}", app.getName(), e.getMessage());
            }
        }
    }

    /**
     * 只修改简单信息， 其他信息设计到重新部署，如修改主机，比较复杂
     *
     * @param input
     */
    @Transactional
    public void updateBaseInfo(App input) {
        if (input.getSysOrg() == null || input.getSysOrg().getId() == null) {
            input.setSysOrg(null);
        }

        App old = appRepository.findById(input.getId()).orElse(null);
        Assert.notNull(old, "应用不存在");
        old.setSysOrg(input.getSysOrg());
        old.setRemark(input.getRemark());
        old.setImageUrl(input.getImageUrl());
        old.setImageTag(input.getImageTag());
        appRepository.save(old);
    }


    /**
     * 复制应用到指定主机。
     *
     * @param name 新应用名称；为空时自动生成（原名 + _copy）
     */
    public App copyApp(String appId, String hostId, String name) {
        App app = requireApp(appId);
        Host host = requireHost(hostId);

        String newName = StrUtil.isBlank(name) ? buildCopyName(app.getName()) : name.trim();
        assertNameAvailable(newName);

        return appRepository.save(buildCopiedApp(app, newName, host));
    }

    /**
     * 迁移应用：先在目标主机部署并启动新容器，成功后切换应用的主机归属并清理原主机旧容器。
     * 部署失败时应用仍留在原主机，原主机容器保持不变。
     * 应用记录（id、名称、容器配置、镜像等）保持不变。
     */
    public App migrateApp(String appId, String hostId) {
        App app = requireApp(appId);
        Host host = requireHost(hostId);
        Assert.isTrue(!host.getId().equals(app.getHost().getId()), "目标主机与当前主机相同，无需迁移");
        if (!tryAcquireDeploy(appId)) {
            throw new BusinessException("应用「" + app.getName() + "」正在部署中，请等待本次部署结束");
        }
        try {
            dispatchDeployLocked(app, false, DeployTrigger.MIGRATE, host);
        } catch (RuntimeException e) {
            releaseDeploy(appId);
            throw e;
        }
        return app;
    }

    /**
     * 应用名称是否已被占用（供前端复制应用时先行校验）。
     */
    public boolean existsByName(String name) {
        return StrUtil.isNotBlank(name) && appRepository.existsByName(name.trim());
    }

    private App requireApp(String appId) {
        App app = appRepository.findById(appId).orElse(null);
        Assert.notNull(app, "应用不存在");
        return app;
    }

    private Host requireHost(String hostId) {
        Host host = hostRepository.findById(hostId).orElse(null);
        Assert.notNull(host, "主机不存在");
        return host;
    }

    /**
     * 校验名称可用：字母开头，且未被占用。
     */
    private void assertNameAvailable(String newName) {
        Assert.isTrue(StrUtil.isNotBlank(newName) && Character.isLetter(newName.charAt(0)), "应用名称必须以字母开头");
        Assert.isTrue(!appRepository.existsByName(newName), "应用名称已存在：" + newName);
    }

    /**
     * 依据原应用构造副本（不复制 id/name/host 及审计字段）。
     */
    private App buildCopiedApp(App app, String newName, Host host) {
        App newApp = new App();
        BeanUtils.copyProperties(app, newApp, "id", "name", "host", "createUser", "createTime",
                "updateUser", "updateTime", "logUrl", "config", "adoptedContainerId");
        newApp.setName(newName);
        newApp.setHost(host);
        if (app.getConfig() != null) {
            newApp.setConfig(JsonTool.jsonToBean(JsonTool.toJsonQuietly(app.getConfig()), App.AppConfig.class));
        }
        return newApp;
    }

    private String buildCopyName(String name) {
        String candidate = name + "_copy";
        int index = 1;
        while (appRepository.existsByName(candidate)) {
            index++;
            candidate = name + "_copy" + index;
        }
        return candidate;
    }

}
