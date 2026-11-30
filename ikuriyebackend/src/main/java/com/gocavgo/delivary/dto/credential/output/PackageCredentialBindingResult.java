package com.gocavgo.delivary.dto.credential.output;

import com.gocavgo.delivary.enums.credential.CredentialStockStatus;

import java.time.Instant;
import java.util.UUID;

/** Safe projection returned after a bind or void — never contains a CRD1 token. */
public record PackageCredentialBindingResult(
        UUID stockId,
        UUID packageId,
        String publicCode,
        CredentialStockStatus status,
        boolean consumptionPending,
        Instant boundAt
) {
}
