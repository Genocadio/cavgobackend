package com.nexxserve.cavgomain.service;

import com.nexxserve.cavgomain.dto.message.VehicleSettingsMessage;
import com.nexxserve.cavgomain.dto.request.VehicleRequestDto;
import com.nexxserve.cavgomain.dto.request.VehicleAssignmentRequestDto;
import com.nexxserve.cavgomain.dto.request.VehicleSettingsUpdateDto;
import com.nexxserve.cavgomain.dto.response.VehicleAssignmentResponseDto;
import com.nexxserve.cavgomain.dto.response.VehicleLocationResponseDto;
import com.nexxserve.cavgomain.dto.response.VehicleResponseDto;
import com.nexxserve.cavgomain.dto.response.VehicleSettingsResponseDto;
import com.nexxserve.cavgomain.entity.*;
import com.nexxserve.cavgomain.enums.VehicleStatus;
import com.nexxserve.cavgomain.enums.CompanyUserRole;
import com.nexxserve.cavgomain.messaging.EventMessagePublisher;
import com.nexxserve.cavgomain.messaging.VehicleSettingsPublisher;
import com.nexxserve.cavgomain.repository.*;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Transactional
public class VehicleService {

    private final VehicleRepository vehicleRepository;
    private final VehicleAssignmentRepository assignmentRepository;
    private final CompanyUserRepository companyUserRepository;
    private final CompanyRepository companyRepository;
    private final PasswordEncoder passwordEncoder;
    private final VehicleSettingsRepository settingsRepository;
    private final VehicleLocationRepository locationRepository;
    private final VehicleSettingsPublisher settingsPublisher;
    private final AggregatorSyncService aggregatorSyncService;
    private final EventMessagePublisher eventMessagePublisher;


    // CRUD methods
    public VehicleResponseDto createVehicle(VehicleRequestDto vehicle) {
        vehicle.validateForServiceType();
        if (vehicleRepository.existsByLicensePlate(vehicle.getLicensePlate())) {
            throw new IllegalArgumentException("A vehicle with license plate '" + vehicle.getLicensePlate() + "' already exists. Please use a different license plate.");
        }
        Company company = companyRepository.findByCompanyCode(vehicle.getCompanyCode())
            .orElseThrow(() -> new IllegalArgumentException("Company with code '" + vehicle.getCompanyCode() + "' not found. Please check the company code and try again."));
        Vehicle newVehicle = vehicle.toEntity(company);
        return VehicleResponseDto.fromEntity(vehicleRepository.save(newVehicle));
    }

    public record VehicleCreateResult(VehicleResponseDto response, String initialPassword) {}

    public VehicleCreateResult createVehicleWithPassword(VehicleRequestDto vehicle) {
        return createVehicleWithPassword(vehicle, null);
    }

    /**
     * Creates a vehicle. If a company code is provided it is used to resolve the
     * company; otherwise the company is resolved from the authenticated user's
     * company (via nexxauthUserId).
     */
    public VehicleCreateResult createVehicleWithPassword(VehicleRequestDto vehicle, Long authUserId) {
        vehicle.validateForServiceType();
        if (vehicleRepository.existsByLicensePlate(vehicle.getLicensePlate())) {
            throw new IllegalArgumentException("A vehicle with license plate '" + vehicle.getLicensePlate() + "' already exists. Please use a different license plate.");
        }
        Company company = resolveCompany(vehicle.getCompanyCode(), authUserId);
        Vehicle newVehicle = vehicle.toEntity(company);

        String initialPassword = generateSixDigitPassword();
        newVehicle.setPasswordHash(passwordEncoder.encode(initialPassword));

        Vehicle saved = vehicleRepository.save(newVehicle);

        // Initialize vehicle settings with defaults
        VehicleSettings settings = new VehicleSettings();
        settings.setVehicle(saved);
        settings.setLogout(false);
        settings.setDevmode(false);
        settings.setDeactivate(false);
        settings.setAppmode(false);
        settings.setSimulate(false);
        VehicleSettings savedSettings = settingsRepository.save(settings);

        // Publish settings to RabbitMQ on vehicle registration
        VehicleSettingsMessage message = VehicleSettingsMessage.fromEntity(savedSettings, saved.getLicensePlate());
        settingsPublisher.publishSettingsUpdate(message, saved.getId());

        // Trigger immediate aggregator sync for vehicle creation
        try {
            aggregatorSyncService.syncCompanyDataImmediately(saved.getCompany().getId());
        } catch (Exception e) {
            // Log error but don't fail the creation
            // Using System.err as fallback if logger not available
            System.err.println("Error triggering aggregator sync after vehicle creation: " + e.getMessage());
        }

        // Broadcast vehicle CREATE so consumers (adminaggregate) pick it up in real time
        eventMessagePublisher.publishVehicleEvent("CREATE", VehicleResponseDto.fromEntity(saved));

        return new VehicleCreateResult(VehicleResponseDto.fromEntity(saved), initialPassword);
    }

