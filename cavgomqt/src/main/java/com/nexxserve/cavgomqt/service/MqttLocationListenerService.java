package com.nexxserve.cavgomqt.service;

import com.nexxserve.cavgomqt.proto.LocationProto.LocationBatch;
import com.nexxserve.cavgomqt.proto.LocationProto.LocationPoint;
import com.nexxserve.cavgomqt.dto.naviga.NavigaLocationUpdateEvent;
import com.nexxserve.cavgomqt.util.SpeedUnits;
import com.google.protobuf.InvalidProtocolBufferException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * MQTT Location Listener Service
 * 
 * This service consumes vehicle location batches published to the topic:
 * vehicles/{carId}/location/batch
 * 
 * The payload is a binary Protobuf message containing:
 * - vehicleId: unique vehicle identifier
 * - plate: vehicle license plate
 * - points: array of location points with
 * lat/lng/speed/bearing/accuracy/timestamp
 * 
 * Location reporting logic uses adaptive batching:
 * - Real-time: batch every 10 seconds when moving (>1 m/s)
 * - Heartbeat: single point every 5 minutes when stationary
 * - Durable replay: may contain many points after offline periods
 */
@Service
public class MqttLocationListenerService {

    private static final Logger logger = LoggerFactory.getLogger(MqttLocationListenerService.class);

    @Autowired
    private NavigaService navigaService;

    @Autowired
    private RabbitMQNavigaLocationUpdatePublisher rabbitMQNavigaLocationUpdatePublisher;

    @Autowired
    private RabbitMQVehicleLocationPublisherService vehicleLocationPublisherService;

    @Autowired
    private VehicleRegistryService vehicleRegistryService;

    @Autowired
    private DriverStateInboundHandler driverStateInboundHandler;

    @Autowired
    private VehicleDriverBindingValidator vehicleDriverBindingValidator;

    @Autowired
    private LocationFreshnessService locationFreshnessService;

