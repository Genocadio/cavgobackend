package com.nexxserve.cavgomain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Durable consumer-side idempotency ledger. Hibernate's ddl-auto=update creates
 * the table with a composite primary key on (consumer_name, event_id), which is
 * the unique constraint used by the atomic claim insert.
 */
@Entity
@Table(name = "processed_events")
@IdClass(ProcessedEventId.class)
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProcessedEvent {

    @Id
    @Column(name = "consumer_name", nullable = false)
    private String consumerName;

    @Id
    @Column(name = "event_id", nullable = false)
    private String eventId;

    @Column(name = "processed_at", nullable = false)
    private LocalDateTime processedAt;
}
