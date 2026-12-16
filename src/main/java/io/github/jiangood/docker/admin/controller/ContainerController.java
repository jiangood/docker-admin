package io.github.jiangood.docker.admin.controller;

import io.github.jiangood.docker.admin.config.DockerSettings;
import io.github.jiangood.docker.admin.dto.ConvertToAppRequest;
import io.github.jiangood.docker.admin.dto.ConvertToAppVo;
import io.github.jiangood.docker.admin.entity.App;
import io.github.jiangood.docker.admin.entity.DeployTrigger;
import io.github.jiangood.docker.admin.entity.Host;
import io.github.jiangood.docker.admin.dto.ContainerFileVo;
import io.github.jiangood.docker.admin.dto.ContainerFileWriteRequest;
import io.github.jiangood.docker.admin.service.AppService;
import io.github.jiangood.docker.admin.service.ContainerService;
import io.github.jiangood.docker.admin.service.HostService;
import io.github.jiangood.docker.admin.service.HostUsageService;
import io.github.jiangood.docker.admin.util.ContainerPermTool;
import io.github.jiangood.docker.admin.websocket.DockerLogService;
import io.github.jiangood.openadmin.framework.log.Log;
import io.github.jiangood.openadmin.framework.perm.HasPermission;
import io.github.jiangood.openadmin.util.BusinessException;
import io.github.jiangood.openadmin.util.dto.AjaxResult;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.util.Assert;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping(value = "admin/container")
public class ContainerController {

    @Resource
    private HostService hostService;

    @Resource
    private ContainerService containerService;

    @Resource
    private AppService appService;

    @Resource
    private DockerLogService dockerLogService;

    @Resource
    private DockerSettings dockerSettings;

    @Resource
    private HostUsageService hostUsageService;

    // ------------------------------------------------------------------ 查看

    /** 主机上的容器列表。 */
    @RequestMapping("list")
    public AjaxResult list(String hostId, Boolean all) {
        ContainerPermTool.assertView();
        Host host = requireHost(hostId);
        boolean showAll = all == null || all;
        return AjaxResult.ok().data(containerService.list(host, showAll));
    }

    /** 容器详情（基本信息 + 只读配置）。 */
    @RequestMapping("inspect")
    public AjaxResult inspect(String hostId, String containerId) {
        ContainerPermTool.assertView();
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        return AjaxResult.ok().data(containerService.inspect(host, containerId));
    }

    /**
     * 单个容器的实时用量（容器详情「监控」页签），等价于 {@code docker stats <容器>} 的一行。
     * <p>
     * 每次请求现采一轮（{@code stream=0}），不做缓存也不落库；采集失败时返回带 {@code error}
     * 的对象，前端在页签里就地提示，不弹全局错误。
     */
    @RequestMapping("stats")
    public AjaxResult stats(String hostId, String containerId) {
        ContainerPermTool.assertView();
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        return AjaxResult.ok().data(hostUsageService.containerUsage(host, containerId));
    }

    // ------------------------------------------------------------ 转为应用

    /**
     * 「容器转为应用」的预填数据：按容器 inspect 生成应用草稿与提示信息。
     */
    @HasPermission("app:save")
    @RequestMapping("appDraft")
    public AjaxResult appDraft(String hostId, String containerId) {
        // 容器来自主机 / 应用详情，仍需具备对应的查看权限
        ContainerPermTool.assertView();
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        ConvertToAppVo draft = appService.draftFromContainer(host, containerId);
        return AjaxResult.ok().data(draft);
    }

    /**
     * 把已存在的容器登记为平台应用。
     * <p>
     * 默认保留当前容器（只建立关联，不重启）；选择「重建容器」时会按应用配置重新部署，
     * 因此额外要求 {@code app:deploy} 权限。
     */
    @Log("容器-转为应用")
    @HasPermission("app:save")
    @PostMapping("convertToApp")
    public AjaxResult convertToApp(@RequestBody @Valid ConvertToAppRequest request) {
        ContainerPermTool.assertView();
        Assert.notNull(request.getApp(), "应用信息不能为空");
        boolean recreate = Boolean.TRUE.equals(request.getRecreate());
        if (recreate && !ContainerPermTool.has("app:deploy")) {
            throw new AccessDeniedException("缺少应用部署权限，无法在转换后重建容器");
        }

        Host host = requireHost(request.getHostId());
        App saved = appService.convertToApp(request.getApp(), host, request.getContainerId());
        if (recreate) {
            appService.deploy(saved, false, DeployTrigger.ADOPT);
        }
        return AjaxResult.ok()
                .msg(recreate ? "已转为应用，正在按配置重建容器" : "已转为应用")
                .data(saved);
    }

