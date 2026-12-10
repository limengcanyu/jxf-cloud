package com.spring.cloud.common.message.kafka.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 指标口径必须固定下来：告警表达式是按 {@code result} 标签写的，标签值一改，告警就静默失效。
 */
class MicrometerConsumerMetricsRecorderTest {

    private SimpleMeterRegistry registry;

    private MicrometerConsumerMetricsRecorder recorder;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        recorder = new MicrometerConsumerMetricsRecorder(registry);
    }

    @Test
    @DisplayName("成功、重复、失败分别落到不同的 result 标签")
    void countsByResult() {
        recorder.processed("svc:order", TimeUnit.MILLISECONDS.toNanos(12));
        recorder.processed("svc:order", TimeUnit.MILLISECONDS.toNanos(8));
        recorder.duplicate("svc:order");
        recorder.failed("svc:point");

        assertEquals(2, counter("svc:order", "processed"));
        assertEquals(1, counter("svc:order", "duplicate"));
        assertEquals(0, counter("svc:order", "failed"));
        assertEquals(1, counter("svc:point", "failed"));
    }

    @Test
    @DisplayName("耗时只记在真正执行的那一次上")
    void recordsDurationOnlyForProcessed() {
        recorder.processed("svc:order", TimeUnit.MILLISECONDS.toNanos(12));
        recorder.duplicate("svc:order");

        Timer timer = registry.find(MicrometerConsumerMetricsRecorder.DURATION_METRIC)
                .tag("consumer", "svc:order").timer();
        assertEquals(1, timer.count());
        assertEquals(12, timer.totalTime(TimeUnit.MILLISECONDS), 0.5);
    }

    @Test
    @DisplayName("没有 micrometer 时 NOOP 不出错")
    void noopDoesNothing() {
        ConsumerMetricsRecorder noop = ConsumerMetricsRecorder.NOOP;
        noop.processed("svc:order", 1L);
        noop.duplicate("svc:order");
        noop.failed("svc:order");
        assertEquals(0, registry.find(MicrometerConsumerMetricsRecorder.MESSAGES_METRIC).counters().size());
    }

    private double counter(String consumer, String result) {
        Counter counter = registry.find(MicrometerConsumerMetricsRecorder.MESSAGES_METRIC)
                .tag("consumer", consumer).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }
}
