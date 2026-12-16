package io.github.jiangood.docker.admin.service;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.BlkioStatEntry;
import com.github.dockerjava.api.model.BlkioStatsConfig;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.CpuStatsConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.MemoryStatsConfig;
import com.github.dockerjava.api.model.StatisticNetworksConfig;
import com.github.dockerjava.api.model.Statistics;
import com.github.dockerjava.api.model.StatsConfig;
import io.github.jiangood.docker.admin.dao.AppRepository;
import io.github.jiangood.docker.admin.dto.ContainerUsageVo;
import io.github.jiangood.docker.admin.dto.HostUsageVo;
import io.github.jiangood.docker.admin.entity.App;
import io.github.jiangood.docker.admin.entity.Host;
import io.github.jiangood.docker.sdk.engine.DockerClientManager;
import io.github.jiangood.openadmin.util.BusinessException;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 主机实时用量：等价于 {@code docker stats} 的按需采集与汇总。
 * <p>
 * 为什么单独一个服务（而不是塞进 {@link HostSummaryService}）：
 * <ul>
 *   <li>静态容量（{@code docker info}）很快，实时用量（每台主机、每个运行中容器各一次
 *       {@code /stats}）要慢一个数量级，两者的超时、缓存与降级策略完全不同；</li>
 *   <li>{@code /stats?stream=0} 在 docker 守护进程内部要采两个样本（间隔约 1 秒）才有 CPU 百分比，
 *       所以「一轮采集 ≈ 1 秒起」是硬开销，只能靠并发分摊。</li>
 * </ul>
 * 采集策略：一次采集内的 info / 容器列表 / 全部 stats 共用一个 {@link DockerClient}（SSH 是一条 Session 多 Channel），
 * 容器级任务放进固定线程池，超时只影响单个容器；主机级用
 * {@link DockerClientManager#callWithTimeout} 兜住传输层卡死。
 * <p>
 * 只有主机详情「监控」Tab 会调用 {@link #usage(String)} 现采一轮：不做后台定时采集，也不落库。
 */
@Slf4j
@Service
public class HostUsageService {

    /**
     * 应用容器标签键：与 {@link DockerClientManager#getAppLabelFilter(String)} 保持一致。
     */
    private static final String APP_LABEL = "app.name";

    /** 单台主机一轮采集的总预算（含建立连接、info、容器列表与全部 stats）。 */
    private static final Duration PER_HOST_TIMEOUT = Duration.ofSeconds(8);

    /** 主机内部等待容器结果的预算（从进入采集算起，含 info / 容器列表的耗时）。 */
    private static final long CONTAINER_BUDGET_MILLIS = 6_000;

    /** 单容器采集超时：dockerd 的两次采样本身约 1 秒，留足余量。 */
    private static final long PER_CONTAINER_TIMEOUT_MILLIS = 4_000;

    /** 容器详情「监控」页签单次采集的总预算（建立连接 + inspect + info + stats）。 */
    private static final Duration PER_CONTAINER_HOST_TIMEOUT = Duration.ofSeconds(8);

    @Resource
    private HostService hostService;

    @Resource
    private DockerClientManager dockerClientManager;

    @Resource
    private AppRepository appRepository;

    /** 容器 stats 线程池。固定大小：每个请求在 dockerd 内部都要等一次采样周期，
     * 并发再高只会把主机压垮，不会更快。
     */
    private final ExecutorService statsExecutor = Executors.newFixedThreadPool(12, r -> {
        Thread thread = new Thread(r, "container-stats");
        thread.setDaemon(true);
        return thread;
    });

    /** 同一主机的在途采集：并发的监控请求只真正采一次。 */
    private final Map<String, CompletableFuture<HostUsageVo>> inflight = new ConcurrentHashMap<>();

    @PreDestroy
    void shutdownExecutor() {
        statsExecutor.shutdownNow();
    }

    /**
     * 单台主机的实时用量（主机详情「监控」Tab 用，含逐容器明细）。
     */
    public HostUsageVo usage(String hostId) {
        Host host = hostService.findById(hostId)
                .orElseThrow(() -> new BusinessException("主机不存在"));
        return collect(host);
    }

    /**
     * 单个容器的实时用量（容器详情「监控」页签用），等价于 {@code docker stats <容器>} 的一行。
     * <p>
     * 与 {@link #usage(String)} 的区别：不列主机上的其他容器、也不做主机汇总，只采这一个容器。
     * 采集失败（容器已停止、容器不存在、主机不可达等）时返回带 {@link ContainerUsageVo#getError()}
     * 的对象而不是抛错，前端据此在页签里就地展示原因。
     */
    public ContainerUsageVo containerUsage(Host host, String containerId) {
        ContainerUsageVo vo;
        try {
            vo = dockerClientManager.callWithTimeout(host, PER_CONTAINER_HOST_TIMEOUT,
                    client -> collectSingle(client, containerId));
        } catch (NotFoundException e) {
            vo = new ContainerUsageVo();
            vo.setId(containerId);
            vo.setError("容器不存在或已被删除");
        } catch (Exception e) {
            log.warn("实时用量：主机 {} 容器 {} 采集失败：{}", host.getName(), containerId, e.toString());
            vo = new ContainerUsageVo();
            vo.setId(containerId);
            vo.setError(rootMessage(e));
        }
        vo.setHostId(host.getId());
        vo.setHostName(host.getName());
        vo.setCollectedAt(System.currentTimeMillis());
        return vo;
    }

    /**
     * 单个容器的一次采集：先确认容器在运行（已停止的容器 stats 没有意义，dockerd 也会直接拒绝），
     * 再取主机 CPU 核数作为 {@code online_cpus} 缺失时的兜底，最后采一次 stats 快照。
     */
    private ContainerUsageVo collectSingle(DockerClient client, String containerId) {
        InspectContainerResponse inspect = client.inspectContainerCmd(containerId).exec();

        ContainerUsageVo vo = new ContainerUsageVo();
        vo.setId(inspect.getId());
        vo.setName(trimSlash(inspect.getName()));
        if (inspect.getConfig() != null) {
            vo.setImage(inspect.getConfig().getImage());
        }

        InspectContainerResponse.ContainerState state = inspect.getState();
        if (state == null || !Boolean.TRUE.equals(state.getRunning())) {
            vo.setError("容器未运行，没有实时用量");
            return vo;
        }

        Info info = client.infoCmd().exec();
        fill(vo, stats(client, containerId), info.getNCPU());
        return vo;
    }

    private static String trimSlash(String name) {
        if (name == null) {
            return null;
        }
        return name.startsWith("/") ? name.substring(1) : name;
    }

    /**
     * 采集并合并同一主机的在途请求，只真正采一次。
     */
    private HostUsageVo collect(Host host) {
        CompletableFuture<HostUsageVo> mine = new CompletableFuture<>();
        CompletableFuture<HostUsageVo> running = inflight.putIfAbsent(host.getId(), mine);
        if (running != null) {
            try {
                return running.get(PER_HOST_TIMEOUT.toMillis() + 3_000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return failed(host, "采集被中断", 0);
            } catch (Exception e) {
                return failed(host, "采集超时", 0);
            }
        }

        long start = System.currentTimeMillis();
        try {
            HostUsageVo vo = dockerClientManager.callWithTimeout(host, PER_HOST_TIMEOUT,
                    client -> collectWithClient(host, client));
            vo.setDurationMillis(System.currentTimeMillis() - start);
            vo.setCollectedAt(System.currentTimeMillis());
            mine.complete(vo);
            return vo;
        } catch (Exception e) {
            log.warn("实时用量：主机 {} 采集失败：{}", host.getName(), e.toString());
            HostUsageVo vo = failed(host, rootMessage(e), System.currentTimeMillis() - start);
            mine.complete(vo);
            return vo;
        } finally {
            inflight.remove(host.getId(), mine);
        }
    }

    private HostUsageVo collectWithClient(Host host, DockerClient client) {
        // 预算从进入采集算起：info / 列表慢的时候，留给容器 stats 的时间相应变少，
        // 保证整体仍在外层 PER_HOST_TIMEOUT 内收口
        long deadline = System.currentTimeMillis() + CONTAINER_BUDGET_MILLIS;

        HostUsageVo vo = new HostUsageVo();
        vo.setHostId(host.getId());
        vo.setName(host.getName());

        Info info = client.infoCmd().exec();
        vo.setCpus(info.getNCPU());
        vo.setMemoryTotal(info.getMemTotal());

        // 只统计运行中的容器：已停止的容器没有用量，逐个 stats 只是白等 1 秒
        List<Container> containers = client.listContainersCmd().withShowAll(false).exec();
        vo.setContainersRunning(containers.size());
        vo.setReachable(true);

        Map<String, App> appsByName = loadAppsByName(host.getId());

        List<Future<ContainerUsageVo>> futures = new ArrayList<>(containers.size());
        for (Container container : containers) {
            futures.add(statsExecutor.submit(() -> containerUsage(client, container, info.getNCPU(), appsByName)));
        }

        for (int i = 0; i < containers.size(); i++) {
            Container container = containers.get(i);
            Future<ContainerUsageVo> future = futures.get(i);
            ContainerUsageVo usage;
            try {
                long remain = deadline - System.currentTimeMillis();
                // 预算用完就不再等；已经算完的仍然直接取结果
                if (remain <= 0 && !future.isDone()) {
                    throw new TimeoutException();
                }
                usage = future.get(Math.max(1, remain), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                usage = failedUsage(container, "采集被中断");
            } catch (TimeoutException e) {
                // 不打断在跑的任务：stats 自身有 4 秒超时，打断反而可能把中断标志带进下一个池内任务
                future.cancel(false);
                usage = failedUsage(container, "采集超时");
            } catch (Exception e) {
                usage = failedUsage(container, rootMessage(e));
            }
            applyApp(usage, container, appsByName);
            vo.getContainers().add(usage);
        }

        aggregate(vo);
        return vo;
    }

    private Map<String, App> loadAppsByName(String hostId) {
        try {
            List<App> apps = appRepository.findAllByHost_Id(hostId);
            if (apps == null || apps.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<String, App> map = new HashMap<>(apps.size());
            for (App app : apps) {
                if (app != null && app.getName() != null) {
                    map.put(app.getName(), app);
                }
            }
            return map;
        } catch (Exception e) {
            log.warn("加载主机应用映射失败 hostId={}：{}", hostId, e.toString());
            return Collections.emptyMap();
        }
    }

    private ContainerUsageVo containerUsage(DockerClient client, Container container, Integer hostCpus,
                                           Map<String, App> appsByName) {
        ContainerUsageVo vo = new ContainerUsageVo();
        vo.setId(container.getId());
        vo.setName(firstName(container.getNames()));
        vo.setImage(container.getImage());
        applyApp(vo, container, appsByName);
        try {
            Statistics statistics = stats(client, container.getId());
            fill(vo, statistics, hostCpus);
        } catch (Exception e) {
            vo.setError(rootMessage(e));
        }
        return vo;
    }

    private static void applyApp(ContainerUsageVo vo, Container container, Map<String, App> appsByName) {
        if (vo == null || container == null || appsByName == null || appsByName.isEmpty()) {
            return;
        }
        Map<String, String> labels = container.getLabels();
        if (labels == null) {
            return;
        }
        String appName = labels.get(APP_LABEL);
        if (appName == null) {
            return;
        }
        App app = appsByName.get(appName);
        if (app != null) {
            vo.setAppId(app.getId());
            vo.setAppName(app.getName());
        } else {
            vo.setAppName(appName);
        }
    }

    /**
     * 取一次 stats 快照（{@code stream=0}）。
     * <p>
     * 不用 {@code stream=1}：持续流会一直占着连接与线程，页面只关心当前这一刻。
     * {@code stream=0} 时 docker 会在守护进程内采两次样本（间隔约 1 秒）再返回，
     * 这样 {@code precpu_stats} 有值，CPU 百分比才算得出来。
     */
    private Statistics stats(DockerClient client, String containerId) {
        AtomicReference<Statistics> holder = new AtomicReference<>();
        ResultCallback.Adapter<Statistics> callback = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Statistics statistics) {
                holder.set(statistics);
            }
        };

        try {
            client.statsCmd(containerId).withNoStream(true).exec(callback);
            if (!callback.awaitCompletion(PER_CONTAINER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("采集超时");
            }
            Statistics statistics = holder.get();
            if (statistics == null) {
                throw new IllegalStateException("docker 未返回统计数据");
            }
            return statistics;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("采集被中断", e);
        }
    }

    /**
     * 按 docker CLI 的口径换算容器用量。
     */
    private static void fill(ContainerUsageVo vo, Statistics statistics, Integer hostCpus) {
        // CPU% = (cpuDelta / systemDelta) * onlineCpus * 100
        CpuStatsConfig cpu = statistics.getCpuStats();
        CpuStatsConfig pre = statistics.getPreCpuStats();
        Long total = totalUsage(cpu);
        Long preTotal = totalUsage(pre);
        Long system = cpu == null ? null : cpu.getSystemCpuUsage();
        Long preSystem = pre == null ? null : pre.getSystemCpuUsage();
        if (total != null && preTotal != null && system != null && preSystem != null && system > preSystem) {
            long cpuDelta = Math.max(0, total - preTotal);
            long systemDelta = system - preSystem;
            long cores = positive(cpu.getOnlineCpus(), hostCpus);
            vo.setCpuPercent((double) cpuDelta / systemDelta * cores * 100.0);
        }

        MemoryStatsConfig memory = statistics.getMemoryStats();
        if (memory != null) {
            Long usage = memory.getUsage();
            Long limit = memory.getLimit();
            if (usage != null) {
                // 与 docker stats 一致：扣掉可回收的 inactive_file（cgroup v1 total_inactive_file / v2 inactive_file）
                Long inactive = inactiveFile(memory.getStats());
                if (inactive != null && inactive > 0 && inactive < usage) {
                    usage -= inactive;
                }
                vo.setMemUsage(usage);
                if (limit != null && limit > 0) {
                    vo.setMemPercent(usage * 100.0 / limit);
                }
            }
            vo.setMemLimit(limit);
        }

        Map<String, StatisticNetworksConfig> networks =
                statistics.getNetworks() != null ? statistics.getNetworks() : statistics.getNetwork();
        if (networks != null) {
            long rx = 0;
            long tx = 0;
            for (StatisticNetworksConfig network : networks.values()) {
                rx += nvl(network.getRxBytes());
                tx += nvl(network.getTxBytes());
            }
            vo.setNetRx(rx);
            vo.setNetTx(tx);
        }

        // 块 I/O：docker stats 在没有 I/O 时显示 0B，因此有列表按 0 起算；整个 blkio 缺失也按 0 处理
        long blockRead = 0;
        long blockWrite = 0;
        BlkioStatsConfig blkio = statistics.getBlkioStats();
        if (blkio != null && blkio.getIoServiceBytesRecursive() != null) {
            for (BlkioStatEntry entry : blkio.getIoServiceBytesRecursive()) {
                if (entry.getValue() == null || entry.getOp() == null) {
                    continue;
                }
                if ("read".equalsIgnoreCase(entry.getOp())) {
                    blockRead += entry.getValue();
                } else if ("write".equalsIgnoreCase(entry.getOp())) {
                    blockWrite += entry.getValue();
                }
            }
        }
        vo.setBlockRead(blockRead);
        vo.setBlockWrite(blockWrite);

        if (statistics.getPidsStats() != null) {
            vo.setPids(statistics.getPidsStats().getCurrent());
        }
    }

    private static void aggregate(HostUsageVo vo) {
        double cores = 0;
        boolean hasCpu = false;
        long mem = 0;
        boolean hasMem = false;
        long netRx = 0;
        long netTx = 0;
        long blockRead = 0;
        long blockWrite = 0;

        for (ContainerUsageVo item : vo.getContainers()) {
            if (item.getCpuPercent() != null) {
                cores += item.getCpuPercent() / 100.0;
                hasCpu = true;
            }
            if (item.getMemUsage() != null) {
                mem += item.getMemUsage();
                hasMem = true;
            }
            netRx += nvl(item.getNetRx());
            netTx += nvl(item.getNetTx());
            blockRead += nvl(item.getBlockRead());
            blockWrite += nvl(item.getBlockWrite());
        }

        vo.setCpuCoresUsed(hasCpu ? round(cores, 2) : null);
        Integer cpus = vo.getCpus();
        vo.setCpuPercent(hasCpu && cpus != null && cpus > 0
                ? Math.min(100, round(cores / cpus * 100, 1))
                : null);

        vo.setMemUsed(hasMem ? mem : null);
        Long total = vo.getMemoryTotal();
        vo.setMemPercent(hasMem && total != null && total > 0
                ? Math.min(100, round((double) mem / total * 100, 1))
                : null);

        vo.setNetRx(netRx);
        vo.setNetTx(netTx);
        vo.setBlockRead(blockRead);
        vo.setBlockWrite(blockWrite);
    }

    private static HostUsageVo failed(Host host, String error, long durationMillis) {
        HostUsageVo vo = new HostUsageVo();
        vo.setHostId(host.getId());
        vo.setName(host.getName());
        vo.setReachable(false);
        vo.setError(error);
        vo.setDurationMillis(durationMillis);
        vo.setCollectedAt(System.currentTimeMillis());
        return vo;
    }

    private static ContainerUsageVo failedUsage(Container container, String error) {
        ContainerUsageVo vo = new ContainerUsageVo();
        vo.setId(container.getId());
        vo.setName(firstName(container.getNames()));
        vo.setImage(container.getImage());
        vo.setError(error);
        return vo;
    }

    private static Long totalUsage(CpuStatsConfig cpu) {
        return cpu == null || cpu.getCpuUsage() == null ? null : cpu.getCpuUsage().getTotalUsage();
    }

    private static Long inactiveFile(StatsConfig stats) {
        if (stats == null) {
            return null;
        }
        Long totalInactive = stats.getTotalInactiveFile();
        return totalInactive != null ? totalInactive : stats.getInactiveFile();
    }

    private static long positive(Long primary, Integer fallback) {
        if (primary != null && primary > 0) {
            return primary;
        }
        return fallback == null || fallback < 1 ? 1 : fallback;
    }

    private static double round(double value, int digits) {
        double factor = Math.pow(10, digits);
        return Math.round(value * factor) / factor;
    }

    private static long nvl(Long value) {
        return value == null ? 0L : value;
    }

    private static String firstName(String[] names) {
        if (names == null || names.length == 0 || names[0] == null) {
            return null;
        }
        String name = names[0];
        return name.startsWith("/") ? name.substring(1) : name;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }
}
