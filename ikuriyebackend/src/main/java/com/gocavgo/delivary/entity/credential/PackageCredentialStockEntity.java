package com.gocavgo.delivary.entity.credential;

import com.gocavgo.delivary.enums.credential.CredentialStockStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * One physical sticker. The NexID CRD1 token and quick code are stored only in
 * encrypted form; the SHA-256 hashes are the lookup keys.
 */
@Entity
@Table(name = "package_credential_stock")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PackageCredentialStockEntity {

    @Id
    private UUID id;

    /** Public sticker / NexID quick code printed on the sticker. Not a secret. */
    @Column(name = "public_code", nullable = false, length = 32)
    private String publicCode;

    @Column(name = "public_code_hash", nullable = false, length = 64)
    private String publicCodeHash;

    /** SHA-256 of the full NexID CRD1 token — never the token itself. */
    @Column(name = "credential_hash", nullable = false, length = 64)
    private String credentialHash;

    @Column(name = "nexid_credential_id_hash", length = 64)
    private String nexidCredentialIdHash;

    /** Opaque tenant-scoped NexID ref; protected, but not a bearer credential. */
    @Column(name = "nexid_ref", length = 64)
    private String nexidRef;

    @Column(name = "encrypted_token", columnDefinition = "TEXT")
    private String encryptedToken;

    @Column(name = "encrypted_quick_code", columnDefinition = "TEXT")
    private String encryptedQuickCode;

    @Column(name = "quick_code_hash", length = 64)
    private String quickCodeHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    @Builder.Default
    private CredentialStockStatus status = CredentialStockStatus.AVAILABLE;

    @Column(name = "package_id")
    private UUID packageId;

    @Column(name = "bound_by")
    private Long boundBy;

    @Column(name = "bound_at")
    private Instant boundAt;

    @Column(name = "consumed_at")
    private Instant consumedAt;

    @Column(name = "void_reason", columnDefinition = "TEXT")
    private String voidReason;

    @Column(name = "batch_id", length = 128)
    private String batchId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    public void prePersist() {
        Instant now = Instant.now();
        if (createdAt == null) createdAt = now;
        if (updatedAt == null) updatedAt = now;
    }

    @PreUpdate
    public void preUpdate() {
        updatedAt = Instant.now();
    }
}