    /**
     * Process incoming location batch message from MQTT
     * 
     * @param topic   The MQTT topic the message was received on
     * @param payload Binary Protobuf payload
     */
    public void processLocationBatch(String topic, byte[] payload) {
        logger.info("═══════════════════════════════════════════════════════════════");
        logger.info("📍 === RECEIVED LOCATION BATCH FROM MQTT ===");
        logger.info("  - Timestamp: {}", System.currentTimeMillis());
        logger.info("  - Topic: {}", topic);
        logger.info("  - Payload size: {} bytes", payload != null ? payload.length : 0);

        if (payload == null || payload.length == 0) {
            logger.warn("  ⚠️  Empty payload received, skipping");
            logger.info("═══════════════════════════════════════════════════════════════");
            return;
        }

        try {
            // Decode Protobuf message
            LocationBatch batch = LocationBatch.parseFrom(payload);

            logger.info("✅ Successfully decoded LocationBatch:");
            logger.info("  - Vehicle ID: {}", batch.getVehicleId());
            logger.info("  - License Plate: {}", batch.getPlate());
            logger.info("  - Number of Points: {}", batch.getPointsCount());

            // The signed-in user used to arrive on a separate JSON topic. It is
            // now carried in the batch itself. Trust it only when the live
            // vehicle assignment confirms the claim; otherwise (or when absent)
            // leave driver state untouched and process only the GPS points.
            String batchUserId = batch.hasUserId() ? batch.getUserId() : null;
            if (batchUserId != null && !batchUserId.isBlank()) {
                VehicleDriverBindingValidator.Result binding =
                        vehicleDriverBindingValidator.check(batch.getVehicleId(), batchUserId);
                if (binding == VehicleDriverBindingValidator.Result.MATCH) {
                    driverStateInboundHandler.handleUserLocation(batchUserId, batch.getVehicleId());
                } else {
                    // Identity is not a precondition for GPS: only the user_id
                    // claim is discarded when the binding cannot be confirmed.
                    logger.warn("⚠️ Ignoring batch user_id={} for vehicle={}: binding={}",
                            batchUserId, batch.getVehicleId(), binding);
                }
            }

            // Check for empty batch (heartbeat only)
            if (batch.getPointsCount() == 0) {
                logger.info("  ℹ️  Empty points list - this is a connection heartbeat only");
            } else {
                logger.info("📊 Location Points:");

                // Collect all GPS updates for batch sending to Naviga
                java.util.List<com.nexxserve.cavgomqt.dto.naviga.NavigaGpsUpdateRequest> gpsUpdates = 
                    new java.util.ArrayList<>();

                // Track the newest valid point for current-location / speed stores.
                LocationPoint latestValidPoint = null;
                long latestValidTimestamp = Long.MIN_VALUE;

                // Process and log each location point
                for (int i = 0; i < batch.getPointsCount(); i++) {
                    LocationPoint point = batch.getPoints(i);

                    logger.info("  Point #{}: ", (i + 1));
                    logger.info("    - Latitude: {}", point.getLat());
                    logger.info("    - Longitude: {}", point.getLng());
                    logger.info("    - Speed: {} m/s", point.getSpeed());

                    // Optional fields
                    Double bearing = null;
                    if (point.hasBearing()) {
                        bearing = (double) point.getBearing();
                        logger.info("    - Bearing: {}°", point.getBearing());
                    }
                    
                    Double accuracy = null;
                    if (point.hasAccuracy()) {
                        accuracy = (double) point.getAccuracy();
                        logger.info("    - Accuracy: {} meters", point.getAccuracy());
                    }
                    
                    logger.info("    - Timestamp: {} (Unix ms)", point.getTimestamp());

                    // Convert timestamp to human-readable format
                    java.time.Instant instant = java.time.Instant.ofEpochMilli(point.getTimestamp());
                    logger.info("    - Time: {}", instant.toString());

                    // Per-point sanity: one future-dated fix must not poison an
                    // otherwise usable batch. The whole batch still goes through
                    // the shared freshness gate before any publish.
                    if (point.getTimestamp() > System.currentTimeMillis() + 60_000L) {
                        logger.warn("    ⚠️ Future-dated point skipped: ts={}", point.getTimestamp());
                        continue;
                    }

                    // Check for valid WGS-84 coordinates
                    if (Double.isNaN(point.getLat()) || Double.isInfinite(point.getLat()) ||
                        Double.isNaN(point.getLng()) || Double.isInfinite(point.getLng()) ||
                        (point.getLat() == 0.0 && point.getLng() == 0.0) ||
                        point.getLat() < -90.0 || point.getLat() > 90.0 ||
                        point.getLng() < -180.0 || point.getLng() > 180.0) {
                        logger.error("    ❌ Invalid WGS-84 coordinates: lat={}, lng={}. Skipping point! (Check GPS client Protobuf encoding: lat/lng must be 64-bit double)", 
                                point.getLat(), point.getLng());
                        continue;
                    }

                    // Build GPS update request
                    com.nexxserve.cavgomqt.dto.naviga.NavigaGpsUpdateRequest gpsUpdate = 
                        new com.nexxserve.cavgomqt.dto.naviga.NavigaGpsUpdateRequest();
                    gpsUpdate.setLatitude(point.getLat());
                    gpsUpdate.setLongitude(point.getLng());
                    gpsUpdate.setSpeed(SpeedUnits.sanitizeMs(point.getSpeed()));
                    
                    if (bearing != null) {
                        gpsUpdate.setHeading(bearing);
                    }
                    if (accuracy != null) {
                        gpsUpdate.setAccuracy(accuracy);
                    }
                    
                    // Convert Unix timestamp to ISO 8601 format
                    gpsUpdate.setTimestamp(
                        java.time.format.DateTimeFormatter.ISO_INSTANT.format(instant)
                    );
                    
                    gpsUpdates.add(gpsUpdate);

                    if (point.getTimestamp() > latestValidTimestamp) {
                        latestValidTimestamp = point.getTimestamp();
                        latestValidPoint = point;
                    }
                }

                // One shared freshness decision for the whole batch. Empty
                // batches (heartbeats) never reach this point, so they cannot
                // advance or regress the per-vehicle watermark.
                if (latestValidPoint != null) {
                    long acceptedTimestamp = latestValidPoint.getTimestamp() > 0
                            ? latestValidPoint.getTimestamp()
                            : System.currentTimeMillis();
                    if (locationFreshnessService.accept(batch.getVehicleId(), acceptedTimestamp)) {
                        // Publish the newest fix to the canonical/location fanout.
                        // This keeps car current-location, car_locations history and
                        // admin speed fresh even when there is no active Naviga trip.
                        String parentEventId =
                                publishVehicleLocationUpdate(batch.getVehicleId(), latestValidPoint, acceptedTimestamp);

                        // Send all GPS updates in a single batch to Naviga API
                        if (!gpsUpdates.isEmpty()) {
                            try {
                                // Step 1: Publish location batch to RabbitMQ fanout before sending to Naviga
                                try {
                                    java.util.List<NavigaLocationUpdateEvent.NavigaLocationDto> locationDtos =
                                        new java.util.ArrayList<>();
                                    for (com.nexxserve.cavgomqt.dto.naviga.NavigaGpsUpdateRequest gpsUpdate : gpsUpdates) {
                                        locationDtos.add(new NavigaLocationUpdateEvent.NavigaLocationDto(
                                            batch.getVehicleId(),
                                            gpsUpdate.getLatitude(),
                                            gpsUpdate.getLongitude(),
                                            gpsUpdate.getSpeed(),
                                            gpsUpdate.getHeading(),
                                            gpsUpdate.getAccuracy(),
                                            gpsUpdate.getTimestamp()
                                        ));
                                    }

                                    // Consumers use the last batch element as the newest sample.
                                    // Publish oldest-first (stable sort) so an out-of-order
                                    // replay cannot make them overwrite a fresher location.
                                    locationDtos.sort((a, b) -> Long.compare(
                                            timestampMillis(a.getTimestamp()),
                                            timestampMillis(b.getTimestamp())));

                                    NavigaLocationUpdateEvent locationEvent = new NavigaLocationUpdateEvent(
                                        batch.getVehicleId(),
                                        locationDtos,
                                        "location-batch"
                                    );

                                    if (rabbitMQNavigaLocationUpdatePublisher.isConnectionAvailable()) {
                                        rabbitMQNavigaLocationUpdatePublisher.publishLocationUpdateEvent(
                                                locationEvent, parentEventId);
                                    } else {
                                        logger.debug("⚠️ RabbitMQ unavailable; skipping location fanout publish (will continue with Naviga)");
                                    }
                                } catch (Exception rabbitError) {
                                    logger.warn("⚠️ Failed to publish to location fanout (continuing with Naviga): {}",
                                            rabbitError.getMessage());
                                }

                                // Step 2: Send GPS batch to Naviga only when the car has a
                                // registered active trip. Current-location stores were already
                                // updated above, so online/idle location tracking is unaffected.
                                navigaService.updateGpsBatch(batch.getVehicleId(), gpsUpdates);
                            } catch (Exception e) {
                                logger.warn("⚠️ Failed to send GPS batch to Naviga API: {}", e.getMessage());
                            }
                        }
                    } else {
                        logger.info("⏭️ Skipping location publish and Naviga fanout for vehicle={}: stale batch",
                                batch.getVehicleId());
                    }
                }
            }

            // TODO: Forward to RabbitMQ as needed (if required for other services)

        } catch (InvalidProtocolBufferException e) {
            logger.error("❌ FAILED to decode Protobuf LocationBatch:");
            logger.error("  - Topic: {}", topic);
            logger.error("  - Payload size: {} bytes", payload.length);
            logger.error("  - Error: {}", e.getMessage());
            e.printStackTrace();
        } catch (Exception e) {
            logger.error("❌ Unexpected error processing location batch:");
            logger.error("  - Topic: {}", topic);
            logger.error("  - Error: {}", e.getMessage());
            e.printStackTrace();
        }

        logger.info("✅ Finished processing location batch");
        logger.info("═══════════════════════════════════════════════════════════════");
    }

