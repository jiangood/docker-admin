package io.github.jiangood.docker.admin.util;

import io.github.jiangood.docker.admin.entity.App;
import io.github.jiangood.docker.admin.entity.converter.AppConfigConverter;
import io.github.jiangood.openadmin.util.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PortMappingUtilsTest {

    private static App.PortBinding port(String publicPort, String privatePort, String protocol) {
        App.PortBinding p = new App.PortBinding();
        p.setPublicPort(publicPort);
        p.setPrivatePort(privatePort);
        p.setProtocol(protocol);
        return p;
    }

    private static App.AppConfig config(App.PortBinding... ports) {
        App.AppConfig cfg = new App.AppConfig();
        cfg.setPorts(List.of(ports));
        return cfg;
    }

    @Test
    void singlePortAndUnmappedPort() {
        List<PortMappingUtils.PortMapping> expanded = PortMappingUtils.expand(config(
                port("8080", "80", "TCP"),
                port(null, "443", null)));

        assertEquals(2, expanded.size());
        assertEquals(80, expanded.get(0).privatePort());
        assertEquals(8080, expanded.get(0).publicPort());
        assertEquals("tcp", expanded.get(0).protocol());
        assertEquals(443, expanded.get(1).privatePort());
        assertNull(expanded.get(1).publicPort());
        assertEquals("tcp", expanded.get(1).protocol());
    }

    @Test
    void equalLengthRangeExpandsPairByPair() {
        List<PortMappingUtils.PortMapping> expanded =
                PortMappingUtils.expand(config(port("8000-8002", "80-82", "TCP")));

        assertEquals(3, expanded.size());
        for (int i = 0; i < 3; i++) {
            assertEquals(80 + i, expanded.get(i).privatePort());
            assertEquals(8000 + i, expanded.get(i).publicPort());
        }
    }

    @Test
    void singleContainerPortWithHostRangeReplicatesMappings() {
        List<PortMappingUtils.PortMapping> expanded =
                PortMappingUtils.expand(config(port("8000~8002", "80", "udp")));

        assertEquals(3, expanded.size());
        for (int i = 0; i < 3; i++) {
            assertEquals(80, expanded.get(i).privatePort());
            assertEquals(8000 + i, expanded.get(i).publicPort());
            assertEquals("udp", expanded.get(i).protocol());
        }
    }

    @Test
    void unmappedPrivateRangeExposesEveryPort() {
        List<PortMappingUtils.PortMapping> expanded =
                PortMappingUtils.expand(config(port("", "9000-9002", "tcp")));

        assertEquals(3, expanded.size());
        assertEquals(9000, expanded.get(0).privatePort());
        assertEquals(9002, expanded.get(2).privatePort());
        assertNull(expanded.get(0).publicPort());
    }

    @Test
    void readsHistoricalNumericJson() {
        String json = "{\"networkMode\":\"bridge\",\"ports\":["
                + "{\"publicPort\":8080,\"privatePort\":80,\"protocol\":\"tcp\"},"
                + "{\"publicPort\":null,\"privatePort\":443,\"protocol\":\"tcp\"}]}";
        App.AppConfig cfg = new AppConfigConverter().convertToEntityAttribute(json);
        List<PortMappingUtils.PortMapping> expanded = PortMappingUtils.expand(cfg);
        assertEquals(2, expanded.size());
        assertEquals(8080, expanded.get(0).publicPort());
        assertEquals(80, expanded.get(0).privatePort());
        assertNull(expanded.get(1).publicPort());
        assertEquals(443, expanded.get(1).privatePort());
    }

    @Test
    void blankRowIsIgnored() {
        List<PortMappingUtils.PortMapping> expanded = PortMappingUtils.expand(config(port(null, null, "TCP")));
        assertEquals(0, expanded.size());
    }

    @Test
    void rejectsMismatchedRangeCountsAndReversedRanges() {
        assertThrows(BusinessException.class,
                () -> PortMappingUtils.validate(config(port("8000-8005", "80-82", "TCP"))));
        assertThrows(BusinessException.class,
                () -> PortMappingUtils.validate(config(port("8000-7990", "80-82", "TCP"))));
        assertThrows(BusinessException.class,
                () -> PortMappingUtils.validate(config(port("70000", "80", "TCP"))));
        assertThrows(BusinessException.class,
                () -> PortMappingUtils.validate(config(port("abc", "80", "TCP"))));
    }
}
