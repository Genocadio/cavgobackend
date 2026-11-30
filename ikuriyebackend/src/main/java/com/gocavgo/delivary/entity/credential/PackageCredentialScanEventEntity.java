package com.gocavgo.delivary.entity.credential;

import com.gocavgo.delivary.enums.credential.CredentialScanSource;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/** Privacy-safe scan record used for rate limiting and clone detection. */
@Entity
@Table(name = "package_credential_scan_event")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PackageCredentialScanEventEntity {

    @Id
    private UUID id;

    @Column(name = "stock_id", nullable = false)
    private UUID stockId;

    @Column(name = "actor_id", nullable = false)
    private Long actorId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private CredentialScanSource source;

    @Column(name = "device_hash", length = 64)
    private String deviceHash;

    @Column(name = "ip_hash", length = 64)
    private String ipHash;

    /** Coarse location only — two decimal places, never exact coordinates. */
    @Column(name = "latitude")
    private Double latitude;

    @Column(name = "longitude")
    private Double longitude;

    @Column(name = "clone_flag", nullable = false)
    @Builder.Default
    private boolean cloneFlag = false;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @PrePersist
    public void prePersist() {
        if (createdAt == null) createdAt = Instant.now();
    }
}
