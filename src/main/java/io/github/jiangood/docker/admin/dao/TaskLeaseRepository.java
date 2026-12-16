package io.github.jiangood.docker.admin.dao;

import io.github.jiangood.docker.admin.entity.TaskLease;
import io.github.jiangood.openadmin.framework.data.BaseRepository;

import java.util.List;
import java.util.Optional;

public interface TaskLeaseRepository extends BaseRepository<TaskLease, String> {

    Optional<TaskLease> findByLogId(String logId);

    List<TaskLease> findByStatus(String status);
}
