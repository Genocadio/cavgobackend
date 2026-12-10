package com.gocavgo.delivary.service.credential;

import com.gocavgo.delivary.config.CavgomainSyncClient;
import com.gocavgo.delivary.config.nexid.NexIdClient;
import com.gocavgo.delivary.config.nexid.NexIdProperties;
import com.gocavgo.delivary.dto.credential.input.BindPackageCredentialInput;
import com.gocavgo.delivary.dto.nexid.NexIdException;
import com.gocavgo.delivary.dto.nexid.NexIdLifecycleResult;
import com.gocavgo.delivary.dto.nexid.NexIdVerifyResponse;
import com.gocavgo.delivary.entity.credential.PackageCredentialOutboxEntity;
import com.gocavgo.delivary.entity.credential.PackageCredentialScanEventEntity;
import com.gocavgo.delivary.entity.credential.PackageCredentialStockEntity;
import com.gocavgo.delivary.entity.delivery.PackageEntity;
import com.gocavgo.delivary.enums.credential.CredentialOutboxStatus;
import com.gocavgo.delivary.enums.credential.CredentialScanSource;
import com.gocavgo.delivary.enums.credential.CredentialStockStatus;
import com.gocavgo.delivary.enums.user.Role;
import com.gocavgo.delivary.exception.BusinessValidationException;
import com.gocavgo.delivary.repository.credential.PackageCredentialOutboxJpaRepository;
import com.gocavgo.delivary.repository.credential.PackageCredentialScanEventJpaRepository;
import com.gocavgo.delivary.repository.credential.PackageCredentialStockJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageJpaRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PackageCredentialBindingServiceTest {

    private static final Long ACTOR_ID = 7L;
    private static final String TOKEN = "CRD1.test-token";
    private static final String REF = "ref-123";
    private static final String PUBLIC_CODE = "ABC123";

    private final UUID stockId = UUID.randomUUID();
    private final UUID packageId = UUID.randomUUID();

    private PackageCredentialStockJpaRepository stockRepo;
    private PackageCredentialScanEventJpaRepository scanRepo;
    private PackageCredentialOutboxJpaRepository outboxRepo;
    private PackageJpaRepository packageRepo;
    private CavgomainSyncClient cavgomain;
    private NexIdClient nexIdClient;
    private CredentialCryptoService crypto;
    private PackageCredentialBindingService service;

    @BeforeEach
    void setUp() {
        stockRepo = mock(PackageCredentialStockJpaRepository.class);
        scanRepo = mock(PackageCredentialScanEventJpaRepository.class);
        outboxRepo = mock(PackageCredentialOutboxJpaRepository.class);
        packageRepo = mock(PackageJpaRepository.class);
        cavgomain = mock(CavgomainSyncClient.class);
        nexIdClient = mock(NexIdClient.class);
        ClientAddressProvider addressProvider = mock(ClientAddressProvider.class);

        NexIdProperties properties = new NexIdProperties(
                "", "cavgo", "", "", "", "", "",
                Base64.getEncoder().encodeToString(new byte[32]));
        crypto = new CredentialCryptoService(properties);
        service = new PackageCredentialBindingService(
                stockRepo, scanRepo, outboxRepo, packageRepo, cavgomain,
                nexIdClient, crypto, addressProvider);

        when(cavgomain.syncUserAndGetResult(ACTOR_ID)).thenReturn(
                new CavgomainSyncClient.CavgomainUser(ACTOR_ID, 1L, "WORKER", null));
        when(cavgomain.isRoleEffective(
                eq(Role.WORKER), any(CavgomainSyncClient.CavgomainUser.class), eq(ACTOR_ID)))
                .thenReturn(true);
        when(packageRepo.findById(any(UUID.class))).thenReturn(Optional.of(mock(PackageEntity.class)));
        when(scanRepo.findOtherActorScansSince(any(UUID.class), eq(ACTOR_ID), any(Instant.class)))
                .thenReturn(List.of());
        when(addressProvider.currentIpHash()).thenReturn(null);
    }

    @Test
    void consumesOnceAndRejectsSecondPackage() {
        PackageCredentialStockEntity stock = availableStock();
        stubStockLookup(stock);
        stubSuccessfulNexIdFlow();

        var first = service.bind(ACTOR_ID, Role.WORKER, qrInput(packageId, "accept-1"));

        assertEquals(CredentialStockStatus.CONSUMED, first.status());
        assertEquals(packageId, first.packageId());
        assertFalse(first.consumptionPending());

        UUID secondPackageId = UUID.randomUUID();
        var ex = assertThrows(BusinessValidationException.class,
                () -> service.bind(ACTOR_ID, Role.WORKER, qrInput(secondPackageId, "accept-2")));
        assertEquals("Credential is already assigned to another package", ex.getMessage());
        verify(nexIdClient, times(1)).consume(eq(REF), eq("consume-receipt"), anyString());
    }

    @Test
    void createsOutboxWhenConsumeFailsTransiently() {
        stubStockLookup(availableStock());
        when(nexIdClient.verify(TOKEN, "ACTIVATE", null)).thenReturn(activatableVerify());
        when(nexIdClient.activate(eq(REF), eq("activate-receipt"), anyString()))
                .thenReturn(new NexIdLifecycleResult("ACTIVATED", REF, null, 2));
        when(nexIdClient.verify(TOKEN, "STANDARD", null)).thenReturn(acceptedVerify());
        when(nexIdClient.consume(eq(REF), eq("consume-receipt"), anyString()))
                .thenThrow(new NexIdException(503, "upstream_unavailable", "NexID unavailable"));

        var result = service.bind(ACTOR_ID, Role.WORKER, qrInput(packageId, "accept-1"));

        assertEquals(CredentialStockStatus.BINDING, result.status());
        assertTrue(result.consumptionPending());

        ArgumentCaptor<PackageCredentialOutboxEntity> captor =
                ArgumentCaptor.forClass(PackageCredentialOutboxEntity.class);
        verify(outboxRepo).save(captor.capture());
        assertEquals(CredentialOutboxStatus.PENDING, captor.getValue().getStatus());
        assertTrue(captor.getValue().getIdempotencyKey().endsWith(":consume"));
    }

    @Test
    void deniesUnapprovedWorkerBeforeCallingNexId() {
        when(cavgomain.isRoleEffective(
                eq(Role.WORKER), any(CavgomainSyncClient.CavgomainUser.class), eq(ACTOR_ID)))
                .thenReturn(false);

        var ex = assertThrows(BusinessValidationException.class,
                () -> service.bind(ACTOR_ID, Role.WORKER, qrInput(packageId, "accept-1")));

        assertEquals("Worker or driver membership is not approved", ex.getMessage());
        verifyNoInteractions(nexIdClient);
    }

    @Test
    void quarantinesCredentialScannedByDifferentActor() {
        PackageCredentialStockEntity stock = availableStock();
        stubStockLookup(stock);
        when(scanRepo.findOtherActorScansSince(any(UUID.class), eq(ACTOR_ID), any(Instant.class)))
                .thenReturn(List.of(mock(PackageCredentialScanEventEntity.class)));

        var ex = assertThrows(BusinessValidationException.class,
                () -> service.bind(ACTOR_ID, Role.WORKER, qrInput(packageId, "accept-1")));

        assertEquals("Credential scanned by another user outside valid window", ex.getMessage());
        assertEquals(CredentialStockStatus.QUARANTINE, stock.getStatus());
        verifyNoInteractions(nexIdClient);
    }

    @Test
    void rateLimitsManualCodeEntry() {
        when(scanRepo.countByActorSince(
                eq(CredentialScanSource.MANUAL), eq(ACTOR_ID), any(Instant.class)))
                .thenReturn(10L);
        BindPackageCredentialInput input = new BindPackageCredentialInput(
                packageId, PUBLIC_CODE, CredentialScanSource.MANUAL, null, null, null, "accept-1");

        var ex = assertThrows(BusinessValidationException.class,
                () -> service.bind(ACTOR_ID, Role.WORKER, input));

        assertTrue(ex.getMessage().contains("Too many manual credential attempts"));
        verifyNoInteractions(nexIdClient);
    }

    @Test
    void resolvesBoundPackageByQrPayloadOrPublicCode() {
        PackageCredentialStockEntity bound = availableStock();
        bound.setPackageId(packageId);
        bound.setStatus(CredentialStockStatus.CONSUMED);
        when(stockRepo.findByCredentialHash(crypto.sha256Hex(TOKEN))).thenReturn(Optional.of(bound));
        when(stockRepo.findByPublicCodeHash(crypto.sha256Hex(PUBLIC_CODE))).thenReturn(Optional.of(bound));

        assertEquals(Optional.of(packageId), service.resolveBoundPackageId(TOKEN));
        assertEquals(Optional.of(packageId), service.resolveBoundPackageId("abc-123"));
        assertTrue(service.resolveBoundPackageId("NOT-A-CODE").isEmpty());

        bound.setStatus(CredentialStockStatus.VOID);
        assertTrue(service.resolveBoundPackageId(TOKEN).isEmpty());
        verifyNoInteractions(nexIdClient);
    }

    @Test
    void bindsLiveSevenCharQuickCodeViaNexIdAndRejectsAlreadyUsed() {
        String quickCode = "JTWPE0R";
        String liveRef = "ref-live-7";
        PackageEntity pkg = mock(PackageEntity.class);
        when(packageRepo.findById(packageId)).thenReturn(Optional.of(pkg));
        when(nexIdClient.isEnabled()).thenReturn(true);
        when(stockRepo.findByPublicCodeHashForUpdate(crypto.sha256Hex(quickCode))).thenReturn(Optional.empty());
        when(stockRepo.findByNexidRef(liveRef)).thenReturn(Optional.empty());
        when(nexIdClient.verifyManual(eq(quickCode), eq("ACTIVATE"), eq(null), anyString()))
                .thenReturn(new NexIdVerifyResponse(false, true, "AVAILABLE", Instant.now(), "LIVE", null,
                        liveRef, "act-rcpt", Instant.now().plusSeconds(180), null));
        when(nexIdClient.activate(eq(liveRef), eq("act-rcpt"), anyString()))
                .thenReturn(new NexIdLifecycleResult("ACTIVATED", liveRef, null, 2));
        when(nexIdClient.verifyManual(eq(quickCode), eq("STANDARD"), eq(null), anyString()))
                .thenReturn(new NexIdVerifyResponse(true, false, "ACTIVATED", Instant.now(), "LIVE", null,
                        liveRef, "con-rcpt", Instant.now().plusSeconds(180), null));
        when(nexIdClient.consume(eq(liveRef), eq("con-rcpt"), anyString()))
                .thenReturn(new NexIdLifecycleResult("CONSUMED", liveRef, null, 3));

        var result = service.bind(ACTOR_ID, Role.WORKER, new BindPackageCredentialInput(
                packageId, quickCode, CredentialScanSource.MANUAL, null, null, null, "live-1"));

        assertEquals(quickCode, result.publicCode());
        assertEquals(CredentialStockStatus.CONSUMED, result.status());
        assertFalse(result.consumptionPending());
        verify(pkg).setTrackingCode(quickCode);
        verify(stockRepo).saveAndFlush(any(PackageCredentialStockEntity.class));

        // Second package with an already-CONSUMED quick code at NexID must be rejected
        UUID secondPkg = UUID.randomUUID();
        when(nexIdClient.verifyManual(eq("0AWCGYW"), eq("ACTIVATE"), eq(null), anyString()))
                .thenReturn(new NexIdVerifyResponse(false, false, "CONSUMED", Instant.now(), "LIVE", null,
                        "ref-used", null, null, "NOT_ACCEPTED"));
        var ex = assertThrows(BusinessValidationException.class, () -> service.bind(ACTOR_ID, Role.WORKER,
                new BindPackageCredentialInput(secondPkg, "0AWCGYW", CredentialScanSource.MANUAL, null, null, null, "live-2")));
        assertEquals("Credential has already been used", ex.getMessage());
    }

    private void stubStockLookup(PackageCredentialStockEntity stock) {
        when(stockRepo.findByCredentialHashForUpdate(crypto.sha256Hex(TOKEN)))
                .thenReturn(Optional.of(stock));
    }

    private void stubSuccessfulNexIdFlow() {
        when(nexIdClient.verify(TOKEN, "ACTIVATE", null)).thenReturn(activatableVerify());
        when(nexIdClient.activate(eq(REF), eq("activate-receipt"), anyString()))
                .thenReturn(new NexIdLifecycleResult("ACTIVATED", REF, null, 2));
        when(nexIdClient.verify(TOKEN, "STANDARD", null)).thenReturn(acceptedVerify());
        when(nexIdClient.consume(eq(REF), eq("consume-receipt"), anyString()))
                .thenReturn(new NexIdLifecycleResult("CONSUMED", REF, null, 3));
    }

    private PackageCredentialStockEntity availableStock() {
        return PackageCredentialStockEntity.builder()
                .id(stockId)
                .publicCode(PUBLIC_CODE)
                .publicCodeHash(crypto.sha256Hex(PUBLIC_CODE))
                .credentialHash(crypto.sha256Hex(TOKEN))
                .encryptedToken(crypto.encrypt(TOKEN))
                .status(CredentialStockStatus.AVAILABLE)
                .build();
    }

    private static BindPackageCredentialInput qrInput(UUID packageId, String idempotencyKey) {
        return new BindPackageCredentialInput(
                packageId, TOKEN, CredentialScanSource.QR, null, null, null, idempotencyKey);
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

    @Test
    void resolvesQrScanViaNexIdRefWhenOriginallyBoundByQuickCode() {
        String qrToken = "CRD1.live-qr-payload";
        String liveRef = "ref-quick-1";
        PackageCredentialStockEntity stock = PackageCredentialStockEntity.builder()
                .id(stockId)
                .publicCode("0AWCGYV")
                .publicCodeHash(crypto.sha256Hex("0AWCGYV"))
                .credentialHash(crypto.sha256Hex("0AWCGYV"))
                .nexidRef(liveRef)
                .status(CredentialStockStatus.CONSUMED)
                .packageId(packageId)
                .build();

        when(stockRepo.findByCredentialHash(crypto.sha256Hex(qrToken))).thenReturn(Optional.empty());
        when(nexIdClient.isEnabled()).thenReturn(true);
        when(nexIdClient.verify(qrToken, "STANDARD", null)).thenReturn(
                new NexIdVerifyResponse(true, false, "CONSUMED", Instant.now(), "LIVE", null,
                        liveRef, null, null, null));
        when(stockRepo.findByNexidRef(liveRef)).thenReturn(Optional.of(stock));

        var resolved = service.resolveBoundPackageId(qrToken);
        assertEquals(Optional.of(packageId), resolved);
    }

    @Test
    void extractsTrackingCodeFromShareUrlInResolveBoundPackageId() {
        PackageCredentialStockEntity stock = PackageCredentialStockEntity.builder()
                .id(stockId)
                .publicCode(PUBLIC_CODE)
                .publicCodeHash(crypto.sha256Hex(PUBLIC_CODE))
                .credentialHash(crypto.sha256Hex(TOKEN))
                .status(CredentialStockStatus.CONSUMED)
                .packageId(packageId)
                .build();

        when(stockRepo.findByPublicCodeHash(crypto.sha256Hex(PUBLIC_CODE))).thenReturn(Optional.of(stock));

        assertEquals(
                Optional.of(packageId),
                service.resolveBoundPackageId("https://twese.gocavgo.com/track/" + PUBLIC_CODE + "?src=qr"));
    }
}
