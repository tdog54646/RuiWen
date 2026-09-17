package com.tongji.relation.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.alibaba.otter.canal.protocol.CanalEntry;
import com.alibaba.otter.canal.protocol.Message;
import com.tongji.messaging.MessagePublisher;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskExecutor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class CanalKafkaBridgeTest {

    @Test
    void disabledBridgeDoesNotStartBackgroundLoop() {
        MessagePublisher publisher = mock(MessagePublisher.class);
        TaskExecutor executor = mock(TaskExecutor.class);
        CanalKafkaBridge bridge = new CanalKafkaBridge(
                publisher, new ObjectMapper(), executor, false,
                "localhost", 11111, "example", "", "", ".*\\.outbox",
                100, 100L, 1000L);

        bridge.start();

        assertFalse(bridge.isRunning());
        verifyNoInteractions(executor);
    }

    @Test
    void brokerFailureEscapesBeforeCanalBatchCanBeAcknowledged() {
        MessagePublisher publisher = mock(MessagePublisher.class);
        doThrow(new IllegalStateException("broker unavailable"))
                .when(publisher).publish(anyString(), anyString(), anyString());
        CanalKafkaBridge bridge = new CanalKafkaBridge(
                publisher, new ObjectMapper(), mock(TaskExecutor.class), true,
                "localhost", 11111, "example", "", "", ".*\\.outbox",
                100, 100L, 1000L);
        CanalEntry.Column payload = CanalEntry.Column.newBuilder()
                .setName("payload").setValue("{\"x\":1}").build();
        CanalEntry.RowData row = CanalEntry.RowData.newBuilder()
                .addAfterColumns(payload).build();
        CanalEntry.RowChange change = CanalEntry.RowChange.newBuilder()
                .setEventType(CanalEntry.EventType.INSERT).addRowDatas(row).build();
        CanalEntry.Entry entry = CanalEntry.Entry.newBuilder()
                .setEntryType(CanalEntry.EntryType.ROWDATA)
                .setHeader(CanalEntry.Header.newBuilder().setTableName("outbox"))
                .setStoreValue(change.toByteString())
                .build();

        assertThrows(Exception.class, () -> bridge.forwardEntries(new Message(1L, java.util.List.of(entry))));
    }
}
