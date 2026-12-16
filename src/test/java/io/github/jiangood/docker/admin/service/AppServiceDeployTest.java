package io.github.jiangood.docker.admin.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppServiceDeployTest {

    @Test
    void backupContainerNameKeepsOriginalPrefixAndIsUnique() {
        String first = DeploymentBackupSupport.buildBackupContainerName("my-app", "app1234567890");
        String second = DeploymentBackupSupport.buildBackupContainerName("my-app", "app1234567890");

        assertTrue(first.startsWith("my-app-bak-app12345-"), first);
        assertTrue(first.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*"), first);
        assertNotEquals(first, second);
        assertNotEquals("my-app", first);
    }

    @Test
    void backupContainerNameHandlesBlankAndVeryLongName() {
        String blank = DeploymentBackupSupport.buildBackupContainerName("", "id");
        assertTrue(blank.startsWith("app-bak-id-"), blank);

        String longName = "a".repeat(300);
        String name = DeploymentBackupSupport.buildBackupContainerName(longName, "id");
        assertTrue(name.length() < 200, "长度应被截断: " + name.length());
    }
}
