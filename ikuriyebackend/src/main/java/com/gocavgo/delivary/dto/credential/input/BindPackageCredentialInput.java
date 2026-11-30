package com.gocavgo.delivary.dto.credential.input;

import com.gocavgo.delivary.enums.credential.CredentialScanSource;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Binds a physical credential to a package at first acceptance.
 *
 * <p>{@code credential} is either the full signed CRD1 QR payload or the
 * Cavgo-owned six-character public code. The NexID quick code is never accepted
 * here; it remains provisioning-only.
 */
public record BindPackageCredentialInput(
        @NotNull UUID packageId,
        @NotBlank @Size(max = 4096) String credential,
        @NotNull CredentialScanSource source,
        @Size(max = 128) String deviceId,
        @DecimalMin("-90.0") @DecimalMax("90.0") Double latitude,
        @DecimalMin("-180.0") @DecimalMax("180.0") Double longitude,
        @NotBlank @Size(max = 128) String idempotencyKey
) {
}
