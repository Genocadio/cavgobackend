package com.gocavgo.delivary.dto.delivery.input;

import com.gocavgo.delivary.enums.credential.CredentialScanSource;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Optional physical credential presented at first acceptance.
 *
 * <p>When a transfer contains more than one package, {@code packageId} must name
 * the package being handed over. For single-package transfers it may be omitted.
 */
public record AcceptTransferCredentialInput(
        @NotNull UUID packageId,
        @NotBlank @Size(max = 4096) String credential,
        @NotNull CredentialScanSource source,
        @Size(max = 128) String deviceId,
        @DecimalMin("-90.0") @DecimalMax("90.0") Double latitude,
        @DecimalMin("-180.0") @DecimalMax("180.0") Double longitude,
        @NotBlank @Size(max = 128) String idempotencyKey
) {
}
