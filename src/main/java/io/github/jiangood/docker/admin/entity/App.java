package io.github.jiangood.docker.admin.entity;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.github.jiangood.docker.admin.entity.converter.AppConfigConverter;
import io.github.jiangood.openadmin.util.annotation.Remark;
import io.github.jiangood.openadmin.framework.data.BaseEntity;
import io.github.jiangood.openadmin.framework.validator.ValidateStartWithLetter;
import io.github.jiangood.openadmin.modules.system.entity.SysOrg;
import jakarta.persistence.*;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.FieldNameConstants;

import java.util.ArrayList;
import java.util.List;

@Remark("应用")
@Entity
@Getter
@Setter
@Table(name = "t_app")
@FieldNameConstants
public class App extends BaseEntity {

    @ValidateStartWithLetter
    @NotNull
    @Column(unique = true)
    String name;

    @ManyToOne
    SysOrg sysOrg;



    @Remark("标签")
    String tag;


    @NotNull
    @ManyToOne
    Host host;


    /**
     * 镜像url（不带 tag 的镜像地址），应用运行的镜像。
     */
    @Remark("镜像地址")
    @Column(length = 400)
    String imageUrl;

    /**
     * 镜像版本。Docker 规范里 tag 最长 128 个字符（如 {@code gogost___gost__latest}），
     * 这里按上限放宽，避免长 tag 在保存应用时报 "Value too long"。
     */
    @Remark("版本")
    @Column(length = 128)
    String imageTag;


    Boolean autoDeploy;


    @Transient
    String logUrl;


    @Lob
    @Convert(converter = AppConfigConverter.class)
    AppConfig config;

    /**
     * 「转为应用」接管的容器 id。
     * <p>
     * 平台创建的应用容器带 {@code app.name} 标签，按标签即可找到；而手工 / 历史遗留的容器
     * 没有该标签（甚至容器名不符合应用名规则），只能先按 id 关联。下一次成功部署会写入平台
     * 标签并清空该字段，此后完全按标签 + 容器名管理。
     */
    @Remark("接管容器ID")
    @Column(length = 100)
    String adoptedContainerId;

    @Remark("备注")
    String remark;

    @PrePersist
    public void prePersist() {
        if (autoDeploy == null) {
            autoDeploy = true;
        }
        if (config == null) {
            config = new AppConfig();
            config.setNetworkMode("bridge");
        }


    }


    @Data
    public static class AppConfig {


        String cmd; //启动命令

        String extraHosts; // ip映射

        // 主机:容器
        List<PortBinding> ports = new ArrayList<>(); //  - 7100:7100/udp  - 7100:7100/tcp

        /**
         * /var/run/docker.sock:/var/run/docker.sock:ro
         * /var/run/docker.sock:/var/run/docker.sock:rw
         */
        List<BindConfig> binds = new ArrayList<>();


        /**
         * 环境变量（键值对）。
         */
        List<EnvVar> envs = new ArrayList<>();

        /**
         * 容器 labels（键值对），对应 docker run --label。
         * 平台自身的编排标签（app.name 等）始终保留，用户标签不会覆盖。
         */
        List<Label> labels = new ArrayList<>();

        /**
         *   host:主机模式（同主机IP）
         *   bridge:桥接（虚拟IP，NAT）
         *   none:  无需网络'
         */
        String networkMode;

        public String getNetworkMode() {
            if (networkMode == null) {
                networkMode = "bridge";
            }
            return networkMode;
        }

        /**
         * 部署时的健康检查命令（在容器内执行，需容器内有 sh）。
         * 留空时不检查；配置后新容器启动后执行该命令，退出码 0 视为健康，
         * 超时或非 0 则回滚到旧容器。
         */
        String healthCheckCmd;

        /**
         * 健康检查最长等待时间（秒），为空时默认 30 秒。
         */
        Integer healthCheckTimeoutSeconds;

        /**
         * 设备请求（GPU 等），对应 Docker API 的 HostConfig.DeviceRequests。
         * 与 docker run --gpus / compose 的 devices 一致，为空表示不请求设备。
         */
        List<DeviceRequest> deviceRequests = new ArrayList<>();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Data
    public static class DeviceRequest {
        String driver;                    // Driver，如 nvidia
        Integer count;                    // Count，-1 表示全部
        List<List<String>> capabilities;  // Capabilities，默认 [["gpu"]]
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Data
    public static class BindConfig {
        String publicVolume;
        String privateVolume;
        Boolean readOnly; // ro, rw

    }


    @JsonIgnoreProperties(ignoreUnknown = true)
    @Data
    public static class PortBinding {
        /** 主机端口，支持单端口 "8080" 或范围 "8000-8010" */
        String publicPort;
        /** 容器端口，支持单端口 "80" 或范围 "8000-8010" */
        String privatePort;
        String protocol;

    }


    @JsonIgnoreProperties(ignoreUnknown = true)
    @Data
    public static class EnvVar {
        String name;
        String value;

    }

    /**
     * 容器 label（键值对），对应 docker run --label，与 EnvVar 同构。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @Data
    public static class Label {
        String name;
        String value;

    }


}
