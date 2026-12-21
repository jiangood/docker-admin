package io.github.jiangood.docker.admin.service;

/**
 * 后台长任务类型常量，同时作为 logId 前缀与日志查看权限的映射依据。
 */
public final class TaskTypes {

    public static final String BUILD = "build";
    public static final String DEPLOY = "deploy";
    public static final String BUILD_TEST = "build-test";
    public static final String IMAGE_EXPORT = "image-export";
    public static final String IMAGE_IMPORT = "image-import";
    public static final String IMAGE_DOWNLOAD = "image-download";
    public static final String HOST_IMAGE_EXPORT = "host-image-export";
    public static final String AGENT_DEPLOY = "agent-deploy";

    private TaskTypes() {
    }

    public static String permissionOf(String type) {
        if (type == null) {
            return null;
        }
        return switch (type) {
            case BUILD -> "project:view";
            case DEPLOY -> "app:view";
            case BUILD_TEST -> "build-test:view";
            case IMAGE_EXPORT -> "image:export";
            case IMAGE_IMPORT -> "image:import";
            case IMAGE_DOWNLOAD -> "image-download:download";
            case HOST_IMAGE_EXPORT -> "host:image";
            case AGENT_DEPLOY -> "host:list";
            default -> null;
        };
    }
}
