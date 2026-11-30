'use strict';

/**
 * Minimal validator for the JSON Schema constructs used by the contract schemas.
 *
 * Supported: type (single type or union), required, properties,
 * additionalProperties (boolean only), items, const, enum, pattern,
 * minimum/maximum and format=date-time.
 *
 * Scope: this is intentionally NOT a general JSON Schema implementation.
 * assertSupportedSchema() rejects unsupported assertion keywords so a new
 * schema feature can never be silently ignored by this validator. Use a full
 * validator if the contracts move beyond this subset.
 */

const KEYWORDS = new Set([
  '$schema', '$id', 'title', 'description',
  'type', 'required', 'properties', 'additionalProperties', 'items',
  'const', 'enum', 'pattern', 'minimum', 'maximum', 'format',
]);

const TYPES = new Set(['object', 'array', 'string', 'number', 'integer', 'boolean', 'null']);
const FORMATS = new Set(['date-time']);
const DATE_TIME = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.\d+)?(Z|[+-]\d{2}:\d{2})$/;

function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function typeName(value) {
  if (value === null) return 'null';
  if (Array.isArray(value)) return 'array';
  return typeof value;
}

function matchesType(value, type) {
  switch (type) {
    case 'object': return isPlainObject(value);
    case 'array': return Array.isArray(value);
    case 'string': return typeof value === 'string';
    case 'number': return typeof value === 'number' && Number.isFinite(value);
    case 'integer': return Number.isInteger(value);
    case 'boolean': return typeof value === 'boolean';
    case 'null': return value === null;
    default: return false;
  }
}

function isValidDateTime(value) {
  if (typeof value !== 'string') return false;
  const match = DATE_TIME.exec(value);
  if (!match) return false;
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  const hour = Number(match[4]);
  const minute = Number(match[5]);
  const second = Number(match[6]);
  if (month < 1 || month > 12) return false;
  const daysInMonth = new Date(Date.UTC(year, month, 0)).getUTCDate();
  if (day < 1 || day > daysInMonth) return false;
  if (hour > 23 || minute > 59 || second > 59) return false;
  const zone = match[7];
  if (zone !== 'Z') {
    if (Number(zone.slice(1, 3)) > 23 || Number(zone.slice(4, 6)) > 59) return false;
  }
  return true;
}

/** Reject schemas that use keywords or values this focused validator cannot enforce. */
function assertSupportedSchema(schema, path = '$') {
  if (!isPlainObject(schema)) {
    throw new Error(`${path}: schema must be an object`);
  }
  for (const [keyword, value] of Object.entries(schema)) {
    if (!KEYWORDS.has(keyword)) {
      throw new Error(`${path}: unsupported keyword '${keyword}' (outside the validator subset)`);
    }
    switch (keyword) {
      case '$schema':
      case '$id':
      case 'title':
      case 'description':
        if (typeof value !== 'string') throw new Error(`${path}.${keyword}: must be a string`);
        break;
      case 'type': {
        const types = Array.isArray(value) ? value : [value];
        if (types.length === 0 || types.some(type => typeof type !== 'string' || !TYPES.has(type))) {
          throw new Error(`${path}.type: unsupported type ${JSON.stringify(value)}`);
        }
        break;
      }
      case 'required':
        if (!Array.isArray(value) || value.length === 0 ||
            value.some(field => typeof field !== 'string' || field.length === 0) ||
            new Set(value).size !== value.length) {
          throw new Error(`${path}.required: must be a non-empty array of unique field names`);
        }
        break;
      case 'properties':
        if (!isPlainObject(value)) throw new Error(`${path}.properties: must be an object`);
        for (const [field, child] of Object.entries(value)) {
          assertSupportedSchema(child, `${path}.properties.${field}`);
        }
        break;
      case 'additionalProperties':
        if (typeof value !== 'boolean') {
          throw new Error(`${path}.additionalProperties: only boolean values are supported`);
        }
        break;
      case 'items':
        assertSupportedSchema(value, `${path}.items`);
        break;
      case 'enum':
        if (!Array.isArray(value) || value.length === 0) {
          throw new Error(`${path}.enum: must be a non-empty array`);
        }
        break;
      case 'pattern':
        if (typeof value !== 'string') throw new Error(`${path}.pattern: must be a string`);
        try {
          new RegExp(value);
        } catch (error) {
          throw new Error(`${path}.pattern: invalid regular expression: ${error.message}`);
        }
        break;
      case 'minimum':
      case 'maximum':
        if (typeof value !== 'number' || !Number.isFinite(value)) {
          throw new Error(`${path}.${keyword}: must be a finite number`);
        }
        break;
      case 'format':
        if (!FORMATS.has(value)) throw new Error(`${path}.format: unsupported format '${value}'`);
        break;
      default:
        break;
    }
  }
}

/** Validate a value; returns a list of human-readable violations (empty means valid). */
function validate(value, schema, path = '$') {
  const errors = [];

  if (schema.type !== undefined) {
    const types = Array.isArray(schema.type) ? schema.type : [schema.type];
    if (!types.some(type => matchesType(value, type))) {
      errors.push(`${path}: expected ${types.join(' | ')}, got ${typeName(value)}`);
    }
  }

  if (Object.prototype.hasOwnProperty.call(schema, 'const') &&
      JSON.stringify(value) !== JSON.stringify(schema.const)) {
    errors.push(`${path}: must equal ${JSON.stringify(schema.const)}`);
  }

  if (schema.enum !== undefined &&
      !schema.enum.some(option => JSON.stringify(option) === JSON.stringify(value))) {
    errors.push(`${path}: must be one of ${JSON.stringify(schema.enum)}`);
  }

  if (schema.pattern !== undefined && typeof value === 'string' &&
      !new RegExp(schema.pattern).test(value)) {
    errors.push(`${path}: must match pattern ${schema.pattern}`);
  }

  if (schema.format === 'date-time' && typeof value === 'string' && !isValidDateTime(value)) {
    errors.push(`${path}: must be an RFC 3339 date-time`);
  }

  if (typeof value === 'number' && Number.isFinite(value)) {
    if (schema.minimum !== undefined && value < schema.minimum) {
      errors.push(`${path}: must be >= ${schema.minimum}`);
    }
    if (schema.maximum !== undefined && value > schema.maximum) {
      errors.push(`${path}: must be <= ${schema.maximum}`);
    }
  }

  if (isPlainObject(value)) {
    for (const field of schema.required || []) {
      if (!Object.prototype.hasOwnProperty.call(value, field)) {
        errors.push(`${path}.${field}: required property is missing`);
      }
    }
    for (const [field, childSchema] of Object.entries(schema.properties || {})) {
      if (Object.prototype.hasOwnProperty.call(value, field)) {
        errors.push(...validate(value[field], childSchema, `${path}.${field}`));
      }
    }
    if (schema.additionalProperties === false) {
      for (const field of Object.keys(value)) {
        if (!Object.prototype.hasOwnProperty.call(schema.properties || {}, field)) {
          errors.push(`${path}.${field}: additional property is not allowed`);
        }
      }
    }
  }

  if (Array.isArray(value) && schema.items !== undefined) {
    value.forEach((item, index) => {
      errors.push(...validate(item, schema.items, `${path}[${index}]`));
    });
  }

  return errors;
}

module.exports = { assertSupportedSchema, isValidDateTime, validate, KEYWORDS };
