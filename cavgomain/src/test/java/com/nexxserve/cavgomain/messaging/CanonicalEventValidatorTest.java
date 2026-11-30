package com.nexxserve.cavgomain.messaging;

import com.nexxserve.cavgomain.dto.message.CanonicalVehicleLocationEvent;
import com.nexxserve.cavgomain.dto.message.VehicleLocationObservedData;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CanonicalEventValidatorTest {

    private static final long NOW = 1_796_040_000_000L; // 2026-11-30T12:00:00Z

    @Test
    void acceptsValidLocationEnvelope() {
        assertTrue(CanonicalEventValidator.violations(validEvent(), CanonicalEventValidator.LOCATION_EVENT_TYPE, NOW).isEmpty());
    }

    @Test
    void rejectsMissingEnvelopeFieldsAndWrongEventType() {
        CanonicalVehicleLocationEvent event = validEvent();
        event.setEventId("");
        event.setEventType("vehicle.status.updated.v1");

        List<String> errors = CanonicalEventValidator.violations(event, CanonicalEventValidator.LOCATION_EVENT_TYPE, NOW);
        assertTrue(errors.stream().anyMatch(e -> e.contains("event_id is required")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("expected vehicle.location.observed.v1")));
        assertThrows(CanonicalEventValidationException.class,
                () -> CanonicalEventValidator.validateOrThrow(event));
    }

    @Test
    void rejectsWrongSchemaMajor() {
        CanonicalVehicleLocationEvent event = validEvent();
        event.setSchemaVersion("2.0");
        assertTrue(CanonicalEventValidator.violations(event, CanonicalEventValidator.LOCATION_EVENT_TYPE, NOW)
                .stream().anyMatch(e -> e.contains("schema_version=2.0")));
    }

    @Test
    void validatesUnitBearingNumbers() {
        CanonicalVehicleLocationEvent event = validEvent();
        VehicleLocationObservedData data = event.getData();
        data.setSpeedMps(-1d);
        data.setAccuracyM(-5d);
        data.setBearingDeg(400d);

        List<String> errors = CanonicalEventValidator.violations(event, CanonicalEventValidator.LOCATION_EVENT_TYPE, NOW);
        assertTrue(errors.stream().anyMatch(e -> e.contains("data.speed_mps")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("data.accuracy_m")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("data.bearing_deg")));
    }

    @Test
    void rejectsFutureDatedAndImplausiblyOldOccurrences() {
        CanonicalVehicleLocationEvent future = validEvent();
        future.setOccurredAt("2026-11-30T12:01:01Z");
        assertTrue(CanonicalEventValidator.violations(future, CanonicalEventValidator.LOCATION_EVENT_TYPE, NOW)
                .stream().anyMatch(e -> e.contains("future-dated")));

        CanonicalVehicleLocationEvent old = validEvent();
        old.setOccurredAt("2019-01-01T00:00:00Z");
        assertTrue(CanonicalEventValidator.violations(old, CanonicalEventValidator.LOCATION_EVENT_TYPE, NOW)
                .stream().anyMatch(e -> e.contains("implausibly old")));
    }

    @Test
    void rejectsRecordedAtPrecedingOccurrence() {
        CanonicalVehicleLocationEvent event = validEvent();
        event.setRecordedAt("2026-11-30T11:58:00Z");
        assertTrue(CanonicalEventValidator.violations(event, CanonicalEventValidator.LOCATION_EVENT_TYPE, NOW)
                .stream().anyMatch(e -> e.contains("recorded_at precedes occurred_at")));
    }

    private static CanonicalVehicleLocationEvent validEvent() {
        CanonicalVehicleLocationEvent event = new CanonicalVehicleLocationEvent();
        event.setEventId("loc-1");
        event.setEventType(CanonicalEventValidator.LOCATION_EVENT_TYPE);
        event.setSchemaVersion("1.0");
        event.setOccurredAt("2026-11-30T11:59:58Z");
        event.setRecordedAt("2026-11-30T11:59:59Z");
        event.setSourceService("cavgomqt");

        VehicleLocationObservedData data = new VehicleLocationObservedData();
        data.setCarId("2");
        data.setLatitude(-1.9546684d);
        data.setLongitude(30.052621d);
        data.setSpeedMps(9.861d);
        data.setAccuracyM(12.5d);
        data.setBearingDeg(180d);
        event.setData(data);
        return event;
    }
}
