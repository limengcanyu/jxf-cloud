package com.spring.cloud.common.message.kafka.lag;

import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * lag 计算：{@code latest − 已提交 offset}，把边界情况都收在这一处，方便单测钉住。
 *
 * <p>边界口径：</p>
 * <ul>
 *   <li>没提交过 offset（新组）：以 {@code earliest} 兜底，等于「全量待消费」；</li>
 *   <li>已提交 offset 早于 {@code earliest}（日志被清理）：同样以 {@code earliest} 为准；</li>
 *   <li>已提交 offset 超过 {@code latest}（offset 回退、topic 重建）：lag 记 0，不报负数。</li>
 * </ul>
 */
public final class ConsumerLagCalculator {

    private ConsumerLagCalculator() {
    }

    /**
     * @param group         消费组
     * @param committed     已提交 offset，可能缺分区
     * @param earliest      分区最早 offset
     * @param latest        分区最新 offset
     * @param topicPrefixes 只保留这些前缀的 topic，空表示不限
     */
    public static List<PartitionLag> calculate(String group,
                                               Map<TopicPartition, OffsetAndMetadata> committed,
                                               Map<TopicPartition, Long> earliest,
                                               Map<TopicPartition, Long> latest,
                                               Collection<String> topicPrefixes) {
        List<PartitionLag> rows = new ArrayList<>();
        for (Map.Entry<TopicPartition, Long> entry : latest.entrySet()) {
            TopicPartition partition = entry.getKey();
            if (!matches(partition.topic(), topicPrefixes)) {
                continue;
            }
            long end = entry.getValue() == null ? 0L : entry.getValue();
            long start = earliest.getOrDefault(partition, 0L);
            OffsetAndMetadata offset = committed.get(partition);
            long consumed = offset == null ? start : Math.max(offset.offset(), start);
            long lag = Math.max(0L, end - Math.min(consumed, end));
            rows.add(new PartitionLag(group, partition.topic(), partition.partition(), lag));
        }
        rows.sort(Comparator.comparing(PartitionLag::topic).thenComparingInt(PartitionLag::partition));
        return rows;
    }

    static boolean matches(String topic, Collection<String> prefixes) {
        if (prefixes == null || prefixes.isEmpty()) {
            return true;
        }
        for (String prefix : prefixes) {
            if (topic.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