    /** ISO-8601 timestamp to epoch millis; unparseable values sort first. */
    private static long timestampMillis(String timestamp) {
        if (timestamp == null) {
            return Long.MIN_VALUE;
        }
        try {
            return java.time.Instant.parse(timestamp).toEpochMilli();
        } catch (java.time.format.DateTimeParseException e) {
            return Long.MIN_VALUE;
        }
    }

    /**
     * Fan out the newest decoded fix to the vehicle-location exchange.
     *
     * MQTT GPS speed is metres/second; the vehicle-location contract used by
     * cavgomain/adminaggregate is km/h, so conversion happens here exactly once.
     */
    private String publishVehicleLocationUpdate(String carId, LocationPoint point, long acceptedTimestamp) {
        if (carId == null || carId.trim().isEmpty() || point == null) {
            return null;
        }

        // Freshness was already decided by LocationFreshnessService; this method
        // only converts and publishes the accepted fix.
        long timestamp = acceptedTimestamp;

        double speedMs = SpeedUnits.sanitizeMs(point.getSpeed());
        double speedKmh = speedMs * 3.6d;

        Double bearing = null;
        if (point.hasBearing() && Double.isFinite(point.getBearing())) {
            bearing = (double) point.getBearing();
        }
        Double accuracy = null;
        if (point.hasAccuracy() && Double.isFinite(point.getAccuracy())) {
            accuracy = (double) point.getAccuracy();
        }

        String parentEventId = null;
        try {
            parentEventId = vehicleLocationPublisherService.publishLocationUpdate(
                    carId,
                    "ONLINE",
                    timestamp,
                    point.getLat(),
                    point.getLng(),
                    speedKmh,
                    accuracy,
                    bearing
            );
            logger.info("📤 Enqueued vehicle location fanout: carId={} speed={} km/h eventId={}",
                    carId, speedKmh, parentEventId);
        } catch (Exception e) {
            logger.warn("⚠️ Failed to enqueue vehicle location fanout for carId={}: {}",
                    carId, e.getMessage());
        }

        try {
            vehicleRegistryService.updateVehicleStatus(Long.valueOf(carId), true, timestamp);
        } catch (NumberFormatException e) {
            logger.debug("Vehicle id is not numeric; skipping registry status update: {}", carId);
        }
        return parentEventId;
    }
}
