package com.nexxserve.cavgomqt.service;

import com.nexxserve.cavgomqt.dto.VehicleLocationUpdateMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Stable ingress API for vehicle location/status updates. Transport publishing
 * now happens in the outbox relay; this service only durably enqueues the fact.
 */
@Service
public class RabbitMQVehicleLocationPublisherService {

    private static final Logger logger = LoggerFactory.getLogger(RabbitMQVehicleLocationPublisherService.class);

    @Autowired
    private VehicleLocationOutboxService vehicleLocationOutboxService;

    /**
     * Enqueue a vehicle location/status update once. Callers keep their existing
     * void-style usage; the returned parent event id is used by batch ingress.
     */
    public String publish(VehicleLocationUpdateMessage message) {
        if (message == null) {
            return null;
        }

        boolean hasLocation = message.getCurrentLatitude() != null && message.getCurrentLongitude() != null;
        logger.info("📤 Enqueuing vehicle {} to outbox: carId={} status={} timestamp={}",
                hasLocation ? "location" : "status", message.getCarId(),
                message.getStatus(), message.getTimestamp());

        try {
            if (hasLocation) {
                return vehicleLocationOutboxService.enqueueLocationObservation(message);
            }
            return vehicleLocationOutboxService.enqueueLegacyStatus(message);
        } catch (Exception e) {
            logger.warn("⚠️ Failed to enqueue vehicle location update: carId={} error={}",
                    message.getCarId(), e.getMessage());
            return null;
        }
    }

    /** Create and enqueue a vehicle status message. */
    public String publishStatus(String carId, String status, Long timestamp) {
        VehicleLocationUpdateMessage message = new VehicleLocationUpdateMessage();
        message.setCarId(carId);
        message.setStatus(status);
        message.setTimestamp(timestamp);
        return publish(message);
    }

    /** Create and enqueue a full vehicle location update. */
    public String publishLocationUpdate(String carId, String status, Long timestamp,
                                       Double latitude, Double longitude,
                                       Double speed, Double accuracy, Double bearing) {
        VehicleLocationUpdateMessage message = new VehicleLocationUpdateMessage();
        message.setCarId(carId);
        message.setStatus(status);
        message.setTimestamp(timestamp);
        message.setCurrentLatitude(latitude);
        message.setCurrentLongitude(longitude);
        message.setCurrentSpeed(speed);
        message.setAccuracy(accuracy);
        message.setBearing(bearing);
        return publish(message);
    }
}
