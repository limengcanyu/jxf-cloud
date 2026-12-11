package com.spring.cloud.common.message.kafka.lag;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 采集调度：成功落指标、失败把 success 置 0 且不覆盖旧值、没有消费组时不启动、间隔非法直接拒绝。
 */
@DisplayName("lag 采集调度")
class ConsumerLagMonitorTest {

    private SimpleMeterRegistry registry;

    private ConsumerLagMetrics metrics;

    private ConsumerLagCollector collector;

    private ConsumerLagProperties properties;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new ConsumerLagMetrics(registry);
        collector = mock(ConsumerLagCollector.class);
        properties = new ConsumerLagProperties();
        properties.setEnabled(true);
        properties.setInterval(Duration.ofSeconds(30));
        properties.setGroupIds(List.of("athena-point"));
    }

    @AfterEach
    void tearDown() {
        registry.close();
    }

    private ConsumerLagMonitor monitor(List<String> groups) {
        return new ConsumerLagMonitor(properties, collector, metrics, groups);
    }

    @Test
    @DisplayName("采集成功：分区 lag 与成员数都进指标，success=1")
    void publishesSnapshotOnSuccess() throws Exception {
        when(collector.collect(anyCollection(), anyCollection())).thenReturn(new ConsumerLagSnapshot(
                List.of(new PartitionLag("athena-point", "athena.point.increase", 0, 42),
                        new PartitionLag("athena-point", "athena.point.increase", 1, 8)),
                Map.of("athena-point", 2)));

        monitor(List.of("athena-point")).collectOnce();

        assertThat(metrics.lagOf("athena-point", "athena.point.increase", 0)).isEqualTo(42);
        assertThat(metrics.lagOf("athena-point", "athena.point.increase", 1)).isEqualTo(8);
        assertThat(metrics.membersOf("athena-point")).isEqualTo(2);
        assertThat(metrics.successFlag()).isEqualTo(1);
        assertThat(metrics.errorCount()).isZero();
    }

    @Test
    @DisplayName("采集抛异常：success=0、错误计数 +1，旧数据不被覆盖")
    void marksFailureWithoutOverwritingLastSnapshot() throws Exception {
        when(collector.collect(anyCollection(), anyCollection()))
                .thenReturn(new ConsumerLagSnapshot(
                        List.of(new PartitionLag("athena-point", "athena.point.increase", 0, 42)),
                        Map.of("athena-point", 1)))
                .thenThrow(new IllegalStateException("broker 不可达"));
        ConsumerLagMonitor monitor = monitor(List.of("athena-point"));

        monitor.collectOnce();
        monitor.collectOnce();

        assertThat(metrics.successFlag()).isZero();
        assertThat(metrics.errorCount()).isEqualTo(1);
        assertThat(metrics.lagOf("athena-point", "athena.point.increase", 0)).isEqualTo(42);
    }

    @Test
    @DisplayName("没有可观测消费组时不启动调度")
    void doesNotStartWithoutGroups() {
        ConsumerLagMonitor monitor = monitor(List.of());

        monitor.start();

        assertThat(monitor.isRunning()).isFalse();
    }

    @Test
    @DisplayName("间隔为 0 直接拒绝，避免把采集打成死循环")
    void rejectsNonPositiveInterval() {
        properties.setInterval(Duration.ZERO);
        ConsumerLagMonitor monitor = monitor(List.of("athena-point"));

        assertThatThrownBy(monitor::start).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("启动后可运行，停止后排空调度并关闭 AdminClient")
    void startsAndStops() {
        ConsumerLagMonitor monitor = monitor(List.of("athena-point"));

        monitor.start();
        assertThat(monitor.isRunning()).isTrue();

        monitor.stop();
        assertThat(monitor.isRunning()).isFalse();
        verify(collector).close();
    }

    @Test
    @DisplayName("调度会按间隔真的跑起来")
    void schedulesPeriodicCollection() throws Exception {
        when(collector.collect(anyCollection(), anyCollection()))
                .thenReturn(ConsumerLagSnapshot.EMPTY);
        properties.setInterval(Duration.ofMillis(20));
        ConsumerLagMonitor monitor = monitor(List.of("athena-point"));

        monitor.start();
        long deadline = System.currentTimeMillis() + 3_000;
        while (metrics.successFlag() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        monitor.stop();

        assertThat(metrics.successFlag()).isEqualTo(1);
        verify(collector, org.mockito.Mockito.atLeastOnce()).collect(any(), any());
    }
}