    /**
     * Resolves the company for a new vehicle. Prefers an explicit company code
     * when present; otherwise falls back to the authenticated user's company.
     */
    private Company resolveCompany(String companyCode, Long authUserId) {
        if (companyCode != null && !companyCode.isBlank()) {
            return companyRepository.findByCompanyCode(companyCode.trim())
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Company with code '" + companyCode + "' not found. Please check the company code and try again."));
        }
        if (authUserId != null) {
            return companyUserRepository.findById(authUserId)
                    .map(CompanyUser::getCompany)
                    .orElseThrow(() -> new IllegalStateException(
                            "Authenticated user has no associated company. Please set a company for this user."));
        }
        throw new IllegalArgumentException("Company code is required when the user has no company.");
    }

    public VehicleResponseDto getByDriver(Long id) {
        CompanyUser driver = companyUserRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Driver not found"));

        if (driver.getRole() != CompanyUserRole.DRIVER) {
            throw new IllegalArgumentException("User is not a driver");
        }

        List<VehicleAssignment> activeAssignments = assignmentRepository.findActiveAssignmentsByDriver(id);

        if (activeAssignments.isEmpty()) {
            throw new EntityNotFoundException("No vehicle assigned to this driver");
        }

        Vehicle vehicle = activeAssignments.get(0).getVehicle();
        return VehicleResponseDto.fromEntity(vehicle, driver);
    }

    private String generateSixDigitPassword() {
        int code = (int) (Math.random() * 1_000_000);
        return String.format("%06d", code);
    }
    public Vehicle getVehicle(Long id) {
        return vehicleRepository.findByIdWithActiveAssignment(id)
                .orElseThrow(() -> new EntityNotFoundException("Vehicle not found"));
    }

    public VehicleResponseDto getVehicleResponse(Long id) {
        return VehicleResponseDto.fromEntity(getVehicle(id));
    }

