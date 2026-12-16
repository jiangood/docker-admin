package io.github.jiangood.docker.admin.service;

import io.github.jiangood.openadmin.framework.auth.LoginTool;
import io.github.jiangood.openadmin.framework.config.security.LoginUser;
import io.github.jiangood.openadmin.modules.system.entity.SysLog;
import io.github.jiangood.openadmin.modules.system.service.SysLogService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 操作审计辅助入口：用于 WebSocket 握手等无法使用 {@code @Log} 切面的高风险操作，
 * 写入框架的操作日志表（SysLog，异步落库）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OperationAuditService {

    private final SysLogService sysLogService;

    public void record(String operation, String detail) {
        try {
            SysLog log = new SysLog();
            log.setOperation(operation);
            log.setDetail(detail);
            log.setSuccess(true);
            log.setDuration(0);
            log.setOperationTime(LocalDateTime.now());
            LoginUser user = LoginTool.getUser();
            if (user != null) {
                log.setUserId(user.getId());
                log.setUsername(user.getUsername());
            }
            sysLogService.saveOperationLogAsync(log);
        } catch (Exception e) {
            log.warn("记录操作审计日志失败: operation={} {}", operation, e.getMessage());
        }
    }
}
