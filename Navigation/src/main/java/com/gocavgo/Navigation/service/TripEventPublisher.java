package com.gocavgo.Navigation.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gocavgo.Navigation.config.RabbitConfig;
import com.gocavgo.Navigation.model.OutboxEvent;
import com.gocavgo.Navigation.model.dto.TripDto;
import com.gocavgo.Navigation.model.dto.TripResponse;
import com.gocavgo.Navigation.model.enums.OutboxStatus;
import com.gocavgo.Navigation.store.OutboxEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Component
@RequiredArgsConstructor
@Slf4j
public class TripEventPublisher {
    private static final String EVENT_TYPE = "navigation.trip.completed.v1";
    private static final String SCHEMA_VERSION = "1.0";
    private static final String SOURCE_SERVICE = "navigation";

    // Mirrors contracts/schemas/event-envelope.v1.schema.json and the
    // navigation.trip.completed.v1 data schema. Kept local so no Java service
    // needs a JSON Schema dependency at runtime.
    private static final Set<String> ENVELOPE_FIELDS = Set.of(
            "event_id", "event_type", "schema_version", "occurred_at",
            "recorded_at", "source_service", "data");
    private static final Set<String> DATA_FIELDS = Set.of(
            "trip_id", "car_id", "status", "completed_at");
    private static final Pattern EVENT_TYPE_PATTERN = Pattern.compile("^[a-z][a-z0-9_.]*\\.v[0-9]+$");
    private static final Pattern SCHEMA_VERSION_PATTERN = Pattern.compile("^[0-9]+\\.[0-9]+$");

    private final RabbitTemplate rabbitTemplate;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    /**
     * Legacy fanout for read models still migrating off cavgomqt. The canonical
     * event is recorded in the outbox by {@link #recordTripCompleted(TripResponse)}.
     */
    public void publishTripUpdate(TripResponse response) {
        TripDto trip = response == null ? null : response.getTrip();
        Long tripId = trip == null ? null : trip.getId();

        try {
            rabbitTemplate.convertAndSend(RabbitConfig.TRIP_UPDATE_EXCHANGE, "", response);
            log.info("Published trip update to exchange {} for tripId: {} with status: {}",
                    RabbitConfig.TRIP_UPDATE_EXCHANGE,
                    tripId,
                    trip == null ? null : trip.getStatus());
        } catch (Exception ex) {
            log.error("Failed to publish trip update to exchange {} for tripId: {}", RabbitConfig.TRIP_UPDATE_EXCHANGE,
                    tripId, ex);
        }
    }

    /**
     * Records the canonical completion fact in the same caller transaction as the
     * trip status change. The relay publishes the stored payload after commit.
     */
    public void recordTripCompleted(TripResponse response) {
        TripDto trip = response == null ? null : response.getTrip();
        Long tripId = trip == null ? null : trip.getId();
        if (tripId == null) {
            log.warn("Skipping canonical navigation completion without trip id");
            return;
        }

        Map<String, Object> envelope;
        try {
            envelope = buildCanonicalCompletion(trip);
        } catch (IllegalArgumentException ex) {
            log.error("Invalid canonical navigation completion for tripId: {}", tripId, ex);
            return;
        }

        String eventId = (String) envelope.get("event_id");
        if (outboxEventRepository.findByEventId(eventId).isPresent()) {
            log.debug("Canonical navigation completion {} for tripId {} is already outboxed", eventId, tripId);
            return;
        }

        String payload;
        try {
            payload = objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize canonical navigation completion for tripId: " + tripId,
                    ex);
        }

        Instant now = Instant.now();
        OutboxEvent event = OutboxEvent.builder()
                .eventId(eventId)
                .eventType(EVENT_TYPE)
                .exchange(RabbitConfig.CANONICAL_EVENTS_EXCHANGE)
                .routingKey(RabbitConfig.CANONICAL_NAVIGATION_COMPLETED_ROUTING_KEY)
                .payload(payload)
                .status(OutboxStatus.PENDING)
                .attempts(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build();
        // Deliberately not caught: a failed insert must roll back the caller's status change.
        outboxEventRepository.save(event);
        log.info("Recorded {} for tripId {}", EVENT_TYPE, tripId);
    }

