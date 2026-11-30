package com.gocavgo.delivary.service.credential;

import com.gocavgo.delivary.config.nexid.NexIdClient;
import com.gocavgo.delivary.dto.nexid.NexIdException;
import com.gocavgo.delivary.dto.nexid.NexIdLifecycleResult;
import com.gocavgo.delivary.dto.nexid.NexIdVerifyResponse;
import com.gocavgo.delivary.entity.credential.PackageCredentialOutboxEntity;
import com.gocavgo.delivary.entity.credential.PackageCredentialStockEntity;
import com.gocavgo.delivary.enums.credential.CredentialOutboxOperation;
import com.gocavgo.delivary.enums.credential.CredentialOutboxStatus;
import com.gocavgo.delivary.enums.credential.CredentialStockStatus;
import com.gocavgo.delivary.repository.credential.PackageCredentialOutboxJpaRepository;
import com.gocavgo.delivary.repository.credential.PackageCredentialStockJpaRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Finishes a one-time consume after activation succeeded but consume did not. */
@Service
@RequiredArgsConstructor
public class PackageCredentialOutboxProcessor {

    private static final Logger log = LoggerFactory.getLogger(PackageCredentialOutboxProcessor.class);
    private static final int MAX_ATTEMPTS = 8;

    private final PackageCredentialOutboxJpaRepository outboxRepo;
    private final PackageCredentialStockJpaRepository stockRepo;
    private final NexIdClient nexIdClient;
    private final CredentialCryptoService crypto;

    @Scheduled(fixedDelayString = "${nexid.outbox.poll-ms:60000}",
            initialDelayString = "${nexid.outbox.initial-delay-ms:10000}")
    @Transactional
    public void processDue() {
        if (!nexIdClient.isEnabled()) return;
        List<UUID> dueIds = outboxRepo.findDue(CredentialOutboxStatus.PENDING, Instant.now())
                .stream().map(job -> job.getId()).toList();
        for (UUID id : dueIds) {
            processOne(id);
        }
    }

    private void processOne(UUID jobId) {
        int claimed = outboxRepo.claim(jobId,
                CredentialOutboxStatus.PENDING, CredentialOutboxStatus.IN_PROGRESS);
        if (claimed != 1) return;

        var job = outboxRepo.findById(jobId).orElse(null);
        if (job == null || job.getOperation() != CredentialOutboxOperation.CONSUME) {
            if (job != null) {
                job.setStatus(CredentialOutboxStatus.FAILED);
                job.setLastErrorCode("unsupported_operation");
                outboxRepo.save(job);
            }
            return;
        }
        var stock = stockRepo.findById(job.getStockId()).orElse(null);
        if (stock == null) {
            job.setStatus(CredentialOutboxStatus.FAILED);
            job.setLastErrorCode("stock_missing");
            outboxRepo.save(job);
            return;
        }
        if (stock.getStatus() == CredentialStockStatus.CONSUMED) {
            job.setStatus(CredentialOutboxStatus.DONE);
            outboxRepo.save(job);
            return;
        }

        String ref = stock.getNexidRef();
        if (ref == null || ref.isBlank()) {
            fail(job, stock, "missing_ref");
            return;
        }
        String token;
        try {
            token = crypto.decrypt(stock.getEncryptedToken());
        } catch (RuntimeException e) {
            fail(job, stock, "decrypt_failed");
            return;
        }
        if (token == null || token.isBlank()) {
            fail(job, stock, "missing_token");
            return;
        }

        try {
            NexIdVerifyResponse standard = nexIdClient.verify(token, "STANDARD", null);
            if (!standard.accepted()) {
                if (!recoverActivation(job, stock, token, ref)) {
                    return;
                }
                standard = nexIdClient.verify(token, "STANDARD", null);
                if (!standard.accepted()) {
                    retry(job, "standard_verify_denied");
                    return;
                }
            }
            NexIdLifecycleResult result = nexIdClient.consume(ref, standard.receipt(), job.getIdempotencyKey());
            if (result == null || !"CONSUMED".equalsIgnoreCase(result.status())) {
                retry(job, "consume_incomplete");
                return;
            }
            markConsumed(job, stock);
        } catch (NexIdException e) {
            if (e.isClientError()) {
                fail(job, stock, e.errorCode());
            } else {
                retry(job, e.errorCode());
            }
        } catch (RuntimeException e) {
            log.warn("Credential consume outbox failed: job={}, type={}", jobId, e.getClass().getSimpleName());
            retry(job, "unexpected_error");
        }
    }

