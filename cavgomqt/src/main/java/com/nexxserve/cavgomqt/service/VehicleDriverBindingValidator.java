package com.nexxserve.cavgomqt.service;

/**
 * Checks whether the user id carried by a GPS batch really is the driver
 * currently assigned to that vehicle.
 *
 * <p>Tri-state by design: when the authoritative assignment source is
 * unavailable, or has no definitive answer, the result is {@link #UNKNOWN}.
 * Location samples must never be dropped just because the identity check
 * could not be performed — only the user_id claim is ignored in that case.
 */
public interface VehicleDriverBindingValidator {

    enum Result {
        /** Claimed user is the active driver of the vehicle: trust user_id. */
        MATCH,
        /** Claimed user is definitely a different driver: ignore user_id. */
        MISMATCH,
        /** Binding cannot be checked: ignore user_id, keep processing GPS. */
        UNKNOWN
    }

    Result check(String vehicleId, String userId);
}
