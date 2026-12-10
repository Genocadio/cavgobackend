package com.gocavgo.delivary.service.delivery;

import com.gocavgo.delivary.entity.delivery.DeliveryRatingEntity;
import com.gocavgo.delivary.entity.delivery.PackageCustodianEntity;
import com.gocavgo.delivary.entity.delivery.PackageEntity;
import com.gocavgo.delivary.entity.delivery.PackagePersonEntity;
import com.gocavgo.delivary.entity.user.UserEntity;
import com.gocavgo.delivary.enums.delivery.CustodianRole;
import com.gocavgo.delivary.enums.delivery.PackageStatus;
import com.gocavgo.delivary.enums.delivery.PersonRole;
import com.gocavgo.delivary.exception.BusinessValidationException;
import com.gocavgo.delivary.repository.delivery.DeliveryRatingJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageCarrierLegJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageCustodianJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageEventJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackagePersonJpaRepository;
import com.gocavgo.delivary.repository.user.UserJpaRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DriverRatingServiceTest {

    private PackageJpaRepository packageRepo;
    private PackagePersonJpaRepository personRepo;
    private PackageCarrierLegJpaRepository carrierLegRepo;
    private PackageCustodianJpaRepository custodianRepo;
    private PackageEventJpaRepository eventRepo;
    private DeliveryRatingJpaRepository ratingRepo;
    private UserJpaRepository userRepo;
    private DriverRatingService service;

    private final UUID packageId = UUID.randomUUID();
    private final Instant deliveredAt = Instant.parse("2026-12-01T10:00:00Z");

    @BeforeEach
    void setUp() {
        packageRepo = mock(PackageJpaRepository.class);
        personRepo = mock(PackagePersonJpaRepository.class);
        carrierLegRepo = mock(PackageCarrierLegJpaRepository.class);
        custodianRepo = mock(PackageCustodianJpaRepository.class);
        eventRepo = mock(PackageEventJpaRepository.class);
        ratingRepo = mock(DeliveryRatingJpaRepository.class);
        userRepo = mock(UserJpaRepository.class);
        service = new DriverRatingService(
                packageRepo, personRepo, carrierLegRepo, custodianRepo, eventRepo, ratingRepo, userRepo);

        var pkg = PackageEntity.builder()
                .id(packageId)
                .creatorId(999L)
                .status(PackageStatus.DELIVERED)
                .deliveredAt(deliveredAt)
                .updatedAt(deliveredAt)
                .build();
        when(packageRepo.findById(packageId)).thenReturn(Optional.of(pkg));
        when(carrierLegRepo.findByPackageIdOrderByLinkedAtDesc(packageId)).thenReturn(List.of());
        when(custodianRepo.findByPackageIdAndRole(packageId, CustodianRole.DRIVER)).thenReturn(List.of(
                PackageCustodianEntity.builder()
                        .packageId(packageId)
                        .userId(50L)
                        .role(CustodianRole.DRIVER)
                        .assignedAt(deliveredAt.minusSeconds(60))
                        .build()
        ));
        when(ratingRepo.existsByPackageIdAndClientId(any(), any())).thenReturn(false);
        when(ratingRepo.saveAndFlush(any(DeliveryRatingEntity.class))).thenAnswer(inv -> {
            DeliveryRatingEntity e = inv.getArgument(0);
            if (e.getId() == null) e.setId(UUID.randomUUID());
            return e;
        });
    }

    @Test
    void allowsRatingWithNullOrBlankCommentWithoutNpe() {
        when(personRepo.findByPackageId(packageId)).thenReturn(List.of(
                PackagePersonEntity.builder()
                        .packageId(packageId)
                        .role(PersonRole.SENDER)
                        .userId(10L)
                        .phone("+250788111111")
                        .build()
        ));

        var resNull = service.rateDelivery(10L, packageId, 5, null, deliveredAt.plusSeconds(300));
        assertEquals(5, resNull.score());
        assertNull(resNull.comment());

        var resBlank = service.rateDelivery(10L, packageId, 4, "   ", deliveredAt.plusSeconds(300));
        assertEquals(4, resBlank.score());
        assertNull(resBlank.comment());
    }

    @Test
    void allowsReceiverMatchedByNormalizedPhoneWhenPersonUserIdIsNull() {
        when(personRepo.findByPackageId(packageId)).thenReturn(List.of(
                PackagePersonEntity.builder()
                        .packageId(packageId)
                        .role(PersonRole.RECEIVER)
                        .userId(null)
                        .phone("+250788222333")
                        .build()
        ));
        when(userRepo.findById(22L)).thenReturn(Optional.of(
                UserEntity.builder().id(22L).email("rx@twese.rw").phone("0788222333").build()
        ));

        var saved = service.rateDelivery(22L, packageId, 5, "Great service", deliveredAt.plusSeconds(600));
        assertEquals(5, saved.score());
        assertEquals("Great service", saved.comment());
    }

    @Test
    void rejectsNonParticipantUser() {
        when(personRepo.findByPackageId(packageId)).thenReturn(List.of(
                PackagePersonEntity.builder()
                        .packageId(packageId)
                        .role(PersonRole.RECEIVER)
                        .userId(null)
                        .phone("+250788222333")
                        .build()
        ));
        when(userRepo.findById(77L)).thenReturn(Optional.of(
                UserEntity.builder().id(77L).email("other@twese.rw").phone("+250788999999").build()
        ));

        var ex = assertThrows(BusinessValidationException.class,
                () -> service.rateDelivery(77L, packageId, 3, "hmm", deliveredAt.plusSeconds(600)));
        assertEquals("Only the sender or receiver can rate this delivery", ex.getMessage());
    }

    @Test
    void attributesRatingToLatestDriverCustodianWhenCarrierLegsAreEmpty() {
        when(personRepo.findByPackageId(packageId)).thenReturn(List.of(
                PackagePersonEntity.builder()
                        .packageId(packageId)
                        .role(PersonRole.SENDER)
                        .userId(10L)
                        .build()
        ));
        when(custodianRepo.findByPackageIdAndRole(packageId, CustodianRole.DRIVER)).thenReturn(List.of(
                PackageCustodianEntity.builder()
                        .packageId(packageId)
                        .userId(41L)
                        .role(CustodianRole.DRIVER)
                        .assignedAt(deliveredAt.minusSeconds(7200))
                        .build(),
                PackageCustodianEntity.builder()
                        .packageId(packageId)
                        .userId(82L)
                        .role(CustodianRole.DRIVER)
                        .assignedAt(deliveredAt.minusSeconds(120))
                        .build()
        ));

        service.rateDelivery(10L, packageId, 5, null, deliveredAt.plusSeconds(300));

        var captor = ArgumentCaptor.forClass(DeliveryRatingEntity.class);
        verify(ratingRepo).saveAndFlush(captor.capture());
        assertEquals(82L, captor.getValue().getDriverId());
    }
}
