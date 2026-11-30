package com.gocavgo.Navigation.service;

import com.gocavgo.Navigation.model.OutboxEvent;
import com.gocavgo.Navigation.model.enums.OutboxStatus;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static com.gocavgo.Navigation.service.OutboxPublisher.Result.ACK;
import static com.gocavgo.Navigation.service.OutboxPublisher.Result.ERROR;
import static com.gocavgo.Navigation.service.OutboxPublisher.Result.NACK;
import static com.gocavgo.Navigation.service.OutboxPublisher.Result.RETURNED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OutboxRelayTest {

    private static final Instant NOW = Instant.parse("2026-11-30T11:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void ackPublishesAndMarksRowSent() {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.ResultPublisher publisher = new OutboxTestFakes.ResultPublisher();
        OutboxEvent row = pendingRow(1);
        outbox.rows.add(row);
        publisher.results.add(ACK);

        relay(outbox, publisher, 5, 1000).relayOnce();

        assertEquals(1, publisher.published.size());
        assertEquals(row, publisher.published.get(0));
        assertEquals(OutboxStatus.SENT, row.getStatus());
        assertEquals(NOW, row.getSentAt());
        assertEquals(0, row.getAttempts());
    }

    @Test
    void nackKeepsRowPendingAndIncrementsAttempts() {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.ResultPublisher publisher = new OutboxTestFakes.ResultPublisher();
        OutboxEvent row = pendingRow(1);
        outbox.rows.add(row);
        publisher.results.add(NACK);

        relay(outbox, publisher, 5, 1000).relayOnce();

        assertEquals(1, publisher.published.size());
        assertEquals(OutboxStatus.PENDING, row.getStatus());
        assertEquals(1, row.getAttempts());
        assertTrue(row.getNextAttemptAt().isAfter(NOW));
        assertNull(row.getSentAt());
    }

    @Test
    void returnedKeepsRowPendingAndIncrementsAttempts() {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.ResultPublisher publisher = new OutboxTestFakes.ResultPublisher();
        OutboxEvent row = pendingRow(1);
        outbox.rows.add(row);
        publisher.results.add(RETURNED);

        relay(outbox, publisher, 5, 1000).relayOnce();

        assertEquals(1, publisher.published.size());
        assertEquals(OutboxStatus.PENDING, row.getStatus());
        assertEquals(1, row.getAttempts());
        assertTrue(row.getNextAttemptAt().isAfter(NOW));
        assertNull(row.getSentAt());
    }

    @Test
    void errorMarksFailedOnlyAfterMaxAttempts() {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.ResultPublisher publisher = new OutboxTestFakes.ResultPublisher();
        OutboxEvent row = pendingRow(1);
        outbox.rows.add(row);
        publisher.results.add(ERROR);
        publisher.results.add(ERROR);

        OutboxRelay relay = relay(outbox, publisher, 2, 1000);
        relay.relayOnce();
        assertEquals(OutboxStatus.PENDING, row.getStatus());
        assertEquals(1, row.getAttempts());

        row.setNextAttemptAt(NOW.minusSeconds(1));
        relay.relayOnce();

        assertEquals(2, publisher.published.size());
        assertEquals(OutboxStatus.FAILED, row.getStatus());
        assertEquals(2, row.getAttempts());
        assertNotNull(row.getLastError());
    }

    @Test
    void sentAndFailedRowsAreSkipped() {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.ResultPublisher publisher = new OutboxTestFakes.ResultPublisher();
        OutboxEvent sent = pendingRow(1);
        sent.setStatus(OutboxStatus.SENT);
        OutboxEvent failed = pendingRow(2);
        failed.setStatus(OutboxStatus.FAILED);
        outbox.rows.add(sent);
        outbox.rows.add(failed);

        relay(outbox, publisher, 5, 1000).relayOnce();

        assertTrue(publisher.published.isEmpty());
        assertFalse(publisher.results.iterator().hasNext());
    }

    private static OutboxEvent pendingRow(int id) {
        return OutboxEvent.builder()
                .id((long) id)
                .eventId("event-" + id)
                .eventType("navigation.trip.completed.v1")
                .exchange("cavgo.events")
                .routingKey("cavgo.navigation.v1.trip.completed")
                .payload("{}")
                .status(OutboxStatus.PENDING)
                .attempts(0)
                .nextAttemptAt(NOW.minusSeconds(1))
                .createdAt(NOW.minusSeconds(2))
                .build();
    }

    private static OutboxRelay relay(OutboxTestFakes.OutboxRepositoryFake outbox,
            OutboxTestFakes.ResultPublisher publisher, int maxAttempts, long backoffMs) {
        return new OutboxRelay(outbox.proxy(), publisher, CLOCK, 50, maxAttempts, backoffMs);
    }
}
