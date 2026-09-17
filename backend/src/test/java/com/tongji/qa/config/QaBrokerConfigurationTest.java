package com.tongji.qa.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class QaBrokerConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(QaConfig.class);

    @Test
    void defaultRedisModeDoesNotAskKafkaAdminToCreateTopics() {
        context.run(app -> {
            assertThat(app).hasNotFailed();
            assertThat(app).doesNotHaveBean(NewTopic.class);
            assertThat(app).hasSingleBean(QaProperties.class);
        });
    }

    @Test
    void explicitRedisModeDoesNotDeclareKafkaTopics() {
        context.withPropertyValues("messaging.backend=redis").run(app ->
                assertThat(app).doesNotHaveBean(NewTopic.class));
    }

    @Test
    void kafkaModeRetainsMemoryTopicProvisioning() {
        context.withPropertyValues("messaging.backend=kafka").run(app -> {
            assertThat(app).hasSingleBean(NewTopic.class);
            assertThat(app.getBean(NewTopic.class).name()).isEqualTo("qa-memory-update");
        });
    }
}
