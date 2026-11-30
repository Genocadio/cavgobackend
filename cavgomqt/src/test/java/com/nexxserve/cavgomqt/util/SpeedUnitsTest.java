package com.nexxserve.cavgomqt.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SpeedUnitsTest {

    @Test
    void convertsDocumentedKmhIntoNavigaMs() {
        assertEquals(5d, SpeedUnits.kmhToMs(18d), 1e-9);
        assertEquals(35.5d, SpeedUnits.kmhToMs(127.8d), 1e-6);
    }

    @Test
    void rejectsNonFiniteAndNegativeKmh() {
        assertEquals(0d, SpeedUnits.sanitizeKmh(Double.NaN), 1e-9);
        assertEquals(0d, SpeedUnits.sanitizeKmh(Double.POSITIVE_INFINITY), 1e-9);
        assertEquals(0d, SpeedUnits.sanitizeKmh(-12d), 1e-9);
        assertNull(SpeedUnits.sanitizeKmh(null));
    }

    @Test
    void capsImplausibleSpeeds() {
        assertEquals(162d, SpeedUnits.sanitizeKmh(1_000d), 1e-9);
        assertEquals(45d, SpeedUnits.sanitizeMs(100d), 1e-9);
    }
}
