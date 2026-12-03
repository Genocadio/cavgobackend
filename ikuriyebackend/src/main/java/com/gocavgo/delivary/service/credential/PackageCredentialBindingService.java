package com.gocavgo.delivary.service.credential;

import com.gocavgo.delivary.config.CavgomainSyncClient;
import com.gocavgo.delivary.config.nexid.NexIdClient;
import com.gocavgo.delivary.dto.credential.input.BindPackageCredentialInput;
import com.gocavgo.delivary.dto.credential.input.VoidPackageCredentialInput;
import com.gocavgo.delivary.dto.credential.output.PackageCredentialBindingResult;
import com.gocavgo.delivary.dto.credential.output.PackageCredentialView;
import com.gocavgo.delivary.dto.nexid.NexIdException;
import com.gocavgo.delivary.dto.nexid.NexIdLifecycleResult;
import com.gocavgo.delivary.dto.nexid.NexIdVerifyResponse;
import com.gocavgo.delivary.entity.credential.PackageCredentialOutboxEntity;
import com.gocavgo.delivary.entity.credential.PackageCredentialScanEventEntity;
import com.gocavgo.delivary.entity.credential.PackageCredentialStockEntity;
import com.gocavgo.delivary.enums.credential.CredentialOutboxOperation;
import com.gocavgo.delivary.enums.credential.CredentialOutboxStatus;
import com.gocavgo.delivary.enums.credential.CredentialScanSource;
import com.gocavgo.delivary.enums.credential.CredentialStockStatus;
import com.gocavgo.delivary.enums.user.Role;
import com.gocavgo.delivary.exception.BusinessValidationException;
import com.gocavgo.delivary.repository.credential.PackageCredentialOutboxJpaRepository;
import com.gocavgo.delivary.repository.credential.PackageCredentialScanEventJpaRepository;
import com.gocavgo.delivary.repository.credential.PackageCredentialStockJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageJpaRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Binds a physical credential to a package exactly once.
 *
 * <p>NexID ONE_TIME credentials are activated and consumed at first acceptance.
 * After consumption all later scans are Cavgo lookups, not NexID verifications.
 */
@Service
@RequiredArgsConstructor
public class PackageCredentialBindingService {

    private static final Logger log = LoggerFactory.getLogger(PackageCredentialBindingService.class);

    private static final Duration RATE_WINDOW = Duration.ofMinutes(1);
    /** Tracks credential references that have been consumed, to prevent reuse across threads/requests. */
    private static final Map<String, Boolean> CONSUMED_CREDENTIALS = new ConcurrentHashMap<>();

    private static synchronized void markConsumedLocally(String nexIdRef) {
        CONSUMED_CREDENTIALS.put(nexIdRef, true);
    }

    private static synchronized boolean isConsumedLocally(String nexIdRef) {
        return Boolean.TRUE.equals(CONSUMED_CREDENTIALS.get(nexIdRef));
    }
    private static final Duration CLONE_WINDOW = Duration.ofMinutes(15);
    private static final long MAX_MANUAL_PER_ACTOR = 10;
    private static final long MAX_MANUAL_PER_DEVICE = 8;
    private static final long MAX_MANUAL_PER_IP = 20;

    private final PackageCredentialStockJpaRepository stockRepo;
    private final PackageCredentialScanEventJpaRepository scanRepo;
    private final PackageCredentialOutboxJpaRepository outboxRepo;
    private final PackageJpaRepository packageRepo;
    private final CavgomainSyncClient cavgomain;
    private final NexIdClient nexIdClient;
    private final CredentialCryptoService crypto;
    private final ClientAddressProvider addressProvider;