    private Map<String, Object> buildCanonicalCompletion(TripDto trip) {
        // occurred_at is the domain fact time; recorded_at is the time we recorded it.
        Instant occurredAt = trip.getCompletedAt() != null ? trip.getCompletedAt() : Instant.now();
        String occurred = occurredAt.toString();
        String tripId = String.valueOf(trip.getId());
        String status = trip.getStatus() == null ? "COMPLETED" : trip.getStatus().name();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("trip_id", tripId);
        data.put("car_id", trip.getCarId());
        data.put("status", status);
        data.put("completed_at", occurred);

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("event_id", deterministicEventId(tripId, occurred, status));
        envelope.put("event_type", EVENT_TYPE);
        envelope.put("schema_version", SCHEMA_VERSION);
        envelope.put("occurred_at", occurred);
        envelope.put("recorded_at", Instant.now().toString());
        envelope.put("source_service", SOURCE_SERVICE);
        envelope.put("data", data);

        validateCanonicalEnvelope(envelope);
        return envelope;
    }

    /**
     * Stable dedupe key derived only from the domain fact: trip, completion
     * time and status. Republishing the same fact produces the same id even if
     * recorded_at differs.
     */
    private String deterministicEventId(String tripId, String occurredAt, String status) {
        String domainFact = EVENT_TYPE + "|" + tripId + "|" + occurredAt + "|" + status;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(domainFact.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                result.append(String.format("%02x", value));
            }
            return result.toString();
        } catch (Exception ex) {
            // SHA-256 is required by the JDK; keep the fallback deterministic too.
            return EVENT_TYPE + ":" + tripId + ":" + occurredAt + ":" + status;
        }
    }

    /** Focused runtime check for the canonical envelope contract (no external dependency). */
    private void validateCanonicalEnvelope(Map<String, Object> envelope) {
        if (envelope == null) {
            throw new IllegalArgumentException("Invalid canonical envelope: envelope is null");
        }
        List<String> errors = new ArrayList<>();

        for (String field : ENVELOPE_FIELDS) {
            if (envelope.get(field) == null) {
                errors.add("missing " + field);
            }
        }
        for (String field : envelope.keySet()) {
            if (!ENVELOPE_FIELDS.contains(field)) {
                errors.add("unexpected envelope field " + field);
            }
        }

        requireNonBlankString(errors, "event_id", envelope.get("event_id"));
        requireNonBlankString(errors, "event_type", envelope.get("event_type"));
        requireMatches(errors, "event_type", envelope.get("event_type"), EVENT_TYPE_PATTERN);
        if (envelope.get("event_type") != null && !EVENT_TYPE.equals(envelope.get("event_type"))) {
            errors.add("event_type must be " + EVENT_TYPE);
        }
        requireNonBlankString(errors, "schema_version", envelope.get("schema_version"));
        requireMatches(errors, "schema_version", envelope.get("schema_version"), SCHEMA_VERSION_PATTERN);
        requireDateTime(errors, "occurred_at", envelope.get("occurred_at"));
        requireDateTime(errors, "recorded_at", envelope.get("recorded_at"));
        requireNonBlankString(errors, "source_service", envelope.get("source_service"));
        if (envelope.get("correlation_id") != null && !(envelope.get("correlation_id") instanceof String)) {
            errors.add("correlation_id must be a string or null");
        }

        Object dataValue = envelope.get("data");
        if (dataValue != null && !(dataValue instanceof Map<?, ?>)) {
            errors.add("data must be an object");
        } else if (dataValue instanceof Map<?, ?> data) {
            for (Object key : data.keySet()) {
                if (!(key instanceof String) || !DATA_FIELDS.contains(key)) {
                    errors.add("unexpected data field " + key);
                }
            }
            requireNonBlankString(errors, "data.trip_id", data.get("trip_id"));
            requireNonBlankString(errors, "data.car_id", data.get("car_id"));
            requireNonBlankString(errors, "data.status", data.get("status"));
            if (data.get("completed_at") != null) {
                requireDateTime(errors, "data.completed_at", data.get("completed_at"));
            }
        }

        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Invalid canonical envelope: " + String.join("; ", errors));
        }
    }

    private static void requireNonBlankString(List<String> errors, String field, Object value) {
        if (!(value instanceof String text) || text.isBlank()) {
            errors.add(field + " must be a non-blank string");
        }
    }

    private static void requireMatches(List<String> errors, String field, Object value, Pattern pattern) {
        if (value instanceof String text && !pattern.matcher(text).matches()) {
            errors.add(field + " does not match " + pattern.pattern());
        }
    }

    private static void requireDateTime(List<String> errors, String field, Object value) {
        if (!(value instanceof String text)) {
            errors.add(field + " must be an RFC 3339 date-time");
            return;
        }
        try {
            Instant.parse(text);
        } catch (Exception ex) {
            errors.add(field + " must be an RFC 3339 date-time");
        }
    }
}
