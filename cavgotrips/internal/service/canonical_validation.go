package service

import (
	"bytes"
	"encoding/json"
	"fmt"
	"math"
	"strings"
	"time"

	"cavgotrips/internal/models"
)

const (
	// CanonicalNavigationCompletionEventType is the only navigation fact
	// cavgotrips is allowed to consume from the canonical exchange.
	CanonicalNavigationCompletionEventType = "navigation.trip.completed.v1"

	canonicalMaxFutureSkew = 24 * time.Hour
	canonicalMaxPastAge    = 365 * 24 * time.Hour
	// canonicalNoTimestamp is the deterministic fallback for facts whose
	// domain model has no usable timestamp. It is exempt from the age check.
	canonicalNoTimestamp = "1970-01-01T00:00:00Z"
)

var canonicalRequiredFields = []string{
	"event_id",
	"event_type",
	"schema_version",
	"occurred_at",
	"recorded_at",
	"source_service",
	"data",
}

// ValidateCanonicalEnvelopeJSON performs lightweight runtime validation of a
// canonical envelope. expectedEventType, when non-empty, must match exactly;
// this is how consumers reject unrelated facts delivered by a binding.
func ValidateCanonicalEnvelopeJSON(body []byte, expectedEventType string) error {
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.UseNumber()

	var envelope map[string]interface{}
	if err := decoder.Decode(&envelope); err != nil {
		return fmt.Errorf("canonical envelope is not valid JSON: %w", err)
	}
	if envelope == nil {
		return fmt.Errorf("canonical envelope is empty")
	}

	for _, field := range canonicalRequiredFields {
		value, exists := envelope[field]
		if !exists || value == nil {
			return fmt.Errorf("canonical envelope missing required field %q", field)
		}
		if field == "data" {
			if _, ok := value.(map[string]interface{}); !ok {
				return fmt.Errorf("canonical envelope field %q must be an object", field)
			}
			continue
		}
		text, ok := value.(string)
		if !ok || strings.TrimSpace(text) == "" {
			return fmt.Errorf("canonical envelope field %q must be a non-empty string", field)
		}
	}

	if expectedEventType != "" && envelope["event_type"] != expectedEventType {
		return fmt.Errorf("unexpected canonical event_type %q (want %q)", envelope["event_type"], expectedEventType)
	}
	if envelope["schema_version"] != CanonicalSchemaVersion {
		return fmt.Errorf("unsupported canonical schema_version %q", envelope["schema_version"])
	}

	now := time.Now().UTC()
	if err := validateCanonicalTimestamp("occurred_at", envelope["occurred_at"].(string), now, true); err != nil {
		return err
	}
	if err := validateCanonicalTimestamp("recorded_at", envelope["recorded_at"].(string), now, false); err != nil {
		return err
	}

	return validateCanonicalUnits(envelope["data"])
}

// ValidateCanonicalEnvelope validates an outgoing envelope using the same
// rules as incoming deliveries.
func ValidateCanonicalEnvelope(envelope models.CanonicalEvent, expectedEventType string) error {
	body, err := json.Marshal(envelope)
	if err != nil {
		return fmt.Errorf("failed to marshal canonical envelope for validation: %w", err)
	}
	return ValidateCanonicalEnvelopeJSON(body, expectedEventType)
}

func validateCanonicalTimestamp(field, value string, now time.Time, enforceSkew bool) error {
	parsed, err := time.Parse(time.RFC3339Nano, value)
	if err != nil {
		return fmt.Errorf("canonical envelope field %q is not RFC3339: %w", field, err)
	}
	if !enforceSkew || value == canonicalNoTimestamp {
		return nil
	}
	if parsed.After(now.Add(canonicalMaxFutureSkew)) {
		return fmt.Errorf("canonical envelope field %q is too far in the future: %s", field, value)
	}
	if parsed.Before(now.Add(-canonicalMaxPastAge)) {
		return fmt.Errorf("canonical envelope field %q is too old: %s", field, value)
	}
	return nil
}

// validateCanonicalUnits checks only fields whose names declare their unit.
// Ambiguous fields are intentionally left alone; this keeps validation cheap
// while stopping clearly wrong values such as speed_mps: "fast".
func validateCanonicalUnits(data interface{}) error {
	return validateCanonicalUnitsRecursive(data, "data")
}

func validateCanonicalUnitsRecursive(value interface{}, path string) error {
	switch typed := value.(type) {
	case map[string]interface{}:
		for key, child := range typed {
			childPath := path + "." + key
			if hasUnitSuffix(key) {
				number, ok := canonicalNumber(child)
				if !ok {
					return fmt.Errorf("canonical field %q must be a finite number", childPath)
				}
				if isNonNegativeUnit(key) && number < 0 {
					return fmt.Errorf("canonical field %q must not be negative", childPath)
				}
				continue
			}
			if err := validateCanonicalUnitsRecursive(child, childPath); err != nil {
				return err
			}
		}
	case []interface{}:
		for i, child := range typed {
			if err := validateCanonicalUnitsRecursive(child, fmt.Sprintf("%s[%d]", path, i)); err != nil {
				return err
			}
		}
	}
	return nil
}

func hasUnitSuffix(key string) bool {
	lower := strings.ToLower(key)
	for _, suffix := range []string{"_mps", "_kmh", "_meters", "_metres", "_seconds", "_celsius"} {
		if strings.HasSuffix(lower, suffix) {
			return true
		}
	}
	return false
}

func isNonNegativeUnit(key string) bool {
	lower := strings.ToLower(key)
	return strings.HasSuffix(lower, "_mps") || strings.HasSuffix(lower, "_kmh") ||
		strings.HasSuffix(lower, "_meters") || strings.HasSuffix(lower, "_metres") ||
		strings.HasSuffix(lower, "_seconds")
}

func canonicalNumber(value interface{}) (float64, bool) {
	switch typed := value.(type) {
	case json.Number:
		number, err := typed.Float64()
		if err != nil || math.IsNaN(number) || math.IsInf(number, 0) {
			return 0, false
		}
		return number, true
	case float64:
		if math.IsNaN(typed) || math.IsInf(typed, 0) {
			return 0, false
		}
		return typed, true
	case int:
		return float64(typed), true
	case int64:
		return float64(typed), true
	default:
		return 0, false
	}
}
