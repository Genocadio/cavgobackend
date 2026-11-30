package com.gocavgo.delivary.service.credential;

import com.gocavgo.delivary.dto.credential.output.PackageCredentialView;
import com.gocavgo.delivary.entity.credential.PackageCredentialStockEntity;
import com.gocavgo.delivary.enums.credential.CredentialStockStatus;
import com.gocavgo.delivary.exception.BusinessValidationException;
import com.gocavgo.delivary.repository.credential.PackageCredentialStockJpaRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Internal import path for the controlled printing job. It is intentionally not
 * a GraphQL mutation: plaintext credentials must never traverse the public API.
 */
@Service
@RequiredArgsConstructor
public class PackageCredentialProvisioningService {

    private final PackageCredentialStockJpaRepository stockRepo;
    private final CredentialCryptoService crypto;

    public record ImportRow(
            String credentialToken,
            String publicCode,
            String quickCode,
            String nexidCredentialId,
            String nexidRef,
            String batchId
    ) {
    }

    @Transactional
    public List<PackageCredentialView> importCredentials(List<ImportRow> rows) {
        List<PackageCredentialView> result = new ArrayList<>(rows.size());
        for (ImportRow row : rows) {
            result.add(importCredential(row));
        }
        return result;
    }

    @Transactional
    public PackageCredentialView importCredential(ImportRow row) {
        if (!crypto.isEncryptionConfigured()) {
            throw new IllegalStateException("Provisioning encryption key is not configured");
        }
        if (row.credentialToken() == null || row.credentialToken().isBlank()) {
            throw new BusinessValidationException("Credential token is required");
        }

        String token = row.credentialToken().trim();
        String credentialHash = crypto.sha256Hex(token);
        var existing = stockRepo.findByCredentialHash(credentialHash);
        if (existing.isPresent()) {
            return toView(existing.get());
        }

        String publicCode = normalizeOrGeneratePublicCode(row.publicCode());
        String publicHash = crypto.sha256Hex(publicCode);
        if (stockRepo.findByPublicCodeHash(publicHash).isPresent()) {
            throw new BusinessValidationException("Public credential code is already in use");
        }

        String quickCode = row.quickCode() == null || row.quickCode().isBlank()
                ? null : crypto.normalizePublicCode(row.quickCode());
        String credentialIdHash = row.nexidCredentialId() == null || row.nexidCredentialId().isBlank()
                ? null : crypto.sha256Hex(row.nexidCredentialId().trim());
        if (credentialIdHash != null && stockRepo.findByNexidCredentialIdHash(credentialIdHash).isPresent()) {
            throw new BusinessValidationException("NexID credential id is already in stock");
        }

        var entity = PackageCredentialStockEntity.builder()
                .id(UUID.randomUUID())
                .publicCode(publicCode)
                .publicCodeHash(publicHash)
                .credentialHash(credentialHash)
                .nexidCredentialIdHash(credentialIdHash)
                .nexidRef(row.nexidRef() == null || row.nexidRef().isBlank() ? null : row.nexidRef().trim())
                .encryptedToken(crypto.encrypt(token))
                .encryptedQuickCode(quickCode == null ? null : crypto.encrypt(quickCode))
                .quickCodeHash(quickCode == null ? null : crypto.sha256Hex(quickCode))
                .status(CredentialStockStatus.AVAILABLE)
                .batchId(row.batchId())
                .createdAt(java.time.Instant.now())
                .updatedAt(java.time.Instant.now())
                .build();

        try {
            return toView(stockRepo.saveAndFlush(entity));
        } catch (DataIntegrityViolationException e) {
            throw new BusinessValidationException("Credential stock conflicts with an existing sticker");
        }
    }

    private String normalizeOrGeneratePublicCode(String supplied) {
        if (supplied == null || supplied.isBlank()) {
            for (int attempt = 0; attempt < 20; attempt++) {
                String generated = crypto.generatePublicCode();
                if (stockRepo.findByPublicCodeHash(crypto.sha256Hex(generated)).isEmpty()) {
                    return generated;
                }
            }
            throw new BusinessValidationException("Could not allocate a unique credential code");
        }
        String normalized = crypto.normalizePublicCode(supplied).toUpperCase(Locale.ROOT);
        if (!normalized.matches("[0-9A-HJKMNP-TV-Z]{6}")) {
            throw new BusinessValidationException("Public credential code must be six Crockford Base32 characters");
        }
        return normalized;
    }

    private static PackageCredentialView toView(PackageCredentialStockEntity entity) {
        return new PackageCredentialView(
                entity.getId(),
                entity.getPackageId(),
                entity.getPublicCode(),
                entity.getStatus(),
                entity.getBoundAt(),
                entity.getConsumedAt()
        );
    }
}
