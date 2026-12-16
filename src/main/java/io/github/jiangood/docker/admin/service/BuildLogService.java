package io.github.jiangood.docker.admin.service;

import cn.hutool.core.util.StrUtil;
import io.github.jiangood.docker.admin.dao.BuildLogRepository;
import io.github.jiangood.docker.admin.dao.ProjectRepository;
import io.github.jiangood.docker.admin.entity.BuildLog;
import io.github.jiangood.docker.admin.entity.Project;
import io.github.jiangood.openadmin.framework.auth.LoginTool;
import io.github.jiangood.openadmin.framework.data.BaseService;
import io.github.jiangood.openadmin.framework.data.specification.Spec;
import io.github.jiangood.openadmin.util.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class BuildLogService extends BaseService<BuildLog> {

    private final BuildLogRepository buildLogRepository;
    private final ProjectRepository projectRepository;

    /**
     * 当前用户可访问的项目 id 列表（管理员返回全部）。
     */
    public List<String> accessibleProjectIds() {
        Spec<Project> q = Spec.of();
        if (!LoginTool.isAdmin()) {
            io.github.jiangood.docker.base.OrgAccessTool.applyScope(q);
        }
        return projectRepository.findAll(q, Sort.unsorted()).stream().map(Project::getId).toList();
    }

    /**
     * 构建记录分页：指定项目时校验项目组织权限，未指定时限制在当前用户可访问项目内。
     */
    public Page<BuildLog> pageAccessible(String projectId, Pageable pageable) {
        Spec<BuildLog> q = Spec.of();
        if (StrUtil.isNotBlank(projectId)) {
            Project project = projectRepository.findById(projectId).orElse(null);
            Assert.notNull(project, "项目不存在");
            io.github.jiangood.docker.base.OrgAccessTool.assertAccess(project.getSysOrg());
            q.eq("projectId", projectId);
        } else {
            List<String> projectIds = accessibleProjectIds();
            if (projectIds.isEmpty()) {
                q.eq("projectId", "__no_access__");
            } else {
                q.in("projectId", projectIds);
            }
        }
        return findAll(q, pageable);
    }

    /**
     * 首页「构建中」列表：仍在处理中的构建记录，受组织数据范围约束。
     */
    public Page<BuildLog> pageProcessing(Pageable pageable) {
        Spec<BuildLog> q = Spec.of();
        q.isNull(BuildLog.Fields.success);
        if (!LoginTool.isAdmin()) {
            List<String> projectIds = accessibleProjectIds();
            if (projectIds.isEmpty()) {
                q.eq("projectId", "__no_access__");
            } else {
                q.in("projectId", projectIds);
            }
        }
        return findAll(q, pageable);
    }

    /**
     * 读取构建记录并校验所属项目的组织权限。
     */
    public BuildLog requireAccessibleLog(String id) {
        BuildLog log = findById(id).orElse(null);
        Assert.notNull(log, "构建记录不存在");
        Project project = projectRepository.findById(log.getProjectId()).orElse(null);
        if (project == null) {
            throw new BusinessException("关联项目不存在");
        }
        io.github.jiangood.docker.base.OrgAccessTool.assertAccess(project.getSysOrg());
        return log;
    }

    /**
     * 某个项目下所有构建成功的版本（tag），倒序。
     */
    public List<String> versions(String projectId) {
        Spec<BuildLog> q = Spec.of();
        q.eq(BuildLog.Fields.projectId, projectId);
        q.eq(BuildLog.Fields.success, true);
        return distinctTagsDesc(buildLogRepository.findAll(q));
    }

    private List<String> distinctTagsDesc(List<BuildLog> list) {
        return list.stream()
                .map(BuildLog::getTag)
                .filter(StrUtil::isNotBlank)
                .distinct()
                .sorted(Comparator.reverseOrder())
                .collect(Collectors.toList());
    }

    @Transactional
    public BuildLog saveLog(BuildLog buildLog) {
        return buildLogRepository.saveAndFlush(buildLog);
    }

    public List<BuildLog> findByProject(String projectId) {
        Spec<BuildLog> q = Spec.of();
        q.eq(BuildLog.Fields.projectId, projectId);
        return buildLogRepository.findAll(q);
    }

    @Transactional
    public void cleanErrorLog(String projectId) {
        buildLogRepository.deleteErrorLogsByProjectId(projectId);
    }

    public List<BuildLog> findByProjectProcessing(String projectId) {
        Spec<BuildLog> q = Spec.of();
        q.eq(BuildLog.Fields.projectId, projectId);
        q.isNull(BuildLog.Fields.success);
        return buildLogRepository.findAll(q);
    }
}