    @Transactional
    public PackageCredentialBindingResult bind(Long actorId, Role role,
                                               BindPackageCredentialInput input) {
        assertWorkerOrDriver(actorId, role);
        if (packageRepo.findById(input.packageId()).isEmpty()) {
            throw new BusinessValidationException("Package not found");
        }

        String deviceHash = input.deviceId() == null || input.deviceId().isBlank()
                ? null : crypto.sha256Hex(input.deviceId().trim());
        String ipHash = addressProvider.currentIpHash();
        if (input.source() == CredentialScanSource.MANUAL) {
            assertManualRateLimit(actorId, deviceHash, ipHash);
        }

        ParsedCredential parsed = parseCredential(input.credential());
        var stockOpt = parsed.qrToken()
                ? stockRepo.findByCredentialHashForUpdate(parsed.hash())
                : stockRepo.findByPublicCodeHashForUpdate(parsed.hash());
        if (stockOpt.isEmpty()) {
            throw new BusinessValidationException("Credential not found");
        }
        var stock = stockOpt.get();

        boolean differentActorScan = !scanRepo.findOtherActorScansSince(
                stock.getId(), actorId, Instant.now().minus(CLONE_WINDOW)).isEmpty();
        boolean alreadyBound = stock.getPackageId() != null;
        saveScanEvent(stock, actorId, input.source(), deviceHash, ipHash,
                input.latitude(), input.longitude(), differentActorScan && !alreadyBound);

        if (stock.getStatus() == CredentialStockStatus.VOID
                || stock.getStatus() == CredentialStockStatus.QUARANTINE) {
            throw new BusinessValidationException("Credential is voided or quarantined");
        }
        if (differentActorScan && !alreadyBound) {
            stock.setStatus(CredentialStockStatus.QUARANTINE);
            stockRepo.save(stock);
            throw new BusinessValidationException("Credential scanned by another user outside valid window");
        }
        if (alreadyBound && !stock.getPackageId().equals(input.packageId())) {
            throw new BusinessValidationException("Credential is already assigned to another package");
        }
        if (!alreadyBound && stockRepo.existsByPackageId(input.packageId())) {
            throw new BusinessValidationException("Package already has a credential bound");
        }
        if (!alreadyBound && stockRepo.existsByPackageId(input.packageId())) {
            throw new BusinessValidationException("Package already has a credential");
        }
        if (alreadyBound && stock.getStatus() == CredentialStockStatus.CONSUMED) {
            return toResult(stock, false);
        }

        stock.setPackageId(input.packageId());
        stock.setBoundBy(actorId);

        // Set the package's tracking code to the credential's public code
        // This makes the credential's 6-char code the single global identifier
        // (was null since package creation; now set on first bind)
        if (input.packageId() != null) {
            var pkgOpt = packageRepo.findById(input.packageId());
            pkgOpt.ifPresent(pkg -> {
                pkg.setTrackingCode(stock.getPublicCode());
                packageRepo.save(pkg);
            });
        }
        if (stock.getBoundAt() == null) stock.setBoundAt(Instant.now());
        stock.setStatus(CredentialStockStatus.BINDING);
        stockRepo.save(stock);

        String token = crypto.decrypt(stock.getEncryptedToken());
        if (token == null || token.isBlank()) {
            quarantine(stock);
            throw new BusinessValidationException("Invalid credential format - could not decrypt token");
        }

        String idemKey = logicalIdempotencyKey(stock.getId(), input.idempotencyKey());
        try {
            NexIdVerifyResponse activationVerify = nexIdClient.verify(token, "ACTIVATE", deviceHash);
            if (!activationVerify.accepted() && !Boolean.TRUE.equals(activationVerify.activatable())) {
                quarantine(stock);
                throw new BusinessValidationException("Credential verification failed with NexID");
            }
            if (activationVerify.ref() != null && !activationVerify.ref().isBlank()) {
                stock.setNexidRef(activationVerify.ref());
                stockRepo.save(stock);
            }
            String ref = stock.getNexidRef();
            if (ref == null || ref.isBlank()) {
                quarantine(stock);
                throw new BusinessValidationException("Credential could not be registered with NexID");
            }

            if (Boolean.TRUE.equals(activationVerify.activatable())) {
                if (activationVerify.receipt() == null || activationVerify.receipt().isBlank()) {
                    quarantine(stock);
                    throw new BusinessValidationException("Activation receipt missing - credential could not be completed");
                }
                try {
                    nexIdClient.activate(ref, activationVerify.receipt(), idemKey + ":activate");
                } catch (NexIdException e) {
                    if (e.isClientError()) {
                        quarantine(stock);
                        throw new BusinessValidationException("Credential activation failed");
                    }
                    // A lost activation response is indistinguishable from a
                    // failed one. Lock the sticker and let the outbox finish it
                    // with the same idempotency key.
                    return pending(stock, idemKey, e.errorCode());
                }
            }

            NexIdVerifyResponse standard = nexIdClient.verify(token, "STANDARD", deviceHash);
            if (!standard.accepted()) {
                if (alreadyConsumedAtNexId(ref)) {
                    return markConsumed(stock);
                }
                return pending(stock, idemKey, "standard_verify_denied");
            }

            NexIdLifecycleResult consumed = nexIdClient.consume(
                    ref, standard.receipt(), idemKey + ":consume");
            if (consumed == null || !"CONSUMED".equalsIgnoreCase(consumed.status())) {
                return pending(stock, idemKey, "consume_incomplete");
            }
            return markConsumed(stock);
        } catch (NexIdException e) {
            if (e.isClientError()) {
                quarantine(stock);
                throw new BusinessValidationException("Credential verification failed - please check credential and try again");
            }
            return pending(stock, idemKey, e.errorCode());
        } catch (BusinessValidationException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Credential binding failed before NexID mutation: stock={}, type={}",
                    stock.getId(), e.getClass().getSimpleName());
            stock.setStatus(CredentialStockStatus.AVAILABLE);
            stock.setPackageId(null);
            stock.setBoundBy(null);
            stock.setBoundAt(null);
            stockRepo.save(stock);
            throw new BusinessValidationException("Credential could not be verified");
        }
    }

    @Transactional
    public PackageCredentialBindingResult voidCredential(Long actorId, Role role,
                                                         VoidPackageCredentialInput input) {
        assertCanVoid(actorId, role);
        var stock = stockRepo.findById(input.stockId())
                .orElseThrow(() -> new BusinessValidationException("Credential not found"));
        if (stock.getStatus() == CredentialStockStatus.CONSUMED) {
            throw new BusinessValidationException("Consumed credentials cannot be voided");
        }
        if (stock.getNexidRef() == null || stock.getNexidRef().isBlank()) {
            throw new BusinessValidationException("Credential has no NexID reference");
        }

        String idemKey = logicalIdempotencyKey(stock.getId(), "void:" + input.idempotencyKey());
        try {
            switch (input.action()) {
                case SUSPEND -> nexIdClient.suspend(stock.getNexidRef(), idemKey + ":suspend");
                case REVOKE -> {
                    var challenge = nexIdClient.challenge("revoke", stock.getNexidRef());
                    nexIdClient.revoke(stock.getNexidRef(), challenge.challenge(), idemKey + ":revoke");
                }
            }
        } catch (NexIdException e) {
            throw new BusinessValidationException("NexID could not void the credential");
        }
        stock.setStatus(CredentialStockStatus.VOID);
        stock.setVoidReason(input.reason());
        stock.setPackageId(null);
        stockRepo.save(stock);
        return toResult(stock, false);
    }

    @Transactional(readOnly = true)
    public PackageCredentialView viewForPackage(UUID packageId) {
        return stockRepo.findByPackageId(packageId).map(PackageCredentialBindingService::toView)
                .orElseThrow(() -> new BusinessValidationException("Package has no credential"));
    }

    @Transactional(readOnly = true)
    public PackageCredentialView viewByStockId(UUID stockId) {
        return stockRepo.findById(stockId).map(PackageCredentialBindingService::toView)
                .orElseThrow(() -> new BusinessValidationException("Credential not found"));
    }

    /**
     * Resolves a scanned NexID QR payload (CRD1.*) or 6-char public tag code
     * to its bound package id. After consumption, all lookups stay local to Cavgo
     * (never hitting NexID) and only BINDING/CONSUMED stock is returned.
     */
    @Transactional(readOnly = true)
    public Optional<UUID> resolveBoundPackageId(String rawValue) {
        if (rawValue == null || rawValue.isBlank()) return Optional.empty();
        String raw = rawValue.trim();
        if (raw.regionMatches(true, 0, "TWESE_CODE:", 0, "TWESE_CODE:".length())) {
            raw = raw.substring("TWESE_CODE:".length()).trim();
        }
        if (raw.isEmpty()) return Optional.empty();

        Optional<PackageCredentialStockEntity> stockOpt;
        if (raw.regionMatches(true, 0, "CRD1.", 0, 5)) {
            stockOpt = stockRepo.findByCredentialHash(crypto.sha256Hex(raw));
        } else {
            String code = crypto.normalizePublicCode(raw);
            if (!code.matches("[0-9A-HJKMNP-TV-Z]{6}")) {
                return Optional.empty();
            }
            stockOpt = stockRepo.findByPublicCodeHash(crypto.sha256Hex(code));
        }
        return stockOpt
                .filter(s -> s.getPackageId() != null)
                .filter(s -> s.getStatus() == CredentialStockStatus.CONSUMED
                        || s.getStatus() == CredentialStockStatus.BINDING)
                .map(PackageCredentialStockEntity::getPackageId);
    }

    private void assertWorkerOrDriver(Long actorId, Role role) {
        if (role != Role.WORKER && role != Role.DRIVER) {
            throw new BusinessValidationException("Only workers and drivers can bind credentials");
        }
        var cavgomainUser = cavgomain.syncUserAndGetResult(actorId);
        if (!cavgomain.isRoleEffective(role, cavgomainUser, actorId)) {
            throw new BusinessValidationException("Worker or driver membership is not approved");
        }
    }

    private void assertCanVoid(Long actorId, Role role) {
        if (role == Role.ADMIN || role == Role.SUPER_ADMIN) return;
        assertWorkerOrDriver(actorId, role);
    }

    private void assertManualRateLimit(Long actorId, String deviceHash, String ipHash) {
        Instant since = Instant.now().minus(RATE_WINDOW);
        if (scanRepo.countByActorSince(CredentialScanSource.MANUAL, actorId, since) >= MAX_MANUAL_PER_ACTOR) {
            throw new BusinessValidationException("Too many manual credential attempts; scan the QR code instead");
        }
        if (deviceHash != null
                && scanRepo.countByDeviceSince(CredentialScanSource.MANUAL, deviceHash, since) >= MAX_MANUAL_PER_DEVICE) {
            throw new BusinessValidationException("Too many manual credential attempts; scan the QR code instead");
        }
        if (ipHash != null
                && scanRepo.countByIpSince(CredentialScanSource.MANUAL, ipHash, since) >= MAX_MANUAL_PER_IP) {
            throw new BusinessValidationException("Too many manual credential attempts; scan the QR code instead");
        }
    }

    private void saveScanEvent(PackageCredentialStockEntity stock, Long actorId,
                               CredentialScanSource source, String deviceHash, String ipHash,
                               Double latitude, Double longitude, boolean cloneFlag) {
        scanRepo.save(PackageCredentialScanEventEntity.builder()
                .id(UUID.randomUUID())
                .stockId(stock.getId())
                .actorId(actorId)
                .source(source)
                .deviceHash(deviceHash)
                .ipHash(ipHash)
                .latitude(coarse(latitude))
                .longitude(coarse(longitude))
                .cloneFlag(cloneFlag)
                .createdAt(Instant.now())
                .build());
    }

    private static Double coarse(Double value) {
        if (value == null) return null;
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private ParsedCredential parseCredential(String rawValue) {
        String raw = rawValue.trim();
        if (raw.startsWith("TWESE_CODE:")) {
            raw = raw.substring("TWESE_CODE:".length()).trim();
        }
        boolean qrToken = raw.regionMatches(true, 0, "CRD1.", 0, 5);
        if (qrToken) {
            return new ParsedCredential(true, crypto.sha256Hex(raw));
        }
        String code = crypto.normalizePublicCode(raw);
        if (!code.matches("[0-9A-HJKMNP-TV-Z]{6}")) {
            throw new BusinessValidationException("Invalid credential format - expected 6-character public code");
        }
        return new ParsedCredential(false, crypto.sha256Hex(code));
    }

    private record ParsedCredential(boolean qrToken, String hash) {
    }

    private boolean alreadyConsumedAtNexId(String ref) {
        // Check local cache first to prevent race conditions
        if (isConsumedLocally(ref)) return true;
        try {
            var result = nexIdClient.status(ref);
            boolean consumed = result != null && "CONSUMED".equalsIgnoreCase(result.status());
            if (consumed) markConsumedLocally(ref);
            return consumed;
        } catch (Exception ignored) {
            return false;
        }
    }

    private PackageCredentialBindingResult pending(PackageCredentialStockEntity stock,
                                                   String idemKey, String errorCode) {
        stock.setStatus(CredentialStockStatus.BINDING);
        stockRepo.save(stock);
        if (!outboxRepo.existsByIdempotencyKey(idemKey + ":consume")) {
            outboxRepo.save(PackageCredentialOutboxEntity.builder()
                    .id(UUID.randomUUID())
                    .stockId(stock.getId())
                    .operation(CredentialOutboxOperation.CONSUME)
                    .status(CredentialOutboxStatus.PENDING)
                    .idempotencyKey(idemKey + ":consume")
                    .attempts(0)
                    .nextAttemptAt(Instant.now().plusSeconds(30))
                    .lastErrorCode(errorCode)
                    .createdAt(Instant.now())
                    .updatedAt(Instant.now())
                    .build());
        }
        return toResult(stock, true);
    }

    private void quarantine(PackageCredentialStockEntity stock) {
        stock.setStatus(CredentialStockStatus.QUARANTINE);
        stock.setPackageId(null);
        stock.setBoundBy(null);
        stock.setBoundAt(null);
        stockRepo.save(stock);
    }

    private PackageCredentialBindingResult markConsumed(PackageCredentialStockEntity stock) {
        markConsumedLocally(stock.getNexidRef());
        stock.setStatus(CredentialStockStatus.CONSUMED);
        if (stock.getConsumedAt() == null) stock.setConsumedAt(Instant.now());
        stockRepo.save(stock);
        return toResult(stock, false);
    }

    private static String logicalIdempotencyKey(UUID stockId, String clientKey) {
        String raw = stockId + ":" + clientKey.trim().toLowerCase(Locale.ROOT);
        return raw.length() <= 160 ? raw : raw.substring(0, 160);
    }

    private static PackageCredentialBindingResult toResult(PackageCredentialStockEntity stock,
                                                           boolean consumptionPending) {
        return new PackageCredentialBindingResult(
                stock.getId(),
                stock.getPackageId(),
                stock.getPublicCode(),
                stock.getStatus(),
                consumptionPending,
                stock.getBoundAt()
        );
    }

    private static PackageCredentialView toView(PackageCredentialStockEntity stock) {
        return new PackageCredentialView(
                stock.getId(),
                stock.getPackageId(),
                stock.getPublicCode(),
                stock.getStatus(),
                stock.getBoundAt(),
                stock.getConsumedAt()
        );
    }
}
