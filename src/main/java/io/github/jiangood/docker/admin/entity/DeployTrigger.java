package io.github.jiangood.docker.admin.entity;

import io.github.jiangood.openadmin.framework.dict.DictItem;
import io.github.jiangood.openadmin.framework.dict.DictType;

/**
 * 部署触发方式：说明某次部署是怎么被发起的，用于「部署日志」列表展示。
 * <p>
 * 手动部署来自应用详情的「重新部署」/「部署」页的手动发布；其余为配置变更、改名、迁移等
 * 伴随重新部署的操作，以及镜像构建成功后的自动部署。
 */
@DictType(code = "deployTrigger", label = "部署触发方式")
public enum DeployTrigger {

    @DictItem(label = "手动部署")
    MANUAL,

    @DictItem(label = "新建应用")
    CREATE,

    @DictItem(label = "配置变更")
    CONFIG,

    @DictItem(label = "应用改名")
    RENAME,

    @DictItem(label = "主机迁移")
    MIGRATE,

    @DictItem(label = "构建自动部署")
    BUILD,

    /**
     * 历史值：应用定时更新功能已移除，枚举保留是为了让升级前的部署记录仍能正常反序列化。
     */
    @DictItem(label = "定时更新")
    SCHEDULE,

    @DictItem(label = "转为应用")
    ADOPT,

    /**
     * 历史值：配置版本回滚功能已移除，枚举保留是为了让升级前的部署记录仍能正常反序列化。
     */
    @DictItem(label = "版本回滚")
    ROLLBACK

}
