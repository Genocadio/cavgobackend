package com.nexxserve.cavgomqt.service;

import com.nexxserve.cavgomqt.dto.canonical.CanonicalEvent;
import com.nexxserve.cavgomqt.dto.canonical.VehicleLocationObservedData;
import com.nexxserve.cavgomqt.util.CanonicalEventValidator;
import com.nexxserve.cavgomqt.util.SpeedUnits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Builds and validates canonical domain events, then hands them to the outbox.
 * Legacy fanout publishers remain during migration but never publish directly.
 */
@Service
public class CanonicalEventPublisherService {

    private static final Logger logger = LoggerFactory.getLogger(CanonicalEventPublisherService.class);

    public static final String VEHICLE_LOCATION_OBSERVED = "vehicle.location.observed.v1";
    public static final String SCHEMA_VERSION = "1.0";
    public static final String SOURCE_SERVICE = "cavgomqt";

    @Autowired
    private VehicleLocationOutboxService outboxService;

    /**
     * Enqueue one canonical vehicle-location observation.
     *
     * @param speedKmh legacy caller contract; converted to the canonical m/s field here
     */
    public void publishVehicleLocationObserved(String carId, long occurredAtMs, Double latitude,
            Double longitude, Double speedKmh, Double accuracyM, Double bearingDeg) {
        if (carId == null || carId.isBlank() || latitude == null || longitude == null) {
            return;
        }

        CanonicalEvent<VehicleLocationObservedData> event = buildVehicleLocationObserved(
                carId, occurredAtMs, latitude, longitude, speedKmh, accuracyM, bearingDeg);

        Optional<String> invalid = CanonicalEventValidator.validate(event, VEHICLE_LOCATION_OBSERVED);
        if (invalid.isPresent()) {
            logger.error("❌ Dropping invalid canonical location event: eventId={} carId={} reason={}",
                    event.getEventId(), carId, invalid.get());
            return;
        }

        String routingKey = "cavgo.location.v1.vehicle." + carId;
        try {
            outboxService.enqueueCanonicalEvent(event, routingKey, event.getEventId());
            logger.debug("📤 Enqueued canonical location event: eventId={} carId={} routingKey={}",
                    event.getEventId(), carId, routingKey);
        } catch (Exception e) {
            logger.warn("⚠️ Failed to enqueue canonical location event: eventId={} carId={} error={}",
                    event.getEventId(), carId, e.getMessage());
        }
    }

    /** One builder so canonical IDs, units and timestamps never diverge. */
    static CanonicalEvent<VehicleLocationObservedData> buildVehicleLocationObserved(
            String carId, long occurredAtMs, Double latitude, Double longitude,
            Double speedKmh, Double accuracyM, Double bearingDeg) {
        long observedAt = occurredAtMs > 0 ? occurredAtMs : System.currentTimeMillis();
        String eventId = deterministicEventId(carId, observedAt, latitude, longitude);

        VehicleLocationObservedData data = new VehicleLocationObservedData(
                carId,
                latitude,
                longitude,
                SpeedUnits.kmhToMs(speedKmh),
                finiteOrNull(accuracyM),
                finiteOrNull(bearingDeg));

        return new CanonicalEvent<>(
                eventId,
                VEHICLE_LOCATION_OBSERVED,
                SCHEMA_VERSION,
                Instant.ofEpochMilli(observedAt).toString(),
                Instant.now().toString(),
                SOURCE_SERVICE,
                eventId,
                data);
    }

    /** Stable id lets consumers deduplicate canonical and legacy representations of one sample. */
    static String deterministicEventId(String carId, long occurredAtMs, Double latitude, Double longitude) {
        String key = String.join("|",
                carId,
                Long.toString(occurredAtMs),
                String.format(Locale.ROOT, "%.7f", latitude),
                String.format(Locale.ROOT, "%.7f", longitude));
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static Double finiteOrNull(Double value) {
        return value != null && Double.isFinite(value) ? value : null;
    }
}
