package com.nexxserve.cavgomqt.outbox;

import com.nexxserve.cavgomqt.entity.OutboxEventEntity;
import com.nexxserve.cavgomqt.entity.OutboxStatus;
import com.nexxserve.cavgomqt.repository.OutboxEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OutboxRelayTest {

    private OutboxEventRepository repository;
    private OutboxPublisher publisher;
    private OutboxRelay relay;

    @BeforeEach
    void setUp() {
        repository = mock(OutboxEventRepository.class);
        publisher = mock(OutboxPublisher.class);
        relay = new OutboxRelay(repository, publisher);
        ReflectionTestUtils.setField(relay, "batchSize", 5);
        ReflectionTestUtils.setField(relay, "maxAttempts", 3);
        ReflectionTestUtils.setField(relay, "retryBackoffMs", 1_000L);
        ReflectionTestUtils.setField(relay, "claimLeaseMs", 30_000L);

        when(repository.saveAndFlush(any(OutboxEventEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(repository.save(any(OutboxEventEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void ackMarksRowSentWithOneAttempt() {
        OutboxEventEntity row = pendingRow(1L);
        stubClaimable(row);
        when(publisher.send(row)).thenReturn(OutboxPublisher.Result.ACK);

        relay.relayOnce();

        ArgumentCaptor<OutboxEventEntity> saved = ArgumentCaptor.forClass(OutboxEventEntity.class);
        verify(repository).save(saved.capture());
        assertEquals(OutboxStatus.SENT, saved.getValue().getStatus());
        assertEquals(1, saved.getValue().getAttempts());
        assertNotNull(saved.getValue().getSentAt());
        assertNull(saved.getValue().getLastError());
        verify(repository).saveAndFlush(row);
    }

    @Test
    void nackRetriesWithBackoffAndIncrementsAttempts() {
        assertRetry(OutboxPublisher.Result.NACK, "nack");
    }

    @Test
    void returnedRetriesWithBackoffAndIncrementsAttempts() {
        assertRetry(OutboxPublisher.Result.RETURNED, "returned");
    }

    @Test
    void errorRetriesWithBackoffAndIncrementsAttempts() {
        assertRetry(OutboxPublisher.Result.ERROR, "error");
    }

    @Test
    void failedAfterMaxAttemptsIsSkippedOnLaterRuns() {
        OutboxEventEntity row = pendingRow(1L);
        row.setAttempts(2);
        stubClaimable(row);
        when(publisher.send(row)).thenReturn(OutboxPublisher.Result.ERROR);

        relay.relayOnce();

        ArgumentCaptor<OutboxEventEntity> saved = ArgumentCaptor.forClass(OutboxEventEntity.class);
        verify(repository).save(saved.capture());
        assertEquals(OutboxStatus.FAILED, saved.getValue().getStatus());
        assertEquals(3, saved.getValue().getAttempts());
        assertNotNull(saved.getValue().getLastError());
        assertNull(saved.getValue().getSentAt());

        relay.relayOnce();
        verify(publisher, times(1)).send(any(OutboxEventEntity.class));
    }

    @Test
    void sentAndFailedRowsAreSkipped() {
        OutboxEventEntity sent = pendingRow(1L);
        sent.setStatus(OutboxStatus.SENT);
        OutboxEventEntity failed = pendingRow(2L);
        failed.setStatus(OutboxStatus.FAILED);
        stubClaimable(sent, failed);

        relay.relayOnce();

        verifyNoInteractions(publisher);
        verify(repository, never()).saveAndFlush(any(OutboxEventEntity.class));
    }

    @Test
    void claimConflictSkipsPublish() {
        OutboxEventEntity row = pendingRow(1L);
        stubClaimable(row);
        doThrow(new OptimisticLockingFailureException("concurrent claim"))
                .when(repository).saveAndFlush(row);

        relay.relayOnce();

        verifyNoInteractions(publisher);
    }

    @Test
    void usesBoundedClaimableQuery() {
        stubClaimable();
        when(repository.findClaimable(any(Pageable.class))).thenReturn(List.of());

        relay.relayOnce();

        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findClaimable(pageable.capture());
        assertEquals(0, pageable.getValue().getPageNumber());
        assertEquals(5, pageable.getValue().getPageSize());
        assertTrue(pageable.getValue().getSort().isSorted());
    }

    private void assertRetry(OutboxPublisher.Result result, String errorFragment) {
        OutboxEventEntity row = pendingRow(1L);
        stubClaimable(row);
        when(publisher.send(row)).thenReturn(result);

        relay.relayOnce();

        ArgumentCaptor<OutboxEventEntity> saved = ArgumentCaptor.forClass(OutboxEventEntity.class);
        verify(repository).save(saved.capture());
        assertEquals(OutboxStatus.PENDING, saved.getValue().getStatus());
        assertEquals(1, saved.getValue().getAttempts());
        assertTrue(saved.getValue().getNextAttemptAt().isAfter(LocalDateTime.now().minusSeconds(1)));
        assertNotNull(saved.getValue().getLastError());
        assertTrue(saved.getValue().getLastError().contains(errorFragment));
        assertNull(saved.getValue().getSentAt());
    }

    private void stubClaimable(OutboxEventEntity... rows) {
        when(repository.findClaimable(any(Pageable.class))).thenReturn(List.of(rows));
    }

    private static OutboxEventEntity pendingRow(long id) {
        OutboxEventEntity row = OutboxEventEntity.pending(
                "event-" + id,
                "event-" + id,
                "cavgo.events",
                "cavgo.location.v1.vehicle.2",
                "{}");
        row.setId(id);
        row.setNextAttemptAt(LocalDateTime.now().minusMinutes(1));
        return row;
    }
}
