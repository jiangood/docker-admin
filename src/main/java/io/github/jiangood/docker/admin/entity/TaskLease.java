package io.github.jiangood.docker.admin.entity;

import io.github.jiangood.openadmin.framework.data.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 长任务租约：记录任务类型、存活心跳与终态，也作为任务日志查看鉴权的依据。
 * <p>
 * heartbeatAt 由后台线程定期续期；平台重启或进程异常退出后，遗留的 RUNNING 租约会被清扫为失败终态。
 */
@Getter
@Setter
@Entity
@Table(name = "t_task_lease")
public class TaskLease extends BaseEntity {

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_EXPIRED = "EXPIRED";

    @Column(unique = true, length = 100)
    String logId;

    String type;

    String status;

    /** 任务持有的平台实例标识（主机名 + pid + 随机串） */
    String owner;

    @Column(length = 1000)
    String error;

    LocalDateTime heartbeatAt;

    LocalDateTime endTime;

}
