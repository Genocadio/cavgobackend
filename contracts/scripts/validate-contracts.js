'use strict';

/**
 * Dependency-light validation for contracts/**.
 *
 * Checks: every JSON file parses and uses the supported draft, schemas stay
 * inside the documented validator subset, the common envelope is required by
 * every event schema, event types have exactly one owner in OWNERSHIP.md, and
 * every schema has passing/failing sample events.
 *
 * Run from anywhere: node contracts/scripts/validate-contracts.js
 */

const fs = require('node:fs');
const path = require('node:path');
const { assertSupportedSchema, validate } = require('./mini-json-schema');
const { SAMPLES } = require('../test/samples');

const CONTRACTS_DIR = path.resolve(__dirname, '..');
const OWNERSHIP_FILE = path.join(CONTRACTS_DIR, 'OWNERSHIP.md');
const ENVELOPE_FILE = 'event-envelope.v1.schema.json';
const DRAFT_2020_12 = 'https://json-schema.org/draft/2020-12/schema';
const ENVELOPE_REQUIRED = [
  'event_id', 'event_type', 'schema_version', 'occurred_at',
  'recorded_at', 'source_service', 'data',
];
const KNOWN_ENVELOPE_PROPERTIES = new Set([...ENVELOPE_REQUIRED, 'correlation_id']);

function listJsonFiles(directory) {
  const files = [];
  for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
    if (entry.name === 'node_modules') continue;
    const fullPath = path.join(directory, entry.name);
    if (entry.isDirectory()) {
      files.push(...listJsonFiles(fullPath));
    } else if (entry.name.endsWith('.json')) {
      files.push(fullPath);
    }
  }
  return files.sort();
}

function typesOf(schema) {
  if (schema.type === undefined) return [];
  return Array.isArray(schema.type) ? schema.type : [schema.type];
}

function checkSchemaShape(name, schema, errors) {
  const prefix = name;

  if (!schema || typeof schema !== 'object' || Array.isArray(schema)) {
    errors.push(`${prefix}: schema must be a JSON object`);
    return;
  }
  try {
    assertSupportedSchema(schema, prefix);
  } catch (error) {
    errors.push(error.message);
  }

  if (schema.$schema !== DRAFT_2020_12) {
    errors.push(`${prefix}: $schema must be ${DRAFT_2020_12}`);
  }
  if (typeof schema.$id !== 'string' || !schema.$id.endsWith(`/${name}`)) {
    errors.push(`${prefix}: $id must end with /${name}`);
  }
  if (schema.type !== 'object') {
    errors.push(`${prefix}: root type must be "object"`);
  }

  const required = Array.isArray(schema.required) ? schema.required : [];
  for (const field of ENVELOPE_REQUIRED) {
    if (!required.includes(field)) {
      errors.push(`${prefix}: required envelope field '${field}' is missing`);
    }
  }

  const properties = schema.properties && typeof schema.properties === 'object' ? schema.properties : {};
  if (name === ENVELOPE_FILE) {
    for (const field of required) {
      if (!Object.prototype.hasOwnProperty.call(properties, field)) {
        errors.push(`${prefix}: required field '${field}' is not declared in properties`);
      }
    }
  }
  for (const field of Object.keys(properties)) {
    if (!KNOWN_ENVELOPE_PROPERTIES.has(field)) {
      errors.push(`${prefix}: '${field}' is not part of the common envelope contract`);
    }
  }

  // Envelope fields are defined once, in the shared envelope schema.
  if (name !== ENVELOPE_FILE) {
    for (const field of ENVELOPE_REQUIRED.filter(field => field !== 'event_type' && field !== 'data')) {
      if (Object.prototype.hasOwnProperty.call(properties, field)) {
        errors.push(`${prefix}: envelope field '${field}' must only be defined in ${ENVELOPE_FILE}`);
      }
    }
  }

  const eventType = properties.event_type;
  if (name === ENVELOPE_FILE) {
    if (!eventType || typeof eventType.pattern !== 'string') {
      errors.push(`${prefix}: the shared envelope must constrain event_type with a pattern`);
    }
  } else if (!eventType) {
    errors.push(`${prefix}: properties.event_type is required to bind the schema to an event type`);
  } else if (Object.prototype.hasOwnProperty.call(eventType, 'const') === false &&
             !Array.isArray(eventType.enum)) {
    errors.push(`${prefix}: event_type must declare a const or enum`);
  }

  const data = properties.data;
  if (!data || !typesOf(data).includes('object')) {
    errors.push(`${prefix}: properties.data must be an object`);
  } else if (name !== ENVELOPE_FILE && data.additionalProperties !== false) {
    errors.push(`${prefix}: properties.data.additionalProperties must be false`);
  }

  if (name === ENVELOPE_FILE) {
    const fields = [...ENVELOPE_REQUIRED];
    if (required.length !== fields.length || fields.some(field => !required.includes(field))) {
      errors.push(`${prefix}: required list must be exactly the common envelope fields`);
    }
    if (schema.additionalProperties !== false) {
      errors.push(`${prefix}: additionalProperties must be false`);
    }
    for (const field of ENVELOPE_REQUIRED.filter(field => field !== 'data')) {
      if (!typesOf(properties[field] || {}).includes('string')) {
        errors.push(`${prefix}: envelope field '${field}' must be a string`);
      }
    }
    for (const field of ['occurred_at', 'recorded_at']) {
      if ((properties[field] || {}).format !== 'date-time') {
        errors.push(`${prefix}: envelope field '${field}' must use format date-time`);
      }
    }
  }
}

