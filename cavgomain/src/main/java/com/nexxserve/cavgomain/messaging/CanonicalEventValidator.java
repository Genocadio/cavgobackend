package com.nexxserve.cavgomain.messaging;

import com.nexxserve.cavgomain.dto.message.CanonicalVehicleLocationEvent;
import com.nexxserve.cavgomain.dto.message.VehicleLocationObservedData;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dependency-free runtime check of the canonical envelope on consume. It mirrors
 * contracts/events/vehicle.location.observed.v1.schema.json: required envelope
 * fields, expected event type/version, unit-bearing payload numbers and clock
 * sanity. Violations are collected so the DLQ diagnosis is actionable.
 */
public final class CanonicalEventValidator {

    public static final String LOCATION_EVENT_TYPE = "vehicle.location.observed.v1";
    static final long MAX_FUTURE_SKEW_MS = 60_000L;
    private static final long EARLIEST_PLAUSIBLE_MS = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli();
    private static final double MAX_SPEED_MPS = 45d; // 162 km/h
    private static final double MAX_ACCURACY_M = 100_000d;

    private CanonicalEventValidator() {
    }

    public static List<String> violations(CanonicalVehicleLocationEvent event, String expectedEventType) {
        return violations(event, expectedEventType, System.currentTimeMillis());
    }

    static List<String> violations(CanonicalVehicleLocationEvent event, String expectedEventType, long nowMs) {
        List<String> errors = new ArrayList<>();
        if (event == null) {
            errors.add("envelope is null");
            return errors;
        }

        requireText(errors, "event_id", event.getEventId());
        requireText(errors, "schema_version", event.getSchemaVersion());
        requireText(errors, "source_service", event.getSourceService());
        if (!expectedEventType.equals(event.getEventType())) {
            errors.add("event_type=" + event.getEventType() + " (expected " + expectedEventType + ")");
        }

        String version = event.getSchemaVersion();
        Matcher typeVersion = Pattern.compile("\\.v(\\d+)$").matcher(expectedEventType);
        if (version != null && version.matches("\\d+\\.\\d+") && typeVersion.find()) {
            String major = typeVersion.group(1);
            if (!version.startsWith(major + ".")) {
                errors.add("schema_version=" + version + " (expected major " + major + ")");
            }
        }

        Instant occurredAt = parseInstant(errors, "occurred_at", event.getOccurredAt());
        Instant recordedAt = parseInstant(errors, "recorded_at", event.getRecordedAt());
        if (occurredAt != null) {
            long occurredMs = occurredAt.toEpochMilli();
            if (occurredMs > nowMs + MAX_FUTURE_SKEW_MS) {
                errors.add("occurred_at is future-dated: " + event.getOccurredAt());
            }
            if (occurredMs < EARLIEST_PLAUSIBLE_MS) {
                errors.add("occurred_at is implausibly old: " + event.getOccurredAt());
            }
        }
        if (recordedAt != null && recordedAt.toEpochMilli() > nowMs + MAX_FUTURE_SKEW_MS) {
            errors.add("recorded_at is future-dated: " + event.getRecordedAt());
        }
        if (occurredAt != null && recordedAt != null
                && recordedAt.toEpochMilli() < occurredAt.toEpochMilli() - MAX_FUTURE_SKEW_MS) {
            errors.add("recorded_at precedes occurred_at");
        }

        VehicleLocationObservedData data = event.getData();
        if (data == null) {
            errors.add("data is required");
        } else {
            requireText(errors, "data.car_id", data.getCarId());
            requireRange(errors, "data.latitude", data.getLatitude(), -90d, 90d, true);
            requireRange(errors, "data.longitude", data.getLongitude(), -180d, 180d, true);
            // speed_kmh is a different contract; only speed_mps is valid here.
            requireRange(errors, "data.speed_mps", data.getSpeedMps(), 0d, MAX_SPEED_MPS, false);
            requireRange(errors, "data.accuracy_m", data.getAccuracyM(), 0d, MAX_ACCURACY_M, false);
            requireRange(errors, "data.bearing_deg", data.getBearingDeg(), 0d, 360d, false);
        }
        return errors;
    }

    public static void validateOrThrow(CanonicalVehicleLocationEvent event) {
        List<String> errors = violations(event, LOCATION_EVENT_TYPE);
        if (!errors.isEmpty()) {
            throw new CanonicalEventValidationException(errors);
        }
    }

    private static void requireText(List<String> errors, String field, String value) {
        if (value == null || value.isBlank()) {
            errors.add(field + " is required");
        }
    }

    private static void requireRange(List<String> errors, String field, Double value,
                                     double min, double max, boolean required) {
        if (value == null) {
            if (required) {
                errors.add(field + " is required");
            }
            return;
        }
        if (!Double.isFinite(value) || value < min || value > max) {
            errors.add(field + " is out of range: " + value);
        }
    }

    private static Instant parseInstant(List<String> errors, String field, String value) {
        if (value == null || value.isBlank()) {
            errors.add(field + " is required");
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (RuntimeException e) {
            errors.add(field + " must be an ISO-8601 instant: " + value);
            return null;
        }
    }
}
