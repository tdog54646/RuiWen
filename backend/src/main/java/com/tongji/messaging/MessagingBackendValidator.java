package com.tongji.messaging;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Set;

/** Fails startup early when an unsupported transport is configured. */
@Component
public class MessagingBackendValidator {

    private static final Set<String> SUPPORTED = Set.of("redis", "kafka");

    public MessagingBackendValidator(@Value("${messaging.backend:redis}") String backend) {
        if (!SUPPORTED.contains(backend)) {
            throw new IllegalArgumentException(
                    "Unsupported messaging.backend '" + backend + "'; expected redis or kafka");
        }
    }
}
