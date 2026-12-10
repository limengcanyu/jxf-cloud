package com.spring.cloud.common.message.kafka;

import com.spring.cloud.common.message.config.ReliableMessageAutoConfiguration;
import com.spring.cloud.common.message.consumer.ReliableMessageConsumer;
import com.spring.cloud.common.message.transport.MessageSender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 装配条件：有 KafkaTemplate 才装发送器，服务自定义 MessageSender 时不顶替，
 * 且必须抢在 core 默认的日志投递前面。
 */
class ReliableMessageKafkaAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ReliableMessageKafkaAutoConfiguration.class,
                    ReliableMessageKafkaConsumerAutoConfiguration.class));

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<Object, Object> kafkaTemplate = mock(KafkaTemplate.class);

    @Test
    @DisplayName("有 KafkaTemplate 时装配发送器与监听模板")
    void assemblesSenderAndListener() {
        runner.withBean(KafkaTemplate.class, () -> kafkaTemplate)
                .withBean(ReliableMessageConsumer.class, () -> mock(ReliableMessageConsumer.class))
                .withPropertyValues("spring.application.name=order-service")
                .run(context -> {
                    assertThat(context).hasSingleBean(KafkaMessageSender.class);
                    assertThat(context).hasSingleBean(ReliableKafkaListener.class);
                });
    }

    @Test
    @DisplayName("服务自定义了 MessageSender 时不顶替")
    void customSenderWins() {
        runner.withBean(KafkaTemplate.class, () -> kafkaTemplate)
                .withBean(MessageSender.class, () -> message -> {
                })
                .run(context -> assertThat(context).doesNotHaveBean(KafkaMessageSender.class));
    }

    @Test
    @DisplayName("enabled=false 时什么都不装")
    void disabledByProperty() {
        runner.withBean(KafkaTemplate.class, () -> kafkaTemplate)
                .withBean(ReliableMessageConsumer.class, () -> mock(ReliableMessageConsumer.class))
                .withPropertyValues("athena.reliable-message.kafka.enabled=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(KafkaMessageSender.class);
                    assertThat(context).doesNotHaveBean(ReliableKafkaListener.class);
                });
    }

    @Test
    @DisplayName("没有 KafkaTemplate 时不装发送器，也不报错")
    void requiresKafkaTemplate() {
        runner.withBean(ReliableMessageConsumer.class, () -> mock(ReliableMessageConsumer.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(KafkaMessageSender.class);
                });
    }

    @Test
    @DisplayName("与 core 同时装配时，Kafka 发送器顶掉默认日志投递")
    void kafkaSenderReplacesDefaultSender() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ReliableMessageAutoConfiguration.class,
                        ReliableMessageKafkaAutoConfiguration.class))
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
                .withBean(KafkaTemplate.class, () -> kafkaTemplate)
                .withPropertyValues("athena.reliable-message.dispatch-interval=1h")
                .run(context -> assertThat(context.getBean(MessageSender.class))
                        .isInstanceOf(KafkaMessageSender.class));
    }
}
