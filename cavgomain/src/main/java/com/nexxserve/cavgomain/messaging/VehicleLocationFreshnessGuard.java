package com.nexxserve.cavgomain.messaging;

import com.nexxserve.cavgomain.repository.VehicleLocationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Monotonic per-vehicle freshness guard shared by the legacy and canonical
 * listeners. The DB history is the source of truth (it survives restarts and is
 * visible across replicas); a process-local map is kept as a fallback when the
 * DB lookup fails, so a temporary outage cannot silently let old samples win.
 *
 * <p>The map is also advanced after every successful save to close the read /
 * write gap between two messages in the same batch. It is best-effort: two
 * concurrent listeners that both read an empty history can still race, so
 * producers' event_id dedupe remains the cross-replica guard.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class VehicleLocationFreshnessGuard {

    static final long MAX_FUTURE_SKEW_MS = 60_000L;

    private final VehicleLocationRepository locationRepository;
    private final ConcurrentHashMap<Long, Long> latestSeenMs = new ConcurrentHashMap<>();

    public boolean isFresh(Long vehicleId, long timestampMs) {
        return isFresh(vehicleId, timestampMs, System.currentTimeMillis());
    }

    boolean isFresh(Long vehicleId, long timestampMs, long nowMs) {
        if (!isPlausible(timestampMs, nowMs)) {
            return false;
        }

        Long latest = latestSeenMs.get(vehicleId);
        Long dbLatest;
        try {
            dbLatest = locationRepository.findLatestTimestampByVehicleId(vehicleId).orElse(null);
        } catch (RuntimeException e) {
            log.warn("DB latest-location lookup failed for vehicle {}; using in-memory freshness fallback",
                    vehicleId, e);
            dbLatest = null;
        }
        if (dbLatest != null && (latest == null || dbLatest > latest)) {
            latest = dbLatest;
        }

        return latest == null || timestampMs > latest;
    }

    /** Called only after the location has been persisted successfully. */
    public void recordApplied(Long vehicleId, long timestampMs) {
        latestSeenMs.merge(vehicleId, timestampMs, Math::max);
    }

    static boolean isPlausible(long timestampMs, long nowMs) {
        return timestampMs > 0 && timestampMs <= nowMs + MAX_FUTURE_SKEW_MS;
    }
}
