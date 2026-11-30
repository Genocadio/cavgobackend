package com.gocavgo.delivary.dto.nexid;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;

/**
 * Fixed-shape verification response. Denials contain only reason NOT_ACCEPTED;
 * no internal failure detail is exposed by NexID or logged here.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record NexIdVerifyResponse(
        boolean accepted,
        boolean activatable,
        String lifecycleStatus,
        Instant checkedAt,
        String mode,
        String assurance,
        String ref,
        String receipt,
        Instant receiptExpiresAt,
        String reason
) {
}
