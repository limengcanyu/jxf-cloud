package com.spring.cloud.common.message.kafka.lag;

import java.util.List;
import java.util.Map;

/**
 * 一次采集的结果：各分区积压量 + 各组成员数。
 *
 * @param partitions 分区级明细
 * @param members    消费组成员数，key 为 groupId
 */
public record ConsumerLagSnapshot(List<PartitionLag> partitions, Map<String, Integer> members) {

    public static final ConsumerLagSnapshot EMPTY = new ConsumerLagSnapshot(List.of(), Map.of());
}
