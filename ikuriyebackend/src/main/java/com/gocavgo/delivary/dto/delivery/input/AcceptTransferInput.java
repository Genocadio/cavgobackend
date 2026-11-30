package com.gocavgo.delivary.dto.delivery.input;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record AcceptTransferInput(
        @NotNull UUID transferId,
        String transferCode,
        Long tripId,
        @Valid AcceptTransferCredentialInput credential
) {
}
