package com.gocavgo.delivary.dto.credential.input;

import com.gocavgo.delivary.enums.credential.CredentialVoidAction;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

public record VoidPackageCredentialInput(
        @NotNull UUID stockId,
        @NotNull CredentialVoidAction action,
        @NotBlank @Size(max = 500) String reason,
        @NotBlank @Size(max = 128) String idempotencyKey
) {
}
