package com.tongji.messaging;

import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KafkaMessagePublisherTest {

    @Test
    void publishWaitsForBrokerConfirmationAndPropagatesFailure() {
        @SuppressWarnings("unchecked") KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send("topic", "key", "payload"))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")));

        MessagePublisher publisher = new KafkaMessagePublisher(kafka, 1L);

        assertThrows(MessagePublishException.class,
                () -> publisher.publish("topic", "key", "payload"));
    }
}
