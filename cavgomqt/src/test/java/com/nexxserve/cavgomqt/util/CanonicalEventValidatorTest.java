package com.nexxserve.cavgomqt.util;

import com.nexxserve.cavgomqt.dto.canonical.CanonicalEvent;
import com.nexxserve.cavgomqt.dto.canonical.VehicleLocationObservedData;
import com.nexxserve.cavgomqt.service.CanonicalEventPublisherService;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CanonicalEventValidatorTest {

    @Test
    void acceptsWellFormedLocationEvent() {
        assertTrue(CanonicalEventValidator.validate(
                event(CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED),
                CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED).isEmpty());
    }

    @Test
    void rejectsMissingEnvelopeFields() {
        CanonicalEvent<VehicleLocationObservedData> event = event(
                CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED);
        CanonicalEvent<VehicleLocationObservedData> invalid = new CanonicalEvent<>(
                "", null, "", event.getOccurredAt(), event.getRecordedAt(), "", null, event.getData());

        String reason = CanonicalEventValidator.validate(
                invalid, CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED).orElse("");
        assertTrue(reason.contains("event_id is required"));
        assertTrue(reason.contains("schema_version is required"));
        assertTrue(reason.contains("source_service is required"));
        assertTrue(reason.contains("event_type"));
    }

    @Test
    void rejectsFutureAndMalformedTimestamps() {
        CanonicalEvent<VehicleLocationObservedData> future = event(
                CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED);
        CanonicalEvent<VehicleLocationObservedData> futureEvent = new CanonicalEvent<>(
                future.getEventId(), future.getEventType(), future.getSchemaVersion(),
                Instant.now().plusSeconds(300).toString(), future.getRecordedAt(),
                future.getSourceService(), null, future.getData());
        assertTrue(CanonicalEventValidator.validate(
                futureEvent, CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED)
                .orElse("").contains("future-dated"));

        CanonicalEvent<VehicleLocationObservedData> malformed = new CanonicalEvent<>(
                future.getEventId(), future.getEventType(), future.getSchemaVersion(),
                "not-a-timestamp", future.getRecordedAt(), future.getSourceService(), null, future.getData());
        assertTrue(CanonicalEventValidator.validate(
                malformed, CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED)
                .orElse("").contains("not an ISO-8601 instant"));
    }

    @Test
    void rejectsUnitBearingNumbersOutsideDeclaredUnits() {
        CanonicalEvent<VehicleLocationObservedData> event = event(
                CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED);
        VehicleLocationObservedData badData = new VehicleLocationObservedData(
                "2", -1.95d, 30.05d, 200d, -1d, 400d);
        CanonicalEvent<VehicleLocationObservedData> invalid = new CanonicalEvent<>(
                event.getEventId(), event.getEventType(), event.getSchemaVersion(),
                event.getOccurredAt(), event.getRecordedAt(), event.getSourceService(), null, badData);

        String reason = CanonicalEventValidator.validate(
                invalid, CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED).orElse("");
        assertTrue(reason.contains("speed_mps"));
        assertTrue(reason.contains("accuracy_m"));
        assertTrue(reason.contains("bearing_deg"));
    }

    @Test
    void rejectsOutOfRangeCoordinates() {
        CanonicalEvent<VehicleLocationObservedData> event = event(
                CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED);
        VehicleLocationObservedData badData = new VehicleLocationObservedData(
                "2", 200d, -400d, 1d, null, null);
        CanonicalEvent<VehicleLocationObservedData> invalid = new CanonicalEvent<>(
                event.getEventId(), event.getEventType(), event.getSchemaVersion(),
                event.getOccurredAt(), event.getRecordedAt(), event.getSourceService(), null, badData);

        String reason = CanonicalEventValidator.validate(
                invalid, CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED).orElse("");
        assertTrue(reason.contains("latitude"));
        assertTrue(reason.contains("longitude"));
    }

    @Test
    void rejectsUnexpectedEventType() {
        CanonicalEvent<VehicleLocationObservedData> invalid = event("vehicle.location.other.v1");
        String reason = CanonicalEventValidator.validate(
                invalid, CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED).orElse("");
        assertFalse(reason.isEmpty());
        assertTrue(reason.contains("expected"));
    }

    private static CanonicalEvent<VehicleLocationObservedData> event(String eventType) {
        String occurredAt = Instant.now().minusSeconds(5).toString();
        return new CanonicalEvent<>(
                "event-1",
                eventType,
                CanonicalEventPublisherService.SCHEMA_VERSION,
                occurredAt,
                Instant.now().toString(),
                CanonicalEventPublisherService.SOURCE_SERVICE,
                null,
                new VehicleLocationObservedData("2", -1.95d, 30.05d, 8d, 20d, 90d));
    }
}
