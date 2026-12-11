package com.spring.cloud.common.message.kafka.lag;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 把一次采集结果挂到 Micrometer。
 *
 * <p>lag 用 {@link MultiGauge}：每次采集整批替换行，行数随分区变化，用普通 Gauge 会越积越多。
 * {@code collect.success} 是 0/1 的 Gauge，告警规则必须带上它——采集挂了等于监控瞎了，
 * 不能让「没有数据」被读成「一切正常」。</p>
 */
public class ConsumerLagMetrics {

    public static final String LAG_METRIC = "athena.kafka.consumer.lag";

    public static final String MEMBERS_METRIC = "athena.kafka.consumer.members";

    public static final String SUCCESS_METRIC = "athena.kafka.consumer.collect.success";

    public static final String ERRORS_METRIC = "athena.kafka.consumer.collect.errors";

    private final MeterRegistry registry;

    private final MultiGauge lagGauge;

    private final Map<String, AtomicInteger> membersByGroup = new ConcurrentHashMap<>();

    private final AtomicInteger success = new AtomicInteger();

    private final Counter errors;

    public ConsumerLagMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.lagGauge = MultiGauge.builder(LAG_METRIC)
                .description("分区积压条数，按消费组与分区展开")
                .register(registry);
        Gauge.builder(SUCCESS_METRIC, success, AtomicInteger::doubleValue)
                .description("最近一次 lag 采集是否成功：1 成功，0 失败")
                .strongReference(true)
                .register(registry);
        this.errors = Counter.builder(ERRORS_METRIC)
                .description("lag 采集失败次数")
                .register(registry);
    }

    public void publish(ConsumerLagSnapshot snapshot) {
        List<MultiGauge.Row<?>> rows = new ArrayList<>(snapshot.partitions().size());
        for (PartitionLag partition : snapshot.partitions()) {
            rows.add(MultiGauge.Row.of(Tags.of(
                    "group", partition.group(),
                    "topic", partition.topic(),
                    "partition", String.valueOf(partition.partition())), partition.lag()));
        }
        lagGauge.register(rows, true);
        snapshot.members().forEach((group, count) -> memberGauge(group).set(count));
        success.set(1);
    }

    public void markFailure() {
        success.set(0);
        errors.increment();
    }

    private AtomicInteger memberGauge(String group) {
        return membersByGroup.computeIfAbsent(group, key -> {
            AtomicInteger holder = new AtomicInteger();
            Gauge.builder(MEMBERS_METRIC, holder, AtomicInteger::doubleValue)
                    .description("消费组当前成员数，0 表示没有活着的消费者")
                    .tag("group", key)
                    .strongReference(true)
                    .register(registry);
            return holder;
        });
    }

    /**
     * 采集次数，便于测试与排查「调度有没有在跑」。
     */
    public long errorCount() {
        return (long) errors.count();
    }

    public int successFlag() {
        return success.get();
    }

    /**
     * 暴露给测试断言：读某一行 lag 的当前值。
     */
    public double lagOf(String group, String topic, int partition) {
        var gauge = registry.find(LAG_METRIC)
                .tags("group", group, "topic", topic, "partition", String.valueOf(partition))
                .gauge();
        return gauge == null ? Double.NaN : gauge.value();
    }

    public double membersOf(String group) {
        AtomicInteger holder = membersByGroup.get(group);
        return holder == null ? Double.NaN : holder.get();
    }
}
