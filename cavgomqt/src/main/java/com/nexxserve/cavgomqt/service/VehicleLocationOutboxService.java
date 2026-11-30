package com.nexxserve.cavgomqt.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexxserve.cavgomqt.config.RabbitMQConfig;
import com.nexxserve.cavgomqt.dto.VehicleLocationUpdateMessage;
import com.nexxserve.cavgomqt.dto.canonical.CanonicalEvent;
import com.nexxserve.cavgomqt.dto.naviga.NavigaLocationUpdateEvent;
import com.nexxserve.cavgomqt.entity.OutboxEventEntity;
import com.nexxserve.cavgomqt.repository.OutboxEventRepository;
import com.nexxserve.cavgomqt.util.CanonicalEventValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

/** Captures each location fact once and durably fans it out through the outbox. */
@Service
public class VehicleLocationOutboxService {

    private static final Logger logger = LoggerFactory.getLogger(VehicleLocationOutboxService.class);

    private final OutboxEventRepository repository;
    private final ObjectMapper objectMapper;

    public VehicleLocationOutboxService(OutboxEventRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    /**
     * One logical observation: canonical event and legacy vehicle fanout share
     * the same parent event id. Stale/invalid samples enqueue nothing.
     */
    @Transactional
    public String enqueueLocationObservation(VehicleLocationUpdateMessage message) {
        if (message == null || isBlank(message.getCarId())
                || message.getCurrentLatitude() == null || message.getCurrentLongitude() == null) {
            return null;
        }

        long occurredAt = message.getTimestamp() != null && message.getTimestamp() > 0
                ? message.getTimestamp()
                : System.currentTimeMillis();
        CanonicalEvent<?> event = CanonicalEventPublisherService.buildVehicleLocationObserved(
                message.getCarId(), occurredAt,
                message.getCurrentLatitude(), message.getCurrentLongitude(),
                message.getCurrentSpeed(), message.getAccuracy(), message.getBearing());

        Optional<String> invalid = CanonicalEventValidator.validate(
                event, CanonicalEventPublisherService.VEHICLE_LOCATION_OBSERVED);
        if (invalid.isPresent()) {
            logger.error("❌ Dropping invalid canonical location event: eventId={} carId={} reason={}",
                    event.getEventId(), message.getCarId(), invalid.get());
            return null;
        }

        String eventId = event.getEventId();
        String routingKey = "cavgo.location.v1.vehicle." + message.getCarId();
        enqueueCanonicalEvent(event, routingKey, eventId);
        enqueueLegacyMessage(message, eventId, eventId);
        return eventId;
    }

    /** Status-only ingress has no coordinates, so it never creates a canonical row. */
    @Transactional
    public String enqueueLegacyStatus(VehicleLocationUpdateMessage message) {
        if (message == null || isBlank(message.getCarId())) {
            return null;
        }
        String eventId = statusEventId(message);
        enqueueLegacyMessage(message, eventId, eventId);
        return eventId;
    }

    /** Enqueue a pre-built canonical envelope without publishing it here. */
    @Transactional
    public String enqueueCanonicalEvent(CanonicalEvent<?> event, String routingKey, String parentEventId) {
        if (event == null || isBlank(event.getEventId())) {
            return null;
        }
        String payload = writeJson(event);
        if (payload == null) {
            return null;
        }
        saveIfAbsent(event.getEventId(), parentEventId,
                RabbitMQConfig.CANONICAL_EVENTS_EXCHANGE, routingKey, payload);
        return event.getEventId();
    }

    /** All GPS points still reach the legacy Naviga batch fanout, newest-last. */
    @Transactional
    public String enqueueLocationBatch(String carId, NavigaLocationUpdateEvent event, String parentEventId) {
        if (isBlank(carId) || event == null) {
            return null;
        }
        String eventId = parentEventId != null && !parentEventId.isBlank()
                ? parentEventId
                : batchEventId(carId, event);
        String payload = writeJson(event);
        if (payload == null) {
            return null;
        }
        saveIfAbsent(eventId, eventId,
                RabbitMQConfig.CAVGOMQT_LOCATION_UPDATES_EXCHANGE, "", payload);
        return eventId;
    }

    private void enqueueLegacyMessage(VehicleLocationUpdateMessage message,
            String eventId, String parentEventId) {
        if (message == null || isBlank(eventId)) {
            return;
        }
        String payload = writeJson(message);
        if (payload != null) {
            saveIfAbsent(eventId, parentEventId,
                    RabbitMQConfig.VEHICLE_LOCATION_UPDATES_EXCHANGE, "", payload);
        }
    }

    private void saveIfAbsent(String eventId, String parentEventId,
            String exchange, String routingKey, String payload) {
        String key = routingKey == null ? "" : routingKey;
        Optional<OutboxEventEntity> existing = repository
                .findByEventIdAndDestinationExchangeAndRoutingKey(eventId, exchange, key);
        if (existing.isPresent()) {
            logger.debug("Outbox row already exists: eventId={} exchange={} routingKey={}",
                    eventId, exchange, key);
            return;
        }
        repository.save(OutboxEventEntity.pending(eventId, parentEventId, exchange, key, payload));
    }

    private String writeJson(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            logger.error("❌ Failed to serialize outbox payload: {}", e.getMessage());
            return null;
        }
    }

    private static String statusEventId(VehicleLocationUpdateMessage message) {
        String key = String.join("|",
                message.getCarId(),
                Long.toString(message.getTimestamp() != null ? message.getTimestamp() : 0L),
                String.valueOf(message.getStatus()),
                "status-only");
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String batchEventId(String carId, NavigaLocationUpdateEvent event) {
        String key = String.join("|",
                carId,
                String.valueOf(event.getTimestamp()),
                Integer.toString(event.getLocations() == null ? 0 : event.getLocations().size()),
                "location-batch");
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
