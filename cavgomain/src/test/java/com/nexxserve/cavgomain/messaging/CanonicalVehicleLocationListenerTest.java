package com.nexxserve.cavgomain.messaging;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class CanonicalVehicleLocationListenerTest {

    @Test
    void parsesIsoAndEpochOccurredAt() {
        assertEquals(1_796_004_010_194L,
                CanonicalVehicleLocationListener.parseOccurredAt("2026-11-30T02:00:10.194Z"));
        assertEquals(1_796_004_010_194L,
                CanonicalVehicleLocationListener.parseOccurredAt("1796004010194"));
        assertNull(CanonicalVehicleLocationListener.parseOccurredAt("not-a-time"));
    }

    @Test
    void convertsCanonicalMetresPerSecondToStoredKilometresPerHour() {
        assertEquals(127.8d, CanonicalVehicleLocationListener.toKmh(35.5d), 1e-9);
        assertNull(CanonicalVehicleLocationListener.toKmh(null));
        assertNull(CanonicalVehicleLocationListener.toKmh(-1d));
    }

    @Test
    void clampsImplausibleSpeed() {
        assertEquals(300d, CanonicalVehicleLocationListener.toKmh(500d), 1e-9);
    }
}
