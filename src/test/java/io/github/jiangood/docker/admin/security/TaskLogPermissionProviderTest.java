package io.github.jiangood.docker.admin.security;

import io.github.jiangood.docker.admin.dao.TaskLeaseRepository;
import io.github.jiangood.docker.admin.entity.TaskLease;
import io.github.jiangood.openadmin.modules.logviewer.perm.LogKeyPermissionProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TaskLogPermissionProviderTest {

    @Mock
    TaskLeaseRepository taskLeaseRepository;

    @InjectMocks
    TaskLogPermissionProvider provider;

    @Test
    void mapsTaskTypeToPermission() {
        TaskLease lease = new TaskLease();
        lease.setType("deploy");
        when(taskLeaseRepository.findByLogId("deploy-1")).thenReturn(Optional.of(lease));

        assertEquals("app:view", provider.requiredPermission("task/deploy-1"));
    }

    @Test
    void ignoresNonTaskKeys() {
        assertNull(provider.requiredPermission("job/1"));
    }

    @Test
    void rejectsMissingLease() {
        when(taskLeaseRepository.findByLogId("missing")).thenReturn(Optional.empty());

        assertThrows(AccessDeniedException.class, () -> provider.requiredPermission("task/missing"));
    }

    @Test
    void unknownTypeRequiresLoginOnly() {
        TaskLease lease = new TaskLease();
        lease.setType("unknown");
        when(taskLeaseRepository.findByLogId("x")).thenReturn(Optional.of(lease));

        assertEquals(LogKeyPermissionProvider.LOGIN_REQUIRED, provider.requiredPermission("task/x"));
    }
}
