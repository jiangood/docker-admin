package io.github.jiangood.docker.admin.service;

import cn.hutool.core.util.StrUtil;
import io.github.jiangood.docker.admin.dao.ImageRepository;
import io.github.jiangood.docker.admin.entity.Image;
import io.github.jiangood.docker.base.OrgAccessTool;
import io.github.jiangood.openadmin.framework.data.BaseService;
import io.github.jiangood.openadmin.framework.data.specification.Spec;
import io.github.jiangood.openadmin.modules.system.entity.SysOrg;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 镜像服务：维护 registry.url/namespace/name 形式的镜像。
 */
@Service
@RequiredArgsConstructor
public class ImageService extends BaseService<Image> {

    private final ImageRepository imageRepository;

    public Image findByImageUrl(String imageUrl) {
        if (StrUtil.isBlank(imageUrl)) {
            return null;
        }
        return imageRepository.findByImageUrl(imageUrl);
    }

    /**
     * 镜像分页查询：在服务层统一应用组织数据范围。
     */
    public Page<Image> pageImages(String name, String searchText, Pageable pageable) {
        Spec<Image> q = Spec.of();
        q.orLike(searchText, "imageUrl", "name", "remark");
        if (StrUtil.isNotBlank(name)) {
            q.like("name", name);
        }
        OrgAccessTool.applyScope(q);
        return findAll(q, pageable);
    }

    /**
     * 镜像下拉选项（同样受组织数据范围约束）。
     */
    public List<Image> listOptions(String searchText) {
        Spec<Image> q = Spec.of();
        if (StrUtil.isNotBlank(searchText)) {
            q.orLike(searchText, "imageUrl", "name");
        }
        OrgAccessTool.applyScope(q);
        return findAll(q, Sort.by(Sort.Direction.DESC, "updateTime"));
    }

    /**
     * 按 id 读取镜像并校验组织权限。
     */
    public Image requireAccessibleImage(String id) {
        Image image = findById(id).orElse(null);
        if (image == null) {
            throw new io.github.jiangood.openadmin.util.BusinessException("镜像不存在");
        }
        OrgAccessTool.assertAccess(image.getSysOrg());
        return image;
    }

    /**
     * 按地址读取镜像并校验组织权限；不存在时返回 null。
     */
    public Image findAccessibleByImageUrl(String imageUrl) {
        Image image = findByImageUrl(imageUrl);
        if (image != null) {
            OrgAccessTool.assertAccess(image.getSysOrg());
        }
        return image;
    }

    /**
     * 按 imageUrl 新增或更新镜像（构建/同步时调用）。
     */
    @Transactional
    public Image upsert(String imageUrl, String name, String source, String registryId, SysOrg sysOrg) {
        if (StrUtil.isBlank(imageUrl)) {
            return null;
        }
        Image image = imageRepository.findByImageUrl(imageUrl);
        if (image == null) {
            image = new Image();
            image.setImageUrl(imageUrl);
        }
        if (StrUtil.isNotBlank(name)) {
            image.setName(name);
        }
        if (StrUtil.isNotBlank(source)) {
            image.setSource(source);
        }
        if (StrUtil.isNotBlank(registryId)) {
            image.setRegistryId(registryId);
        }
        if (sysOrg != null) {
            image.setSysOrg(sysOrg);
        }
        return imageRepository.save(image);
    }

    @Transactional
    public void deleteByImageUrl(String imageUrl) {
        Image image = findByImageUrl(imageUrl);
        if (image != null) {
            imageRepository.deleteById(image.getId());
        }
    }

}
