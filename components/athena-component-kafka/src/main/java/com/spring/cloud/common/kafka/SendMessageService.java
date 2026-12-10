package com.spring.cloud.common.kafka;

import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.common.PartitionInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.BiConsumer;

@Slf4j
@Component
public class SendMessageService {
    @Autowired
    private KafkaTemplate<String, Object> kafkaTemplate;

    public void sendMessage(String topic, Object data) {
        kafkaTemplate.send(topic, data).whenComplete(callback(topic));
    }

    public void sendMessage(String topic, String key, Object data) {
        kafkaTemplate.send(topic, key, data).whenComplete(callback(topic));
    }

    public void sendMessage(String topic, Integer partition, String key, Object data) {
        kafkaTemplate.send(topic, partition, key, data).whenComplete(callback(topic));
    }

    private BiConsumer<SendResult<String, Object>, Throwable> callback(String topic) {
        return (result, ex) -> {
            if (ex != null) {
                log.error("topic: {} send data failed", topic, ex);
                return;
            }
            log.debug("topic: {} send data success SendResult: {}", topic, result);
        };
    }

    public List<PartitionInfo> partitionsFor(String topic) {
        return kafkaTemplate.partitionsFor(topic);
    }

}
