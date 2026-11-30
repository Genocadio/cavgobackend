package com.nexxserve.cavgomqt.service;

import com.nexxserve.cavgomqt.service.VehicleRegistryService.AssignmentSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Validates batch user_id against cavgomain's live vehicle assignments.
 *
 * <p>The collection endpoint is cheap but the per-vehicle lookup behind
 * {@link VehicleRegistryService#getCurrentAssignments()} is not, and every GPS
 * batch carries a user id. Results are therefore cached for a short, bounded
 * TTL. A failed lookup yields UNKNOWN so GPS processing continues unchanged.
 */
@Component
public class RegistryVehicleDriverBindingValidator implements VehicleDriverBindingValidator {

    private static final Logger logger = LoggerFactory.getLogger(RegistryVehicleDriverBindingValidator.class);

    @Autowired
    private VehicleRegistryService vehicleRegistryService;

    /** Short cache so a reassignment is honoured quickly without an HTTP call per batch. */
    @Value("${location.user-binding.cache.ttl.ms:30000}")
    private long cacheTtlMs = 30_000L;

    private final AtomicReference<CachedAssignments> cached = new AtomicReference<>();

    @Override
    public Result check(String vehicleId, String userId) {
        Long vehicle = parseId(vehicleId);
        Long driver = parseId(userId);
        if (vehicle == null || driver == null) {
            return Result.UNKNOWN;
        }

        CachedAssignments snapshot = snapshot();
        if (snapshot == null) {
            return Result.UNKNOWN;
        }

        Integer assignedDriver = snapshot.vehicleToDriver.get(vehicle.intValue());
        if (assignedDriver == null) {
            // An unassigned vehicle gives no definitive answer either way.
            return Result.UNKNOWN;
        }
        return assignedDriver.longValue() == driver.longValue() ? Result.MATCH : Result.MISMATCH;
    }

    private CachedAssignments snapshot() {
        long now = System.currentTimeMillis();
        CachedAssignments current = cached.get();
        if (current != null && now < current.expiresAtMs) {
            return current;
        }

        synchronized (this) {
            current = cached.get();
            if (current != null && now < current.expiresAtMs) {
                return current;
            }
            try {
                AssignmentSnapshot assignments = vehicleRegistryService.getCurrentAssignments();
                CachedAssignments refreshed = new CachedAssignments(
                        new HashMap<>(assignments.vehicleToDriver),
                        now + Math.max(1_000L, cacheTtlMs));
                cached.set(refreshed);
                return refreshed;
            } catch (Exception e) {
                logger.warn("⚠️ Cannot validate batch user/vehicle binding (user_id ignored, GPS kept): {}",
                        e.getMessage());
                return null;
            }
        }
    }

    private static Long parseId(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final class CachedAssignments {
        private final Map<Integer, Integer> vehicleToDriver;
        private final long expiresAtMs;

        private CachedAssignments(Map<Integer, Integer> vehicleToDriver, long expiresAtMs) {
            this.vehicleToDriver = vehicleToDriver;
            this.expiresAtMs = expiresAtMs;
        }
    }
}
