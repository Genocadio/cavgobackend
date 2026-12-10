package com.gocavgo.delivary.service.delivery;

import com.gocavgo.delivary.enums.user.Role;
import com.gocavgo.delivary.enums.delivery.CustodianRole;
import com.gocavgo.delivary.exception.BusinessValidationException;
import com.gocavgo.delivary.security.SecurityUtils;
import com.gocavgo.delivary.security.NexxauthRoles;
import com.gocavgo.delivary.enums.delivery.DeliveryType;
import com.gocavgo.delivary.enums.delivery.LocationType;
import com.gocavgo.delivary.enums.delivery.MediaType;
import com.gocavgo.delivary.enums.delivery.PackageEventType;
import com.gocavgo.delivary.enums.delivery.PackageOrigin;
import com.gocavgo.delivary.enums.delivery.PackageStatus;
import com.gocavgo.delivary.enums.delivery.SortOrder;
import com.gocavgo.delivary.dto.delivery.input.AcceptTransferCredentialInput;
import com.gocavgo.delivary.dto.credential.input.BindPackageCredentialInput;
import com.gocavgo.delivary.dto.delivery.input.AssignDriverInput;
import com.gocavgo.delivary.dto.delivery.input.AssignPackageCompanyInput;
import com.gocavgo.delivary.dto.delivery.input.AssignPackageTripInput;
import com.gocavgo.delivary.dto.delivery.input.CreatePackageInput;
import com.gocavgo.delivary.dto.delivery.input.UpdatePackageStatusInput;
import com.gocavgo.delivary.dto.delivery.output.AcceptOfferResponse;
import com.gocavgo.delivary.dto.delivery.output.DeliveryCodeResult;
import com.gocavgo.delivary.dto.delivery.output.DeliveryPackagePage;
import com.gocavgo.delivary.dto.delivery.output.DriverAssignmentResponse;
import com.gocavgo.delivary.dto.delivery.output.OfficeClaimResponse;
import com.gocavgo.delivary.dto.delivery.output.PackageCreationResponse;
import com.gocavgo.delivary.dto.delivery.output.PackageResponse;
import com.gocavgo.delivary.dto.delivery.output.PublicTrackedPackage;
import com.gocavgo.delivary.dto.delivery.output.TransferAcceptResult;
import com.gocavgo.delivary.entity.delivery.OfficeClaimEntity;
import com.gocavgo.delivary.entity.delivery.PackageAssignmentEntity;
import com.gocavgo.delivary.entity.delivery.PackageCarrierLegEntity;
import com.gocavgo.delivary.entity.delivery.PackageCustodianEntity;
import com.gocavgo.delivary.entity.delivery.PackageCustodyEntity;
import com.gocavgo.delivary.entity.delivery.PackageDetailEntity;
import com.gocavgo.delivary.entity.delivery.PackageEntity;
import com.gocavgo.delivary.entity.delivery.PackageEventEntity;
import com.gocavgo.delivary.entity.delivery.PackageLocationEntity;
import com.gocavgo.delivary.entity.delivery.PackageMediaEntity;
import com.gocavgo.delivary.entity.delivery.PackagePersonEntity;
import com.gocavgo.delivary.entity.delivery.DeliveryCodeEntity;
import com.gocavgo.delivary.entity.trip.CavgoTripEntity;
import com.gocavgo.delivary.entity.user.UserEntity;
import com.gocavgo.delivary.repository.delivery.OfficeClaimJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageAssignmentJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageCarrierLegJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageCustodianJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageCustodyJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageDetailJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageEventJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageLocationJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackageMediaJpaRepository;
import com.gocavgo.delivary.repository.delivery.PackagePersonJpaRepository;
import com.gocavgo.delivary.repository.delivery.DeliveryCodeJpaRepository;
import com.gocavgo.delivary.repository.delivery.DeliveryRatingJpaRepository;
import com.gocavgo.delivary.repository.trip.CavgoTripJpaRepository;
import com.gocavgo.delivary.mapper.delivery.DeliveryMapper;
import com.gocavgo.delivary.repository.user.UserRepository;
import com.gocavgo.delivary.enums.notification.NoticeEventType;
import com.gocavgo.delivary.service.notification.NoticeEventMapper;
import com.gocavgo.delivary.service.notification.NoticeService;
import com.gocavgo.delivary.service.storage.StorageService;
import com.gocavgo.delivary.service.credential.PackageCredentialBindingService;
import com.gocavgo.delivary.dto.delivery.output.OfferClaimedEvent;
import com.gocavgo.delivary.config.PackageAggregatorSyncClient;
import com.gocavgo.delivary.service.subscription.OfferClaimedPublisher;
import com.gocavgo.delivary.service.subscription.PackageTransferPublisher;
import com.gocavgo.delivary.service.transfer.TransferService;
import com.gocavgo.delivary.service.user.UserService;
import com.gocavgo.delivary.util.AfterCommitActions;
import com.gocavgo.delivary.util.DeliveryWindowUtil;
import com.gocavgo.delivary.enums.transfer.TransferAcceptorType;
import com.gocavgo.delivary.enums.transfer.TransferRuleType;
import com.gocavgo.delivary.enums.transfer.TransferStatus;
import com.gocavgo.delivary.dto.transfer.input.CreateTransferInput;
import com.gocavgo.delivary.dto.transfer.output.TransferResponse;
import com.gocavgo.delivary.entity.transfer.TransferEntity;
import com.gocavgo.delivary.entity.transfer.TransferPackageEntity;
import com.gocavgo.delivary.repository.transfer.TransferJpaRepository;
import com.gocavgo.delivary.repository.transfer.TransferPackageJpaRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class PackageService {

    private static final Logger log = LoggerFactory.getLogger(PackageService.class);

    private final PackageValidationService validationService;
    private final PackageJpaRepository packageRepo;
    private final PackagePersonJpaRepository personRepo;
    private final PackageLocationJpaRepository locationRepo;
    private final PackageDetailJpaRepository detailRepo;
    private final PackageMediaJpaRepository mediaRepo;
    private final PackageAssignmentJpaRepository assignmentRepo;
    private final OfficeClaimJpaRepository officeClaimRepo;
    private final PackageCarrierLegJpaRepository carrierLegRepo;
    private final CavgoTripJpaRepository cavgoTripRepo;
    private final PackageEventJpaRepository eventRepo;
    private final PackageCustodyJpaRepository custodyRepo;
    private final PackageCustodianJpaRepository custodianRepo;
    private final DeliveryCodeJpaRepository deliveryCodeRepo;
    private final DeliveryRatingJpaRepository ratingRepo;
    private final DeliveryCodeRateLimiter deliveryCodeRateLimiter;
    private final UserRepository userRepository;
    private final NoticeService noticeService;
    private final PackageTransferPublisher packageTransferPublisher;
    private final OfferClaimedPublisher offerClaimedPublisher;
    private final TransferService transferService;
    private final TransferJpaRepository transferRepo;
    private final TransferPackageJpaRepository transferPackageRepo;
    private final UserService userService;
    private final DeliveryMapper deliveryMapper;
    private final StorageService storageService;
    private final PackageAggregatorSyncClient packageAggregatorSyncClient;
    private final com.gocavgo.delivary.repository.user.DriverProfileJpaRepository driverProfileRepo;
    private final com.gocavgo.delivary.repository.user.WorkerProfileJpaRepository workerProfileRepo;
    private final PackageCredentialBindingService credentialBindingService;

    private static final SecureRandom RANDOM = new SecureRandom();

    static boolean areSamePhoneNumbers(String rawA, String rawB) {
        String a = normalizePhoneDigits(rawA);
        String b = normalizePhoneDigits(rawB);
        if (a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        // Handle one number with country code (+250788123456) and one local (0788123456 -> 788123456)
        if (a.length() <= 9 && b.length() > 9 && b.endsWith(a)) return true;
        if (b.length() <= 9 && a.length() > 9 && a.endsWith(b)) return true;
        return false;
    }

    private static String normalizePhoneDigits(String raw) {
        if (raw == null) return "";
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.startsWith("00")) digits = digits.substring(2);
        while (digits.startsWith("0") && digits.length() > 1) {
            digits = digits.substring(1);
        }
        return digits;
    }

    @Transactional
    public PackageCreationResponse createPackage(Long creatorId, Role role, UUID companyId, CreatePackageInput input) {
        return createPackage(creatorId, role, companyId, null, input);
    }

    @Transactional
    public PackageCreationResponse createPackage(Long creatorId, Role role, UUID companyId, Long companyRefId,
                                                 CreatePackageInput input) {
        validationService.validateCreator(creatorId, role, companyRefId);

        if (input.sender() != null && input.receiver() != null
                && areSamePhoneNumbers(input.sender().phone(), input.receiver().phone())) {
            throw new BusinessValidationException("Sender and receiver cannot have the same phone number");
        }

        boolean hasCredential = input.credential() != null
                && input.credential().credential() != null
                && !input.credential().credential().isBlank();
        if ((role == Role.WORKER || role == Role.DRIVER) && credentialBindingService.isNexIdEnabled() && !hasCredential) {
            throw new BusinessValidationException("A NexID sticker credential is required when a worker or driver creates a package");
        }

        PackageStatus initialStatus;
        PackageEventType initialEventType;
        String initialEventDesc;

        switch (role) {
            case DRIVER -> {
                initialStatus = PackageStatus.ACCEPTED;
                initialEventType = PackageEventType.ACCEPTED;
                initialEventDesc = "Package auto-accepted by driver";
            }
            case WORKER -> {
                initialStatus = PackageStatus.ORIGIN_OFFICE;
                initialEventType = PackageEventType.ORIGIN_ARRIVED;
                initialEventDesc = "Package arrived at origin office";
            }
            default -> {
                // CUSTOMER — package enters the pool, no custodian yet
                initialStatus = PackageStatus.CREATED;
                initialEventType = PackageEventType.CREATED;
                initialEventDesc = "Package created";
            }
        }

        var pkg = PackageEntity.builder()
                .deliveryType(input.deliveryType())
                .status(initialStatus)
                .creatorId(creatorId)
                .companyId(companyId)
                .companyRefId(companyRefId)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();
        packageRepo.save(pkg);

        // Workers and drivers attach a NexID sticker credential at creation;
        // binding and consumption happen atomically (a rejected credential rolls back creation).
        if ((role == Role.WORKER || role == Role.DRIVER) && hasCredential) {
            var cred = input.credential();
            var bindInput = new BindPackageCredentialInput(
                    pkg.getId(),
                    cred.credential(),
                    cred.source(),
                    cred.deviceId(),
                    cred.latitude(),
                    cred.longitude(),
                    cred.idempotencyKey() != null && !cred.idempotencyKey().isBlank()
                            ? cred.idempotencyKey()
                            : (input.idempotencyKey() != null && !input.idempotencyKey().isBlank()
                                    ? input.idempotencyKey()
                                    : pkg.getId().toString())
            );
            var bindResult = credentialBindingService.bind(creatorId, role, bindInput);
            pkg.setTrackingCode(bindResult.publicCode());
            packageRepo.save(pkg);
        }

        // Only WORKER and DRIVER become the first custodian — CUSTOMER is not a custodian
        if (role == Role.WORKER) {
            saveCustodian(pkg.getId(), creatorId, CustodianRole.WORKER);
        } else if (role == Role.DRIVER) {
            saveCustodian(pkg.getId(), creatorId, CustodianRole.DRIVER);
        }

        savePerson(pkg.getId(), input.sender());
        savePerson(pkg.getId(), input.receiver());

        saveLocation(pkg.getId(), input.origin());
        saveLocation(pkg.getId(), input.destination());

        if (input.details() != null) {
            var det = input.details();
            var detail = PackageDetailEntity.builder()
                    .packageId(pkg.getId())
                    .category(det.category())
                    .description(det.description())
                    .fragile(Boolean.TRUE.equals(det.fragile()))
                    .weight(det.weight())
                    .length(det.length())
                    .width(det.width())
                    .height(det.height())
                    .declaredValue(det.declaredValue())
                    .build();
            detailRepo.save(detail);

            if (det.media() != null) {
                for (var m : det.media()) {
                    // Link pre-uploaded media to this package by mediaId
                    try {
                        var mediaId = java.util.UUID.fromString(m.mediaId());
                        var existingMedia = mediaRepo.findById(mediaId).orElse(null);
                        if (existingMedia != null) {
                            existingMedia.setPackageId(pkg.getId());
                            mediaRepo.save(existingMedia);
                        } else {
                            log.warn("Media not found for mediaId={}, skipping", m.mediaId());
                        }
                    } catch (IllegalArgumentException e) {
                        log.warn("Invalid mediaId format: {}, skipping", m.mediaId());
                    }
                }
            }
        }

        if (role == Role.DRIVER) {
            saveCustody(pkg.getId(), "SENDER", CustodianRole.DRIVER.name(), "Auto-accepted by driver at creation");
        }

        saveEvent(pkg.getId(), initialEventType, creatorId, initialEventDesc);

        // === Optional: auto-create a transfer with this package ===
        TransferResponse transferResponse = null;
        var ruleType = input.transferRuleType();
        if (ruleType != null) {
            var createTransferInput = new CreateTransferInput(
                    List.of(pkg.getId()),
                    ruleType,
                    null, // acceptorType defaults to BOTH in TransferService
                    input.transferMatchCompanyId(),
                    input.transferMatchUserId()
            );
            transferResponse = transferService.createTransfer(creatorId, createTransferInput);
        }

        // Notify: package created
        noticeService.notifyPackageEvent(pkg, NoticeEventMapper.fromPackageStatus(pkg.getStatus()), creatorId, null);
        if (input.destination() != null && input.destination().officeLocationId() != null) {
            String pkgLabel = pkg.getTrackingCode() != null
                    ? pkg.getTrackingCode()
                    : pkg.getId().toString().substring(0, 8);
            noticeService.notifyOfficePackageEvent(pkg, NoticeEventType.PACKAGE_OFFICE_UPDATE, creatorId,
                    input.destination().officeLocationId(), "Incoming package for your office",
                    String.format("Package %s is addressed to your office for intake.", pkgLabel));
        }

        var response = new PackageCreationResponse(toResponse(pkg), transferResponse);

        // Publish to real-time subscription subscribers if a transfer was auto-created
        if (transferResponse != null) {
            AfterCommitActions.run(() -> packageTransferPublisher.publish(response));
        }

        publishPackageSnapshot(pkg);
        return response;
    }

    private void validateAllPackagesAcceptable(List<PackageEntity> packages) {
        for (var pkg : packages) {
            if (pkg.getStatus() == PackageStatus.COMPLETED || pkg.getStatus() == PackageStatus.CANCELLED) {
                throw new BusinessValidationException("Cannot accept a package with status: " + pkg.getStatus());
            }
        }
    }

    private List<PackageEntity> loadTransferPackagesInOrder(List<TransferPackageEntity> transferPackages) {
        var ids = transferPackages.stream().map(TransferPackageEntity::getPackageId).toList();
        var byId = packageRepo.findAllById(ids).stream()
                .collect(Collectors.toMap(PackageEntity::getId, Function.identity(), (first, second) -> first));
        var ordered = new ArrayList<PackageEntity>(transferPackages.size());
        for (var tp : transferPackages) {
            var pkg = byId.get(tp.getPackageId());
            if (pkg == null) {
                throw new BusinessValidationException("Package not found: " + tp.getPackageId());
            }
            ordered.add(pkg);
        }
        return ordered;
    }

    /** Trip statuses that count as a driver's current active trip. */
    private static final List<String> ACTIVE_TRIP_STATUSES = List.of("IN_PROGRESS", "SCHEDULED");
    private static final ObjectMapper VEHICLE_JSON_MAPPER = new ObjectMapper();

    /**
     * Resolves the trip a driver is working when they take custody of a package.
     *
     * <p>The tripId stays optional in the GraphQL input for worker/legacy callers.
     * When supplied, the trip is validated against the driver and its status. When
     * omitted, the driver's most recent active trip is derived from the trip mirror
     * ("driver role is matched to their active trip"). Either way, a DRIVER cannot
     * take custody without a real, active trip so the package always has context
     * to report on.
     *
     * <p>Passenger-only vehicles cannot be used for package shipping/delivery.
     */
    private CavgoTripEntity requireActiveTripForDriver(Long driverId, Long tripId) {
        CavgoTripEntity trip;
        if (tripId != null) {
            trip = cavgoTripRepo.findById(tripId)
                    .orElseThrow(() -> new BusinessValidationException("Trip not found: " + tripId));
            if (!Objects.equals(trip.getDriverId(), driverId)) {
                throw new BusinessValidationException("Trip " + tripId + " does not belong to driver " + driverId);
            }
            var status = trip.getStatus() == null ? "" : trip.getStatus().toUpperCase(Locale.ROOT);
            if (!ACTIVE_TRIP_STATUSES.contains(status)) {
                throw new BusinessValidationException("Trip " + tripId + " is not active (status=" + trip.getStatus() + ")");
            }
        } else {
            trip = ACTIVE_TRIP_STATUSES.stream()
                    .map(status -> cavgoTripRepo.findTopByDriverIdAndStatusOrderByDepartureTimeDesc(driverId, status))
                    .filter(Objects::nonNull)
                    .max(Comparator.comparing(CavgoTripEntity::getDepartureTime,
                            Comparator.nullsFirst(Comparator.naturalOrder())))
                    .orElseThrow(() -> new BusinessValidationException(
                            "Driver " + driverId + " has no active trip — cannot take custody of a package"));
        }
        validateTripVehicleCanCarryPackages(trip);
        return trip;
    }

    /**
     * Passenger-only vehicles cannot be used for shipping/cargo delivery.
     * Defaults to PASSENGER_CARGO when service type is unknown (old data/trips).
     */
    private void validateTripVehicleCanCarryPackages(CavgoTripEntity trip) {
        String serviceType = resolveTripVehicleServiceType(trip);
        if ("PASSENGER".equalsIgnoreCase(serviceType)) {
            throw new BusinessValidationException(
                    "Vehicle for trip " + trip.getTripId() + " is passenger-only and cannot be used for package shipping");
        }
    }

    private String resolveTripVehicleServiceType(CavgoTripEntity trip) {
        String vehicleJson = trip.getVehicleJson();
        if (vehicleJson == null || vehicleJson.isBlank()) {
            return "PASSENGER_CARGO";
        }
        try {
            JsonNode node = VEHICLE_JSON_MAPPER.readTree(vehicleJson);
            if (node == null || node.isNull()) {
                return "PASSENGER_CARGO";
            }
            JsonNode serviceType = node.get("serviceType");
            if (serviceType == null || serviceType.isNull()) {
                serviceType = node.get("service_type");
            }
            if (serviceType == null || serviceType.isNull() || serviceType.asText().isBlank()) {
                return "PASSENGER_CARGO";
            }
            return serviceType.asText().trim().toUpperCase(Locale.ROOT);
        } catch (Exception e) {
            return "PASSENGER_CARGO";
        }
    }

    /**
     * Writes the current trip/company context onto the package and appends an
     * immutable carrier leg so the driver → trip → vehicle → company chain
     * survives the short-lived trip mirror.
     */
    private void attachDriverContext(PackageEntity pkg, Long driverId, CavgoTripEntity trip,
                                     CustodianRole role, PackageStatus fromStatus, PackageStatus toStatus) {
        attachDriverContext(pkg, driverId, trip, userService.getCompanyIdForUser(driverId), role, fromStatus, toStatus);
    }

    private void attachDriverContext(PackageEntity pkg, Long driverId, CavgoTripEntity trip, UUID companyId,
                                     CustodianRole role, PackageStatus fromStatus, PackageStatus toStatus) {
        var now = Instant.now();

        pkg.setTripId(trip.getTripId());
        pkg.setCompanyRefId(trip.getCompanyId());
        if (companyId != null) {
            pkg.setCompanyId(companyId);
        }
        pkg.setPackageOrigin(PackageOrigin.FLEET);
        pkg.setUpdatedAt(now);
        packageRepo.save(pkg);

        carrierLegRepo.save(PackageCarrierLegEntity.builder()
                .packageId(pkg.getId())
                .driverId(driverId)
                .tripId(trip.getTripId())
                .companyId(companyId)
                .companyRefId(trip.getCompanyId())
                .vehicleId(trip.getVehicleId())
                .vehicleJson(trip.getVehicleJson())
                .custodianRole(role)
                .fromStatus(fromStatus == null ? null : fromStatus.name())
                .toStatus(toStatus == null ? null : toStatus.name())
                .linkedAt(now)
                .createdAt(now)
                .build());
    }

    /**
     * Publish a minimal package snapshot to adminaggregate after the current
     * transaction commits. Building the payload before registering the callback
     * avoids lazy-loading outside the transaction; the HTTP send itself is
     * fire-and-forget and never fails the package mutation.
     */
    private void publishPackageSnapshot(PackageEntity pkg) {
        if (!packageAggregatorSyncClient.isEnabled()) {
            return;
        }
        try {
            var legs = carrierLegRepo.findByPackageIdOrderByLinkedAtAsc(pkg.getId());
            var snapshot = new PackageAggregatorSyncClient.PackageSnapshot(
                    pkg.getId(),
                    pkg.getTrackingCode(),
                    pkg.getDeliveryType() == null ? null : pkg.getDeliveryType().name(),
                    pkg.getPackageOrigin() == null ? null : pkg.getPackageOrigin().name(),
                    pkg.getStatus() == null ? null : pkg.getStatus().name(),
                    pkg.getCompanyId(),
                    pkg.getCompanyRefId(),
                    pkg.getTripId(),
                    pkg.getCreatedAt(),
                    pkg.getUpdatedAt(),
                    legs.stream()
                            .map(leg -> new PackageAggregatorSyncClient.CarrierLeg(
                                    leg.getId(),
                                    leg.getDriverId(),
                                    leg.getTripId(),
                                    leg.getCompanyId(),
                                    leg.getCompanyRefId(),
                                    leg.getVehicleId(),
                                    leg.getLinkedAt(),
                                    leg.getFromStatus(),
                                    leg.getToStatus()))
                            .toList()
            );

            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        packageAggregatorSyncClient.publishPackage(snapshot);
                    }
                });
            } else {
                packageAggregatorSyncClient.publishPackage(snapshot);
            }
        } catch (Exception e) {
            log.warn("Failed to prepare package snapshot for aggregator: packageId={}, error={}",
                    pkg.getId(), e.getMessage());
        }
    }

    private void publishPackageSnapshots(List<PackageEntity> packages) {
        if (!packageAggregatorSyncClient.isEnabled() || packages.isEmpty()) {
            return;
        }
        try {
            var ids = packages.stream().map(PackageEntity::getId).toList();
            var legsByPackageId = carrierLegRepo.findAllByPackageIdIn(ids).stream()
                    .collect(Collectors.groupingBy(PackageCarrierLegEntity::getPackageId));
            for (var pkg : packages) {
                var legs = legsByPackageId.getOrDefault(pkg.getId(), List.of());
                var snapshot = new PackageAggregatorSyncClient.PackageSnapshot(
                        pkg.getId(),
                        pkg.getTrackingCode(),
                        pkg.getDeliveryType() == null ? null : pkg.getDeliveryType().name(),
                        pkg.getPackageOrigin() == null ? null : pkg.getPackageOrigin().name(),
                        pkg.getStatus() == null ? null : pkg.getStatus().name(),
                        pkg.getCompanyId(),
                        pkg.getCompanyRefId(),
                        pkg.getTripId(),
                        pkg.getCreatedAt(),
                        pkg.getUpdatedAt(),
                        legs.stream()
                                .map(leg -> new PackageAggregatorSyncClient.CarrierLeg(
                                        leg.getId(),
                                        leg.getDriverId(),
                                        leg.getTripId(),
                                        leg.getCompanyId(),
                                        leg.getCompanyRefId(),
                                        leg.getVehicleId(),
                                        leg.getLinkedAt(),
                                        leg.getFromStatus(),
                                        leg.getToStatus()))
                                .toList()
                );

                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            packageAggregatorSyncClient.publishPackage(snapshot);
                        }
                    });
                } else {
                    packageAggregatorSyncClient.publishPackage(snapshot);
                }
            }
        } catch (Exception e) {
            log.warn("Failed to prepare package snapshots for aggregator: count={}, error={}",
                    packages.size(), e.getMessage());
        }
    }

    /**
     * Core logic: accept a single package — update status (CREATED → ACCEPTED for
     * OPEN_ROUTE, CREATED → ORIGIN_OFFICE for FIXED_ROUTE; in-flight packages
     * keep their status and swap custodian), add custodian, record custody and event.
     * Response assembly is intentionally deferred so batch callers can build responses once.
     */
    private PackageEntity acceptPackageEntity(PackageEntity pkg, Long actorId, CustodianRole custodianRole,
                                              CavgoTripEntity driverTrip, UUID actorCompanyId) {
        // Re-validate right before mutation — guards against race conditions
        // where the package status was changed (e.g. cancelled) after
        // pre-validation but before the actual status update.
        if (pkg.getStatus() == PackageStatus.COMPLETED || pkg.getStatus() == PackageStatus.CANCELLED) {
            throw new BusinessValidationException("Cannot accept a package with status: " + pkg.getStatus());
        }

        var previousStatus = pkg.getStatus();
        var priorCustodian = custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(pkg.getId());
        PackageStatus newStatus = null;
        var effectiveCustodianRole = custodianRole;
        if (previousStatus == PackageStatus.CREATED) {
            // A DRIVER accepting from the sender directly already holds the package
            // (any delivery type) → PICKED_UP, so they can deliver or transfer onward
            // without a redundant office "pick up" step.
            // A WORKER accepting at the office: FIXED_ROUTE → ORIGIN_OFFICE,
            // OPEN_ROUTE → ACCEPTED (at office, to be handed to a driver).
            if (custodianRole == CustodianRole.DRIVER) {
                newStatus = PackageStatus.PICKED_UP;
            } else if (pkg.getDeliveryType() == DeliveryType.FIXED_ROUTE) {
                newStatus = PackageStatus.ORIGIN_OFFICE;
            } else {
                newStatus = PackageStatus.ACCEPTED;
            }
            validationService.validateTransition(pkg.getStatus(), newStatus, pkg.getDeliveryType());
            pkg.setStatus(newStatus);
        } else if (custodianRole == CustodianRole.WORKER
                && pkg.getDeliveryType() == DeliveryType.FIXED_ROUTE
                && priorCustodian.map(c -> c.getRole() == CustodianRole.DRIVER).orElse(false)
                && (previousStatus == PackageStatus.PICKED_UP || previousStatus == PackageStatus.IN_TRANSIT)) {
            // A DRIVER transferred an in-flight FIXED_ROUTE package to the office and
            // the office accepted it: the package has now physically arrived at that
            // office → DESTINATION_OFFICE. The accepting worker is recorded under an
            // OFFICE custody row (same convention as marking arrival via updateStatus),
            // so any office staff can run the delivery leg.
            newStatus = PackageStatus.DESTINATION_OFFICE;
            validationService.validateTransition(previousStatus, newStatus, pkg.getDeliveryType());
            pkg.setStatus(newStatus);
            // Custody role OFFICE (not WORKER) — mirrors updateCustodianForStatus's
            // DESTINATION_OFFICE handling so all office staff can see the package.
            effectiveCustodianRole = CustodianRole.OFFICE;
        } else if (custodianRole == CustodianRole.WORKER
                && pkg.getDeliveryType() == DeliveryType.FIXED_ROUTE
                && (previousStatus == PackageStatus.DESTINATION_OFFICE || previousStatus == PackageStatus.READY_FOR_COLLECTION)) {
            // Package is already office-held (e.g. handed between office staff) — record
            // the acceptor under an OFFICE row too, not a private WORKER row, so every
            // office worker keeps seeing and acting on it.
            effectiveCustodianRole = CustodianRole.OFFICE;
        }
        if (driverTrip != null) {
            attachDriverContext(pkg, actorId, driverTrip, actorCompanyId, effectiveCustodianRole, previousStatus, newStatus);
        } else {
            pkg.setUpdatedAt(Instant.now());
            packageRepo.save(pkg);
        }

        // Notify previous custodian (if any) that they've been replaced
        priorCustodian.ifPresent(prev -> {
            if (!prev.getUserId().equals(actorId)) {
                noticeService.notifyPackageCustodianRemoved(pkg, prev.getUserId(), actorId);
            }
        });

        saveCustodian(pkg.getId(), actorId, effectiveCustodianRole);

        // Notify: package status changed + custodian assigned
        var notifyStatus = newStatus != null ? newStatus : PackageStatus.ACCEPTED;
        noticeService.notifyPackageEvent(pkg, NoticeEventMapper.fromPackageStatus(notifyStatus), actorId, previousStatus);
        noticeService.notifyPackageEvent(pkg, NoticeEventType.PACKAGE_CUSTODIAN_ASSIGNED, actorId, previousStatus);

        var fromEntity = priorCustodian
                .map(c -> c.getRole().name())
                .orElse("SENDER");
        saveCustody(pkg.getId(), fromEntity, effectiveCustodianRole.name(),
                "Accepted by " + effectiveCustodianRole.name().toLowerCase());
        saveEvent(pkg.getId(), mapStatusToEvent(notifyStatus), actorId, "Package accepted");

        return pkg;
    }

    @Transactional
    public TransferAcceptResult acceptPackageByTransfer(Long actorId, UUID transferId, String transferCode) {
        return acceptPackageByTransfer(actorId, transferId, transferCode, null);
    }

    @Transactional
    public TransferAcceptResult acceptPackageByTransfer(Long actorId, UUID transferId, String transferCode, Long tripId) {
        return acceptPackageByTransfer(actorId, transferId, transferCode, tripId, null);
    }

    @Transactional
    public TransferAcceptResult acceptPackageByTransfer(Long actorId, UUID transferId, String transferCode, Long tripId,
                                                        AcceptTransferCredentialInput credentialInput) {
        // Find and validate the transfer (with pessimistic lock to prevent race conditions)
        var transferEntity = transferService.getTransferEntityWithLock(transferId);

        if (transferEntity.getRuleType() == TransferRuleType.CONFIRM) {
            throw new BusinessValidationException("CONFIRM transfers must use acceptTransfer (CONFIRM mode) then confirmTransfer");
        }
        if (transferEntity.getStatus() == TransferStatus.DONE) {
            // A lost response can make the client retry acceptTransfer. If this
            // actor is already the current custodian of every package in the
            // transfer, replay the result without re-mutating anything.
            var existingLinks = transferPackageRepo.findByTransferId(transferId);
            var existingPackages = loadTransferPackagesInOrder(existingLinks);
            boolean acceptedByActor = !existingPackages.isEmpty() && existingPackages.stream()
                    .allMatch(pkg -> custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(pkg.getId())
                            .map(custodian -> Objects.equals(custodian.getUserId(), actorId))
                            .orElse(false));
            if (acceptedByActor) {
                log.info("acceptPackageByTransfer: idempotent replay actorId={}, transferId={}", actorId, transferId);
                var replayResponses = toResponses(existingPackages).stream()
                        .map(AcceptOfferResponse::new)
                        .toList();
                var replayTransfer = transferService.toResponse(transferEntity, existingLinks, null);
                return new TransferAcceptResult(replayTransfer, replayResponses);
            }
        }
        if (transferEntity.getStatus() != TransferStatus.PENDING) {
            throw new BusinessValidationException("Transfer is not open for acceptance (status=" + transferEntity.getStatus() + ")");
        }

        // If SECURE, verify the transfer code
        if (transferEntity.getRuleType() == TransferRuleType.SECURE) {
            if (transferCode == null || transferCode.isBlank()) {
                throw new BusinessValidationException("Transfer code is required for SECURE transfers");
            }
            var hash = hashCode(transferCode);
            if (!hash.equals(transferEntity.getTransferCodeHash())) {
                throw new BusinessValidationException("Invalid transfer code");
            }
        }

        // Determine role from the JWT token
        var actorRole = SecurityUtils.getCurrentUserRole();
        if (transferEntity.getAcceptorType() == TransferAcceptorType.DRIVER && SecurityUtils.hasAuthorityRole(Role.DRIVER)) {
            actorRole = Role.DRIVER;
        } else if (transferEntity.getAcceptorType() == TransferAcceptorType.WORKER && SecurityUtils.hasAuthorityRole(Role.WORKER)) {
            actorRole = Role.WORKER;
        } else if (tripId != null && SecurityUtils.hasAuthorityRole(Role.DRIVER)) {
            actorRole = Role.DRIVER;
        }
        validationService.validateAcceptor(actorId, actorRole);
        final var eventRole = actorRole;

        // Validate that the acceptor's role matches the transfer's acceptorType
        validationService.validateAcceptorType(transferEntity.getAcceptorType(), actorRole, transferId);

        var custodianRole = actorRole == Role.DRIVER ? CustodianRole.DRIVER : CustodianRole.WORKER;

        // Get all packages in the transfer
        var transferPackages = transferPackageRepo.findByTransferId(transferId);
        if (transferPackages.isEmpty()) {
            throw new BusinessValidationException("Transfer has no packages");
        }

        var packages = loadTransferPackagesInOrder(transferPackages);

        // ★ Pre-validate ALL packages before accepting any (fail-fast)
        validateAllPackagesAcceptable(packages);

        var driverTrip = custodianRole == CustodianRole.DRIVER
                ? requireActiveTripForDriver(actorId, tripId)
                : null;
        var actorCompanyId = driverTrip != null ? userService.getCompanyIdForUser(actorId) : null;

        // Accept all packages (mutations/notices) without per-package response assembly.
        var acceptedPackages = new ArrayList<PackageEntity>(packages.size());
        for (var pkg : packages) {
            acceptedPackages.add(acceptPackageEntity(pkg, actorId, custodianRole, driverTrip, actorCompanyId));
        }

        // Bind and burn the physical sticker in the same transaction as
        // acceptance. A rejected NexID credential rolls the acceptance back.
        if (credentialInput != null) {
            UUID bindPackageId = resolveCredentialPackageId(credentialInput, packages);
            var bindInput = new BindPackageCredentialInput(
                    bindPackageId,
                    credentialInput.credential(),
                    credentialInput.source(),
                    credentialInput.deviceId(),
                    credentialInput.latitude(),
                    credentialInput.longitude(),
                    credentialInput.idempotencyKey());
            var bindResult = credentialBindingService.bind(actorId, actorRole, bindInput);
            for (var acceptedPkg : acceptedPackages) {
                if (acceptedPkg.getId().equals(bindPackageId)) {
                    acceptedPkg.setTrackingCode(bindResult.publicCode());
                }
            }
        }

        // Complete the transfer
        transferEntity.setStatus(TransferStatus.DONE);
        // Persist the derived trip too, not just a caller-supplied ID, so the
        // transfer record stays consistent with packages/carrier legs.
        if (driverTrip != null) {
            transferEntity.setTripId(driverTrip.getTripId());
        }
        transferEntity.setUpdatedAt(Instant.now());
        transferService.saveTransferEntity(transferEntity);

        // Notify: transfer completed — the acceptor already knows they accepted,
        // so only the transfer creator is informed their transfer is done.
        noticeService.notifyTransferEvent(transferEntity,
                NoticeEventMapper.fromTransferStatus(TransferStatus.DONE), actorId, TransferStatus.PENDING);

        // Batch-build responses once for all accepted packages.
        var packageResponses = toResponses(acceptedPackages);
        var acceptResults = new ArrayList<AcceptOfferResponse>(packageResponses.size());
        for (var pkgResp : packageResponses) {
            acceptResults.add(new AcceptOfferResponse(pkgResp));
            // Broadcast OfferClaimedEvent only after commit so a rollback cannot
            // make subscribers see a package as taken when it was never accepted.
            AfterCommitActions.run(() -> offerClaimedPublisher.publish(new OfferClaimedEvent(
                    pkgResp.id(),
                    pkgResp.trackingCode(),
                    transferId,
                    actorId,
                    eventRole.name(),
                    Instant.now().toString()
            )));
        }

        publishPackageSnapshots(acceptedPackages);

        var transferResp = transferService.toResponse(transferEntity, transferPackages, null);

        return new TransferAcceptResult(transferResp, acceptResults);
    }

    private static UUID resolveCredentialPackageId(AcceptTransferCredentialInput input,
                                                   List<PackageEntity> packages) {
        if (input.packageId() != null) {
            UUID requested = input.packageId();
            boolean belongs = packages.stream().anyMatch(pkg -> requested.equals(pkg.getId()));
            if (!belongs) {
                throw new BusinessValidationException("Credential package is not part of this transfer");
            }
            return requested;
        }
        if (packages.size() != 1) {
            throw new BusinessValidationException(
                    "Credential packageId is required when a transfer contains multiple packages");
        }
        return packages.get(0).getId();
    }

    @Transactional
    public List<PackageResponse> acceptPackagesForTransferConfirmation(Long requestorId, UUID transferId) {
        return acceptPackagesForTransferConfirmation(requestorId, transferId, null);
    }

    /**
     * Accepts all packages in a transfer as part of the CONFIRM flow.
     * Called by TransferService.confirmTransfer() when the owner confirms.
     * The requestor (who previously called requestTransfer) becomes the custodian.
     */
    @Transactional
    public List<PackageResponse> acceptPackagesForTransferConfirmation(Long requestorId, UUID transferId, Long tripId) {
        log.info("acceptPackagesForTransferConfirmation: requestorId={}, transferId={}, tripId={}", requestorId, transferId, tripId);

        // The requestor must exist and be ACTIVE
        var requestor = userRepository.findById(requestorId)
                .orElseThrow(() -> new BusinessValidationException("Requestor not found: " + requestorId));
        if (requestor.getStatus() != com.gocavgo.delivary.enums.user.UserStatus.ACTIVE) {
            throw new BusinessValidationException("Requestor is not ACTIVE");
        }

        // Resolve the requestor's role from their profile to determine custodian role.
        var custodianRole = resolveRequestorCustodianRole(requestorId);

        // Get all packages in the transfer
        var transferPackages = transferPackageRepo.findByTransferId(transferId);
        if (transferPackages.isEmpty()) {
            throw new BusinessValidationException("Transfer has no packages");
        }

        var packages = loadTransferPackagesInOrder(transferPackages);

        // ★ Pre-validate ALL packages before accepting any (fail-fast)
        validateAllPackagesAcceptable(packages);

        var driverTrip = custodianRole == CustodianRole.DRIVER
                ? requireActiveTripForDriver(requestorId, tripId)
                : null;
        var actorCompanyId = driverTrip != null ? userService.getCompanyIdForUser(requestorId) : null;

        // The trip may have been derived from the driver's active trip rather
        // than supplied by the caller — write it back to the transfer record.
        if (driverTrip != null) {
            transferRepo.findById(transferId).ifPresent(transfer -> {
                transfer.setTripId(driverTrip.getTripId());
                transferRepo.save(transfer);
            });
        }

        // Accept all packages (mutations/notices) without per-package response assembly.
        var acceptedPackages = new ArrayList<PackageEntity>(packages.size());
        for (var pkg : packages) {
            acceptedPackages.add(acceptPackageEntity(pkg, requestorId, custodianRole, driverTrip, actorCompanyId));
        }

        // Batch-build responses once for all accepted packages.
        var results = toResponses(acceptedPackages);
        for (var pkgResp : results) {
            // Broadcast OfferClaimedEvent only after commit so a rollback cannot
            // make subscribers see a package as taken when it was never accepted.
            AfterCommitActions.run(() -> offerClaimedPublisher.publish(new OfferClaimedEvent(
                    pkgResp.id(),
                    pkgResp.trackingCode(),
                    transferId,
                    requestorId,
                    custodianRole.name(),
                    Instant.now().toString()
            )));
        }

        publishPackageSnapshots(acceptedPackages);

        return results;
    }

    /**
     * Resolves a user's custodian role from their profile.
     * Checks driver profile → DRIVER, worker profile → WORKER, otherwise → RECEIVER.
     * Used by CONFIRM transfer confirmation where the requestor is not the JWT caller.
     */
    private CustodianRole resolveRequestorCustodianRole(Long userId) {
        // Check driver profile first
        if (driverProfileRepo.findByUserId(userId).isPresent()) {
            return CustodianRole.DRIVER;
        }
        // Check worker profile
        if (workerProfileRepo.findByUserId(userId).isPresent()) {
            return CustodianRole.WORKER;
        }
        // No profile → CUSTOMER receiving their own package
        return CustodianRole.RECEIVER;
    }

    /**
     * Validates the actor is an active WORKER or DRIVER and returns their role.
     * Used by TransferService for CONFIRM mode validation.
     */
    @Transactional(readOnly = true)
    public com.gocavgo.delivary.enums.user.Role validateAndGetAcceptorRole(Long actorId) {
        var role = SecurityUtils.getCurrentUserRole();
        validationService.validateAcceptor(actorId, role);
        return role;
    }

    /**
     * Initiates delivery for a package: transitions it to PENDING_CONFIRMATION,
     * generates a one-time delivery code, and publishes that code to the
     * package's people (sender/receiver) ONLY via their notice feed. Custodians
     * (workers/drivers) never receive the code — the mutation returns a null
     * code so confirmation can only be completed by the party the code was
     * issued to (or by someone they shared it with). Only the current
     * custodian (an active WORKER/DRIVER) or trusted office staff can initiate
     * — the office must be able to run the delivery leg for packages it
     * received from a driver (custody row is role OFFICE).
     */
    @Transactional
    public DeliveryCodeResult initiateDelivery(Long actorId, UUID packageId) {
        var pkg = packageRepo.findById(packageId)
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + packageId));

        var role = SecurityUtils.getCurrentUserRole();
        validationService.validateAcceptor(actorId, role);
        validateDeliveryActor(pkg, actorId);
        validationService.validateTransition(pkg.getStatus(), PackageStatus.PENDING_CONFIRMATION, pkg.getDeliveryType());

        var previousStatus = pkg.getStatus();
        var rawCode = generateDeliveryCode();
        saveDeliveryCode(pkg.getId(), rawCode);

        applyTransition(pkg, actorId, PackageStatus.PENDING_CONFIRMATION, "Delivery initiated");

        // Publish the status change + delivery code to the sender and receiver ONLY via
        // notices (applyTransition skips its generic notice for this status to avoid a
        // duplicate). Custodians never receive this notice — they initiated it.
        // The client picks it up through Supabase Realtime on notice_viewers → notice payload.
        noticeService.notifyDeliveryCodeIssued(pkg, rawCode, actorId, previousStatus);

        log.info("initiateDelivery: package={}, delivery code issued", packageId);
        // The code is NOT returned to the initiating custodian — it is delivered
        // to the sender/receiver through the notice feed only.
        return new DeliveryCodeResult(toResponse(pkg), null);
    }

    /**
     * Confirms delivery of a package that is awaiting confirmation. The caller
     * must present the delivery code and must be the sender, the receiver, or
     * the custodian who initiated the delivery. Transitions to DELIVERED.
     */
    @Transactional
    public PackageResponse confirmDelivery(Long actorId, UUID packageId, String deliveryCode) {
        return confirmDelivery(actorId, packageId, deliveryCode, null);
    }

    /**
     * Confirms delivery and optionally attaches an uploaded proof photo. The
     * proof value is the mediaId returned by POST /api/files/upload; it is
     * stored as storage keys on the package so it never leaks through the
     * ordinary package media carousel.
     */
    @Transactional
    public PackageResponse confirmDelivery(Long actorId, UUID packageId, String deliveryCode,
                                           String proofPhotoMediaId) {
        var pkg = packageRepo.findById(packageId)
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + packageId));

        if (pkg.getStatus() != PackageStatus.PENDING_CONFIRMATION) {
            throw new BusinessValidationException("Package is not awaiting delivery confirmation (status=" + pkg.getStatus() + ")");
        }

        validateConfirmingActor(pkg, actorId);
        verifyDeliveryCode(pkg.getId(), deliveryCode);

        if (proofPhotoMediaId != null && !proofPhotoMediaId.isBlank()) {
            applyProofPhoto(pkg, resolveProofPhotoMedia(proofPhotoMediaId));
        }

        return applyTransition(pkg, actorId, PackageStatus.DELIVERED, "Delivery confirmed");
    }

    /**
     * Attaches or replaces a proof-of-delivery photo for 5 minutes after the
     * DELIVERED transition. Only the driver/worker who handled the package may
     * call this; the DTO URL is later masked by the GraphQL field resolver.
     */
    @Transactional
    public PackageResponse attachDeliveryProofPhoto(Long actorId, UUID packageId, String proofPhotoMediaId) {
        return attachDeliveryProofPhoto(actorId, packageId, proofPhotoMediaId, Instant.now());
    }

    @Transactional
    public PackageResponse attachDeliveryProofPhoto(Long actorId, UUID packageId, String proofPhotoMediaId,
                                                    Instant now) {
        var pkg = packageRepo.findById(packageId)
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + packageId));

        if (pkg.getStatus() != PackageStatus.DELIVERED && pkg.getStatus() != PackageStatus.COMPLETED) {
            throw new BusinessValidationException("Proof photos can only be added after delivery");
        }
        validateProofActor(pkg, actorId);

        var deliveredAt = resolveDeliveredAt(pkg);
        if (!DeliveryWindowUtil.isWithin(deliveredAt, now, DeliveryWindowUtil.PROOF_PHOTO_WINDOW)) {
            throw new BusinessValidationException("Proof photos can only be added within 5 minutes of delivery");
        }

        var oldMediaId = pkg.getProofPhotoMediaId();
        applyProofPhoto(pkg, resolveProofPhotoMedia(proofPhotoMediaId));
        packageRepo.save(pkg);

        if (oldMediaId != null && !oldMediaId.equals(pkg.getProofPhotoMediaId())) {
            deleteProofMedia(oldMediaId);
        }
        return toResponse(pkg);
    }

    /** True when the authenticated user may see this package's proof photo. */
    public boolean canViewProofPhoto(UUID packageId, Long actorId, Role role) {
        if (actorId == null || packageId == null) return false;
        if (role == Role.ADMIN || role == Role.SUPER_ADMIN || role == Role.WORKER) return true;

        var pkg = packageRepo.findById(packageId).orElse(null);
        if (pkg == null) return false;
        if (pkg.getCreatorId() != null && pkg.getCreatorId().equals(actorId)) return true;

        var isPerson = personRepo.findByPackageId(packageId).stream()
                .anyMatch(p -> p.getUserId() != null && p.getUserId().equals(actorId));
        if (isPerson) return true;

        var isDriver = carrierLegRepo.findByPackageIdOrderByLinkedAtDesc(packageId).stream()
                .anyMatch(leg -> actorId.equals(leg.getDriverId()));
        if (isDriver) return true;

        return custodianRepo.findByPackageId(packageId).stream()
                .anyMatch(c -> c.getUserId() != null && c.getUserId().equals(actorId));
    }

    /**
     * Regenerates the delivery code for a package. Only allowed while the
     * package is in PENDING_CONFIRMATION and only for the current custodian.
     * The previous code is invalidated by overwriting its hash.
     */
    @Transactional
    public DeliveryCodeResult regenerateDeliveryCode(Long actorId, UUID packageId) {
        var pkg = packageRepo.findById(packageId)
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + packageId));

        if (pkg.getStatus() != PackageStatus.PENDING_CONFIRMATION) {
            throw new BusinessValidationException("Delivery code can only be regenerated while the package is PENDING_CONFIRMATION (status=" + pkg.getStatus() + ")");
        }

        var role = SecurityUtils.getCurrentUserRole();
        validationService.validateAcceptor(actorId, role);
        validateDeliveryActor(pkg, actorId);

        var previousStatus = pkg.getStatus();
        var rawCode = generateDeliveryCode();
        saveDeliveryCode(pkg.getId(), rawCode);
        noticeService.notifyDeliveryCodeIssued(pkg, rawCode, actorId, previousStatus);

        log.info("regenerateDeliveryCode: package={}, delivery code reissued", packageId);
        return new DeliveryCodeResult(toResponse(pkg), null);
    }

    @Transactional
    public PackageResponse assignDriver(AssignDriverInput input) {
        var pkg = packageRepo.findById(input.packageId())
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + input.packageId()));

        // Guard: cannot assign a driver to a package that is already completed or cancelled
        if (pkg.getStatus() == PackageStatus.COMPLETED || pkg.getStatus() == PackageStatus.CANCELLED) {
            throw new BusinessValidationException("Cannot assign a driver to a package with status: " + pkg.getStatus());
        }

        // The assigner must be a WORKER/ADMIN/SUPER_ADMIN or the driver assigning themselves
        var assignerRole = SecurityUtils.getCurrentUserRole();
        validationService.validateAssigner(input.assignedBy(), assignerRole);
        validationService.validateDriver(input.driverId());
        var driverTrip = requireActiveTripForDriver(input.driverId(), input.tripId());

        // The assigner must hold current custody (or be trusted office staff) —
        // replaces the old one-time handover-token proof.
        validateAssignerHoldsCustody(pkg, input.assignedBy());

        // For FIXED_ROUTE: ORIGIN_OFFICE → ASSIGNED_DRIVER is the valid transition
        // For OPEN_ROUTE: no status change at assign time (ACCEPTED → driver picks up via PICKED_UP)
        var previousStatus = pkg.getStatus();
        if (pkg.getDeliveryType() == DeliveryType.FIXED_ROUTE) {
            validationService.validateTransition(pkg.getStatus(), PackageStatus.ASSIGNED_DRIVER, pkg.getDeliveryType());
            pkg.setStatus(PackageStatus.ASSIGNED_DRIVER);
        }
        attachDriverContext(pkg, input.driverId(), driverTrip, userService.getCompanyIdForUser(input.driverId()),
                CustodianRole.DRIVER, previousStatus, pkg.getStatus());

        var priorCustodian = custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(pkg.getId());

        // Notify previous custodian (if any) that they've been replaced
        priorCustodian.ifPresent(prev -> {
            if (!prev.getUserId().equals(input.driverId())) {
                noticeService.notifyPackageCustodianRemoved(pkg, prev.getUserId(), input.assignedBy());
            }
        });

        saveCustodian(pkg.getId(), input.driverId(), CustodianRole.DRIVER);

        // Notify: custodian assigned + status change if FIXED_ROUTE
        noticeService.notifyPackageEvent(pkg, NoticeEventType.PACKAGE_CUSTODIAN_ASSIGNED, input.assignedBy(), previousStatus);
        if (pkg.getDeliveryType() == DeliveryType.FIXED_ROUTE) {
            noticeService.notifyPackageEvent(pkg, NoticeEventMapper.fromPackageStatus(PackageStatus.ASSIGNED_DRIVER), input.assignedBy(), previousStatus);
        }

        var now = Instant.now();
        var assignment = PackageAssignmentEntity.builder()
                .packageId(pkg.getId())
                .driverId(input.driverId())
                .assignedBy(input.assignedBy())
                .assignedAt(now)
                .batchId(input.batchId())
                .acceptedAt(input.acceptedAt() != null ? input.acceptedAt() : now)
                .objectionDeadline(input.objectionDeadline() != null
                        ? input.objectionDeadline()
                        : now.plusSeconds(DriverAssignmentFlowService.OBJECTION_WINDOW_MINUTES * 60L))
                .notes(input.notes())
                .build();
        assignmentRepo.save(assignment);

        // fromEntity: use the prior custodian's role; if none yet, use SENDER
        var fromEntity = priorCustodian
                .map(c -> c.getRole().name())
                .orElse("SENDER");
        saveCustody(pkg.getId(), fromEntity, CustodianRole.DRIVER.name(), "Driver assigned");
        saveEvent(pkg.getId(), PackageEventType.ASSIGNED, input.assignedBy(),
                "Driver assigned: " + input.driverId());

        publishPackageSnapshot(pkg);
        return toResponse(pkg);
    }

    /**
     * Destination-office intake: a worker takes custody directly from the driver
     * without waiting for a driver-created transfer. The package becomes
     * DESTINATION_OFFICE and is held under OFFICE custody so all office staff can
     * continue the delivery leg.
     */
    @Transactional
    public PackageResponse claimFromDriver(UUID packageId, Long workerId, UUID officeLocationId) {
        var pkg = packageRepo.findById(packageId)
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + packageId));

        var priorCustodian = custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(packageId)
                .orElseThrow(() -> new BusinessValidationException(
                        "Package " + packageId + " has no current custodian"));
        if (priorCustodian.getRole() != CustodianRole.DRIVER) {
            throw new BusinessValidationException(
                    "Package " + packageId + " is not currently held by a driver");
        }

        var previousStatus = pkg.getStatus();
        if (!List.of(PackageStatus.ASSIGNED_DRIVER, PackageStatus.PICKED_UP,
                PackageStatus.IN_TRANSIT, PackageStatus.DESTINATION_OFFICE).contains(previousStatus)) {
            throw new BusinessValidationException(
                    "Cannot claim a package with status: " + previousStatus);
        }

        if (previousStatus != PackageStatus.DESTINATION_OFFICE) {
            validationService.validateTransition(previousStatus, PackageStatus.DESTINATION_OFFICE,
                    pkg.getDeliveryType());
            pkg.setStatus(PackageStatus.DESTINATION_OFFICE);
        }
        pkg.setUpdatedAt(Instant.now());
        packageRepo.save(pkg);

        if (!priorCustodian.getUserId().equals(workerId)) {
            noticeService.notifyPackageCustodianRemoved(pkg, priorCustodian.getUserId(), workerId);
        }
        saveCustodian(packageId, workerId, CustodianRole.OFFICE);
        saveCustody(packageId, priorCustodian.getRole().name(), CustodianRole.OFFICE.name(),
                "Claimed by destination office" + (officeLocationId != null ? " " + officeLocationId : ""));
        saveEvent(packageId, PackageEventType.DESTINATION_ARRIVED, workerId,
                "Claimed by destination office without driver transfer");

        noticeService.notifyPackageEvent(pkg, NoticeEventType.PACKAGE_DESTINATION_OFFICE, workerId, previousStatus);
        noticeService.notifyPackageEvent(pkg, NoticeEventType.PACKAGE_CUSTODIAN_ASSIGNED, workerId, previousStatus);

        publishPackageSnapshot(pkg);
        return toResponse(pkg);
    }

    @Transactional
    public PackageResponse updateStatus(UpdatePackageStatusInput input) {
        var pkg = packageRepo.findById(input.packageId())
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + input.packageId()));

        validationService.validateTransition(pkg.getStatus(), input.status(), pkg.getDeliveryType());

        if (input.status() == PackageStatus.PENDING_CONFIRMATION) {
            throw new BusinessValidationException("PENDING_CONFIRMATION must be set via the initiateDelivery mutation");
        }
        if (input.status() == PackageStatus.DELIVERED) {
            throw new BusinessValidationException("DELIVERED must be set via the confirmDelivery mutation with the delivery code");
        }

        // The actor must hold current custody (or be trusted office staff) —
        // replaces the old one-time handover-token proof on PICKED_UP.
        validateStatusActor(pkg, input.actorId());

        return applyTransition(pkg, input.actorId(), input.status(), input.notes());
    }

    /**
     * Shared core of every status transition: persists the new status, updates
     * the custody chain, emits the package event notice, appends the event and
     * returns the package response. Callers are responsible for validating the
     * transition and any codes/tokens beforehand.
     */
    private PackageResponse applyTransition(PackageEntity pkg, Long actorId, PackageStatus status,
                                            String notes) {
        var previousStatus = pkg.getStatus();
        var now = Instant.now();
        pkg.setStatus(status);
        pkg.setUpdatedAt(now);
        if (status == PackageStatus.DELIVERED && pkg.getDeliveredAt() == null) {
            pkg.setDeliveredAt(now);
        }
        packageRepo.save(pkg);

        updateCustodianForStatus(pkg, actorId);

        // Notify: package status change. PENDING_CONFIRMATION is excluded — its notice
        // (status change + delivery code) is sent by notifyDeliveryCodeIssued.
        if (status != PackageStatus.PENDING_CONFIRMATION) {
            noticeService.notifyPackageEvent(pkg, NoticeEventMapper.fromPackageStatus(status), actorId, previousStatus);
        }

        var eventType = mapStatusToEvent(status);
        saveEvent(pkg.getId(), eventType, actorId,
                notes != null ? notes : "Status: " + status);

        publishPackageSnapshot(pkg);
        return toResponse(pkg);
    }

    /**
     * Updates custody to match the new package status.
     */
    private void updateCustodianForStatus(PackageEntity pkg, Long actorId) {
        var currentCustodian = custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(pkg.getId());

        // Notify previous custodian when they are being replaced (applies in cases below)
        Runnable notifyRemoved = () -> currentCustodian.ifPresent(prev -> {
            if (!prev.getUserId().equals(actorId)) {
                noticeService.notifyPackageCustodianRemoved(pkg, prev.getUserId(), actorId);
            }
        });

        switch (pkg.getStatus()) {
            case PICKED_UP -> {
                notifyRemoved.run();
                saveCustodian(pkg.getId(), actorId, CustodianRole.DRIVER);
                if (currentCustodian.isPresent()) {
                    saveCustody(pkg.getId(), currentCustodian.get().getRole().name(), CustodianRole.DRIVER.name(),
                            "Picked up by driver");
                }
            }
            case IN_TRANSIT -> {
                notifyRemoved.run();
                saveCustodian(pkg.getId(), actorId, CustodianRole.DRIVER);
                if (currentCustodian.isPresent()) {
                    saveCustody(pkg.getId(), currentCustodian.get().getRole().name(), CustodianRole.DRIVER.name(),
                            "In transit");
                }
            }
            case ORIGIN_OFFICE -> {
                notifyRemoved.run();
                saveCustodian(pkg.getId(), actorId, CustodianRole.WORKER);
                if (currentCustodian.isPresent()) {
                    saveCustody(pkg.getId(), currentCustodian.get().getRole().name(), CustodianRole.WORKER.name(),
                            "Arrived at origin office");
                }
            }
            case DESTINATION_OFFICE -> {
                notifyRemoved.run();
                saveCustodian(pkg.getId(), actorId, CustodianRole.OFFICE);
                if (currentCustodian.isPresent()) {
                    saveCustody(pkg.getId(), currentCustodian.get().getRole().name(), CustodianRole.OFFICE.name(),
                            "Arrived at destination office");
                }
            }
            case READY_FOR_COLLECTION -> {
                if (currentCustodian.isPresent()) {
                    saveCustody(pkg.getId(), currentCustodian.get().getRole().name(), CustodianRole.OFFICE.name(),
                            "Ready for collection");
                }
            }
            case PENDING_CONFIRMATION -> {
                // No new custodian — the package stays with the current custodian
                // while the delivery code is awaiting confirmation.
                if (currentCustodian.isPresent()) {
                    saveCustody(pkg.getId(), currentCustodian.get().getRole().name(), currentCustodian.get().getRole().name(),
                            "Delivery initiated, awaiting confirmation");
                }
            }
            case DELIVERED -> {
                // The driver completes delivery — custody passes to RECEIVER (the recipient person).
                // We record the custody transfer but do NOT add a custodian row for the receiver
                // because the receiver is tracked in package_people, not package_custodians.
                if (currentCustodian.isPresent()) {
                    saveCustody(pkg.getId(), currentCustodian.get().getRole().name(), CustodianRole.RECEIVER.name(),
                            "Delivered to receiver");
                }
            }
            case COMPLETED -> {
                if (currentCustodian.isPresent()) {
                    saveCustody(pkg.getId(), currentCustodian.get().getRole().name(), "COMPLETED",
                            "Package completed");
                }
            }
            case CANCELLED -> {
                // No new custodian on cancellation — the package is simply closed.
                // Record where it was when cancelled.
                if (currentCustodian.isPresent()) {
                    saveCustody(pkg.getId(), currentCustodian.get().getRole().name(), "CANCELLED",
                            "Package cancelled");
                } else {
                    saveCustody(pkg.getId(), "SENDER", "CANCELLED", "Package cancelled before pickup");
                }
            }
            default -> {
                // no custody change
            }
        }
    }

    @Transactional
    public PackageResponse assignPackageCompany(AssignPackageCompanyInput input) {
        var pkg = packageRepo.findById(input.packageId())
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + input.packageId()));

        // A non-admin may only attach a package to their own company.
        var callerId = SecurityUtils.getCurrentUserId();
        var callerCompanyId = callerId == null ? null : userService.getCompanyIdForUser(callerId);
        if (!SecurityUtils.hasAnyRole(Role.ADMIN, Role.SUPER_ADMIN)
                && !Objects.equals(callerCompanyId, input.companyId())) {
            throw new BusinessValidationException("Cannot assign a package to a company you do not belong to");
        }

        pkg.setCompanyId(input.companyId());
        pkg.setPackageOrigin(PackageOrigin.FLEET);
        if (pkg.getTripId() != null) {
            cavgoTripRepo.findById(pkg.getTripId()).ifPresent(t -> pkg.setCompanyRefId(t.getCompanyId()));
        }
        pkg.setUpdatedAt(Instant.now());
        packageRepo.save(pkg);
        publishPackageSnapshot(pkg);
        return toResponse(pkg);
    }

    @Transactional
    public PackageResponse assignPackageTrip(AssignPackageTripInput input) {
        var pkg = packageRepo.findById(input.packageId())
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + input.packageId()));

        var currentDriverId = custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(pkg.getId())
                .filter(c -> c.getRole() == CustodianRole.DRIVER)
                .map(com.gocavgo.delivary.entity.delivery.PackageCustodianEntity::getUserId)
                .orElse(null);

        if (currentDriverId != null) {
            // Repair path: keep the link consistent with the package's current driver.
            var trip = requireActiveTripForDriver(currentDriverId, input.tripId());
            attachDriverContext(pkg, currentDriverId, trip, userService.getCompanyIdForUser(currentDriverId),
                    CustodianRole.DRIVER, pkg.getStatus(), pkg.getStatus());
        } else {
            if (!SecurityUtils.hasAnyRole(Role.ADMIN, Role.SUPER_ADMIN)) {
                throw new BusinessValidationException("Only admins may set a trip on a package with no driver");
            }
            pkg.setTripId(input.tripId());
            pkg.setUpdatedAt(Instant.now());
            packageRepo.save(pkg);
        }
        publishPackageSnapshot(pkg);
        return toResponse(pkg);
    }

    /**
     * The actor performing a status transition must hold current custody of the
     * package, or be trusted office staff (WORKER/ADMIN/SUPER_ADMIN) acting on
     * the office's behalf. Replaces the old one-time handover-token proof.
     */
    private void validateStatusActor(PackageEntity pkg, Long actorId) {
        var isCustodian = custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(pkg.getId())
                .map(c -> c.getUserId().equals(actorId))
                .orElse(false);
        if (isCustodian) return;

        // Role is verified from the JWT token, not the database.
        var role = SecurityUtils.getCurrentUserRole();
        if (role == Role.WORKER || role == Role.ADMIN || role == Role.SUPER_ADMIN) return;

        throw new BusinessValidationException("Only the current custodian or office staff can update this package's status");
    }

    /**
     * The driver-assign target check: the assigner must hold current custody of
     * the package, or be trusted office staff (WORKER/ADMIN/SUPER_ADMIN) acting
     * on the office's behalf. Replaces the old one-time handover-token proof.
     */
    private void validateAssignerHoldsCustody(PackageEntity pkg, Long assignerId) {
        // Role is verified from the JWT token, not the database.
        var role = SecurityUtils.getCurrentUserRole();
        if (role == Role.WORKER || role == Role.ADMIN || role == Role.SUPER_ADMIN) return;
        validateCurrentCustodian(pkg.getId(), assignerId);
    }

    private void verifyDeliveryCode(UUID packageId, String rawCode) {
        deliveryCodeRateLimiter.checkRateLimit(packageId);

        if (rawCode == null || rawCode.isBlank()) {
            throw new BusinessValidationException("Delivery code is required");
        }
        var code = deliveryCodeRepo.findByPackageId(packageId)
                .orElseThrow(() -> new BusinessValidationException("Delivery code not found for package: " + packageId));
        if (code.getUsedAt() != null) {
            throw new BusinessValidationException("Delivery code already used");
        }
        if (code.getExpiresAt() != null && code.getExpiresAt().isBefore(Instant.now())) {
            throw new BusinessValidationException("Delivery code has expired");
        }
        if (!verifyCode(rawCode, code.getCodeHash())) {
            deliveryCodeRateLimiter.recordFailedAttempt(packageId);
            throw new BusinessValidationException("Invalid delivery code");
        }
        deliveryCodeRateLimiter.recordSuccess(packageId);
        code.setUsedAt(Instant.now());
        deliveryCodeRepo.save(code);
    }

    /**
     * Stores the delivery code hash for a package, overwriting any previous
     * code (which is thereby invalidated).
     */
    private void saveDeliveryCode(UUID packageId, String rawCode) {
        var codeHash = hashCode(rawCode);
        var existing = deliveryCodeRepo.findByPackageId(packageId);
        if (existing.isPresent()) {
            var code = existing.get();
            code.setCodeHash(codeHash);
            code.setUsedAt(null);
            code.setExpiresAt(Instant.now().plusSeconds(86400 * 7));
            deliveryCodeRepo.save(code);
        } else {
            deliveryCodeRepo.save(DeliveryCodeEntity.builder()
                    .packageId(packageId)
                    .codeHash(codeHash)
                    .expiresAt(Instant.now().plusSeconds(86400 * 7))
                    .build());
        }
    }

    private void validateCurrentCustodian(UUID packageId, Long actorId) {
        custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(packageId)
                .filter(c -> c.getUserId().equals(actorId))
                .orElseThrow(() -> new BusinessValidationException("Only the current custodian can perform this action"));
    }

    /**
     * Delivery initiation (and code regeneration) may be performed by the
     * current custodian OR by trusted office staff (WORKER/ADMIN/SUPER_ADMIN)
     * acting on the office's behalf. This mirrors the staff bypass already used
     * by {@code updateStatus} / {@code assignDriver}: packages handed to an
     * office are held under an OFFICE-role custody row that belongs to the
     * driver who dropped them off, so the office worker must be able to run
     * the delivery leg without being the recorded user.
     */
    private void validateDeliveryActor(PackageEntity pkg, Long actorId) {
        var isCustodian = custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(pkg.getId())
                .map(c -> c.getUserId().equals(actorId))
                .orElse(false);
        if (isCustodian) return;

        // Role is verified from the JWT token, not the database.
        var role = SecurityUtils.getCurrentUserRole();
        if (role == Role.WORKER || role == Role.ADMIN || role == Role.SUPER_ADMIN) return;

        throw new BusinessValidationException("Only the current custodian or office staff can initiate delivery");
    }

    private PackageMediaEntity resolveProofPhotoMedia(String proofPhotoMediaId) {
        UUID mediaId;
        try {
            mediaId = UUID.fromString(proofPhotoMediaId.trim());
        } catch (IllegalArgumentException ex) {
            throw new BusinessValidationException("proofPhotoUrl must be the mediaId returned by the upload endpoint");
        }
        var media = mediaRepo.findById(mediaId)
                .orElseThrow(() -> new BusinessValidationException("Proof photo media not found: " + mediaId));
        if (media.getMediaType() != MediaType.PICTURE) {
            throw new BusinessValidationException("Proof photo must be an image");
        }
        return media;
    }

    private void applyProofPhoto(PackageEntity pkg, PackageMediaEntity media) {
        pkg.setProofPhotoMediaId(media.getId());
        pkg.setProofPhotoStoragePath(media.getStoragePath());
        pkg.setProofPhotoBucket(media.getBucket());
        pkg.setProofPhotoStorageMode(media.getStorageMode());
    }

    private void deleteProofMedia(UUID mediaId) {
        mediaRepo.findById(mediaId).ifPresent(media -> {
            storageService.deleteFile(media.getBucket(), media.getStoragePath(), media.getStorageMode());
            mediaRepo.delete(media);
        });
    }

    private void validateProofActor(PackageEntity pkg, Long actorId) {
        var isLatestCarrier = carrierLegRepo.findByPackageIdOrderByLinkedAtDesc(pkg.getId()).stream()
                .findFirst()
                .map(leg -> actorId.equals(leg.getDriverId()))
                .orElse(false);
        if (isLatestCarrier) return;

        var isLatestCustodian = custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(pkg.getId())
                .map(c -> actorId.equals(c.getUserId())
                        && (c.getRole() == CustodianRole.DRIVER || c.getRole() == CustodianRole.WORKER))
                .orElse(false);
        if (isLatestCustodian) return;

        throw new BusinessValidationException("Only the delivering driver or worker can add proof of delivery");
    }

    /** Uses the immutable business timestamp, falling back to the DELIVERED event. */
    private Instant resolveDeliveredAt(PackageEntity pkg) {
        if (pkg.getDeliveredAt() != null) return pkg.getDeliveredAt();
        return eventRepo.findFirstByPackageIdAndEventTypeOrderByCreatedAtDesc(pkg.getId(), PackageEventType.DELIVERED)
                .map(PackageEventEntity::getCreatedAt)
                .orElse(pkg.getUpdatedAt());
    }

    /**
     * Delivery can be confirmed by the sender, the receiver, the current
     * custodian (e.g. the driver who initiated), or trusted office staff
     * (WORKER/ADMIN/SUPER_ADMIN) acting on the office's behalf — needed when
     * the package was delivered to an anonymous walk-in receiver at the office
     * and the office runs the confirmation with the code shown to the receiver.
     */
    private void validateConfirmingActor(PackageEntity pkg, Long actorId) {
        var isCustodian = custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(pkg.getId())
                .map(c -> c.getUserId().equals(actorId))
                .orElse(false);
        if (isCustodian) return;

        var isPerson = personRepo.findByPackageId(pkg.getId()).stream()
                .anyMatch(p -> p.getUserId() != null && p.getUserId().equals(actorId));
        if (isPerson) return;

        // Role is verified from the JWT token, not the database.
        var role = SecurityUtils.getCurrentUserRole();
        if (role == Role.WORKER || role == Role.ADMIN || role == Role.SUPER_ADMIN) return;

        throw new BusinessValidationException("Only the sender, receiver, or current custodian can confirm delivery");
    }

    /**
     * Deletes a package and ALL its data: media files (from Supabase/local),
     * media DB rows, events, custody, people, locations, details, custodians,
     * assignments, delivery codes, and transfer links.
     */
    @Transactional
    public boolean deletePackage(Long actorId, UUID packageId) {
        var pkg = packageRepo.findById(packageId)
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + packageId));

        // Only creator, admin/super_admin, or current custodian can delete
        var role = SecurityUtils.getCurrentUserRole();
        boolean isCreator = pkg.getCreatorId() != null && pkg.getCreatorId().equals(actorId);
        boolean isAdmin = role == Role.ADMIN || role == Role.SUPER_ADMIN;
        boolean isCustodian = custodianRepo.findTopByPackageIdOrderByAssignedAtDesc(packageId)
                .map(c -> c.getUserId().equals(actorId)).orElse(false);

        if (!isCreator && !isAdmin && !isCustodian) {
            throw new BusinessValidationException("Only the creator, admin, or current custodian can delete this package");
        }

        // 1. Delete media files from storage (Supabase or local disk)
        var mediaItems = mediaRepo.findByPackageId(packageId);
        for (var media : mediaItems) {
            storageService.deleteFile(media.getBucket(), media.getStoragePath(), media.getStorageMode());
        }

        // 2. Delete media DB rows
        mediaRepo.deleteByPackageId(packageId);

        // 2b. Delete the dedicated proof photo (stored with packageId=null so it
        // never appears in the ordinary media carousel).
        if (pkg.getProofPhotoMediaId() != null) {
            deleteProofMedia(pkg.getProofPhotoMediaId());
        }

        // 3. Delete related DB rows (order matters for FK constraints)
        ratingRepo.deleteByPackageId(packageId);
        deliveryCodeRepo.findByPackageId(packageId).ifPresent(deliveryCodeRepo::delete);
        eventRepo.deleteByPackageId(packageId);
        custodyRepo.deleteByPackageId(packageId);
        custodianRepo.deleteByPackageId(packageId);
        personRepo.deleteByPackageId(packageId);
        locationRepo.deleteByPackageId(packageId);
        detailRepo.deleteByPackageId(packageId);
        assignmentRepo.deleteByPackageId(packageId);

        // 4. Delete transfer links (don't delete the transfer itself)
        transferPackageRepo.deleteByPackageId(packageId);

        // 5. Delete the package
        packageRepo.delete(pkg);

        log.info("Package deleted: id={}, media={}, by user={}", packageId, mediaItems.size(), actorId);
        return true;
    }

    @Transactional(readOnly = true)
    public PackageResponse getPackageById(UUID id) {
        var pkg = packageRepo.findById(id)
                .or(() -> transferPackageRepo.findByTransferId(id).stream()
                        .findFirst()
                        .flatMap(tp -> packageRepo.findById(tp.getPackageId())))
                .orElseThrow(() -> new BusinessValidationException("Package not found: " + id));
        return toResponse(pkg);
    }

    private static String safePackageNotFoundMessage(String code) {
        if (code == null || code.isBlank() || code.regionMatches(true, 0, "CRD1.", 0, 5)) {
            return "Package not found";
        }
        return "Package not found: " + code;
    }

    @Transactional(readOnly = true)
    public PackageResponse getPackageByTrackingCode(String code) {
        String raw = PackageCredentialBindingService.extractCredentialOrCode(code);
        var pkg = packageRepo.findByTrackingCode(raw)
                .or(() -> raw.regionMatches(true, 0, "CRD1.", 0, 5)
                        ? Optional.empty()
                        : packageRepo.findByTrackingCode(raw.toUpperCase(Locale.ROOT)))
                .or(() -> credentialBindingService.resolveBoundPackageId(raw).flatMap(packageRepo::findById))
                .orElseThrow(() -> new BusinessValidationException(safePackageNotFoundMessage(raw)));
        return toResponse(pkg);
    }

    /**
     * Narrow projection for shareable public links. Only routing place names and
     * event types are exposed — never people, exact coordinates, declared value,
     * media, custodians, vehicle JSON, company/trip ids or free-text notes.
     */
    @Transactional(readOnly = true)
    public PublicTrackedPackage getPublicTracking(String code) {
        String raw = PackageCredentialBindingService.extractCredentialOrCode(code);
        boolean isQrToken = raw.regionMatches(true, 0, "CRD1.", 0, 5);
        String cleanCode = isQrToken ? raw : raw.toUpperCase(Locale.ROOT);
        var pkg = packageRepo.findByTrackingCode(cleanCode)
                .or(() -> credentialBindingService.resolveBoundPackageId(raw).flatMap(packageRepo::findById))
                .orElseThrow(() -> new BusinessValidationException(safePackageNotFoundMessage(cleanCode)));

        var locations = locationRepo.findByPackageId(pkg.getId());
        String origin = locations.stream()
                .filter(location -> location.getType() == com.gocavgo.delivary.enums.delivery.LocationType.ORIGIN)
                .map(com.gocavgo.delivary.entity.delivery.PackageLocationEntity::getPlaceName)
                .filter(name -> name != null && !name.isBlank())
                .findFirst()
                .orElse("Origin");
        String destination = locations.stream()
                .filter(location -> location.getType() == com.gocavgo.delivary.enums.delivery.LocationType.DESTINATION)
                .map(com.gocavgo.delivary.entity.delivery.PackageLocationEntity::getPlaceName)
                .filter(name -> name != null && !name.isBlank())
                .findFirst()
                .orElse("Destination");

        List<PublicTrackedPackage.PublicTrackingEvent> events = eventRepo
                .findByPackageIdOrderByCreatedAtAsc(pkg.getId())
                .stream()
                .map(event -> new PublicTrackedPackage.PublicTrackingEvent(
                        event.getEventType().name(), event.getCreatedAt()))
                .toList();

        return new PublicTrackedPackage(
                pkg.getTrackingCode(),
                pkg.getDeliveryType().name(),
                pkg.getStatus().name(),
                origin,
                destination,
                pkg.getCreatedAt(),
                pkg.getUpdatedAt(),
                events
        );
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getMyPackages(Long userId, String phone, Role role,
                                             PackageStatus statusFilter, SortOrder order,
                                             int page, int size) {
        var packageIds = new LinkedHashSet<UUID>();

        if (role == Role.CUSTOMER) {
            personRepo.findByUserId(userId).stream()
                    .map(PackagePersonEntity::getPackageId)
                    .forEach(packageIds::add);
            if (phone != null) {
                personRepo.findByPhone(phone).stream()
                        .map(PackagePersonEntity::getPackageId)
                        .forEach(packageIds::add);
            }
        } else if (role == Role.DRIVER) {
            // Only show packages where this driver is the CURRENT (most recent) custodian.
            // Historical custodian records are excluded so drivers never see packages
            // that have been handed off to someone else.
            packageIds.addAll(custodianRepo.findCurrentCustodianPackageIdsByUserId(userId));
        } else {
            // WORKER / ADMIN / SUPER_ADMIN — show packages where the user is the
            // current custodian, plus packages held by THIS worker's office. A
            // physical office is not a user; its custody row is role OFFICE, so
            // filter those rows by the office location on the package to avoid
            // leaking packages held by another office.
            packageIds.addAll(custodianRepo.findCurrentCustodianPackageIdsByUserId(userId));
            packageIds.addAll(officeCustodyPackageIdsForUser(userId));
        }

        // Also include packages from REQUESTED transfers where this user is
        // the matchUserId or the requestorId — they have a pending acceptance
        // offer and should see those packages in their list.
        addPackageIdsFromRequestedTransfers(userId, packageIds);

        // Single batched query instead of one findById per package (N+1)
        var packages = packageRepo.findAllById(packageIds);

        return toPage(filterAndSort(packages, statusFilter, order), page, size);
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getMyPackages(Long userId, String phone, Role role) {
        return getMyPackages(userId, phone, role, null, SortOrder.ASC, 0, 20);
    }

    /**
     * OFFICE custody is not tied to a user id, so scope it to packages whose
     * ORIGIN or DESTINATION office location matches the worker's assigned office.
     * Legacy packages with no office location at all stay visible: customer-side
     * fixed-route handoffs still land at an office without an office id.
     */
    private Set<UUID> officeCustodyPackageIdsForUser(Long userId) {
        var officeCustodyIds = new LinkedHashSet<>(custodianRepo.findCurrentCustodianPackageIdsByRole(CustodianRole.OFFICE));
        if (officeCustodyIds.isEmpty()) {
            return officeCustodyIds;
        }
        var officeId = userService.getCompanyIdForUser(userId);
        if (officeId == null) {
            return officeCustodyIds;
        }
        var officeIds = List.of(officeId);
        var locatedAtOffice = new LinkedHashSet<UUID>();
        locatedAtOffice.addAll(locationRepo.findPackageIdsByTypeAndOfficeLocationIdIn(
                LocationType.ORIGIN, officeIds));
        locatedAtOffice.addAll(locationRepo.findPackageIdsByTypeAndOfficeLocationIdIn(
                LocationType.DESTINATION, officeIds));

        // Only packages with no office information at all are treated as
        // office-agnostic. A package explicitly attached to another office is
        // removed even when one of its two location rows has no office id.
        var unassigned = new LinkedHashSet<>(officeCustodyIds);
        for (var location : locationRepo.findByPackageIdIn(officeCustodyIds)) {
            if (location.getOfficeLocationId() != null) {
                unassigned.remove(location.getPackageId());
            }
        }
        locatedAtOffice.addAll(unassigned);

        officeCustodyIds.retainAll(locatedAtOffice);
        return officeCustodyIds;
    }

    @Transactional(readOnly = true)
    public List<PackageResponse> getPackagesModifiedSince(Long userId, String phone, Role role,
                                                         UUID companyId, Instant since) {
        var packageIds = new LinkedHashSet<UUID>();

        if (userId != null) {
            packageRepo.findByCreatorId(userId, Sort.unsorted()).stream()
                    .map(PackageEntity::getId)
                    .forEach(packageIds::add);

            custodianRepo.findByUserId(userId).stream()
                    .map(PackageCustodianEntity::getPackageId)
                    .forEach(packageIds::add);

            personRepo.findByUserId(userId).stream()
                    .map(PackagePersonEntity::getPackageId)
                    .forEach(packageIds::add);

            addPackageIdsFromRequestedTransfers(userId, packageIds);
        }

        if (phone != null && !phone.isBlank()) {
            personRepo.findByPhone(phone).stream()
                    .map(PackagePersonEntity::getPackageId)
                    .forEach(packageIds::add);
        }

        if (role == Role.WORKER || role == Role.ADMIN || role == Role.SUPER_ADMIN) {
            packageIds.addAll(officeCustodyPackageIdsForUser(userId));
        }

        if (role == Role.DRIVER || role == Role.WORKER || role == Role.ADMIN || role == Role.SUPER_ADMIN) {
            addCreatedPackageIdsForRole(userId, role, since, packageIds);
        }

        if (packageIds.isEmpty()) {
            return List.of();
        }

        var modified = packageRepo.findByIdInAndUpdatedAtGreaterThanEqual(packageIds, since);
        return toResponses(modified);
    }

    /**
     * Drivers need the global CREATED pool to find offers. Office staff only
     * need CREATED packages dispatched from their own office; the dedicated
     * officeOutgoingPackages query covers the rest of that office's lifecycle.
     */
    private void addCreatedPackageIdsForRole(Long userId, Role role, Instant since, Set<UUID> target) {
        var createdSince = packageRepo.findByStatusAndUpdatedAtGreaterThanEqual(PackageStatus.CREATED, since);
        if (role == Role.DRIVER) {
            createdSince.stream().map(PackageEntity::getId).forEach(target::add);
            return;
        }
        var officeId = userId == null ? null : userService.getCompanyIdForUser(userId);
        if (officeId == null) {
            return;
        }
        var fromOffice = new LinkedHashSet<>(locationRepo.findPackageIdsByTypeAndOfficeLocationIdIn(
                LocationType.ORIGIN, List.of(officeId)));
        createdSince.stream()
                .map(PackageEntity::getId)
                .filter(fromOffice::contains)
                .forEach(target::add);
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getPackagesByCreator(Long creatorId, PackageStatus statusFilter,
                                                    SortOrder order, int page, int size) {
        if (statusFilter != null) {
            var sort = order == SortOrder.DESC
                    ? Sort.by(Sort.Direction.DESC, "createdAt")
                    : Sort.by(Sort.Direction.ASC, "createdAt");
            var all = packageRepo.findByCreatorId(creatorId, sort);
            var filtered = all.stream().filter(p -> p.getStatus() == statusFilter).toList();
            return toPage(filtered, page, size);
        }
        var pageable = resolvePageRequest(order, page, size);
        return toPage(packageRepo.findByCreatorId(creatorId, pageable));
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getPackagesByCreator(Long creatorId) {
        return getPackagesByCreator(creatorId, null, SortOrder.ASC, 0, 20);
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getPackagesByDriver(Long driverId, PackageStatus statusFilter,
                                                   SortOrder order, int page, int size) {
        var packageIds = custodianRepo.findByUserIdAndRole(driverId, CustodianRole.DRIVER).stream()
                .map(PackageCustodianEntity::getPackageId)
                .toList();
        // Single batched query instead of one findById per custodian row (N+1)
        var packages = packageRepo.findAllById(packageIds);
        return toPage(filterAndSort(packages, statusFilter, order), page, size);
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getPackagesByDriver(Long driverId) {
        return getPackagesByDriver(driverId, null, SortOrder.ASC, 0, 20);
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getPackagesByStatus(PackageStatus status, SortOrder order,
                                                   int page, int size) {
        var pageable = resolvePageRequest(order, page, size);
        return toPage(packageRepo.findByStatus(status, pageable));
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getAvailablePackages(PackageStatus statusFilter, SortOrder order,
                                                    int page, int size) {
        return getAvailablePackages(statusFilter, order, page, size, null, null, null);
    }

    /**
     * Fetch packages available for the current user, taking into account
     * transfer targeting (matchUserId, acceptorType, matchCompanyId).
     * Packages in PENDING/REQUESTED transfers that target the current user
     * are still shown so drivers/workers don't miss subscription-recovery polls.
     */
    @Transactional(readOnly = true)
    public DeliveryPackagePage getAvailablePackages(PackageStatus statusFilter, SortOrder order,
                                                    int page, int size,
                                                    Long currentUserId, Role currentRole,
                                                    java.util.UUID currentCompanyId) {
        var status = statusFilter != null ? statusFilter : PackageStatus.CREATED;
        var pageable = resolvePageRequest(order, page, size);

        // Exclude packages in PENDING transfers — UNLESS the transfer targets
        // the current user (via matchUserId, acceptorType, or matchCompanyId).
        // REQUESTED transfers are excluded entirely: the requesting worker already
        // sees the package in their "Transfers" tab, and other workers should not
        // see it as an available offer since someone already claimed it.
        var pendingTransfers = transferRepo.findByStatus(TransferStatus.PENDING);
        var requestedTransfers = transferRepo.findByStatus(TransferStatus.REQUESTED);

        var unavailablePackageIds = pendingTransfers.stream()
                .filter(t -> !transferTargetsUser(t, currentUserId, currentRole, currentCompanyId))
                .flatMap(t -> transferPackageRepo.findPackageIdsByTransferId(t.getId()).stream())
                .collect(java.util.stream.Collectors.toSet());

        requestedTransfers.stream()
                .flatMap(t -> transferPackageRepo.findPackageIdsByTransferId(t.getId()).stream())
                .forEach(unavailablePackageIds::add);

        org.springframework.data.domain.Page<PackageEntity> paged;
        if (unavailablePackageIds.isEmpty()) {
            paged = packageRepo.findByStatus(status, pageable);
        } else {
            paged = packageRepo.findByStatusAndIdNotIn(status, unavailablePackageIds, pageable);
        }

        return toPage(paged);
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getAvailablePackages() {
        return getAvailablePackages(null, SortOrder.ASC, 0, 20);
    }

    /**
     * Returns true if the given transfer targets the specified user based on
     * acceptorType, matchUserId, and matchCompanyId filters.
     * Mirrors the subscription resolver's filter logic.
     */
    private boolean transferTargetsUser(TransferEntity transfer,
                                         Long userId, Role role, UUID companyId) {
        if (userId == null) return false;

        // matchUserId filter — only the specified user receives it
        if (transfer.getMatchUserId() != null
                && !transfer.getMatchUserId().equals(userId)) {
            return false;
        }

        // acceptorType filter - check primary role and all granted authorities
        if (transfer.getAcceptorType() != null) {
            boolean isDriver = role == Role.DRIVER || SecurityUtils.hasAuthorityRole(Role.DRIVER);
            boolean isWorker = role == Role.WORKER || SecurityUtils.hasAuthorityRole(Role.WORKER);
            switch (transfer.getAcceptorType()) {
                case DRIVER -> { if (!isDriver) return false; }
                case WORKER -> { if (!isWorker) return false; }
                case BOTH -> {
                    if (!isDriver && !isWorker) return false;
                }
            }
        }

        // matchCompanyId filter
        if (transfer.getMatchCompanyId() != null) {
            if (companyId == null || !transfer.getMatchCompanyId().equals(companyId)) {
                return false;
            }
        }

        return true;
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getPackagesByCustodian(CustodianRole role, Long custodianId,
                                                      PackageStatus statusFilter, SortOrder order,
                                                      int page, int size) {
        var packages = custodianRepo.findByUserIdAndRole(custodianId, role).stream()
                .map(c -> packageRepo.findById(c.getPackageId()).orElse(null))
                .filter(Objects::nonNull)
                .toList();
        return toPage(filterAndSort(packages, statusFilter, order), page, size);
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getPackagesByCustodian(CustodianRole role, Long custodianId) {
        return getPackagesByCustodian(role, custodianId, null, SortOrder.ASC, 0, 20);
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getAllPackagesByCustodian(Long custodianId,
                                                         PackageStatus statusFilter, SortOrder order,
                                                         int page, int size) {
        var packages = custodianRepo.findByUserId(custodianId).stream()
                .map(c -> packageRepo.findById(c.getPackageId()).orElse(null))
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        return toPage(filterAndSort(packages, statusFilter, order), page, size);
    }

    @Transactional(readOnly = true)
    public DeliveryPackagePage getAllPackagesByCustodian(Long custodianId) {
        return getAllPackagesByCustodian(custodianId, null, SortOrder.ASC, 0, 20);
    }

    private PageRequest resolvePageRequest(SortOrder order, int page, int size) {
        var sort = order == SortOrder.DESC
                ? Sort.by(Sort.Direction.DESC, "createdAt")
                : Sort.by(Sort.Direction.ASC, "createdAt");
        return PageRequest.of(page, size, sort);
    }

    private List<PackageEntity> filterAndSort(List<PackageEntity> entities,
                                              PackageStatus statusFilter, SortOrder order) {
        if (statusFilter != null) {
            entities = entities.stream().filter(p -> p.getStatus() == statusFilter).toList();
        }
        if (order == SortOrder.DESC) {
            entities = entities.stream()
                    .sorted((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()))
                    .toList();
        } else {
            entities = entities.stream()
                    .sorted((a, b) -> a.getCreatedAt().compareTo(b.getCreatedAt()))
                    .toList();
        }
        return entities;
    }

    private DeliveryPackagePage toPage(Page<PackageEntity> page) {
        var items = toResponses(page.getContent());
        return new DeliveryPackagePage(items, (int) page.getTotalElements(), page.getTotalPages(), page.getNumber());
    }

    private DeliveryPackagePage toPage(List<PackageEntity> entities, int page, int size) {
        var totalCount = entities.size();
        var totalPages = (int) Math.ceil((double) totalCount / size);
        // Slice in memory (callers pre-filter/sort full result sets), then only
        // hydrate the current page — keeps DB work and payload proportional to size.
        var fromIndex = Math.min(page * size, totalCount);
        var toIndex = Math.min(fromIndex + size, totalCount);
        var items = toResponses(entities.subList(fromIndex, toIndex));
        return new DeliveryPackagePage(items, totalCount, totalPages, page);
    }

    /**
     * Maps an ALREADY-PAGED list (repo applied page/size) without slicing again.
     * Counting follows the legacy post-filter semantics: totalCount is the size
     * of the filtered page list.
     */
    private DeliveryPackagePage toPageMapped(List<PackageEntity> alreadyPaged, int page, int size) {
        var totalCount = alreadyPaged.size();
        var totalPages = (int) Math.ceil((double) totalCount / size);
        return new DeliveryPackagePage(toResponses(alreadyPaged), totalCount, totalPages, page);
    }

    @Transactional(readOnly = true)
    public List<PackageResponse.EventResponse> getPackageHistory(UUID packageId) {
        return eventRepo.findByPackageIdOrderByCreatedAtAsc(packageId).stream()
                .map(e -> new PackageResponse.EventResponse(
                        e.getId(), e.getEventType().name(), e.getActorId(),
                        e.getDescription(), e.getCreatedAt()))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<PackageResponse.CustodyResponse> getPackageCustodyHistory(UUID packageId) {
        return custodyRepo.findByPackageIdOrderByTimestampAsc(packageId).stream()
                .map(c -> new PackageResponse.CustodyResponse(
                        c.getId(), c.getFromEntity(), c.getToEntity(), c.getTimestamp(), c.getNotes()))
                .toList();
    }

    private String generateTrackingCode() {
        var chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        var sb = new StringBuilder("CAV-");
        for (int i = 0; i < 8; i++) {
            sb.append(chars.charAt(RANDOM.nextInt(chars.length())));
        }
        return sb.toString();
    }

    private String generateDeliveryCode() {
        var chars = "0123456789";
        var sb = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            sb.append(chars.charAt(RANDOM.nextInt(chars.length())));
        }
        return sb.toString();
    }

    private String hashCode(String raw) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var hash = digest.digest(raw.getBytes());
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new RuntimeException("Failed to hash code", e);
        }
    }

    private boolean verifyCode(String raw, String hash) {
        return hashCode(raw).equals(hash);
    }

    private void saveCustodian(UUID packageId, Long userId, CustodianRole role) {
        custodianRepo.save(PackageCustodianEntity.builder()
                .packageId(packageId)
                .userId(userId)
                .role(role)
                .assignedAt(Instant.now())
                .build());
    }

    private void savePerson(UUID packageId, CreatePackageInput.PersonInput input) {
        personRepo.save(PackagePersonEntity.builder()
                .packageId(packageId)
                .role(input.role())
                .userId(input.userId())
                .name(input.name())
                .phone(input.phone())
                .build());
    }

    private void saveLocation(UUID packageId, CreatePackageInput.LocationInput input) {
        locationRepo.save(PackageLocationEntity.builder()
                .packageId(packageId)
                .type(input.type())
                .latitude(input.latitude())
                .longitude(input.longitude())
                .placeName(input.placeName())
                .placeId(input.placeId())
                .officeLocationId(input.officeLocationId())
                .build());
    }

    private void saveEvent(UUID packageId, PackageEventType eventType, Long actorId, String description) {
        eventRepo.save(PackageEventEntity.builder()
                .packageId(packageId)
                .eventType(eventType)
                .actorId(actorId)
                .description(description)
                .createdAt(Instant.now())
                .build());
    }

    private void saveCustody(UUID packageId, String fromEntity, String toEntity, String notes) {
        custodyRepo.save(PackageCustodyEntity.builder()
                .packageId(packageId)
                .fromEntity(fromEntity)
                .toEntity(toEntity)
                .timestamp(Instant.now())
                .notes(notes)
                .build());
    }


    /**
     * Adds package IDs from REQUESTED transfers where the given user is either
     * the matchUserId (the intended recipient) or the requestorId (who accepted).
     * This ensures users see packages they have a pending offer on, even though
     * they are not yet custodians.
     */
    private void addPackageIdsFromRequestedTransfers(Long userId, LinkedHashSet<UUID> packageIds) {
        var byMatchUser = transferRepo.findByMatchUserIdAndStatus(userId, TransferStatus.REQUESTED);
        for (var transfer : byMatchUser) {
            transferPackageRepo.findPackageIdsByTransferId(transfer.getId())
                    .forEach(packageIds::add);
        }

        var byRequestor = transferRepo.findByRequestorIdAndStatus(userId, TransferStatus.REQUESTED);
        for (var transfer : byRequestor) {
            transferPackageRepo.findPackageIdsByTransferId(transfer.getId())
                    .forEach(packageIds::add);
        }
    }

    private PackageEventType mapStatusToEvent(PackageStatus status) {
        return switch (status) {
            case ACCEPTED -> PackageEventType.ACCEPTED;
            case PICKED_UP -> PackageEventType.PICKED_UP;
            case IN_TRANSIT -> PackageEventType.TRANSIT_STARTED;
            case PENDING_CONFIRMATION -> PackageEventType.DELIVERY_INITIATED;
            case DELIVERED -> PackageEventType.DELIVERED;
            case COMPLETED -> PackageEventType.COMPLETED;
            case CANCELLED -> PackageEventType.CANCELLED;
            case ORIGIN_OFFICE -> PackageEventType.ORIGIN_ARRIVED;
            case DESTINATION_OFFICE -> PackageEventType.DESTINATION_ARRIVED;
            case READY_FOR_COLLECTION -> PackageEventType.READY_FOR_COLLECTION;
            default -> PackageEventType.CREATED;
        };
    }

    private PackageResponse toResponse(PackageEntity pkg) {
        return toResponses(List.of(pkg)).get(0);
    }

    private PackageResponse.CarrierLegResponse toCarrierLegResponse(PackageCarrierLegEntity leg) {
        return new PackageResponse.CarrierLegResponse(
                leg.getId(),
                leg.getDriverId(),
                leg.getTripId(),
                leg.getCompanyId(),
                leg.getCompanyRefId(),
                leg.getVehicleId(),
                leg.getVehicleJson(),
                leg.getCustodianRole(),
                leg.getFromStatus(),
                leg.getToStatus(),
                leg.getLinkedAt()
        );
    }

    /**
     * Batched assembly of package responses. Instead of running ~10 queries per
     * package (the classic N+1 explosion), every nested collection is fetched
     * for ALL packages in ONE query and grouped in memory:
     * <ul>
     *   <li>custodians + users (2 queries)</li>
     *   <li>people + locations (2 queries)</li>
     *   <li>details + media (2 queries)</li>
     *   <li>events + custody (2 queries)</li>
     *   <li>open transfers via TransferService batch (2-3 queries)</li>
     * </ul>
     * Total: ~11 queries regardless of package count (was ~10 × N).
     */
    private List<PackageResponse> toResponses(List<PackageEntity> packages) {
        if (packages.isEmpty()) return List.of();
        var ids = packages.stream().map(PackageEntity::getId).toList();

        // ── 1. Custodians + their users (2 queries) ──
        var custodiansByPackage = custodianRepo.findByPackageIdIn(ids).stream()
                .collect(Collectors.groupingBy(PackageCustodianEntity::getPackageId));
        var userIds = custodiansByPackage.values().stream()
                .flatMap(List::stream)
                .map(PackageCustodianEntity::getUserId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        var usersById = userRepository.findAllById(userIds).stream()
                .collect(Collectors.toMap(UserEntity::getId, Function.identity()));

        // ── 2. People + locations (2 queries) ──
        var peopleByPackage = personRepo.findByPackageIdIn(ids).stream()
                .collect(Collectors.groupingBy(PackagePersonEntity::getPackageId));
        var locationsByPackage = locationRepo.findByPackageIdIn(ids).stream()
                .collect(Collectors.groupingBy(PackageLocationEntity::getPackageId));

        // ── 3. Details + media (2 queries) ──
        var detailsByPackage = detailRepo.findByPackageIdIn(ids).stream()
                .collect(Collectors.toMap(PackageDetailEntity::getPackageId, Function.identity(), (a, b) -> a));
        var mediaByPackage = mediaRepo.findByPackageIdIn(ids).stream()
                .collect(Collectors.groupingBy(PackageMediaEntity::getPackageId));

        // ── 4. Events + custody history (2 queries) ──
        var eventsByPackage = eventRepo.findByPackageIdInOrderByCreatedAtAsc(ids).stream()
                .collect(Collectors.groupingBy(PackageEventEntity::getPackageId));
        var custodyByPackage = custodyRepo.findByPackageIdInOrderByTimestampAsc(ids).stream()
                .collect(Collectors.groupingBy(PackageCustodyEntity::getPackageId));

        // ── 5. Carrier legs (trip/company/vehicle history), batched ──
        var legsByPackage = carrierLegRepo.findAllByPackageIdIn(ids).stream()
                .collect(Collectors.groupingBy(PackageCarrierLegEntity::getPackageId));

        // ── 6. Open (PENDING/REQUESTED) transfers, batched (2-3 queries) ──
        var transfersByPackage = transferService.getOpenTransfersByPackageIds(ids);

        // ── 7. Direct driver assignments, batched ──
        var assignmentsByPackage = assignmentRepo.findByPackageIdInOrderByAssignedAtDesc(ids).stream()
                .collect(Collectors.groupingBy(PackageAssignmentEntity::getPackageId));

        // ── 8. Destination-office claims, batched ──
        var officeClaimsByPackage = officeClaimRepo.findByPackageIdInOrderByClaimedAtDesc(ids).stream()
                .collect(Collectors.groupingBy(OfficeClaimEntity::getPackageId));

        var results = new ArrayList<PackageResponse>(packages.size());
        for (var pkg : packages) {
            var packageId = pkg.getId();

            var custodians = custodiansByPackage.getOrDefault(packageId, List.of()).stream()
                    .map(c -> toCustodianResponse(c, usersById))
                    .toList();

            var people = peopleByPackage.getOrDefault(packageId, List.of()).stream()
                    .map(deliveryMapper::toPersonResponse)
                    .toList();

            var locations = locationsByPackage.getOrDefault(packageId, List.of()).stream()
                    .map(deliveryMapper::toLocationResponse)
                    .toList();

            var detail = Optional.ofNullable(detailsByPackage.get(packageId)).map(d -> {
                var media = mediaByPackage.getOrDefault(packageId, List.of()).stream()
                        .map(this::toMediaResponse)
                        .toList();
                return deliveryMapper.toDetailResponse(d, media);
            }).orElse(null);

            var events = eventsByPackage.getOrDefault(packageId, List.of()).stream()
                    .map(deliveryMapper::toEventResponse)
                    .toList();

            var custody = custodyByPackage.getOrDefault(packageId, List.of()).stream()
                    .map(deliveryMapper::toCustodyResponse)
                    .toList();

            var transfers = transfersByPackage.getOrDefault(packageId, List.of());

            var driverAssignments = assignmentsByPackage.getOrDefault(packageId, List.of()).stream()
                    .map(DriverAssignmentResponse::from)
                    .toList();

            var officeClaims = officeClaimsByPackage.getOrDefault(packageId, List.of()).stream()
                    .map(OfficeClaimResponse::from)
                    .toList();

            var carrierLegs = legsByPackage.getOrDefault(packageId, List.of()).stream()
                    .map(this::toCarrierLegResponse)
                    .toList();

            var proofPhotoUrl = pkg.getProofPhotoStoragePath() == null
                    ? null
                    : storageService.getFileUrl(
                            pkg.getProofPhotoBucket(),
                            pkg.getProofPhotoStoragePath(),
                            pkg.getProofPhotoStorageMode());

            results.add(deliveryMapper.toFullResponse(
                    pkg, custodians, people, locations, detail, events, custody, carrierLegs,
                    transfers, driverAssignments, officeClaims, proofPhotoUrl
            ));
        }
        return results;
    }

    private PackageResponse.CustodianResponse toCustodianResponse(PackageCustodianEntity c,
                                                                   Map<Long, UserEntity> usersById) {
        var user = Optional.ofNullable(usersById.get(c.getUserId()));
        var name = user.map(u -> {
            var full = (u.getFirstName() != null ? u.getFirstName() + " " : "") + (u.getLastName() != null ? u.getLastName() : "");
            return full.isBlank() ? null : full.trim();
        }).orElse(null);
        var phone = user.map(UserEntity::getPhone).orElse(null);
        return deliveryMapper.toCustodianResponse(c, name, phone);
    }

    private PackageResponse.MediaResponse toMediaResponse(PackageMediaEntity m) {
        // Resolve URL from storage path — handles both local and Supabase
        String url = null;
        if (m.getStoragePath() != null && m.getBucket() != null) {
            url = storageService.getFileUrl(m.getBucket(), m.getStoragePath(), m.getStorageMode());
        }
        // Derive MIME type from mediaType enum
        String mime = m.getMediaType() == com.gocavgo.delivary.enums.delivery.MediaType.VIDEO
                ? "video/mp4" : "image/jpeg";
        return new PackageResponse.MediaResponse(
                m.getId(), url != null ? url : "", mime);
    }
}