    /**
     * 按时间段查询容器日志（末尾最多为系统参数的行数，默认 10000 行，带 Docker 时间戳前缀）。
     */
    @RequestMapping("logs")
    public AjaxResult logs(String hostId, String containerId, Integer since, Integer until) throws InterruptedException {
        ContainerPermTool.assertView();
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        assertTimeRange(since, until);
        return AjaxResult.ok().data(dockerLogService.readContainerLogs(host, containerId, since, until,
                dockerSettings.logRangeTail()));
    }

    /**
     * 下载容器日志。只允许最近 N 天（系统参数，默认 7 天）：未传时间范围时按最近 N 天，
     * 传入的范围早于该窗口时直接拒绝；末尾最多为系统参数的行数（默认 10000 行）。
     */
    @RequestMapping("logDownload")
    public void logDownload(String hostId, String containerId, Integer since, Integer until,
                            HttpServletResponse response) throws Exception {
        ContainerPermTool.assertView();
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        assertTimeRange(since, until);

        int days = dockerSettings.logDownloadDays();
        Integer downloadSince = resolveDownloadSince(since, days);
        assertTimeRange(downloadSince, until);
        String fileName = "container-" + (containerId.length() > 12 ? containerId.substring(0, 12) : containerId) + ".log";
        DownloadTool.prepareDownload(response, DownloadTool.safeFileName(fileName), "text/plain;charset=UTF-8");
        try (OutputStream out = response.getOutputStream()) {
            dockerLogService.writeContainerLogs(host, containerId, downloadSince, until,
                    dockerSettings.logRangeTail(), out);
            out.flush();
        }
    }

    private static void assertTimeRange(Integer since, Integer until) {
        if (since != null && until != null && since > until) {
            throw new BusinessException("开始时间不能晚于结束时间");
        }
    }

    private static Integer resolveDownloadSince(Integer since, int days) {
        long earliest = System.currentTimeMillis() / 1000 - days * 86400L;
        if (since == null) {
            return (int) earliest;
        }
        if (since < earliest) {
            throw new BusinessException("日志下载最多支持最近 " + days + " 天，请缩小时间范围");
        }
        return since;
    }

    // ------------------------------------------------------------------ 文件

    /** 列出容器内目录。 */
    @HasPermission("container:file")
    @RequestMapping("files")
    public AjaxResult files(String hostId, String containerId, String path) {
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        List<ContainerFileVo> list = containerService.listFiles(host, containerId, path);
        return AjaxResult.ok().data(list);
    }

    /** 文本预览容器内文件（截断）。 */
    @HasPermission("container:file")
    @RequestMapping("preview")
    public AjaxResult preview(String hostId, String containerId, String path) {
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        Assert.hasText(path, "path 不能为空");
        return AjaxResult.ok().data(containerService.previewFile(host, containerId, path));
    }

    /** 下载容器内文件。 */
    @HasPermission("container:file")
    @RequestMapping("download")
    public void download(String hostId, String containerId, String path, HttpServletResponse response) throws IOException {
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        Assert.hasText(path, "path 不能为空");
        DownloadTool.prepareDownload(response, DownloadTool.fileName(path), "application/octet-stream");
        try (OutputStream out = response.getOutputStream()) {
            containerService.downloadFile(host, containerId, path, out);
            out.flush();
        }
    }

    /** 下载容器内目录（tar 包）。 */
    @HasPermission("container:file")
    @RequestMapping("downloadDir")
    public void downloadDir(String hostId, String containerId, String path, HttpServletResponse response) throws IOException {
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        Assert.hasText(path, "path 不能为空");
        DownloadTool.prepareDownload(response, DownloadTool.fileName(path) + ".tar", "application/x-tar");
        try (OutputStream out = response.getOutputStream()) {
            containerService.downloadDirectory(host, containerId, path, out);
            out.flush();
        }
    }

