package com.nexxserve.cavgomqt.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nexxserve.cavgomqt.dto.VehicleLocationUpdateMessage;
import com.nexxserve.cavgomqt.dto.naviga.NavigaLocationUpdateEvent;
import com.nexxserve.cavgomqt.entity.OutboxEventEntity;
import com.nexxserve.cavgomqt.entity.OutboxStatus;
import com.nexxserve.cavgomqt.repository.OutboxEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VehicleLocationOutboxServiceTest {

    private static final long OCCURRED_AT = 1_796_004_010_194L;
    private static final double LATITUDE = -1.9546684d;
    private static final double LONGITUDE = 30.052621d;

    private OutboxEventRepository repository;
    private ObjectMapper objectMapper;
    private VehicleLocationOutboxService service;

    @BeforeEach
    void setUp() {
        repository = mock(OutboxEventRepository.class);
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        service = new VehicleLocationOutboxService(repository, objectMapper);
    }

    @Test
    void oneObservationEnqueuesCanonicalAndLegacyRowsWithSharedParentEventId() throws Exception {
        when(repository.findByEventIdAndDestinationExchangeAndRoutingKey(
                anyString(), anyString(), anyString())).thenReturn(Optional.empty());

        String eventId = service.enqueueLocationObservation(locationMessage());

        assertNotNull(eventId);
        assertEquals(
                CanonicalEventPublisherService.deterministicEventId("2", OCCURRED_AT, LATITUDE, LONGITUDE),
                eventId);

        ArgumentCaptor<OutboxEventEntity> rows = ArgumentCaptor.forClass(OutboxEventEntity.class);
        verify(repository, times(2)).save(rows.capture());

        OutboxEventEntity canonical = rows.getAllValues().get(0);
        assertEquals("cavgo.events", canonical.getDestinationExchange());
        assertEquals("cavgo.location.v1.vehicle.2", canonical.getRoutingKey());
        assertEquals(eventId, canonical.getEventId());
        assertEquals(eventId, canonical.getParentEventId());
        assertEquals(OutboxStatus.PENDING, canonical.getStatus());

        JsonNode envelope = objectMapper.readTree(canonical.getPayloadJson());
        assertEquals("vehicle.location.observed.v1", envelope.path("event_type").asText());
        assertEquals(eventId, envelope.path("event_id").asText());
        assertEquals(eventId, envelope.path("correlation_id").asText());
        assertEquals(35.5d / 3.6d, envelope.path("data").path("speed_mps").asDouble(), 1e-9);

        OutboxEventEntity legacy = rows.getAllValues().get(1);
        assertEquals("vehicle.location.updates.fanout", legacy.getDestinationExchange());
        assertEquals("", legacy.getRoutingKey());
        assertEquals(eventId, legacy.getEventId());
        assertEquals(eventId, legacy.getParentEventId());

        JsonNode legacyPayload = objectMapper.readTree(legacy.getPayloadJson());
        assertEquals("2", legacyPayload.path("car_id").asText());
        assertEquals(35.5d, legacyPayload.path("current_speed").asDouble(), 1e-9);
    }

    @Test
    void duplicateEventIdAndDestinationIsIdempotent() {
        when(repository.findByEventIdAndDestinationExchangeAndRoutingKey(
                anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty(), Optional.empty(),
                        Optional.of(existingRow("canonical")), Optional.of(existingRow("legacy")));

        service.enqueueLocationObservation(locationMessage());
        service.enqueueLocationObservation(locationMessage());

        verify(repository, times(2)).save(any(OutboxEventEntity.class));
    }

    @Test
    void invalidCanonicalEventEnqueuesNothing() {
        VehicleLocationUpdateMessage message = locationMessage();
        message.setCurrentLatitude(200d);
        message.setCurrentLongitude(300d);

        service.enqueueLocationObservation(message);

        verify(repository, never()).save(any(OutboxEventEntity.class));
        verify(repository, never()).findByEventIdAndDestinationExchangeAndRoutingKey(
                anyString(), anyString(), anyString());
    }

    @Test
    void enqueuesLegacyBatchWithSameParentEventId() throws Exception {
        when(repository.findByEventIdAndDestinationExchangeAndRoutingKey(
                anyString(), anyString(), anyString())).thenReturn(Optional.empty());

        NavigaLocationUpdateEvent.NavigaLocationDto dto = new NavigaLocationUpdateEvent.NavigaLocationDto(
                "2", LATITUDE, LONGITUDE, 3d, null, null, "2023-11-14T22:13:20Z");
        NavigaLocationUpdateEvent batch =
                new NavigaLocationUpdateEvent("2", List.of(dto), "location-batch");

        String parentEventId = service.enqueueLocationBatch("2", batch, "parent-42");

        assertEquals("parent-42", parentEventId);
        ArgumentCaptor<OutboxEventEntity> row = ArgumentCaptor.forClass(OutboxEventEntity.class);
        verify(repository).save(row.capture());
        assertEquals("cavgomqt.location.updates", row.getValue().getDestinationExchange());
        assertEquals("", row.getValue().getRoutingKey());
        assertEquals("parent-42", row.getValue().getParentEventId());
        assertEquals("parent-42", row.getValue().getEventId());

        JsonNode payload = objectMapper.readTree(row.getValue().getPayloadJson());
        assertEquals("location-batch", payload.path("source").asText());
        assertEquals(1, payload.path("locations").size());
    }

    private static VehicleLocationUpdateMessage locationMessage() {
        VehicleLocationUpdateMessage message = new VehicleLocationUpdateMessage();
        message.setCarId("2");
        message.setStatus("ONLINE");
        message.setTimestamp(OCCURRED_AT);
        message.setCurrentLatitude(LATITUDE);
        message.setCurrentLongitude(LONGITUDE);
        message.setCurrentSpeed(35.5d);
        message.setAccuracy(100d);
        message.setBearing(null);
        return message;
    }

    private static OutboxEventEntity existingRow(String label) {
        OutboxEventEntity row = OutboxEventEntity.pending(
                label,
                label,
                "cavgo.events",
                "cavgo.location.v1.vehicle.2",
                "{}");
        row.setId((long) label.hashCode());
        return row;
    }
}
