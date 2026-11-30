package com.nexxserve.cavgomqt.util;

/**
 * Single place for speed validation and unit conversion.
 *
 * MQTT GPS samples (protobuf batches, user location, Naviga) are metres/second.
 * Vehicle status/heartbeat payloads and the RabbitMQ vehicle-location fanout are
 * kilometres/hour. Mixing the two contracts amplified a stale/parked-device value
 * by 3.6x, so every inbound speed must pass through here first.
 */
public final class SpeedUnits {

    /** 162 km/h — above any plausible road vehicle speed. */
    public static final double MAX_PLAUSIBLE_SPEED_KMH = 162d;
    public static final double MAX_PLAUSIBLE_SPEED_MS = 45d;

    private SpeedUnits() {
    }

    /** Validate a km/h reading. Non-finite/negative becomes 0, implausible is capped. */
    public static Double sanitizeKmh(Double speedKmh) {
        if (speedKmh == null) {
            return null;
        }
        if (!Double.isFinite(speedKmh) || speedKmh < 0d) {
            return 0d;
        }
        return Math.min(speedKmh, MAX_PLAUSIBLE_SPEED_KMH);
    }

    /** Convert a documented km/h reading into the m/s contract used by Naviga. */
    public static Double kmhToMs(Double speedKmh) {
        Double sanitized = sanitizeKmh(speedKmh);
        return sanitized == null ? null : sanitized / 3.6d;
    }

    /** Validate a m/s reading before it is converted or stored. */
    public static double sanitizeMs(double speedMs) {
        if (!Double.isFinite(speedMs) || speedMs < 0d) {
            return 0d;
        }
        return Math.min(speedMs, MAX_PLAUSIBLE_SPEED_MS);
    }
}
