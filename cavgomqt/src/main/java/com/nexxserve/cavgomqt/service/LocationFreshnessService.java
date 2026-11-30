package com.nexxserve.cavgomqt.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Single freshness gate for every location ingress (protobuf batch, car status,
 * heartbeat). A sample is accepted only when its timestamp is strictly newer
 * than the last accepted timestamp for the same vehicle and not more than
 * {@value #MAX_FUTURE_SKEW_MS} ms ahead of wall clock.
 *
 * <p>State is kept in a concurrent map: this service is intentionally
 * dependency-free and process-local. Deployments with multiple cavgomqt
 * replicas should back this with Redis (or another shared store) so the
 * per-vehicle watermark is global; the {@link #accept(String, long)} contract
 * stays the same.
 */
@Service
public class LocationFreshnessService {

    static final long MAX_FUTURE_SKEW_MS = 60_000L;

    private static final Logger logger = LoggerFactory.getLogger(LocationFreshnessService.class);

    private final ConcurrentMap<String, Long> lastAcceptedByVehicle = new ConcurrentHashMap<>();

    /**
     * @return true only when the sample may be published / sent to Naviga.
     *         Missing or non-positive timestamps fall back to wall clock.
     */
    public boolean accept(String vehicleId, long timestampMs) {
        String key = normalizeVehicleId(vehicleId);
        if (key == null) {
            return false;
        }

        long candidate = timestampMs > 0 ? timestampMs : System.currentTimeMillis();
        long now = System.currentTimeMillis();
        if (candidate > now + MAX_FUTURE_SKEW_MS) {
            logger.debug("Skipping future-dated location for vehicle={} (ts={}, now={})", key, candidate, now);
            return false;
        }

        // CAS loop: two ingress handlers can race for the same vehicle.
        while (true) {
            Long previous = lastAcceptedByVehicle.get(key);
            if (previous != null && candidate <= previous) {
                logger.debug("Skipping stale/out-of-order location for vehicle={} (ts={} <= {})",
                        key, candidate, previous);
                return false;
            }
            boolean advanced = previous == null
                    ? lastAcceptedByVehicle.putIfAbsent(key, candidate) == null
                    : lastAcceptedByVehicle.replace(key, previous, candidate);
            if (advanced) {
                return true;
            }
        }
    }

    /** Last accepted timestamp, or 0 when the vehicle has no accepted sample yet. */
    public long lastAcceptedTimestamp(String vehicleId) {
        String key = normalizeVehicleId(vehicleId);
        Long value = key == null ? null : lastAcceptedByVehicle.get(key);
        return value == null ? 0L : value;
    }

    /** Normalizes the optional CAR- prefix so all ingress points share one key. */
    public static String normalizeVehicleId(String vehicleId) {
        if (vehicleId == null) {
            return null;
        }
        String normalized = vehicleId.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        return normalized.startsWith("CAR-") ? normalized.substring(4) : normalized;
    }
}
