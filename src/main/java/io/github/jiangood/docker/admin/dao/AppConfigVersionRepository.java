package io.github.jiangood.docker.admin.dao;

import io.github.jiangood.docker.admin.entity.AppConfigVersion;
import io.github.jiangood.openadmin.framework.data.BaseRepository;

import java.util.List;

public interface AppConfigVersionRepository extends BaseRepository<AppConfigVersion, String> {

    List<AppConfigVersion> findByAppIdOrderByVersionNoDesc(String appId);

    List<AppConfigVersion> findByAppIdOrderByVersionNoAsc(String appId);
}