    /** 上传本地文件到容器内目录（path 为目录）。目标位置已有同名文件 / 目录时拒绝，不允许覆盖。 */
    @Log("容器-上传文件")
    @HasPermission("container:file")
    @PostMapping("upload")
    public AjaxResult upload(String hostId, String containerId, String path,
                             @RequestParam("file") MultipartFile file) throws IOException {
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        Assert.notNull(file, "请选择要上传的文件");
        String raw = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().replace('\\', '/');
        int slash = raw.lastIndexOf('/');
        String filename = slash >= 0 ? raw.substring(slash + 1) : raw;
        Assert.hasText(filename, "文件名不能为空");
        String dir = (path == null || path.isBlank()) ? "/" : path;
        String target = dir.endsWith("/") ? dir + filename : dir + "/" + filename;
        String kind = containerService.fileKind(host, containerId, target);
        if (kind != null) {
            throw new BusinessException(("dir".equals(kind) ? "容器内已存在同名目录 " : "容器内已存在同名文件 ")
                    + target + "，不允许覆盖，请先删除或改名后再上传");
        }
        containerService.writeFile(host, containerId, target, file.getBytes());
        return AjaxResult.ok().msg("已上传 " + filename);
    }

    /** 保存容器内文本文件（覆盖写入，用于在线编辑 yml / toml 等）。 */
    @Log("容器-写入文件")
    @HasPermission("container:file")
    @PostMapping("write")
    public AjaxResult write(@RequestBody ContainerFileWriteRequest request) {
        Host host = requireHost(request.getHostId());
        Assert.hasText(request.getContainerId(), "containerId 不能为空");
        Assert.hasText(request.getPath(), "path 不能为空");
        byte[] content = (request.getContent() == null ? "" : request.getContent()).getBytes(StandardCharsets.UTF_8);
        containerService.writeFile(host, request.getContainerId(), request.getPath(), content);
        return AjaxResult.ok().msg("保存成功");
    }

    /** 删除容器内文件 / 目录（递归）。Docker API 没有删除接口，需容器内有 rm 命令。 */
    @Log("容器-删除文件")
    @HasPermission("container:file")
    @RequestMapping("deleteFile")
    public AjaxResult deleteFile(String hostId, String containerId, String path) {
        Host host = requireHost(hostId);
        Assert.hasText(containerId, "containerId 不能为空");
        Assert.hasText(path, "path 不能为空");
        containerService.deleteFile(host, containerId, path);
        return AjaxResult.ok().msg("已删除 " + path);
    }

    // ------------------------------------------------------------------ 操作

    @Log("容器-启动")
    @HasPermission("container:operate")
    @RequestMapping("start")
    public AjaxResult start(String hostId, String containerId) {
        containerService.start(requireHost(hostId), containerId);
        return AjaxResult.ok().msg("启动指令已发送");
    }

    @Log("容器-停止")
    @HasPermission("container:operate")
    @RequestMapping("stop")
    public AjaxResult stop(String hostId, String containerId) {
        containerService.stop(requireHost(hostId), containerId);
        return AjaxResult.ok().msg("停止指令已发送");
    }

    @Log("容器-重启")
    @HasPermission("container:operate")
    @RequestMapping("restart")
    public AjaxResult restart(String hostId, String containerId) {
        containerService.restart(requireHost(hostId), containerId);
        return AjaxResult.ok().msg("重启指令已发送");
    }

    @Log("容器-删除")
    @HasPermission("container:operate")
    @RequestMapping("remove")
    public AjaxResult remove(String hostId, String containerId, Boolean force) {
        // 删除是同步的：docker rm 返回时容器已经不存在，前端等这个接口返回后再提示结果
        containerService.remove(requireHost(hostId), containerId, force == null || force);
        return AjaxResult.ok().msg("容器已删除");
    }

    /**
     * 清理构建失败 / 中断后残留的临时容器（已停止、日志驱动 none、不属于本平台或 Compose）。
     * <p>
     * 经典构建器不给中间容器打标签，无法精确列举「这是哪次构建留下的」，
     * 因此这里按特征自动识别，界面上仍需用户二次确认。
     */
    @Log("容器-清理构建临时容器")
    @HasPermission("container:operate")
    @RequestMapping("pruneBuildLeftovers")
    public AjaxResult pruneBuildLeftovers(String hostId) {
        int removed = containerService.pruneBuildLeftovers(requireHost(hostId));
        String msg = removed > 0
                ? "已清理 " + removed + " 个构建临时容器"
                : "没有需要清理的构建临时容器";
        return AjaxResult.ok().msg(msg).data(removed);
    }

    // ------------------------------------------------------------------ 工具

    private Host requireHost(String hostId) {
        Assert.hasText(hostId, "hostId 不能为空");
        Host host = hostService.findById(hostId).orElse(null);
        Assert.notNull(host, "主机不存在");
        return host;
    }
}