function eventTypesOf(schema, name, errors) {
  const eventType = schema.properties && schema.properties.event_type;
  if (!eventType) return [];
  if (Object.prototype.hasOwnProperty.call(eventType, 'const')) return [eventType.const];
  if (Array.isArray(eventType.enum)) return eventType.enum;
  errors.push(`${name}: cannot determine event type(s) from event_type const/enum`);
  return [];
}

function readOwnershipMap(errors) {
  const ownersByEventType = new Map();
  const lines = fs.readFileSync(OWNERSHIP_FILE, 'utf8').split(/\r?\n/);
  for (const line of lines) {
    if (!line.trim().startsWith('|')) continue;
    const cells = line.split('|').map(cell => cell.trim());
    if (cells.length < 6) continue;
    if (/^[-: ]+$/.test(cells[1]) || /^domain fact$/i.test(cells[1])) continue;

    const ownerMatch = cells[2].match(/`([^`]+)`/);
    const owner = ownerMatch ? ownerMatch[1] : cells[2];
    const publishes = cells[4];
    const eventTypes = publishes.match(/`[a-z][a-z0-9_.]*\.v\d+`/g) || [];
    for (const token of eventTypes) {
      const eventType = token.slice(1, -1);
      if (!ownersByEventType.has(eventType)) ownersByEventType.set(eventType, new Set());
      ownersByEventType.get(eventType).add(owner);
    }
  }

  if (ownersByEventType.size === 0) {
    errors.push('OWNERSHIP.md: no event types found in the Publishes column');
  }
  for (const [eventType, owners] of ownersByEventType) {
    if (owners.size !== 1) {
      errors.push(`OWNERSHIP.md: ${eventType} has ${owners.size} owners (${[...owners].join(', ')}); exactly one is required`);
    }
  }
  return ownersByEventType;
}

function validateAll() {
  const errors = [];
  const ownersByEventType = readOwnershipMap(errors);
  const schemas = new Map();

  for (const file of listJsonFiles(CONTRACTS_DIR)) {
    const name = path.basename(file);
    let schema;
    try {
      schema = JSON.parse(fs.readFileSync(file, 'utf8'));
    } catch (error) {
      errors.push(`${name}: invalid JSON: ${error.message}`);
      continue;
    }
    checkSchemaShape(name, schema, errors);
    schemas.set(name, schema);
  }

  if (!schemas.has(ENVELOPE_FILE)) {
    errors.push(`${ENVELOPE_FILE}: missing shared envelope schema`);
  }

  const schemaByEventType = new Map();
  for (const [name, schema] of schemas) {
    if (name === ENVELOPE_FILE) continue;
    for (const eventType of eventTypesOf(schema, name, errors)) {
      if (!ownersByEventType.has(eventType)) {
        errors.push(`${name}: ${eventType} has no owner in OWNERSHIP.md`);
      }
      if (schemaByEventType.has(eventType)) {
        errors.push(`${eventType} is declared by both ${schemaByEventType.get(eventType)} and ${name}`);
      }
      schemaByEventType.set(eventType, name);
    }
  }

  const envelopeSchema = schemas.get(ENVELOPE_FILE);
  if (envelopeSchema) {
    for (const sample of SAMPLES) {
      const schema = schemas.get(sample.schema);
      if (!schema) {
        errors.push(`sample ${sample.schema}/${sample.name}: schema not found`);
        continue;
      }
      const issues = [
        ...validate(sample.event, envelopeSchema, 'event'),
        ...(sample.schema === ENVELOPE_FILE ? [] : validate(sample.event, schema, 'event')),
      ];
      const actualValid = issues.length === 0;
      if (actualValid !== sample.valid) {
        const detail = issues.length ? issues.join('; ') : 'no violations found';
        errors.push(`sample ${sample.schema}/${sample.name}: expected ${sample.valid ? 'valid' : 'invalid'}, got ${actualValid ? 'valid' : `invalid (${detail})`}`);
      }
    }
  }

  for (const name of schemas.keys()) {
    const samples = SAMPLES.filter(sample => sample.schema === name);
    if (!samples.some(sample => sample.valid)) errors.push(`${name}: no positive sample`);
    if (!samples.some(sample => !sample.valid)) errors.push(`${name}: no negative sample`);
  }

  return {
    errors,
    schemaCount: schemas.size,
    eventTypeCount: ownersByEventType.size,
    sampleCount: SAMPLES.length,
  };
}

if (require.main === module) {
  const result = validateAll();
  if (result.errors.length > 0) {
    console.error(`Contract validation FAILED (${result.errors.length} error(s)):`);
    for (const error of result.errors) console.error(`  - ${error}`);
    process.exitCode = 1;
  } else {
    console.log(`Contract validation OK: ${result.schemaCount} schemas, ` +
      `${result.eventTypeCount} owned event types, ${result.sampleCount} samples.`);
  }
}

module.exports = { validateAll, ENVELOPE_FILE, ENVELOPE_REQUIRED };
