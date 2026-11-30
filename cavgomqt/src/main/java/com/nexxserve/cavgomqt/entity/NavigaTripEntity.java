package com.nexxserve.cavgomqt.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;

import java.time.LocalDateTime;

/**
 * Entity to track active trips in Naviga navigation service.
 * Used to check if a car has an active trip before sending GPS updates.
 */
@Entity
@Table(name = "naviga_trips", indexes = {
    @Index(name = "idx_car_id", columnList = "car_id"),
    @Index(name = "idx_trip_id", columnList = "trip_id"),
    @Index(name = "idx_naviga_lease_expires_at", columnList = "lease_expires_at")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class NavigaTripEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "trip_id", nullable = false)
    private Long tripId;

    @Column(name = "car_id", nullable = false)
    private String carId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    /** Last GPS call accepted by Naviga; null only for rows created before leases existed. */
    @Column(name = "last_seen_at")
    private LocalDateTime lastSeenAt;

    /** Registration is reusable until this instant; stale rows are cleaned up lazily/periodically. */
    @Column(name = "lease_expires_at")
    private LocalDateTime leaseExpiresAt;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        if (updatedAt == null) {
            updatedAt = LocalDateTime.now();
        }
        if (lastSeenAt == null) {
            lastSeenAt = LocalDateTime.now();
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    @Override
    public String toString() {
        return "NavigaTripEntity{" +
                "id=" + id +
                ", tripId=" + tripId +
                ", carId='" + carId + '\'' +
                ", createdAt=" + createdAt +
                ", updatedAt=" + updatedAt +
                ", lastSeenAt=" + lastSeenAt +
                ", leaseExpiresAt=" + leaseExpiresAt +
                '}';
    }
}
