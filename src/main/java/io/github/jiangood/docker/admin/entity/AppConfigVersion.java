package io.github.jiangood.docker.admin.entity;

import io.github.jiangood.openadmin.framework.data.BaseEntity;
import io.github.jiangood.openadmin.util.annotation.Remark;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.FieldNameConstants;

/**
 * 应用配置版本快照：每次部署成功后保存一份当时的镜像版本与容器配置，
 * 支持查看历史并一键回滚（回滚会以该快照重新部署）。
 */
@Remark("应用配置版本")
@Entity
@Getter
@Setter
@FieldNameConstants
@Table(name = "t_app_config_version", indexes = {
        @Index(name = "idx_app_config_version_app_id", columnList = "app_id"),
        @Index(name = "idx_app_config_version_app_version", columnList = "app_id,version_no")
})
public class AppConfigVersion extends BaseEntity {

    @Column(length = 64, nullable = false)
    String appId;

    Integer versionNo;

    @Column(length = 255)
    String appName;

    @Column(length = 400)
    String imageUrl;

    @Column(length = 128)
    String imageTag;

    @Column(length = 32)
    String triggerType;

    @Column(length = 500)
    String remark;

    @Lob
    String configJson;

}
