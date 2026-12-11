package com.spring.cloud.common.message.kafka.lag;

/**
 * 单个分区的积压量。
 *
 * @param group     消费组
 * @param topic     topic
 * @param partition 分区号
 * @param lag       未消费条数，恒大于等于 0
 */
public record PartitionLag(String group, String topic, int partition, long lag) {
}
