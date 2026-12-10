package com.spring.cloud.common.message.kafka.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;

/**
 * 把消费结果挂到 Micrometer。三个结果统一成一个 Counter，靠 {@code result} 标签区分，
 * 这样告警里用 {@code sum by (result)} 就能一次拿到全部口径。
 */
public class MicrometerConsumerMetricsRecorder implements ConsumerMetricsRecorder {

    /**
     * 消费条数，标签 {@code consumer}（consumerId:handlerName）与 {@code result}（processed/duplicate/failed）。
     */
    public static final String MESSAGES_METRIC = "athena.consumer.messages";

    /**
     * 处理耗时，标签 {@code consumer}。
     */
    public static final String DURATION_METRIC = "athena.consumer.duration";

    public static final String RESULT_PROCESSED = "processed";

    public static final String RESULT_DUPLICATE = "duplicate";

    public static final String RESULT_FAILED = "failed";

    private final MeterRegistry registry;

    public MicrometerConsumerMetricsRecorder(MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void processed(String consumer, long nanos) {
        count(consumer, RESULT_PROCESSED);
        Timer.builder(DURATION_METRIC)
                .description("一次消费的处理耗时（含去重标记写入）")
                .tag("consumer", consumer)
                .register(registry)
                .record(nanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public void duplicate(String consumer) {
        count(consumer, RESULT_DUPLICATE);
    }

    @Override
    public void failed(String consumer) {
        count(consumer, RESULT_FAILED);
    }

    private void count(String consumer, String result) {
        Counter.builder(MESSAGES_METRIC)
                .description("Kafka 消费消息条数，按结果分类")
                .tag("consumer", consumer)
                .tag("result", result)
                .register(registry)
                .increment();
    }
}
