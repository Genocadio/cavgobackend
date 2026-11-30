package com.gocavgo.Navigation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gocavgo.Navigation.config.RabbitConfig;
import com.gocavgo.Navigation.model.dto.TripDto;
import com.gocavgo.Navigation.model.dto.TripResponse;
import com.gocavgo.Navigation.model.enums.TripStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TripEventPublisherOutboxTest {

    private static final Instant COMPLETED_AT = Instant.parse("2026-11-30T10:15:30Z");
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void recordTripCompletedStoresOutboxRowWithoutAnyDirectPublish() {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.RecordingRabbitTemplate rabbit = new OutboxTestFakes.RecordingRabbitTemplate();
        TripEventPublisher publisher = new TripEventPublisher(rabbit, outbox.proxy(), objectMapper);

        publisher.recordTripCompleted(response());

        assertEquals(1, outbox.rows.size());
        assertTrue(rabbit.sends.isEmpty());
    }

    @Test
    void publishTripUpdateStillSendsLegacyFanoutOnly() {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.RecordingRabbitTemplate rabbit = new OutboxTestFakes.RecordingRabbitTemplate();
        TripEventPublisher publisher = new TripEventPublisher(rabbit, outbox.proxy(), objectMapper);

        publisher.publishTripUpdate(response());

        assertEquals(1, rabbit.sends.size());
        assertEquals(RabbitConfig.TRIP_UPDATE_EXCHANGE, rabbit.sends.get(0).exchange());
        assertTrue(rabbit.canonicalSends().isEmpty());
        assertTrue(outbox.rows.isEmpty());
    }

    @Test
    void repositoryExceptionPropagatesFromRecordTripCompleted() {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        outbox.saveFailure = new IllegalStateException("outbox down");
        TripEventPublisher publisher = new TripEventPublisher(
                new OutboxTestFakes.RecordingRabbitTemplate(), outbox.proxy(), objectMapper);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> publisher.recordTripCompleted(response()));

        assertEquals("outbox down", thrown.getMessage());
        assertTrue(outbox.rows.isEmpty());
    }

    private static TripResponse response() {
        return TripResponse.builder()
                .trip(TripDto.builder()
                        .id(42L)
                        .carId("2")
                        .status(TripStatus.COMPLETED)
                        .completedAt(COMPLETED_AT)
                        .build())
                .build();
    }
}
