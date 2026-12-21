package io.github.jiangood.docker.admin.security;

import io.github.jiangood.docker.admin.dao.TaskLeaseRepository;
import io.github.jiangood.docker.admin.entity.TaskLease;
import io.github.jiangood.docker.admin.service.TaskTypes;
import io.github.jiangood.openadmin.modules.logviewer.perm.LogKeyPermissionProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import static io.github.jiangood.openadmin.framework.MessageConst.MSG_FORBIDDEN;

@Slf4j
@Component
@RequiredArgsConstructor
public class TaskLogPermissionProvider implements LogKeyPermissionProvider {
    public static final String KEY_PREFIX = "task";

    private final TaskLeaseRepository taskLeaseRepository;

    @Override
    public String requiredPermission(String key) {
        if (key == null) {
            return null;
        }
        String prefix = KEY_PREFIX + "/";
        if (!key.startsWith(prefix)) {
            return null;
        }
        String logId = key.substring(prefix.length());
        if (logId.isBlank() || logId.contains("/")) {
            throw new AccessDeniedException(MSG_FORBIDDEN + "：非法的任务日志标识");
        }

        TaskLease lease = taskLeaseRepository.findByLogId(logId).orElse(null);
        if (lease == null) {
            log.warn("任务日志访问被拒绝，任务记录不存在: {}", logId);
            throw new AccessDeniedException(MSG_FORBIDDEN + "：任务记录不存在");
        }
        String permission = TaskTypes.permissionOf(lease.getType());
        if (permission == null || permission.isBlank()) {
            return LOGIN_REQUIRED;
        }
        return permission;
    }
}
