package com.tongji.messaging;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/** Kafka implementation retained for deployments that explicitly select Kafka. */
@Component
@ConditionalOnProperty(name = "messaging.backend", havingValue = "kafka")
public class KafkaMessagePublisher implements MessagePublisher {

    private final KafkaTemplate<String, String> kafka;
    private final long sendTimeoutSeconds;

    public KafkaMessagePublisher(KafkaTemplate<String, String> kafka,
                                 @Value("${messaging.kafka.send-timeout-seconds:30}")
                                 long sendTimeoutSeconds) {
        this.kafka = kafka;
        this.sendTimeoutSeconds = sendTimeoutSeconds;
    }

    @Override
    public void publish(String topic, String key, String payload) {
        try {
            kafka.send(topic, key, payload).get(sendTimeoutSeconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new MessagePublishException("Kafka did not confirm message for topic " + topic, e);
        }
    }
}
