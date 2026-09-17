package com.tongji.messaging;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Dedicated Redis connection for application event streams.
 *
 * <p>The connection factory and template deliberately stay encapsulated here. Exposing either as
 * a Spring bean would make existing unqualified {@link StringRedisTemplate} injection ambiguous
 * and could move bitmap facts or caches onto the event Redis by accident.</p>
 */
@Component
@ConditionalOnProperty(name = "messaging.backend", havingValue = "redis", matchIfMissing = true)
public class EventRedisClient implements InitializingBean, DisposableBean {

    private static final DefaultRedisScript<Long> RELEASE_OWNER = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then " +
                    "return redis.call('del', KEYS[1]) else return 0 end", Long.class);

    private final String host;
    private final int port;
    private final String password;
    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate template;

    public EventRedisClient(
            @Value("${messaging.redis.host:${EVENT_REDIS_HOST:${REDIS_HOST:${spring.data.redis.host:localhost}}}}")
            String host,
            @Value("${messaging.redis.port:${EVENT_REDIS_PORT:${REDIS_PORT:${spring.data.redis.port:6379}}}}")
            int port,
            @Value("${messaging.redis.password:${EVENT_REDIS_PASSWORD:${REDIS_PASSWORD:${spring.data.redis.password:}}}}")
            String password) {
        this.host = host;
        this.port = port;
        this.password = password;
    }

    @Override
    public void afterPropertiesSet() {
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(host, port);
        if (StringUtils.hasText(password)) {
            configuration.setPassword(RedisPassword.of(password));
        }
        connectionFactory = new LettuceConnectionFactory(configuration);
        connectionFactory.afterPropertiesSet();
        template = new StringRedisTemplate(connectionFactory);
        template.afterPropertiesSet();
    }

    @Override
    public void destroy() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    public RecordId add(String stream, String key, String payload) {
        try {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("key", key == null ? "" : key);
            fields.put("payload", payload == null ? "" : payload);
            RecordId id = operations().add(stream, fields);
            if (id == null) {
                throw new MessagePublishException("Redis returned no record id for stream " + stream);
            }
            return id;
        } catch (MessagePublishException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new MessagePublishException("Redis did not confirm message for stream " + stream, e);
        }
    }

    void ensureGroup(String stream, String group) {
        try {
            operations().createGroup(stream, ReadOffset.from("0-0"), group);
        } catch (RedisSystemException e) {
            if (!containsBusyGroup(e)) {
                throw e;
            }
        } catch (RuntimeException e) {
            if (!containsBusyGroup(e)) {
                throw e;
            }
        }
    }

    List<MapRecord<String, String, String>> readNew(String stream, String group,
                                                     String consumer, long batchSize,
                                                     Duration block) {
        List<MapRecord<String, String, String>> records = operations().read(
                Consumer.from(group, consumer),
                StreamReadOptions.empty().count(batchSize).block(block),
                StreamOffset.create(stream, ReadOffset.lastConsumed()));
        return records == null ? List.of() : records;
    }

    PendingMessages pending(String stream, String group, long batchSize) {
        return operations().pending(stream, group, Range.unbounded(), batchSize);
    }

    List<MapRecord<String, String, String>> claim(String stream, String group,
                                                  String consumer, Duration minIdle,
                                                  RecordId id) {
        List<MapRecord<String, String, String>> records =
                operations().claim(stream, group, consumer, minIdle, id);
        return records == null ? List.of() : records;
    }

    void acknowledge(String stream, String group, RecordId id) {
        operations().acknowledge(stream, group, id);
    }

    boolean acquireWorkerOwnership(String ownerKey, String token) {
        return Boolean.TRUE.equals(template.opsForValue().setIfAbsent(ownerKey, token));
    }

    boolean releaseWorkerOwnership(String ownerKey, String token) {
        Long released = template.execute(RELEASE_OWNER, List.of(ownerKey), token);
        return Long.valueOf(1L).equals(released);
    }

    StringRedisTemplate template() {
        return template;
    }

    private StreamOperations<String, String, String> operations() {
        return template.opsForStream();
    }

    private static boolean containsBusyGroup(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains("BUSYGROUP")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
