package com.nexxserve.cavgomain.messaging;

import com.nexxserve.cavgomain.config.RabbitMQConfig;
import com.nexxserve.cavgomain.dto.message.CanonicalVehicleLocationEvent;
import com.nexxserve.cavgomain.dto.message.VehicleLocationObservedData;
import com.nexxserve.cavgomain.entity.Vehicle;
import com.nexxserve.cavgomain.entity.VehicleLocation;
import com.nexxserve.cavgomain.repository.ProcessedEventRepository;
import com.nexxserve.cavgomain.repository.VehicleLocationRepository;
import com.nexxserve.cavgomain.repository.VehicleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Consumes the canonical location fact. This listener lets cavgomain stop
 * depending on the legacy fanout without losing any observations.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CanonicalVehicleLocationListener {

    static final String CONSUMER_NAME = "cavgomain.canonical.location";

    private static final double MAX_PLAUSIBLE_SPEED_KMH = 300d;

    private final VehicleRepository vehicleRepository;
    private final VehicleLocationRepository locationRepository;
    private final ProcessedEventRepository processedEventRepository;
    private final VehicleLocationFreshnessGuard freshnessGuard;

    @RabbitListener(queues = RabbitMQConfig.CANONICAL_LOCATION_QUEUE)
    @Transactional
    public void handleVehicleLocationObserved(CanonicalVehicleLocationEvent event) {
        // Schema failures throw so CanonicalDeadLetterErrorHandler can reject and
        // DLQ the delivery instead of silently dropping it.
        CanonicalEventValidator.validateOrThrow(event);

        if (processedEventRepository.claim(CONSUMER_NAME, event.getEventId()) == 0) {
            log.debug("Skipping duplicate canonical event {}", event.getEventId());
            return;
        }

        VehicleLocationObservedData data = event.getData();
        Long timestampMs = parseOccurredAt(event.getOccurredAt());
        if (timestampMs == null || timestampMs <= 0) {
            throw new CanonicalEventValidationException(List.of("occurred_at is invalid"));
        }

        Long vehicleId;
        try {
            vehicleId = Long.valueOf(data.getCarId());
        } catch (NumberFormatException e) {
            throw new CanonicalEventValidationException(
                    List.of("data.car_id is not numeric: " + data.getCarId()));
        }

        if (!freshnessGuard.isFresh(vehicleId, timestampMs)) {
            log.warn("Skipping stale/future canonical location for vehicle {}: eventId={} timestamp={}",
                    vehicleId, event.getEventId(), timestampMs);
            return;
        }

        // Legacy and canonical representations of one observation must not
        // create two history rows during the migration window.
        if (locationRepository.existsByVehicleIdAndTimestampAndLatitudeAndLongitude(
                vehicleId, timestampMs, data.getLatitude(), data.getLongitude())) {
            log.debug("Skipping duplicate canonical location for vehicle {} at {}", vehicleId, timestampMs);
            return;
        }

        Vehicle vehicle = vehicleRepository.findById(vehicleId).orElse(null);
        if (vehicle == null) {
            log.warn("Vehicle {} not found for canonical location event {}", vehicleId, event.getEventId());
            return;
        }

        VehicleLocation location = new VehicleLocation();
        location.setVehicle(vehicle);
        location.setLatitude(data.getLatitude());
        location.setLongitude(data.getLongitude());
        location.setSpeed(toKmh(data.getSpeedMps()));
        location.setAccuracy(data.getAccuracyM());
        location.setBearing(data.getBearingDeg());
        location.setTimestamp(timestampMs);
        location.setRecordedAt(LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC));
        locationRepository.save(location);

        vehicle.setLastOnlineAt(LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC));
        vehicleRepository.save(vehicle);
        // Advance the in-process cache only after all writes in the transaction
        // have succeeded; a rollback must not poison the freshness fallback.
        freshnessGuard.recordApplied(vehicleId, timestampMs);

        log.info("Saved canonical location for vehicle {}: eventId={} speedKmh={}",
                vehicleId, event.getEventId(), location.getSpeed());
    }

    static Long parseOccurredAt(String occurredAt) {
        if (occurredAt == null || occurredAt.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(occurredAt).toEpochMilli();
        } catch (RuntimeException ignored) {
            try {
                return Long.valueOf(occurredAt);
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    /** Canonical speed is m/s; the cavgomain store contracts for km/h. */
    static Double toKmh(Double speedMps) {
        if (speedMps == null || !Double.isFinite(speedMps) || speedMps < 0) {
            return null;
        }
        return Math.min(speedMps * 3.6d, MAX_PLAUSIBLE_SPEED_KMH);
    }
}
