package com.nexxserve.cavgomqt.service;

import com.nexxserve.cavgomqt.dto.naviga.NavigaLocationUpdateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Enqueues Naviga location batch events to the outbox. Publishing to
 * cavgomqt.location.updates happens asynchronously in the relay.
 */
@Service
public class RabbitMQNavigaLocationUpdatePublisher {

    private static final Logger logger = LoggerFactory.getLogger(RabbitMQNavigaLocationUpdatePublisher.class);

    @Autowired
    private VehicleLocationOutboxService vehicleLocationOutboxService;

    /** Backwards-compatible call site for ingestion without a parent event id. */
    public String publishLocationUpdateEvent(NavigaLocationUpdateEvent event) {
        return publishLocationUpdateEvent(event, null);
    }

    /** Enqueue the same parent id used by the canonical/newest-point rows. */
    public String publishLocationUpdateEvent(NavigaLocationUpdateEvent event, String parentEventId) {
        if (event == null) {
            logger.warn("⚠️ Cannot enqueue null location update event");
            return null;
        }
        try {
            String eventId = vehicleLocationOutboxService.enqueueLocationBatch(
                    event.getCarId(), event, parentEventId);
            logger.info("📤 Enqueued location batch: carId={} locations={} eventId={}",
                    event.getCarId(), event.getLocations() != null ? event.getLocations().size() : 0, eventId);
            return eventId;
        } catch (Exception e) {
            logger.warn("⚠️ Failed to enqueue location batch event (continuing with Naviga): {}", e.getMessage());
            return null;
        }
    }

    /** Kept for existing ingestion checks; the outbox service is the dependency now. */
    public boolean isConnectionAvailable() {
        return vehicleLocationOutboxService != null;
    }
}
