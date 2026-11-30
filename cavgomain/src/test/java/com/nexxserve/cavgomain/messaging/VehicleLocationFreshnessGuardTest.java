package com.nexxserve.cavgomain.messaging;

import com.nexxserve.cavgomain.repository.VehicleLocationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VehicleLocationFreshnessGuardTest {

    private static final long NOW = 1_796_040_000_000L;

    @Mock
    private VehicleLocationRepository locationRepository;

    private VehicleLocationFreshnessGuard guard;

    @BeforeEach
    void setUp() {
        guard = new VehicleLocationFreshnessGuard(locationRepository);
    }

    @Test
    void acceptsNewerSampleWhenHistoryIsEmpty() {
        when(locationRepository.findLatestTimestampByVehicleId(2L)).thenReturn(Optional.empty());
        assertTrue(guard.isFresh(2L, NOW - 1_000L, NOW));
    }

    @Test
    void rejectsStaleAndEqualSamplesUsingDbTimestamp() {
        when(locationRepository.findLatestTimestampByVehicleId(2L))
                .thenReturn(Optional.of(NOW - 5_000L));
        assertFalse(guard.isFresh(2L, NOW - 10_000L, NOW));
        assertFalse(guard.isFresh(2L, NOW - 5_000L, NOW));
        assertTrue(guard.isFresh(2L, NOW - 4_000L, NOW));
    }

    @Test
    void rejectsFutureDatedSamplesBeyondSkew() {
        assertTrue(guard.isFresh(2L, NOW + 59_000L, NOW));
        assertFalse(guard.isFresh(2L, NOW + 61_000L, NOW));
        assertFalse(guard.isFresh(2L, 0L, NOW));
    }

    @Test
    void usesInMemoryLatestWithinABatchWithoutRequeryingDb() {
        when(locationRepository.findLatestTimestampByVehicleId(2L)).thenReturn(Optional.empty());
        assertTrue(guard.isFresh(2L, NOW - 5_000L, NOW));
        guard.recordApplied(2L, NOW - 5_000L);

        assertFalse(guard.isFresh(2L, NOW - 6_000L, NOW));
        assertTrue(guard.isFresh(2L, NOW - 4_000L, NOW));
    }

    @Test
    void fallsBackToInMemoryWhenDbLookupFails() {
        when(locationRepository.findLatestTimestampByVehicleId(2L))
                .thenThrow(new IllegalStateException("db down"));

        assertTrue(guard.isFresh(2L, NOW - 5_000L, NOW));
        guard.recordApplied(2L, NOW - 5_000L);
        assertFalse(guard.isFresh(2L, NOW - 6_000L, NOW));
    }
}
