package io.github.jiangood.docker.admin.controller;

import io.github.jiangood.docker.admin.entity.BuildLog;
import io.github.jiangood.docker.admin.entity.Project;
import io.github.jiangood.docker.admin.service.BuildLogService;
import io.github.jiangood.docker.admin.service.HostSummaryService;
import io.github.jiangood.docker.admin.service.ProjectService;
import io.github.jiangood.openadmin.framework.auth.LoginTool;
import io.github.jiangood.openadmin.framework.data.specification.Spec;
import io.github.jiangood.openadmin.framework.perm.HasPermission;
import io.github.jiangood.openadmin.util.dto.AjaxResult;
import jakarta.annotation.Resource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("admin/home")
public class HomeController {

    @Resource
    BuildLogService buildLogService;

    @Resource
    ProjectService projectService;

    @Resource
    HostSummaryService hostSummaryService;

    /**
     * 首页「主机资源汇总」看板。参考 Rancher 首页：全局概览 + 逐主机明细。
     * <p>
     * 需要 {@code host:list}：没有主机查看权限的用户首页不展示该看板，前端据此隐藏。
     *
     * @param refresh 为 true 时忽略 30 秒缓存强制重新汇总
     */
    @HasPermission("host:list")
    @RequestMapping("hostSummary")
    public AjaxResult hostSummary(@RequestParam(defaultValue = "false") boolean refresh) {
        return AjaxResult.ok().data(hostSummaryService.summary(refresh));
    }

    @HasPermission("app:view")
    @RequestMapping("buildingPage")
    public AjaxResult buildingPage(@PageableDefault(direction = Sort.Direction.DESC,sort = "createTime") Pageable pageable) {
        Page<BuildLog> page = buildLogService.pageProcessing(pageable);

        for (BuildLog log : page) {
            log.setLogUrl(LogUrlTool.getLogViewUrl(log.getId()));
            if (log.getTimeSpend() == null) {
                log.setTimeSpend(Duration.between(log.getCreateTime(), LocalDateTime.now()).toMillis());
            }
        }


        return AjaxResult.ok().data(page);

    }
}