    /**
     * A transient activation failure leaves the sticker AVAILABLE without a
     * receipt. Re-run ACTIVATE with the same logical idempotency key before
     * retrying consume, so a lost activation response cannot strand stock.
     */
    private boolean recoverActivation(PackageCredentialOutboxEntity job,
                                      PackageCredentialStockEntity stock,
                                      String token, String ref) {
        try {
            var status = nexIdClient.status(ref);
            if (status != null && "CONSUMED".equalsIgnoreCase(status.status())) {
                markConsumed(job, stock);
                return false;
            }
            if (status == null || !"AVAILABLE".equalsIgnoreCase(status.status())) {
                retry(job, "standard_verify_denied");
                return false;
            }
        } catch (NexIdException e) {
            if (e.isClientError()) {
                fail(job, stock, e.errorCode());
            } else {
                retry(job, e.errorCode());
            }
            return false;
        } catch (RuntimeException e) {
            retry(job, "unexpected_error");
            return false;
        }

        try {
            NexIdVerifyResponse activation = nexIdClient.verify(token, "ACTIVATE", null);
            if (activation == null) {
                retry(job, "activation_incomplete");
                return false;
            }
            if (activation.ref() != null && !activation.ref().isBlank()) {
                stock.setNexidRef(activation.ref());
                stockRepo.save(stock);
            }
            if (Boolean.TRUE.equals(activation.activatable())) {
                if (activation.receipt() == null || activation.receipt().isBlank()) {
                    retry(job, "activation_receipt_missing");
                    return false;
                }
                var activated = nexIdClient.activate(
                        stock.getNexidRef(), activation.receipt(), activationKey(job));
                if (activated == null) {
                    retry(job, "activation_incomplete");
                    return false;
                }
            }
            return true;
        } catch (NexIdException e) {
            if (e.isClientError()) {
                fail(job, stock, e.errorCode());
            } else {
                retry(job, e.errorCode());
            }
            return false;
        } catch (RuntimeException e) {
            retry(job, "unexpected_error");
            return false;
        }
    }

    private static String activationKey(PackageCredentialOutboxEntity job) {
        String key = job.getIdempotencyKey();
        String suffix = ":consume";
        return key.endsWith(suffix)
                ? key.substring(0, key.length() - suffix.length()) + ":activate"
                : key + ":activate";
    }

    private void markConsumed(PackageCredentialOutboxEntity job, PackageCredentialStockEntity stock) {
        stock.setStatus(CredentialStockStatus.CONSUMED);
        if (stock.getConsumedAt() == null) stock.setConsumedAt(Instant.now());
        stockRepo.save(stock);
        job.setStatus(CredentialOutboxStatus.DONE);
        job.setLastErrorCode(null);
        outboxRepo.save(job);
    }

    private void retry(PackageCredentialOutboxEntity job, String errorCode) {
        job.setAttempts(job.getAttempts() + 1);
        job.setLastErrorCode(errorCode);
        if (job.getAttempts() >= MAX_ATTEMPTS) {
            job.setStatus(CredentialOutboxStatus.FAILED);
            outboxRepo.save(job);
            return;
        }
        long delaySeconds = Math.min(30L * (1L << Math.min(job.getAttempts(), 6)), 3600L);
        job.setNextAttemptAt(Instant.now().plusSeconds(delaySeconds));
        job.setStatus(CredentialOutboxStatus.PENDING);
        outboxRepo.save(job);
    }

    private void fail(PackageCredentialOutboxEntity job, PackageCredentialStockEntity stock, String errorCode) {
        stock.setStatus(CredentialStockStatus.QUARANTINE);
        stockRepo.save(stock);
        job.setStatus(CredentialOutboxStatus.FAILED);
        job.setLastErrorCode(errorCode);
        outboxRepo.save(job);
    }
}
