package com.nexxserve.cavgomqt.util;

import com.nexxserve.cavgomqt.dto.canonical.CanonicalEvent;
import com.nexxserve.cavgomqt.dto.canonical.VehicleLocationObservedData;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Dependency-free sanity check for canonical envelopes before publish and on
 * consume. It verifies required envelope fields, the expected event type,
 * unit-bearing payload numbers and timestamp ordering/plausibility.
 *
 * <p>An empty {@code Optional} means the event is safe to publish. No external
 * schema registry or JSON-schema dependency is needed for this small contract.
 */
public final class CanonicalEventValidator {

    static final long MAX_FUTURE_SKEW_MS = 60_000L;
    private static final long EARLIEST_PLAUSIBLE_MS = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli();
    private static final double MAX_ACCURACY_M = 100_000d;

    private CanonicalEventValidator() {
    }

    public static Optional<String> validate(CanonicalEvent<?> event, String expectedEventType) {
        if (event == null) {
            return Optional.of("envelope is null");
        }

        List<String> errors = new ArrayList<>();
        requireText(errors, "event_id", event.getEventId());
        requireText(errors, "schema_version", event.getSchemaVersion());
        requireText(errors, "source_service", event.getSourceService());
        if (expectedEventType != null && !expectedEventType.equals(event.getEventType())) {
            errors.add("event_type=" + event.getEventType() + " (expected " + expectedEventType + ")");
        }

        Instant occurredAt = parseTimestamp(errors, "occurred_at", event.getOccurredAt());
        Instant recordedAt = parseTimestamp(errors, "recorded_at", event.getRecordedAt());
        long now = System.currentTimeMillis();
        if (occurredAt != null) {
            if (occurredAt.toEpochMilli() > now + MAX_FUTURE_SKEW_MS) {
                errors.add("occurred_at is future-dated: " + event.getOccurredAt());
            }
            if (occurredAt.toEpochMilli() < EARLIEST_PLAUSIBLE_MS) {
                errors.add("occurred_at is implausibly old: " + event.getOccurredAt());
            }
        }
        if (recordedAt != null && recordedAt.toEpochMilli() > now + MAX_FUTURE_SKEW_MS) {
            errors.add("recorded_at is future-dated: " + event.getRecordedAt());
        }
        if (occurredAt != null && recordedAt != null && recordedAt.isBefore(occurredAt.minusSeconds(60))) {
            errors.add("recorded_at precedes occurred_at");
        }

        Object data = event.getData();
        if (data == null) {
            errors.add("data is null");
        } else if (data instanceof VehicleLocationObservedData location) {
            validateLocationData(errors, location);
        } else {
            errors.add("data type is not " + VehicleLocationObservedData.class.getSimpleName()
                    + ": " + data.getClass().getSimpleName());
        }

        return errors.isEmpty() ? Optional.empty() : Optional.of(String.join("; ", errors));
    }

    private static void validateLocationData(List<String> errors, VehicleLocationObservedData data) {
        requireText(errors, "data.car_id", data.getCarId());
        validateCoordinate(errors, "data.latitude", data.getLatitude(), 90d);
        validateCoordinate(errors, "data.longitude", data.getLongitude(), 180d);
        // speed_mps must be metres/second, not an unconverted km/h value.
        validateNumber(errors, "data.speed_mps", data.getSpeedMps(), 0d,
                com.nexxserve.cavgomqt.util.SpeedUnits.MAX_PLAUSIBLE_SPEED_MS);
        validateNumber(errors, "data.accuracy_m", data.getAccuracyM(), 0d, MAX_ACCURACY_M);
        validateNumber(errors, "data.bearing_deg", data.getBearingDeg(), 0d, 360d);
    }

    private static void validateCoordinate(List<String> errors, String field, Double value, double limit) {
        if (value == null || !Double.isFinite(value) || value < -limit || value > limit) {
            errors.add(field + " is out of range: " + value);
        }
    }

    private static void validateNumber(List<String> errors, String field, Double value,
            double min, double max) {
        if (value == null) {
            return; // optional unit-bearing fields
        }
        if (!Double.isFinite(value) || value < min || value > max) {
            errors.add(field + " is out of range: " + value);
        }
    }

    private static void requireText(List<String> errors, String field, String value) {
        if (value == null || value.isBlank()) {
            errors.add(field + " is required");
        }
    }

    private static Instant parseTimestamp(List<String> errors, String field, String value) {
        if (value == null || value.isBlank()) {
            errors.add(field + " is required");
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (RuntimeException e) {
            errors.add(field + " is not an ISO-8601 instant: " + value);
            return null;
        }
    }
}
