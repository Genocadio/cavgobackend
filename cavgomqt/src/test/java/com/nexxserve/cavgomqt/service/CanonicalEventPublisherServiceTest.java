package com.nexxserve.cavgomqt.service;

import com.nexxserve.cavgomqt.dto.VehicleLocationUpdateMessage;
import com.nexxserve.cavgomqt.dto.canonical.CanonicalEvent;
import com.nexxserve.cavgomqt.dto.canonical.VehicleLocationObservedData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CanonicalEventPublisherServiceTest {

    private VehicleLocationOutboxService outboxService;
    private CanonicalEventPublisherService publisher;

    @BeforeEach
    void setUp() {
        outboxService = mock(VehicleLocationOutboxService.class);
        publisher = new CanonicalEventPublisherService();
        ReflectionTestUtils.setField(publisher, "outboxService", outboxService);
    }

    @Test
    void publishesLocationWithCanonicalEnvelopeAndExplicitMpsUnit() {
        String eventId = CanonicalEventPublisherService.deterministicEventId(
                "2", 1_796_004_010_194L, -1.9546684d, 30.052621d);
        when(outboxService.enqueueCanonicalEvent(any(CanonicalEvent.class), anyString(), anyString()))
                .thenReturn(eventId);

        publisher.publishVehicleLocationObserved(
                "2", 1_796_004_010_194L, -1.9546684d, 30.052621d, 35.5d, 100d, null);

        ArgumentCaptor<CanonicalEvent> event = ArgumentCaptor.forClass(CanonicalEvent.class);
        verify(outboxService).enqueueCanonicalEvent(
                event.capture(), eq("cavgo.location.v1.vehicle.2"), eq(eventId));

        CanonicalEvent<?> envelope = event.getValue();
        assertEquals("vehicle.location.observed.v1", envelope.getEventType());
        assertEquals("1.0", envelope.getSchemaVersion());
        assertEquals("cavgomqt", envelope.getSourceService());
        assertEquals(eventId, envelope.getEventId());
        assertEquals(eventId, envelope.getCorrelationId());
        assertNotNull(envelope.getOccurredAt());
        assertNotNull(envelope.getRecordedAt());

        VehicleLocationObservedData data = (VehicleLocationObservedData) envelope.getData();
        assertEquals("2", data.getCarId());
        assertEquals(35.5d / 3.6d, data.getSpeedMps(), 1e-9);
        assertEquals(100d, data.getAccuracyM(), 1e-9);
    }

    @Test
    void outboxEnqueueFailureDoesNotBreakCaller() {
        RabbitMQVehicleLocationPublisherService legacyPublisher = new RabbitMQVehicleLocationPublisherService();
        ReflectionTestUtils.setField(legacyPublisher, "vehicleLocationOutboxService", outboxService);
        doThrow(new RuntimeException("outbox unavailable"))
                .when(outboxService).enqueueLocationObservation(any(VehicleLocationUpdateMessage.class));

        VehicleLocationUpdateMessage message = new VehicleLocationUpdateMessage();
        message.setCarId("2");
        message.setTimestamp(1_796_004_010_194L);
        message.setCurrentLatitude(-1.9546684d);
        message.setCurrentLongitude(30.052621d);
        message.setCurrentSpeed(35.5d);

        assertDoesNotThrow(() -> legacyPublisher.publish(message));
        verify(outboxService).enqueueLocationObservation(any(VehicleLocationUpdateMessage.class));
    }

    @Test
    void invalidCanonicalEventIsNotPublished() {
        publisher.publishVehicleLocationObserved(
                "2", System.currentTimeMillis(), 200d, 300d, 35.5d, null, null);

        verifyNoInteractions(outboxService);
    }

    @Test
    void eventIdIsStableForTheSameObservation() {
        String first = CanonicalEventPublisherService.deterministicEventId(
                "2", 1_796_004_010_194L, -1.9546684d, 30.052621d);
        String second = CanonicalEventPublisherService.deterministicEventId(
                "CAR-2".substring(4), 1_796_004_010_194L, -1.9546684d, 30.052621d);

        assertEquals(first, second);
    }
}
