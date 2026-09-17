package com.tongji.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.messaging.MessagePublisher;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class CounterEventProducerTest {

    @Test
    void brokerFailureIsPropagatedToTheWritePath() {
        MessagePublisher publisher = mock(MessagePublisher.class);
        doThrow(new RuntimeException("broker unavailable"))
                .when(publisher).publish(anyString(), anyString(), anyString());
        CounterEventProducer producer = new CounterEventProducer(
                publisher, new ObjectMapper(), mock(StringRedisTemplate.class));

        assertThrows(IllegalStateException.class,
                () -> producer.publish(CounterEvent.of("knowpost", "12", "like", 0, 7L, 1)));
    }
}
