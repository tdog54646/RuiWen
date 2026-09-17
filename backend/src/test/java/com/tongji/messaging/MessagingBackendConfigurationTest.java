package com.tongji.messaging;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class MessagingBackendConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withBean("stringRedisTemplate", StringRedisTemplate.class,
                    () -> mock(StringRedisTemplate.class))
            .withUserConfiguration(
                    MessagingBackendValidator.class,
                    EventRedisClient.class,
                    RedisStreamMessagePublisher.class,
                    KafkaMessagePublisher.class);

    @Test
    void redisIsTheDefaultWithoutKafkaInfrastructure() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(MessagePublisher.class);
            assertThat(context.getBean(MessagePublisher.class))
                    .isInstanceOf(RedisStreamMessagePublisher.class);
            assertThat(context).doesNotHaveBean(KafkaMessagePublisher.class);
            assertThat(context).hasSingleBean(StringRedisTemplate.class);
        });
    }

    @Test
    void kafkaRemainsAvailableWhenExplicitlySelected() {
        @SuppressWarnings("unchecked") KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        contextRunner.withBean(KafkaTemplate.class, () -> kafka)
                .withPropertyValues("messaging.backend=kafka")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(MessagePublisher.class);
                    assertThat(context.getBean(MessagePublisher.class))
                            .isInstanceOf(KafkaMessagePublisher.class);
                    assertThat(context).doesNotHaveBean(EventRedisClient.class);
                });
    }

    @Test
    void unsupportedBackendFailsStartup() {
        contextRunner.withPropertyValues("messaging.backend=amqp")
                .run(context -> assertThat(context).hasFailed());
    }
}