    /**
     * Updates a vehicle's operational status (AVAILABLE, OCCUPIED, MAINTENANCE,
     * OUT_OF_SERVICE). Used by the fleet manager for MAINTENANCE/OUT_OF_SERVICE
     * and by the trip service (internal endpoint) for OCCUPIED/AVAILABLE. The
     * change is broadcast so consumers stay in sync.
     */
    @Transactional
    public VehicleResponseDto updateVehicleStatus(Long id, String status) {
        Vehicle vehicle = getVehicle(id);
        VehicleStatus newStatus;
        try {
            newStatus = VehicleStatus.valueOf(status == null ? "" : status.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid vehicle status: " + status, e);
        }
        if (vehicle.getStatus() == newStatus) {
            return VehicleResponseDto.fromEntity(vehicle);
        }
        vehicle.setStatus(newStatus);
        Vehicle saved = vehicleRepository.save(vehicle);
        eventMessagePublisher.publishVehicleEvent("UPDATE", VehicleResponseDto.fromEntity(saved));
        return VehicleResponseDto.fromEntity(saved);
    }

    public List<VehicleResponseDto> getAllVehicles(LocalDateTime timeLimit) {
        return getAllVehicles(timeLimit, null);
    }

    /**
     * Company-scoped variant used by company endpoints. A null company id keeps
     * the legacy global behaviour for ADMIN/SUPERVISOR callers.
     */
    public List<VehicleResponseDto> getAllVehicles(LocalDateTime timeLimit, Long companyId) {
        var cutoff = timeLimit != null ? timeLimit : LocalDateTime.of(1970, 1, 1, 0, 0);
        List<Vehicle> vehicles = companyId == null
                ? vehicleRepository.findAllWithActiveAssignmentsAfterTime(cutoff)
                : vehicleRepository.findByCompanyIdWithActiveAssignmentsAfterTime(companyId, cutoff);
        return vehicles.stream()
                .sorted(Comparator.comparingInt((Vehicle v) -> v.getStatus() == VehicleStatus.OCCUPIED ? 0 : 1)
                        .thenComparing(Vehicle::getId, Comparator.reverseOrder()))
                .map(VehicleResponseDto::fromEntity)
                .toList();
    }

    public Page<VehicleResponseDto> getCompanyVehiclesPaged(
            Long companyId,
            LocalDateTime timeLimit,
            String plate,
            VehicleStatus status,
            String driverName,
            int page,
            int size
    ) {
        Pageable pageable = PageRequest.of(page, size);
        String normalizedPlate = normalizeQueryFilter(plate);
        String normalizedDriverName = normalizeQueryFilter(driverName);
        LocalDateTime normalizedTimeLimit = timeLimit == null ? LocalDateTime.of(1970, 1, 1, 0, 0) : timeLimit;

        return vehicleRepository
            .searchCompanyVehicles(companyId, normalizedTimeLimit, normalizedPlate, status, normalizedDriverName, pageable)
                .map(VehicleResponseDto::fromEntity);
    }

    private String normalizeQueryFilter(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? "" : trimmed;
    }


    public VehicleResponseDto updateVehicle(Long id, VehicleRequestDto updated) {
        updated.validateForServiceType();
        Vehicle vehicle = getVehicle(id);
        vehicle.setMake(updated.getMake());
        vehicle.setModel(updated.getModel());
        vehicle.setLicensePlate(updated.getLicensePlate());
        vehicle.setVehicleType(updated.getVehicleType());
        vehicle.setServiceType(updated.resolvedServiceType());
        vehicle.setCapacity(updated.resolvedCapacity());
        // Status has its own endpoint. Only apply it here when the body carries
        // one, so saving details can never reset a vehicle to AVAILABLE.
        if (updated.getStatus() != null) {
            vehicle.setStatus(updated.getStatus());
        }
        Vehicle updatedVehicle = vehicleRepository.save(vehicle);
        eventMessagePublisher.publishVehicleEvent("UPDATE", VehicleResponseDto.fromEntity(updatedVehicle));
        return VehicleResponseDto.fromEntity(updatedVehicle);
    }

    public void deleteVehicle(Long id) {
        vehicleRepository.deleteById(id);
        eventMessagePublisher.publishVehicleEvent("DELETE", Map.of("vehicleId", id));
    }

    // Assign vehicle to driver
   @Transactional
   public VehicleAssignmentResponseDto assignVehicleToDriver(Long vehicleId, Long driverId, String notes) {
       Vehicle vehicle = getVehicle(vehicleId);
       if (vehicle.getStatus() != VehicleStatus.AVAILABLE) {
           throw new IllegalStateException("Vehicle is not available for assignment");
       }

       CompanyUser driver = companyUserRepository.findById(driverId)
               .orElseThrow(() -> new EntityNotFoundException("Driver not found"));

       if (driver.getRole() != CompanyUserRole.DRIVER) {
           throw new IllegalArgumentException("User is not a driver");
       }

       // End any previous active assignment for this vehicle
       Optional<VehicleAssignment> activeAssignmentForVehicle =
               assignmentRepository.findActiveAssignmentByVehicle(vehicleId);
       activeAssignmentForVehicle.ifPresent(assignment -> {
           assignment.setUnassignedDate(LocalDateTime.now());
           assignment.setStatus(com.nexxserve.cavgomain.enums.AssignmentStatus.COMPLETED);
           assignmentRepository.save(assignment);
       });

       // Check if driver already has an active assignment
       List<VehicleAssignment> activeAssignmentsForDriver =
               assignmentRepository.findActiveAssignmentsByDriver(driverId);
       if (!activeAssignmentsForDriver.isEmpty()) {
           throw new IllegalStateException("Driver already has an assigned vehicle");
       }

       // Assign vehicle
       VehicleAssignment assignment = new VehicleAssignment();
       assignment.setVehicle(vehicle);
       assignment.setDriver(driver);
       assignment.setAssignedDate(LocalDateTime.now());
       assignment.setNotes(notes);

       // NOTE: assignment does not change vehicle status. OCCUPIED is driven by
       // the trip service (cavgotrips) and only while the vehicle has an active trip.

       VehicleAssignmentResponseDto response = VehicleAssignmentResponseDto.fromEntity(assignmentRepository.save(assignment));
       eventMessagePublisher.publishVehicleEvent("DRIVER_ASSIGNMENT", Map.of("vehicleId", vehicleId, "driverId", driverId));
       syncAfterAssignment(vehicle);
       return response;
   }

   @Transactional
   public VehicleAssignmentResponseDto assignVehicleToDriverWithDto(VehicleAssignmentRequestDto assignmentDto) {
       Vehicle vehicle = getVehicle(assignmentDto.getVehicleId());
       if (vehicle.getStatus() != VehicleStatus.AVAILABLE) {
           throw new IllegalStateException("Vehicle is not available for assignment");
       }

       CompanyUser driver = companyUserRepository.findById(assignmentDto.getDriverId())
               .orElseThrow(() -> new EntityNotFoundException("Driver not found"));

       if (driver.getRole() != CompanyUserRole.DRIVER) {
           throw new IllegalArgumentException("User is not a driver");
       }

       // End any previous active assignment for this vehicle
       Optional<VehicleAssignment> activeAssignmentForVehicle =
               assignmentRepository.findActiveAssignmentByVehicle(assignmentDto.getVehicleId());
       activeAssignmentForVehicle.ifPresent(assignment -> {
           assignment.setUnassignedDate(LocalDateTime.now());
           assignment.setStatus(com.nexxserve.cavgomain.enums.AssignmentStatus.COMPLETED);
           assignmentRepository.save(assignment);
       });

       // Check if driver already has an active assignment
       List<VehicleAssignment> activeAssignmentsForDriver =
               assignmentRepository.findActiveAssignmentsByDriver(assignmentDto.getDriverId());
       if (!activeAssignmentsForDriver.isEmpty()) {
           throw new IllegalStateException("Driver already has an assigned vehicle");
       }

       // Create assignment using DTO
       VehicleAssignment assignment = assignmentDto.toEntity(vehicle, driver);
       assignment.setStatus(assignmentDto.getStatus());

       VehicleAssignmentResponseDto response = VehicleAssignmentResponseDto.fromEntity(assignmentRepository.save(assignment));
       eventMessagePublisher.publishVehicleEvent("DRIVER_ASSIGNMENT",
               Map.of("vehicleId", assignmentDto.getVehicleId(), "driverId", assignmentDto.getDriverId()));
       syncAfterAssignment(vehicle);
       return response;
   }

   public VehicleResponseDto loginVehicle(String companyCode, String licensePlate, String password, String newPubKey) {
       Vehicle vehicle = vehicleRepository.findByLicensePlateWithActiveAssignment(licensePlate)
               .orElseThrow(() -> new EntityNotFoundException("Vehicle with license plate '" + licensePlate + "' not found. Please check the license plate and try again."));

       if (!vehicle.getCompany().getCompanyCode().equals(companyCode)) {
           throw new IllegalArgumentException("Company code does not match this vehicle. Please verify the company code and try again.");
       }

       String storedHash = vehicle.getPasswordHash();
       if (storedHash == null || !passwordEncoder.matches(password, storedHash)) {
           throw new IllegalArgumentException("Invalid password. Please check your password and try again.");
       }

       // Check if logout is true (allowing login)
       VehicleSettings settings = settingsRepository.findByVehicleId(vehicle.getId())
               .orElseThrow(() -> new IllegalStateException("Vehicle settings not found. Please contact support."));
       
       if (!settings.getLogout()) {
           throw new IllegalStateException("This vehicle is already logged in. Only one device can be connected to a vehicle at a time. Please log out the current session first.");
       }

       vehicle.setPubKey(newPubKey);
       vehicle.setLastOnlineAt(LocalDateTime.now());
       vehicleRepository.save(vehicle);

      // Set logout to false after successful login
      settings.setLogout(false);
      VehicleSettings savedSettings = settingsRepository.save(settings);

      // Publish settings update to RabbitMQ on logout state change
      VehicleSettingsMessage message = VehicleSettingsMessage.fromEntity(savedSettings, vehicle.getLicensePlate());
      settingsPublisher.publishSettingsUpdate(message, vehicle.getId());

      return VehicleResponseDto.fromEntity(vehicle);
   }

   public String regenerateVehiclePassword(String licensePlate) {
       Vehicle vehicle = vehicleRepository.findByLicensePlateWithActiveAssignment(licensePlate)
               .orElseThrow(() -> new EntityNotFoundException("Vehicle not found"));

        String newPassword = generateSixDigitPassword();
        vehicle.setPasswordHash(passwordEncoder.encode(newPassword));
        vehicleRepository.save(vehicle);
        return newPassword;
   }

   @Transactional
   public VehicleAssignmentResponseDto unassignVehicle(Long vehicleId) {
       Vehicle vehicle = getVehicle(vehicleId);
       
       // Find active assignment for this vehicle
       Optional<VehicleAssignment> activeAssignment = assignmentRepository.findActiveAssignmentByVehicle(vehicleId);
       if (activeAssignment.isEmpty()) {
           throw new IllegalStateException("No active assignment found for this vehicle");
       }
       
VehicleAssignment assignment = activeAssignment.get();
        assignment.setUnassignedDate(LocalDateTime.now());
        assignment.setStatus(com.nexxserve.cavgomain.enums.AssignmentStatus.COMPLETED);
        assignmentRepository.save(assignment);
        
        VehicleAssignmentResponseDto response = VehicleAssignmentResponseDto.fromEntity(assignment);
        // Broadcast post-state (no driver) so consumers clear the assignment
        eventMessagePublisher.publishVehicleEvent("UPDATE", VehicleResponseDto.fromEntity(vehicle));
        syncAfterAssignment(vehicle);
        return response;
    }

   public void unassignDriverFromCompany(Long driverId, Long companyId) {
       CompanyUser driver = companyUserRepository.findById(driverId)
               .orElseThrow(() -> new EntityNotFoundException("Driver not found"));
       if (driver.getCompany() == null || !driver.getCompany().getId().equals(companyId)
               || driver.getRole() != CompanyUserRole.DRIVER) {
           throw new IllegalArgumentException("Driver does not belong to this company");
       }

       List<VehicleAssignment> activeAssignments = assignmentRepository.findActiveAssignmentsByDriver(driverId);
       for (VehicleAssignment assignment : activeAssignments) {
           Vehicle vehicle = assignment.getVehicle();
           if (vehicle.getCompany() == null || !vehicle.getCompany().getId().equals(companyId)) {
               throw new IllegalArgumentException("Driver has an assignment outside this company");
           }
           assignment.setUnassignedDate(LocalDateTime.now());
           assignment.setStatus(com.nexxserve.cavgomain.enums.AssignmentStatus.COMPLETED);
           assignmentRepository.save(assignment);
           eventMessagePublisher.publishVehicleEvent("UPDATE", VehicleResponseDto.fromEntity(vehicle));
           syncAfterAssignment(vehicle);
       }
   }

   @Transactional
public VehicleAssignmentResponseDto swapAssignment(Long vehicleId, Long newDriverId) {
        Vehicle vehicle = getVehicle(vehicleId);
        if (vehicle.getStatus() != VehicleStatus.AVAILABLE) {
            throw new IllegalStateException("Vehicle is not available for assignment");
        }
        
        CompanyUser newDriver = companyUserRepository.findById(newDriverId)
               .orElseThrow(() -> new EntityNotFoundException("Driver not found"));
       
       if (newDriver.getRole() != CompanyUserRole.DRIVER) {
           throw new IllegalArgumentException("User is not a driver");
       }
       
       // Find current assignment for this vehicle (if any)
       Optional<VehicleAssignment> currentAssignment = assignmentRepository.findActiveAssignmentByVehicle(vehicleId);
       
       // Find new driver's current assignment (if any)
       List<VehicleAssignment> newDriverAssignments = assignmentRepository.findActiveAssignmentsByDriver(newDriverId);
       
       // End current assignment for the vehicle if it exists
       if (currentAssignment.isPresent()) {
           VehicleAssignment assignment = currentAssignment.get();
           assignment.setUnassignedDate(LocalDateTime.now());
           assignment.setStatus(com.nexxserve.cavgomain.enums.AssignmentStatus.COMPLETED);
           assignmentRepository.save(assignment);
       }
       
// End new driver's current assignment if it exists (true swap)
        if (!newDriverAssignments.isEmpty()) {
            VehicleAssignment newDriverAssignment = newDriverAssignments.get(0);
            newDriverAssignment.setUnassignedDate(LocalDateTime.now());
            newDriverAssignment.setStatus(com.nexxserve.cavgomain.enums.AssignmentStatus.COMPLETED);
            assignmentRepository.save(newDriverAssignment);
        }
        
        // Create new assignment
        VehicleAssignment newAssignment = new VehicleAssignment();
        newAssignment.setVehicle(vehicle);
        newAssignment.setDriver(newDriver);
        newAssignment.setAssignedDate(LocalDateTime.now());
        newAssignment.setStatus(com.nexxserve.cavgomain.enums.AssignmentStatus.ACTIVE);
        
        if (currentAssignment.isPresent()) {
            if (!newDriverAssignments.isEmpty()) {
                newAssignment.setNotes("Full swap: Driver " + newDriverId + " from vehicle " + 
                    newDriverAssignments.get(0).getVehicle().getId() + " to vehicle " + vehicleId + 
                    ", Driver " + currentAssignment.get().getDriver().getId() + " unassigned");
            } else {
                newAssignment.setNotes("Assignment swapped from driver ID: " + currentAssignment.get().getDriver().getId());
            }
        } else {
            if (!newDriverAssignments.isEmpty()) {
                newAssignment.setNotes("Driver " + newDriverId + " swapped from vehicle " + 
                    newDriverAssignments.get(0).getVehicle().getId() + " to vehicle " + vehicleId);
            } else {
                newAssignment.setNotes("New assignment created via swap");
            }
        }

        VehicleAssignmentResponseDto response = VehicleAssignmentResponseDto.fromEntity(assignmentRepository.save(newAssignment));
        syncAfterAssignment(vehicle);
        eventMessagePublisher.publishVehicleEvent("UPDATE", VehicleResponseDto.fromEntity(getVehicle(vehicleId)));
        if (!newDriverAssignments.isEmpty()) {
            Vehicle oldVehicle = newDriverAssignments.get(0).getVehicle();
            eventMessagePublisher.publishVehicleEvent("UPDATE", VehicleResponseDto.fromEntity(getVehicle(oldVehicle.getId())));
            syncAfterAssignment(oldVehicle);
        }
        return response;
    }

    @Transactional
    public VehicleAssignmentResponseDto swapDriverAssignment(Long currentDriverId, Long newDriverId) {
       CompanyUser currentDriver = companyUserRepository.findById(currentDriverId)
               .orElseThrow(() -> new EntityNotFoundException("Current driver not found"));
       
       CompanyUser newDriver = companyUserRepository.findById(newDriverId)
               .orElseThrow(() -> new EntityNotFoundException("New driver not found"));
       
       if (currentDriver.getRole() != CompanyUserRole.DRIVER) {
           throw new IllegalArgumentException("Current user is not a driver");
       }
       
       if (newDriver.getRole() != CompanyUserRole.DRIVER) {
           throw new IllegalArgumentException("New user is not a driver");
       }
       
       // Find current driver's active assignment
       List<VehicleAssignment> currentDriverAssignments = assignmentRepository.findActiveAssignmentsByDriver(currentDriverId);
       if (currentDriverAssignments.isEmpty()) {
           throw new IllegalStateException("Current driver has no active assignment");
       }
       
       // Find new driver's current assignment (if any)
       List<VehicleAssignment> newDriverAssignments = assignmentRepository.findActiveAssignmentsByDriver(newDriverId);
       
VehicleAssignment currentAssignment = currentDriverAssignments.get(0);
        Vehicle vehicle = currentAssignment.getVehicle();
        if (vehicle.getStatus() != VehicleStatus.AVAILABLE) {
            throw new IllegalStateException("Vehicle is not available for assignment");
        }
        
        // End current assignment
        currentAssignment.setUnassignedDate(LocalDateTime.now());
        currentAssignment.setStatus(com.nexxserve.cavgomain.enums.AssignmentStatus.COMPLETED);
        assignmentRepository.save(currentAssignment);
        
        // End new driver's current assignment if it exists (true swap)
        if (!newDriverAssignments.isEmpty()) {
            VehicleAssignment newDriverAssignment = newDriverAssignments.get(0);
            newDriverAssignment.setUnassignedDate(LocalDateTime.now());
            newDriverAssignment.setStatus(com.nexxserve.cavgomain.enums.AssignmentStatus.COMPLETED);
            assignmentRepository.save(newDriverAssignment);
        }
        
        // Create new assignment
        VehicleAssignment newAssignment = new VehicleAssignment();
        newAssignment.setVehicle(vehicle);
        newAssignment.setDriver(newDriver);
        newAssignment.setAssignedDate(LocalDateTime.now());
        newAssignment.setStatus(com.nexxserve.cavgomain.enums.AssignmentStatus.ACTIVE);
        
        if (!newDriverAssignments.isEmpty()) {
            newAssignment.setNotes("Full driver swap: Driver " + newDriverId + " from vehicle " + 
                newDriverAssignments.get(0).getVehicle().getId() + " to vehicle " + vehicle.getId() + 
                ", Driver " + currentDriverId + " unassigned");
        } else {
            newAssignment.setNotes("Driver swapped from driver ID: " + currentDriverId);
        }
        
        VehicleAssignmentResponseDto response = VehicleAssignmentResponseDto.fromEntity(assignmentRepository.save(newAssignment));
        syncAfterAssignment(vehicle);
        eventMessagePublisher.publishVehicleEvent("UPDATE", VehicleResponseDto.fromEntity(getVehicle(vehicle.getId())));
        if (!newDriverAssignments.isEmpty()) {
            Vehicle oldVehicle = newDriverAssignments.get(0).getVehicle();
            eventMessagePublisher.publishVehicleEvent("UPDATE", VehicleResponseDto.fromEntity(getVehicle(oldVehicle.getId())));
            syncAfterAssignment(oldVehicle);
        }
        return response;
    }

   /**
    * Pushes this company's vehicles + workers to the aggregator (adminaggregate)
    * so assignment changes are reflected over REST even if the RabbitMQ
    * subscription is unavailable. Fire-and-forget.
    */
   private void syncAfterAssignment(Vehicle vehicle) {
       try {
           aggregatorSyncService.syncCompanyDataImmediately(vehicle.getCompany().getId());
       } catch (Exception e) {
           System.err.println("Error triggering aggregator sync after assignment: " + e.getMessage());
       }
   }

   // Vehicle Settings Methods
   @Transactional
   public VehicleSettingsResponseDto getVehicleSettings(Long vehicleId) {
       Vehicle vehicle = getVehicle(vehicleId);
       VehicleSettings settings = settingsRepository.findByVehicleId(vehicleId)
               .orElseGet(() -> {
                   // Create new settings with defaults if they don't exist
                   VehicleSettings newSettings = new VehicleSettings();
                   newSettings.setVehicle(vehicle);
                   newSettings.setLogout(false);
                   newSettings.setDevmode(false);
                   newSettings.setDeactivate(false);
                   newSettings.setAppmode(false);
                   newSettings.setSimulate(false);
                   return settingsRepository.save(newSettings);
               });
       return VehicleSettingsResponseDto.fromEntity(settings);
   }

   @Transactional
   public VehicleSettingsResponseDto updateVehicleSettings(Long vehicleId, VehicleSettingsUpdateDto updateDto) {
       Vehicle vehicle = getVehicle(vehicleId);
       VehicleSettings settings = settingsRepository.findByVehicleId(vehicleId)
               .orElseGet(() -> {
                   // Create new settings with defaults if they don't exist
                   VehicleSettings newSettings = new VehicleSettings();
                   newSettings.setVehicle(vehicle);
                   newSettings.setLogout(false);
                   newSettings.setDevmode(false);
                   newSettings.setDeactivate(false);
                   newSettings.setAppmode(false);
                   newSettings.setSimulate(false);
                   return settingsRepository.save(newSettings);
               });

       // Update only non-null fields
       if (updateDto.getLogout() != null) {
           settings.setLogout(updateDto.getLogout());
       }
       if (updateDto.getDevmode() != null) {
           settings.setDevmode(updateDto.getDevmode());
       }
       if (updateDto.getDeactivate() != null) {
           settings.setDeactivate(updateDto.getDeactivate());
       }
       if (updateDto.getAppmode() != null) {
           settings.setAppmode(updateDto.getAppmode());
       }
       if (updateDto.getSimulate() != null) {
           settings.setSimulate(updateDto.getSimulate());
       }

       VehicleSettings saved = settingsRepository.save(settings);

       // Publish settings update to RabbitMQ
       VehicleSettingsMessage message = VehicleSettingsMessage.fromEntity(saved, vehicle.getLicensePlate());
       settingsPublisher.publishSettingsUpdate(message, vehicleId);

       return VehicleSettingsResponseDto.fromEntity(saved);
   }

   // Vehicle Location Methods
   public List<VehicleLocationResponseDto> getVehicleLocations(Long vehicleId, LocalDateTime since) {
       LocalDateTime cutoff = since != null ? since : LocalDateTime.now().minusHours(48);
       return locationRepository.findByVehicleIdAndRecordedAtAfter(vehicleId, cutoff)
               .stream()
               .map(VehicleLocationResponseDto::fromEntity)
               .toList();
   }

   public VehicleLocationResponseDto getLatestVehicleLocation(Long vehicleId) {
       return locationRepository.findTopByVehicleIdOrderByRecordedAtDesc(vehicleId)
               .map(VehicleLocationResponseDto::fromEntity)
               .orElse(null);
   }
}