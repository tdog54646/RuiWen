# Task 3 report: Redis Streams default messaging transport

## Result

- Added a synchronous `MessagePublisher.publish(topic, key, payload)` boundary with conditional Redis Streams and Kafka implementations.
- Redis is the default (`messaging.backend` missing or `redis`); only exact `redis` and `kafka` values are accepted. Invalid values fail application-context startup.
- Streams use `events:<topic>` and fields `key` / `payload`. Consumer groups keep the existing topic/group contracts and are created from `0-0`; `BUSYGROUP` is handled idempotently.
- Each topic/group gets a separate bounded worker. A group always drains its oldest pending record before reading new records, so a later event cannot overtake a failed earlier event. Business failures stay pending, idle messages are claimed, worker faults use bounded exponential backoff, and poison messages go to `events:<topic>.DLT` before the original is acknowledged.
- DLT publication failure never acknowledges the original record. Successful DLT moves are logged with topic, group, original record ID, and delivery count; the DLT record retains the original key/payload.
- Phase 1 permits one active Redis Streams worker process. Startup takes a non-expiring, token-owned event-Redis key and a competing replica fails startup. Shutdown interrupts blocking reads, waits up to 30 seconds, and compare-token releases ownership only after all workers terminate.
- Kafka listeners delegate to the same transport-neutral business handlers and have `autoStartup=false` unless `messaging.backend=kafka`. Kafka publishing waits for broker confirmation. Kafka DLT publishing is configured to fail recovery when the DLT send fails.
- `CanalKafkaBridge` keeps its old class name but now publishes through `MessagePublisher`; the Canal batch is acknowledged only after every synchronous publish succeeds, otherwise it is rolled back.
- Counter bitmap facts, counter outbox relay, cache Redis, and existing dedup scripts still inject the ordinary application `StringRedisTemplate`. The event Redis connection factory/template are private fields inside `EventRedisClient`, so Spring cannot inject them into those existing paths by ambiguity.
- Search consumption still calls `SearchIndexService.upsertKnowPost/softDeleteKnowPost` and `RagIndexService.rebuildSinglePost/deletePostChunks`.

## Configuration contract for `application.yml`

Recommended wiring (not edited in this task):

```yaml
messaging:
  backend: ${MESSAGE_BROKER:redis}
  kafka:
    send-timeout-seconds: ${MESSAGE_KAFKA_SEND_TIMEOUT_SECONDS:30}
  redis:
    host: ${EVENT_REDIS_HOST:${REDIS_HOST:redis}}
    port: ${EVENT_REDIS_PORT:${REDIS_PORT:6379}}
    password: ${EVENT_REDIS_PASSWORD:${REDIS_PASSWORD:}}
    consumer-name: ${EVENT_REDIS_CONSUMER_NAME:${HOSTNAME:ruiwen}}
    worker-owner-key: ${EVENT_REDIS_WORKER_OWNER_KEY:events:worker:owner}
    batch-size: ${EVENT_REDIS_BATCH_SIZE:20}
    block-ms: ${EVENT_REDIS_BLOCK_MS:1000}
    claim-idle-ms: ${EVENT_REDIS_CLAIM_IDLE_MS:30000}
    retry-backoff-ms: ${EVENT_REDIS_RETRY_BACKOFF_MS:250}
    max-retry-backoff-ms: ${EVENT_REDIS_MAX_RETRY_BACKOFF_MS:5000}
    max-deliveries: ${EVENT_REDIS_MAX_DELIVERIES:5}
    shutdown-timeout-ms: ${EVENT_REDIS_SHUTDOWN_TIMEOUT_MS:30000}
```

The Java defaults also accept `EVENT_REDIS_HOST/PORT/PASSWORD` directly and fall back to ordinary Redis environment / Spring properties when event-specific values are absent.

`worker-owner-key` must be shared by every Java replica using the event Redis. It intentionally
has no TTL. After an ungraceful worker exit, verify that the former Java process is dead, delete
that key from the event Redis, and then start the replacement. Deleting it while the old process
can still execute permits concurrent, unfenced handlers and is unsafe.

## TDD evidence

### RED

Tests were written first for default Redis selection without Kafka infrastructure, invalid backend rejection, synchronous Kafka failure propagation, two independent Redis groups, pending retention/recovery, DLT-after-retries, and DLT-write failure safety. Producer and Canal tests were changed to the intended `MessagePublisher` API before implementation.

