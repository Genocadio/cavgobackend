package com.gocavgo.delivary.dto.credential.output;

import com.gocavgo.delivary.enums.credential.CredentialStockStatus;

import java.time.Instant;
import java.util.UUID;

public record PackageCredentialView(
        UUID stockId,
        UUID packageId,
        String publicCode,
        CredentialStockStatus status,
        Instant boundAt,
        Instant consumedAt
) {
}
