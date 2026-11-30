package com.gocavgo.delivary.service.credential;

import com.gocavgo.delivary.config.nexid.NexIdClient;
import com.gocavgo.delivary.config.nexid.NexIdProperties;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PackageCredentialOutboxProcessorTest {

    private static final String TOKEN = "CRD1.test-token";
    private static final String REF = "ref-123";
    private static final String JOB_KEY = "stock-1:accept-1:consume";

    private final UUID stockId = UUID.randomUUID();
    private final UUID jobId = UUID.randomUUID();

    private PackageCredentialOutboxJpaRepository outboxRepo;
    private PackageCredentialStockJpaRepository stockRepo;
    private NexIdClient nexIdClient;
    private CredentialCryptoService crypto;
    private PackageCredentialOutboxProcessor processor;

    private PackageCredentialOutboxEntity job;
    private PackageCredentialStockEntity stock;

    @BeforeEach
    void setUp() {
        outboxRepo = mock(PackageCredentialOutboxJpaRepository.class);
        stockRepo = mock(PackageCredentialStockJpaRepository.class);
        nexIdClient = mock(NexIdClient.class);

        NexIdProperties properties = new NexIdProperties(
                "", "cavgo", "", "", "", "", "",
                Base64.getEncoder().encodeToString(new byte[32]));
        crypto = new CredentialCryptoService(properties);
        processor = new PackageCredentialOutboxProcessor(outboxRepo, stockRepo, nexIdClient, crypto);

        job = PackageCredentialOutboxEntity.builder()
                .id(jobId)
                .stockId(stockId)
                .operation(CredentialOutboxOperation.CONSUME)
                .status(CredentialOutboxStatus.PENDING)
                .idempotencyKey(JOB_KEY)
                .attempts(0)
                .nextAttemptAt(Instant.now().minusSeconds(1))
                .build();
        stock = PackageCredentialStockEntity.builder()
                .id(stockId)
                .publicCode("ABC123")
                .publicCodeHash(crypto.sha256Hex("ABC123"))
                .credentialHash(crypto.sha256Hex(TOKEN))
                .encryptedToken(crypto.encrypt(TOKEN))
                .nexidRef(REF)
                .status(CredentialStockStatus.BINDING)
                .build();

        when(nexIdClient.isEnabled()).thenReturn(true);
        when(outboxRepo.findDue(eq(CredentialOutboxStatus.PENDING), any(Instant.class)))
                .thenReturn(List.of(job));
        when(outboxRepo.claim(jobId, CredentialOutboxStatus.PENDING, CredentialOutboxStatus.IN_PROGRESS))
                .thenReturn(1);
        when(outboxRepo.findById(jobId)).thenReturn(Optional.of(job));
        when(stockRepo.findById(stockId)).thenReturn(Optional.of(stock));
    }

    @Test
    void retriesTransientConsumeFailureWithBackoff() {
        when(nexIdClient.verify(TOKEN, "STANDARD", null)).thenReturn(acceptedVerify());
        when(nexIdClient.consume(eq(REF), eq("consume-receipt"), eq(JOB_KEY)))
                .thenThrow(new NexIdException(503, "upstream_unavailable", "NexID unavailable"));

        processor.processDue();

        assertEquals(CredentialOutboxStatus.PENDING, job.getStatus());
        assertEquals(1, job.getAttempts());
        assertTrue(job.getNextAttemptAt().isAfter(Instant.now()));
        assertEquals("upstream_unavailable", job.getLastErrorCode());
        assertEquals(CredentialStockStatus.BINDING, stock.getStatus());
    }

    @Test
    void reactivatesAvailableStockBeforeRetryingConsume() {
        when(nexIdClient.verify(TOKEN, "STANDARD", null))
                .thenReturn(deniedVerify(), acceptedVerify());
        when(nexIdClient.status(REF))
                .thenReturn(new NexIdLifecycleResult("AVAILABLE", REF, null, 1));
        when(nexIdClient.verify(TOKEN, "ACTIVATE", null)).thenReturn(activatableVerify());
        when(nexIdClient.activate(eq(REF), eq("activate-receipt"), eq("stock-1:accept-1:activate")))
                .thenReturn(new NexIdLifecycleResult("ACTIVATED", REF, null, 2));
        when(nexIdClient.consume(eq(REF), eq("consume-receipt"), eq(JOB_KEY)))
                .thenReturn(new NexIdLifecycleResult("CONSUMED", REF, null, 3));

        processor.processDue();

        verify(nexIdClient).activate(eq(REF), eq("activate-receipt"), eq("stock-1:accept-1:activate"));
        assertEquals(CredentialOutboxStatus.DONE, job.getStatus());
        assertEquals(CredentialStockStatus.CONSUMED, stock.getStatus());
        assertEquals(0, job.getAttempts());
    }

    private static NexIdVerifyResponse activatableVerify() {
        return new NexIdVerifyResponse(
                false, true, "AVAILABLE", Instant.now(), "LIVE", null,
                REF, "activate-receipt", Instant.now().plusSeconds(180), null);
    }

    private static NexIdVerifyResponse acceptedVerify() {
        return new NexIdVerifyResponse(
                true, false, "ACTIVATED", Instant.now(), "LIVE", null,
                REF, "consume-receipt", Instant.now().plusSeconds(180), null);
    }

    private static NexIdVerifyResponse deniedVerify() {
        return new NexIdVerifyResponse(
                false, false, "NOT_ACCEPTED", Instant.now(), "LIVE", null,
                REF, null, null, "NOT_ACCEPTED");
    }
}
