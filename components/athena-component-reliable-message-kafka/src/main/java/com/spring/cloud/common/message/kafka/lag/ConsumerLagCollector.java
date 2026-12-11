package com.spring.cloud.common.message.kafka.lag;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.MemberDescription;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用 {@link Admin} 查消费组 offset，算出每个分区的积压量。
 *
 * <p>三次往返：describeConsumerGroups（成员数 + 订阅 topic）、listConsumerGroupOffsets（已提交 offset）、
 * listOffsets（earliest / latest）。任何一步失败都整体抛出，由调用方把 success 置 0——
 * 写半份数据比不写更危险，过期值会冒充新值。</p>
 */
public class ConsumerLagCollector implements AutoCloseable {

    /**
     * 单次管理请求超时，比采集间隔小得多，避免请求堆积。
     */
    private static final int REQUEST_TIMEOUT_MS = 5_000;

    /**
     * 单次采集的整体超时。
     */
    private static final int API_TIMEOUT_MS = 10_000;

    private static final Logger LOG = LoggerFactory.getLogger(ConsumerLagCollector.class);

    private final Map<String, Object> adminConfig;

    private Admin admin;

    public ConsumerLagCollector(String bootstrapServers) {
        Map<String, Object> config = new HashMap<>();
        config.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, REQUEST_TIMEOUT_MS);
        config.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, API_TIMEOUT_MS);
        this.adminConfig = Map.copyOf(config);
    }

    public ConsumerLagCollector(Admin admin) {
        this.adminConfig = Map.of();
        this.admin = admin;
    }

    /**
     * @param groupIds      要观测的消费组
     * @param topicPrefixes 只保留这些前缀的 topic，空表示不限
     */
    public ConsumerLagSnapshot collect(Collection<String> groupIds, Collection<String> topicPrefixes) throws Exception {
        Admin client = admin();
        Map<String, Integer> members = new LinkedHashMap<>();
        Map<String, Map<TopicPartition, OffsetAndMetadata>> committedByGroup = new LinkedHashMap<>();
        Map<String, Set<TopicPartition>> partitionsByGroup = new LinkedHashMap<>();

        for (String groupId : groupIds) {
            ConsumerGroupDescription description = client.describeConsumerGroups(List.of(groupId))
                    .all().get().get(groupId);
            Collection<MemberDescription> memberList = description == null ? List.of() : description.members();
            members.put(groupId, memberList.size());

            Map<TopicPartition, OffsetAndMetadata> committed = client.listConsumerGroupOffsets(groupId)
                    .partitionsToOffsetAndMetadata().get();
            Map<TopicPartition, OffsetAndMetadata> filtered = new LinkedHashMap<>();
            committed.forEach((partition, offset) -> {
                if (ConsumerLagCalculator.matches(partition.topic(), topicPrefixes)) {
                    filtered.put(partition, offset);
                }
            });
            committedByGroup.put(groupId, filtered);

            Set<TopicPartition> partitions = new LinkedHashSet<>(filtered.keySet());
            if (partitions.isEmpty()) {
                partitions.addAll(partitionsOfSubscriptions(client, memberList, topicPrefixes));
            }
            partitionsByGroup.put(groupId, partitions);
        }

        Set<TopicPartition> all = new LinkedHashSet<>();
        partitionsByGroup.values().forEach(all::addAll);
        if (all.isEmpty()) {
            return new ConsumerLagSnapshot(List.of(), members);
        }

        Map<TopicPartition, Long> earliest = offsets(client, all, OffsetSpec.earliest());
        Map<TopicPartition, Long> latest = offsets(client, all, OffsetSpec.latest());

        List<PartitionLag> rows = new ArrayList<>();
        for (Map.Entry<String, Set<TopicPartition>> entry : partitionsByGroup.entrySet()) {
            Map<TopicPartition, Long> groupEarliest = new HashMap<>();
            Map<TopicPartition, Long> groupLatest = new HashMap<>();
            for (TopicPartition partition : entry.getValue()) {
                if (earliest.containsKey(partition)) {
                    groupEarliest.put(partition, earliest.get(partition));
                }
                if (latest.containsKey(partition)) {
                    groupLatest.put(partition, latest.get(partition));
                }
            }
            rows.addAll(ConsumerLagCalculator.calculate(entry.getKey(), committedByGroup.get(entry.getKey()),
                    groupEarliest, groupLatest, topicPrefixes));
        }
        return new ConsumerLagSnapshot(List.copyOf(rows), members);
    }

    /**
     * 新组还没提交过 offset 时，按成员的订阅 topic 反推全部分区，否则它在监控里完全不可见。
     */
    private Set<TopicPartition> partitionsOfSubscriptions(Admin client, Collection<MemberDescription> members,
                                                         Collection<String> topicPrefixes) throws Exception {
        Set<String> topics = new LinkedHashSet<>();
        for (MemberDescription member : members) {
            for (TopicPartition assigned : member.assignment().topicPartitions()) {
                if (ConsumerLagCalculator.matches(assigned.topic(), topicPrefixes)) {
                    topics.add(assigned.topic());
                }
            }
        }
        if (topics.isEmpty()) {
            return Set.of();
        }
        Set<TopicPartition> partitions = new LinkedHashSet<>();
        Map<String, TopicDescription> descriptions = client.describeTopics(topics).allTopicNames().get();
        descriptions.forEach((topic, description) -> description.partitions()
                .forEach(info -> partitions.add(new TopicPartition(topic, info.partition()))));
        return partitions;
    }

    private Map<TopicPartition, Long> offsets(Admin client, Collection<TopicPartition> partitions,
                                              OffsetSpec spec) throws Exception {
        Map<TopicPartition, OffsetSpec> request = new LinkedHashMap<>();
        partitions.forEach(partition -> request.put(partition, spec));
        Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> result = client.listOffsets(request).all().get();
        Map<TopicPartition, Long> offsets = new HashMap<>();
        result.forEach((partition, info) -> offsets.put(partition, info.offset()));
        return offsets;
    }

    private synchronized Admin admin() {
        if (admin == null) {
            admin = Admin.create(adminConfig);
        }
        return admin;
    }

    @Override
    public synchronized void close() {
        if (admin != null) {
            try {
                admin.close();
            } catch (RuntimeException error) {
                LOG.warn("关闭 Kafka AdminClient 失败：{}", error.getMessage());
            } finally {
                admin = null;
            }
        }
    }
}
