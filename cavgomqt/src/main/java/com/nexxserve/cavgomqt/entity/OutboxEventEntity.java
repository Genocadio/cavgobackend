package com.nexxserve.cavgomqt.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Durable integration row. payloadJson is the fully rendered message captured
 * at ingress time; the relay never recomputes event ids or timestamps.
 */
@Entity
@Table(name = "outbox_events", uniqueConstraints = {
        @UniqueConstraint(name = "uk_outbox_idempotency",
                columnNames = {"event_id", "destination_exchange", "routing_key"})
}, indexes = {
        @Index(name = "idx_outbox_claimable", columnList = "status,next_attempt_at,id"),
        @Index(name = "idx_outbox_event_id", columnList = "event_id")
})
@Getter
@Setter
@NoArgsConstructor
public class OutboxEventEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false)
    private String eventId;

    @Column(name = "parent_event_id")
    private String parentEventId;

    @Column(name = "destination_exchange", nullable = false)
    private String destinationExchange;

    @Column(name = "routing_key", nullable = false)
    private String routingKey;

    @Column(name = "payload_json", nullable = false, length = 1_000_000)
    private String payloadJson;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private OutboxStatus status;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "next_attempt_at", nullable = false)
    private LocalDateTime nextAttemptAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "sent_at")
    private LocalDateTime sentAt;

    @Column(name = "last_error", length = 2000)
    private String lastError;

    /** Optimistic lock used by the relay claim. */
    @Version
    @Column(name = "version")
    private Long version;

    public static OutboxEventEntity pending(String eventId, String parentEventId,
            String destinationExchange, String routingKey, String payloadJson) {
        OutboxEventEntity row = new OutboxEventEntity();
        row.eventId = eventId;
        row.parentEventId = parentEventId;
        row.destinationExchange = destinationExchange;
        row.routingKey = routingKey == null ? "" : routingKey;
        row.payloadJson = payloadJson;
        row.status = OutboxStatus.PENDING;
        row.attempts = 0;
        LocalDateTime now = LocalDateTime.now();
        row.createdAt = now;
        row.nextAttemptAt = now;
        return row;
    }

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        if (nextAttemptAt == null) {
            nextAttemptAt = createdAt;
        }
        if (status == null) {
            status = OutboxStatus.PENDING;
        }
    }
}
