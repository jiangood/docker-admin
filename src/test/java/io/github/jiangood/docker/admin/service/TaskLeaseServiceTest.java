package io.github.jiangood.docker.admin.service;

import io.github.jiangood.docker.admin.dao.TaskLeaseRepository;
import io.github.jiangood.docker.admin.entity.TaskLease;
import io.github.jiangood.openadmin.modules.task.registry.TaskLogRegistry;
import io.github.jiangood.openadmin.modules.task.service.SysTaskLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskLeaseServiceTest {

    @Mock
    TaskLeaseRepository repository;
    @Mock
    SysTaskLogService taskLogService;
    @Mock
    TaskLogRegistry taskLogRegistry;

    TaskLeaseService service;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        service = new TaskLeaseService();
        ReflectionTestUtils.setField(service, "repository", repository);
        ReflectionTestUtils.setField(service, "taskLogService", taskLogService);
        ReflectionTestUtils.setField(service, "taskLogRegistry", taskLogRegistry);
    }

    @Test
    void beginAndFinishUpdateLeaseLifecycle() {
        when(repository.findByLogId("log-1")).thenReturn(Optional.empty());
        service.begin("log-1", "build");

        ArgumentCaptor<TaskLease> beginCaptor = ArgumentCaptor.forClass(TaskLease.class);
        verify(repository).save(beginCaptor.capture());
        TaskLease created = beginCaptor.getValue();
        assertEquals(TaskLease.STATUS_RUNNING, created.getStatus());
        assertEquals("build", created.getType());
        assertEquals("log-1", created.getLogId());

        when(repository.findByLogId("log-1")).thenReturn(Optional.of(created));
        service.finish("log-1", true, null);
        ArgumentCaptor<TaskLease> finishCaptor = ArgumentCaptor.forClass(TaskLease.class);
        verify(repository, org.mockito.Mockito.times(2)).save(finishCaptor.capture());
        TaskLease finished = finishCaptor.getAllValues().get(1);
        assertEquals(TaskLease.STATUS_SUCCESS, finished.getStatus());
    }

    @Test
    void recoverAfterRestartMarksRunningLeasesExpired() {
        TaskLease lease = new TaskLease();
        lease.setLogId("log-old");
        lease.setStatus(TaskLease.STATUS_RUNNING);
        lease.setHeartbeatAt(LocalDateTime.now());
        when(repository.findByStatus(TaskLease.STATUS_RUNNING)).thenReturn(List.of(lease));

        int count = service.recoverAfterRestart();

        assertEquals(1, count);
        assertEquals(TaskLease.STATUS_EXPIRED, lease.getStatus());
        assertEquals("平台重启，任务中断", lease.getError());
        verify(repository).saveAll(List.of(lease));
        verify(taskLogRegistry).finish("log-old");
        verify(taskLogService).finish(eq("log-old"), eq(false), eq("平台重启，任务中断"));
    }
}
