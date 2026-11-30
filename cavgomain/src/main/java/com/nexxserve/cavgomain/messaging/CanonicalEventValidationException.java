package com.nexxserve.cavgomain.messaging;

import java.util.List;

/** Raised for a canonical envelope that must be rejected to the DLQ. */
public class CanonicalEventValidationException extends RuntimeException {

    private final List<String> violations;

    public CanonicalEventValidationException(List<String> violations) {
        super("invalid canonical event: " + String.join("; ", violations));
        this.violations = List.copyOf(violations);
    }

    public List<String> getViolations() {
        return violations;
    }
}
