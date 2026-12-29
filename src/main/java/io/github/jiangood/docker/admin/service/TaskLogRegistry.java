package io.github.jiangood.docker.admin.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.Closeable;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
public class TaskLogRegistry {

    private final Set<String> running = ConcurrentHashMap.newKeySet();

    private final Map<String, Closeable> cancellables = new ConcurrentHashMap<>();

    public void start(String logId) {
        if (logId != null) {
            running.add(logId);
        }
    }

    public void register(String logId, Closeable cancellable) {
        if (logId != null && cancellable != null) {
            cancellables.put(logId, cancellable);
        }
    }

    public boolean cancel(String logId) {
        if (logId == null) {
            return false;
        }
        Closeable cancellable = cancellables.remove(logId);
        if (cancellable == null) {
            return false;
        }
        try {
            cancellable.close();
        } catch (IOException e) {
            log.debug("关闭任务资源失败: {}", e.getMessage());
        }
        return true;
    }

    public void finish(String logId) {
        if (logId != null) {
            running.remove(logId);
            cancellables.remove(logId);
        }
    }

    public boolean isRunning(String logId) {
        return logId != null && running.contains(logId);
    }
}
