package io.github.jiangood.docker.admin.util;

import cn.hutool.core.util.StrUtil;
import io.github.jiangood.docker.admin.entity.App;
import io.github.jiangood.openadmin.util.BusinessException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 应用端口映射配置的校验与展开。
 * <p>
 * publicPort / privatePort 直接保存单端口或范围文本（如 "8080"、"8000-8010"），
 * 校验后展开为一条条单端口映射供 Docker API 使用（Docker Engine 只接受逐个端口的 PortBinding）。
 */
public final class PortMappingUtils {

    private static final int MIN_PORT = 1;
    private static final int MAX_PORT = 65535;
    private static final Pattern RANGE_PATTERN = Pattern.compile("^(\\d+)(?:\\s*[-~～]\\s*(\\d+))?$");

    private PortMappingUtils() {
    }

    /** 展开后的单端口映射。 */
    public record PortMapping(int privatePort, Integer publicPort, String protocol) {
    }

    private record PortRange(int start, int end) {
        int count() {
            return end - start + 1;
        }
    }

    /**
     * 校验端口配置，配置非法时抛出业务异常。
     */
    public static void validate(App.AppConfig cfg) {
        if (cfg == null || cfg.getPorts() == null) {
            return;
        }
        for (App.PortBinding p : cfg.getPorts()) {
            if (p == null || isBlankRow(p)) {
                continue;
            }
            if (StrUtil.isBlank(p.getPrivatePort())) {
                throw new BusinessException("端口映射：请填写容器端口");
            }
            PortRange priv = parseRange(p.getPrivatePort(), "容器端口");
            if (StrUtil.isBlank(p.getPublicPort())) {
                continue;
            }
            PortRange pub = parseRange(p.getPublicPort(), "主机端口");
            // 容器单端口可以映射到多个主机端口；容器多端口必须与主机端口一一对应
            if (priv.count() > 1 && pub.count() != priv.count()) {
                throw new BusinessException("端口范围数量不一致：主机端口 "
                        + p.getPublicPort().trim() + " 共 " + pub.count() + " 个，容器端口 "
                        + p.getPrivatePort().trim() + " 共 " + priv.count() + " 个");
            }
        }
    }

    /**
     * 校验并展开为单端口映射列表。同一 容器端口/协议/主机端口 的重复行会被去重。
     */
    public static List<PortMapping> expand(App.AppConfig cfg) {
        List<PortMapping> result = new ArrayList<>();
        if (cfg == null || cfg.getPorts() == null) {
            return result;
        }
        validate(cfg);

        Set<String> seen = new HashSet<>();
        for (App.PortBinding p : cfg.getPorts()) {
            if (p == null || isBlankRow(p)) {
                continue;
            }
            PortRange priv = parseRange(p.getPrivatePort(), "容器端口");
            PortRange pub = StrUtil.isBlank(p.getPublicPort()) ? null : parseRange(p.getPublicPort(), "主机端口");
            String protocol = normalizeProtocol(p.getProtocol());

            if (pub == null) {
                for (int i = 0; i < priv.count(); i++) {
                    addIfAbsent(result, seen, priv.start() + i, null, protocol);
                }
            } else if (priv.count() == 1) {
                for (int i = 0; i < pub.count(); i++) {
                    addIfAbsent(result, seen, priv.start(), pub.start() + i, protocol);
                }
            } else {
                for (int i = 0; i < priv.count(); i++) {
                    addIfAbsent(result, seen, priv.start() + i, pub.start() + i, protocol);
                }
            }
        }
        return result;
    }

    private static void addIfAbsent(List<PortMapping> result, Set<String> seen,
            int privatePort, Integer publicPort, String protocol) {
        String key = privatePort + "/" + protocol + "/" + publicPort;
        if (!seen.add(key)) {
            return;
        }
        result.add(new PortMapping(privatePort, publicPort, protocol));
    }

    private static boolean isBlankRow(App.PortBinding p) {
        return StrUtil.isBlank(p.getPrivatePort()) && StrUtil.isBlank(p.getPublicPort());
    }

    private static PortRange parseRange(String spec, String label) {
        String raw = spec == null ? "" : spec.trim();
        Matcher m = RANGE_PATTERN.matcher(raw);
        if (!m.matches()) {
            throw new BusinessException("端口映射：" + label + "格式不正确「" + raw
                    + "」，应为 8080 或 8000-8010");
        }
        int start;
        int end;
        try {
            start = Integer.parseInt(m.group(1));
            end = m.group(2) != null ? Integer.parseInt(m.group(2)) : start;
        } catch (NumberFormatException e) {
            throw new BusinessException("端口映射：" + label + "格式不正确「" + raw + "」");
        }
        checkPort(start, label);
        checkPort(end, label);
        if (end < start) {
            throw new BusinessException("端口映射：" + label + "范围 " + raw
                    + " 无效，结束端口不能小于起始端口");
        }
        return new PortRange(start, end);
    }

    private static void checkPort(int port, String label) {
        if (port < MIN_PORT || port > MAX_PORT) {
            throw new BusinessException("端口映射：" + label + " " + port + " 超出范围（1-65535）");
        }
    }

    private static String normalizeProtocol(String protocol) {
        return StrUtil.isBlank(protocol) ? "tcp" : protocol.trim().toLowerCase();
    }
}
