package com.gocavgo.Navigation.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gocavgo.Navigation.config.RabbitConfig;
import com.gocavgo.Navigation.model.OutboxEvent;
import com.gocavgo.Navigation.model.dto.TripDto;
import com.gocavgo.Navigation.model.dto.TripResponse;
import com.gocavgo.Navigation.model.enums.OutboxStatus;
import com.gocavgo.Navigation.model.enums.TripStatus;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TripEventPublisherTest {

    private static final Instant COMPLETED_AT = Instant.parse("2026-11-30T10:15:30Z");
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void recordsCanonicalNavigationCompletionWithDeterministicId() throws Exception {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.RecordingRabbitTemplate rabbit = new OutboxTestFakes.RecordingRabbitTemplate();
        TripEventPublisher publisher = new TripEventPublisher(rabbit, outbox.proxy(), objectMapper);
        TripDto trip = trip(42L, "2", TripStatus.COMPLETED, COMPLETED_AT);
        Instant beforeRecord = Instant.now().minusSeconds(1);

        publisher.recordTripCompleted(TripResponse.builder().trip(trip).build());
        Instant afterRecord = Instant.now().plusSeconds(1);

        assertEquals(1, outbox.rows.size());
        assertTrue(rabbit.canonicalSends().isEmpty());

        OutboxEvent row = outbox.rows.get(0);
        assertEquals(OutboxStatus.PENDING, row.getStatus());
        assertEquals(0, row.getAttempts());
        assertEquals(RabbitConfig.CANONICAL_EVENTS_EXCHANGE, row.getExchange());
        assertEquals(RabbitConfig.CANONICAL_NAVIGATION_COMPLETED_ROUTING_KEY, row.getRoutingKey());

        Map<String, Object> envelope = envelope(row);
        assertEquals("navigation.trip.completed.v1", envelope.get("event_type"));
        assertEquals("1.0", envelope.get("schema_version"));
        assertEquals("navigation", envelope.get("source_service"));

        String expectedId = sha256("navigation.trip.completed.v1|42|" + COMPLETED_AT + "|COMPLETED");
        assertEquals(expectedId, envelope.get("event_id"));
        assertEquals(expectedId, row.getEventId());
        assertTrue(((String) envelope.get("event_id")).matches("[0-9a-f]{64}"));

        assertEquals(COMPLETED_AT.toString(), envelope.get("occurred_at"));
        Instant recordedAt = Instant.parse((String) envelope.get("recorded_at"));
        assertTrue(recordedAt.isAfter(beforeRecord) && recordedAt.isBefore(afterRecord));

        Map<String, Object> data = data(envelope);
        assertEquals("42", data.get("trip_id"));
        assertEquals("2", data.get("car_id"));
        assertEquals("COMPLETED", data.get("status"));
        assertEquals(COMPLETED_AT.toString(), data.get("completed_at"));
    }

    @Test
    void eventIdChangesWithStatusForTheSameTripAndCompletionTime() throws Exception {
        OutboxTestFakes.OutboxRepositoryFake completedOutbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.OutboxRepositoryFake cancelledOutbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.RecordingRabbitTemplate rabbit = new OutboxTestFakes.RecordingRabbitTemplate();

        new TripEventPublisher(rabbit, completedOutbox.proxy(), objectMapper).recordTripCompleted(
                TripResponse.builder().trip(trip(42L, "2", TripStatus.COMPLETED, COMPLETED_AT)).build());
        new TripEventPublisher(rabbit, cancelledOutbox.proxy(), objectMapper).recordTripCompleted(
                TripResponse.builder().trip(trip(42L, "2", TripStatus.CANCELLED, COMPLETED_AT)).build());

        String completedId = completedOutbox.rows.get(0).getEventId();
        String cancelledId = cancelledOutbox.rows.get(0).getEventId();
        assertNotEquals(completedId, cancelledId);
        assertEquals(sha256("navigation.trip.completed.v1|42|" + COMPLETED_AT + "|COMPLETED"), completedId);
        assertEquals(sha256("navigation.trip.completed.v1|42|" + COMPLETED_AT + "|CANCELLED"), cancelledId);
    }

    @Test
    void recordingTheSameFactKeepsTheSameEventIdAndOnlySavesOneRow() {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        TripEventPublisher publisher = new TripEventPublisher(
                new OutboxTestFakes.RecordingRabbitTemplate(), outbox.proxy(), objectMapper);
        TripResponse response = TripResponse.builder()
                .trip(trip(42L, "2", TripStatus.COMPLETED, COMPLETED_AT))
                .build();

        publisher.recordTripCompleted(response);
        publisher.recordTripCompleted(response);

        assertEquals(1, outbox.rows.size());
        assertEquals(outbox.rows.get(0).getEventId(),
                sha256Unchecked("navigation.trip.completed.v1|42|" + COMPLETED_AT + "|COMPLETED"));
    }

    @Test
    void invalidCanonicalEnvelopeIsNotRecorded() {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        OutboxTestFakes.RecordingRabbitTemplate rabbit = new OutboxTestFakes.RecordingRabbitTemplate();
        TripEventPublisher publisher = new TripEventPublisher(rabbit, outbox.proxy(), objectMapper);
        TripDto invalidTrip = trip(42L, null, TripStatus.COMPLETED, COMPLETED_AT);

        publisher.recordTripCompleted(TripResponse.builder().trip(invalidTrip).build());

        assertTrue(outbox.rows.isEmpty());
        assertTrue(rabbit.canonicalSends().isEmpty());
    }

    @Test
    void occurredAtFallsBackToRecordTimeWhenCompletionTimeIsMissing() throws Exception {
        OutboxTestFakes.OutboxRepositoryFake outbox = new OutboxTestFakes.OutboxRepositoryFake();
        TripEventPublisher publisher = new TripEventPublisher(
                new OutboxTestFakes.RecordingRabbitTemplate(), outbox.proxy(), objectMapper);
        Instant beforeRecord = Instant.now().minusSeconds(1);

        publisher.recordTripCompleted(TripResponse.builder()
                .trip(trip(42L, "2", TripStatus.COMPLETED, null))
                .build());
        Instant afterRecord = Instant.now().plusSeconds(1);

        Instant occurredAt = Instant.parse((String) envelope(outbox.rows.get(0)).get("occurred_at"));
        assertTrue(occurredAt.isAfter(beforeRecord));
        assertTrue(occurredAt.isBefore(afterRecord));
    }

    private static TripDto trip(Long id, String carId, TripStatus status, Instant completedAt) {
        return TripDto.builder()
                .id(id)
                .carId(carId)
                .status(status)
                .completedAt(completedAt)
                .build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> envelope(OutboxEvent row) throws Exception {
        return objectMapper.readValue(row.getPayload(), new TypeReference<Map<String, Object>>() {
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> envelope) {
        return (Map<String, Object>) envelope.get("data");
    }

    private static String sha256(String input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        StringBuilder result = new StringBuilder();
        for (byte value : digest.digest(input.getBytes(StandardCharsets.UTF_8))) {
            result.append(String.format("%02x", value));
        }
        return result.toString();
    }

    private static String sha256Unchecked(String input) {
        try {
            return sha256(input);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
