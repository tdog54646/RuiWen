package com.tongji.messaging;

/** Synchronous application event publisher. */
public interface MessagePublisher {

    /**
     * Publishes a message and returns only after the selected transport confirms receipt.
     */
    void publish(String topic, String key, String payload);
}
