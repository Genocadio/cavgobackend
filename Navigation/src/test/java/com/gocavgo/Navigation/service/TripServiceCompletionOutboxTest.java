package com.gocavgo.Navigation.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gocavgo.Navigation.config.RabbitConfig;
import com.gocavgo.Navigation.model.Trip;
import com.gocavgo.Navigation.model.dto.TripDto;
import com.gocavgo.Navigation.model.dto.TripResponse;
import com.gocavgo.Navigation.model.enums.TripStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TripServiceCompletionOutboxTest {

    private static final Instant CREATED_AT = Instant.parse("2026-11-30T09:00:00Z");
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void completionSendsLegacyFanoutAndRecordsOutboxForCompletedTrip() throws Exception {
        Trip trip = trip();
        OutboxTestFakes.TripRepositoryFake trips = new OutboxTestFakes.TripRepositoryFake();
        trips.trip = trip;
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.RecordingRabbitTemplate rabbit = new OutboxTestFakes.RecordingRabbitTemplate();
        TripService service = service(trip, trips, outbox, rabbit);

        service.updateTripStatus("2", TripStatus.COMPLETED);

        assertEquals(TripStatus.COMPLETED, trip.getStatus());
        assertNotNull(trip.getCompletedAt());
        assertEquals(1, trips.saves);
        assertEquals(1, rabbit.sends.size());
        assertEquals(RabbitConfig.TRIP_UPDATE_EXCHANGE, rabbit.sends.get(0).exchange());
        assertTrue(rabbit.canonicalSends().isEmpty());
        assertEquals(1, outbox.rows.size());

        Map<String, Object> envelope = objectMapper.readValue(
                outbox.rows.get(0).getPayload(), new TypeReference<Map<String, Object>>() {
                });
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) envelope.get("data");
        assertEquals("42", data.get("trip_id"));
        assertEquals("COMPLETED", data.get("status"));
        assertEquals(trip.getCompletedAt().toString(), data.get("completed_at"));
    }

    @Test
    void outboxFailurePropagatesInsteadOfBeingSwallowed() {
        Trip trip = trip();
        OutboxTestFakes.TripRepositoryFake trips = new OutboxTestFakes.TripRepositoryFake();
        trips.trip = trip;
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        outbox.saveFailure = new IllegalStateException("outbox down");
        TripService service = service(trip, trips, outbox,
                new OutboxTestFakes.RecordingRabbitTemplate());

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> service.updateTripStatus("2", TripStatus.COMPLETED));

        assertEquals("outbox down", thrown.getMessage());
        assertEquals(0, outbox.rows.size());
    }

    private TripService service(Trip trip, OutboxTestFakes.TripRepositoryFake trips,
            OutboxTestFakes.OutboxRepositoryFake outbox, OutboxTestFakes.RecordingRabbitTemplate rabbit) {
        TripEventPublisher publisher = new TripEventPublisher(rabbit, outbox.proxy(), objectMapper);
        return new TripService(trips.proxy(), null, null, null, null, publisher, objectMapper) {
            @Override
            public TripResponse getTripById(Long tripId, boolean render) {
                return TripResponse.builder()
                        .trip(TripDto.builder()
                                .id(tripId)
                                .carId("2")
                                .status(TripStatus.COMPLETED)
                                .completedAt(trip.getCompletedAt())
                                .build())
                        .build();
            }
        };
    }

    private static Trip trip() {
        return Trip.builder()
                .id(42L)
                .carId("2")
                .status(TripStatus.ACTIVE)
                .createdAt(CREATED_AT)
                .build();
    }
}
