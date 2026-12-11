package com.spring.cloud.common.message.kafka.lag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 定时采集 lag 并发布指标。
 *
 * <p>生命周期沿用组件里的 {@code SmartLifecycle} 范式：随容器启动、随容器关闭，
 * 关闭时先停调度再关 {@code AdminClient}。采集异常只记日志与指标，不往外抛——
 * 调度线程抛异常会直接终止后续所有采集，那才是真的停摆。</p>
 */
public class ConsumerLagMonitor implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(ConsumerLagMonitor.class);

    private final ConsumerLagProperties properties;

    private final ConsumerLagCollector collector;

    private final ConsumerLagMetrics metrics;

    private final List<String> groupIds;

    private ScheduledExecutorService executor;

    private volatile boolean running;

    public ConsumerLagMonitor(ConsumerLagProperties properties, ConsumerLagCollector collector,
                              ConsumerLagMetrics metrics, List<String> groupIds) {
        this.properties = properties;
        this.collector = collector;
        this.metrics = metrics;
        this.groupIds = List.copyOf(groupIds);
    }

    @Override
    public void start() {
        if (groupIds.isEmpty()) {
            LOG.warn("lag 采集已开启但没有可观测的消费组：配置 athena.reliable-message.kafka.lag.group-ids "
                    + "或 spring.kafka.consumer.group-id");
            return;
        }
        Duration interval = properties.getInterval();
        if (interval == null || interval.isZero() || interval.isNegative()) {
            throw new IllegalStateException("athena.reliable-message.kafka.lag.interval 必须大于 0");
        }
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "athena-consumer-lag");
            thread.setDaemon(true);
            return thread;
        });
        long millis = interval.toMillis();
        executor.scheduleWithFixedDelay(this::collectOnce, millis, millis, TimeUnit.MILLISECONDS);
        running = true;
        LOG.info("lag 采集已启动：groups={}，间隔 {}ms", groupIds, millis);
    }

    /**
     * 采集一次。包内可见，测试直接调用，不必等调度。
     */
    void collectOnce() {
        try {
            ConsumerLagSnapshot snapshot = collector.collect(groupIds, properties.getTopicPrefixes());
            metrics.publish(snapshot);
            if (LOG.isDebugEnabled()) {
                LOG.debug("lag 采集成功：{} 行，members={}", snapshot.partitions().size(), snapshot.members());
            }
        } catch (Exception error) {
            metrics.markFailure();
            LOG.warn("lag 采集失败，本次结果标记为 unknown：{}", error.toString());
        }
    }

    @Override
    public void stop() {
        running = false;
        ScheduledExecutorService current = executor;
        executor = null;
        if (current != null) {
            current.shutdownNow();
            try {
                current.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        collector.close();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
