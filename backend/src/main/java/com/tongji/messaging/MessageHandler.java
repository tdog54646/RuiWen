package com.tongji.messaging;

/** A transport-neutral application event handler. */
public interface MessageHandler {

    String KAFKA_AUTO_STARTUP = "#{'${messaging.backend:redis}'.equalsIgnoreCase('kafka')}";

    String topic();

    String groupId();

    void handle(String payload) throws Exception;
}