The first normal Maven RED run was temporarily blocked by concurrent Task 2 compilation in `QdrantClient.java`. A test-compile run with main compilation skipped then reached the intended failures: missing `MessagePublisher`, `EventRedisClient`, `RedisStreamMessagePublisher`, `RedisStreamConsumerLifecycle`, `RedisStreamSettings`, and `MessageHandler` types. No production messaging code existed at that point.

The ordering review added a behavior regression that publishes `+1` then `-1`, fails the first
`+1` attempt, and applies the existing non-negative projection rule. Before the fix it failed with
`expected: <0> but was: <1>`, proving that the new `-1` was processed before the pending `+1`.
Additional tests cover ordered recovery after restart, competing-replica startup rejection, and
the non-expiring crash owner/manual recovery contract.

A follow-up lifecycle regression used an uninterruptible handler and a 50ms shutdown timeout. It
failed before the fix because a second `stop()` forgot the still-running executor and released the
owner key, allowing a competitor to start. The lifecycle now retains that executor reference across
timed-out or interrupted stops and releases ownership only after a later stop observes termination.

### GREEN / focused integration

Command (from `backend/`):

```text
TEST_EVENT_REDIS_PORT=16379 python3 /tmp/ruiwen-migration-mvn.py -o -Dtest=MessagingBackendConfigurationTest,KafkaMessagePublisherTest,RedisStreamsTransportTest,CounterEventProducerTest,CanalKafkaBridgeTest,CounterAggregationConsumerTest,UserCounterChangedConsumerTest,MemoryUpdateConsumerTest,CanalOutboxConsumerSearchTest test
```

Fresh result: **15 tests run, 0 failures, 0 errors, 0 skipped; BUILD SUCCESS**.

The four Redis transport tests used only the isolated `127.0.0.1:16379` instance and deleted their unique test streams afterward.

The ordering follow-up used the isolated `127.0.0.1:16380` instance. The complete
`RedisStreamsTransportTest` class passed after the change, including strict pending order across a
graceful restart and explicit ownership recovery.

The full focused command was rerun with `TEST_EVENT_REDIS_PORT=16380`; **20 tests ran with 0
failures, 0 errors, and 0 skipped** across the transport, producers, Canal bridge, counter/user
consumers, memory consumer, and search outbox consumer.

### Full suite attempt

Command:

```text
TEST_EVENT_REDIS_PORT=16379 OPENAI_API_KEY=test python3 /tmp/ruiwen-migration-mvn.py -o test
```

Result at the time of this task: **87 tests run, 3 failures, 1 error, 3 skipped**. All Task 3 tests passed. The failures were outside Task 3 and were reported to the parent:

- two live `ImageRecognitionServiceTest` assertions ran because of the dummy API key and received HTTP 401;
- concurrent Task 2 `AdminIndexServiceTest` expected a removed search projection call;
- `GuoYangCodeSenderTest` application context lacked a DeepSeek API key.

The parent is responsible for the final shared offline suite after concurrent task commits settle; the pre-task shared offline baseline was reported as 65 passing and 4 skipped.

## Delivery and recovery limits

- Delivery is at least once. Existing business dedup remains required; exactly once and zero loss are not claimed.
- A worker handles one consumer group sequentially with a bounded batch. Different groups have different workers and do not share a blocking read. Once any record is pending, that group does not read new records until the oldest pending record succeeds or is safely dead-lettered.
- Redis Streams mode is deliberately single-active in phase 1. It provides fail-closed ordering, not high availability. A competing replica fails startup, and an ungraceful exit leaves the owner key in place until explicit operator recovery.
- Pending recovery occurs only after `claim-idle-ms`; lowering it increases duplicate retry frequency, while raising it increases recovery time. There is no automatic cross-process takeover because an expiring lease cannot fence an already-running downstream write.
- If DLT append succeeds but original ACK fails, recovery can append a duplicate DLT record. Operators should correlate by the logged original Redis record ID.
- Streams are intentionally not trimmed automatically. An operations retention policy must account for every consumer group before deleting history.
- Group creation starts at `0-0`, so a newly introduced group consumes retained history from the beginning.
