package com.spring.cloud.common.message.kafka.lag;

import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * lag 计算的口径：正常差值、未提交兜底、日志清理、offset 回退、topic 前缀过滤。
 */
@DisplayName("消费 lag 计算")
class ConsumerLagCalculatorTest {

    private static final String GROUP = "athena-point";

    private static TopicPartition tp(String topic, int partition) {
        return new TopicPartition(topic, partition);
    }

    @Test
    @DisplayName("已提交 offset：lag = latest - committed")
    void subtractsCommittedFromLatest() {
        TopicPartition partition = tp("athena.point.increase", 0);

        List<PartitionLag> rows = ConsumerLagCalculator.calculate(GROUP,
                Map.of(partition, new OffsetAndMetadata(7)),
                Map.of(partition, 0L),
                Map.of(partition, 10L),
                List.of());

        assertThat(rows).containsExactly(new PartitionLag(GROUP, "athena.point.increase", 0, 3));
    }

    @Test
    @DisplayName("没提交过 offset：以 earliest 兜底，等于全量待消费")
    void fallsBackToEarliestWhenNoCommit() {
        TopicPartition partition = tp("athena.point.increase", 1);

        List<PartitionLag> rows = ConsumerLagCalculator.calculate(GROUP,
                Map.of(),
                Map.of(partition, 4L),
                Map.of(partition, 9L),
                List.of());

        assertThat(rows).containsExactly(new PartitionLag(GROUP, "athena.point.increase", 1, 5));
    }

    @Test
    @DisplayName("已提交 offset 早于 earliest（日志被清理）：以 earliest 为准")
    void clampsToEarliestWhenLogTruncated() {
        TopicPartition partition = tp("athena.point.increase", 0);

        List<PartitionLag> rows = ConsumerLagCalculator.calculate(GROUP,
                Map.of(partition, new OffsetAndMetadata(2)),
                Map.of(partition, 6L),
                Map.of(partition, 10L),
                List.of());

        assertThat(rows).containsExactly(new PartitionLag(GROUP, "athena.point.increase", 0, 4));
    }

    @Test
    @DisplayName("已提交 offset 超过 latest（offset 回退 / topic 重建）：lag 记 0，不报负数")
    void neverReportsNegativeLag() {
        TopicPartition partition = tp("athena.point.increase", 0);

        List<PartitionLag> rows = ConsumerLagCalculator.calculate(GROUP,
                Map.of(partition, new OffsetAndMetadata(12)),
                Map.of(partition, 0L),
                Map.of(partition, 10L),
                List.of());

        assertThat(rows).containsExactly(new PartitionLag(GROUP, "athena.point.increase", 0, 0));
    }

    @Test
    @DisplayName("按分支列出，且按 topic/分区号排序")
    void listsOneRowPerPartitionInOrder() {
        Map<TopicPartition, Long> latest = Map.of(
                tp("athena.point.increase", 1), 5L,
                tp("athena.point.increase", 0), 3L,
                tp("athena.alert.notify", 0), 2L);

        List<PartitionLag> rows = ConsumerLagCalculator.calculate(GROUP, Map.of(), Map.of(), latest, List.of());

        assertThat(rows).extracting(PartitionLag::topic, PartitionLag::partition)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("athena.alert.notify", 0),
                        org.assertj.core.groups.Tuple.tuple("athena.point.increase", 0),
                        org.assertj.core.groups.Tuple.tuple("athena.point.increase", 1));
        assertThat(rows).extracting(PartitionLag::lag).containsExactly(2L, 3L, 5L);
    }

    @Test
    @DisplayName("topic-prefixes 非空时只保留匹配的 topic")
    void filtersByTopicPrefix() {
        Map<TopicPartition, Long> latest = Map.of(
                tp("athena.point.increase", 0), 5L,
                tp("other.topic", 0), 5L);

        List<PartitionLag> rows = ConsumerLagCalculator.calculate(GROUP, Map.of(), Map.of(), latest, List.of("athena."));

        assertThat(rows).extracting(PartitionLag::topic).containsExactly("athena.point.increase");
    }
}
