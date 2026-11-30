'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { assertSupportedSchema, isValidDateTime, validate } = require('../scripts/mini-json-schema');
const { validateAll, ENVELOPE_FILE } = require('../scripts/validate-contracts');
const { SAMPLES } = require('./samples');

const CONTRACTS_DIR = path.resolve(__dirname, '..');

function loadSchema(name) {
  const directory = name === ENVELOPE_FILE ? 'schemas' : 'events';
  return JSON.parse(fs.readFileSync(path.join(CONTRACTS_DIR, directory, name), 'utf8'));
}

test('all contracts pass schema, ownership and sample validation', () => {
  const result = validateAll();
  assert.deepEqual(result.errors, []);
  assert.ok(result.schemaCount >= 8, `expected at least 8 schemas, got ${result.schemaCount}`);
  assert.equal(result.sampleCount, SAMPLES.length);
});

test('every schema has positive and negative sample events', () => {
  const names = [
    ENVELOPE_FILE,
    ...fs.readdirSync(path.join(CONTRACTS_DIR, 'events')).filter(name => name.endsWith('.schema.json')),
  ];
  for (const name of names) {
    const samples = SAMPLES.filter(sample => sample.schema === name);
    assert.ok(samples.some(sample => sample.valid), `${name}: missing positive sample`);
    assert.ok(samples.some(sample => !sample.valid), `${name}: missing negative sample`);
  }
});

test('valid samples pass both envelope and event schemas; invalid samples fail', () => {
  const envelopeSchema = loadSchema(ENVELOPE_FILE);
  for (const sample of SAMPLES) {
    const eventSchema = sample.schema === ENVELOPE_FILE ? null : loadSchema(sample.schema);
    const errors = [
      ...validate(sample.event, envelopeSchema, 'event'),
      ...(eventSchema ? validate(sample.event, eventSchema, 'event') : []),
    ];
    if (sample.valid) {
      assert.deepEqual(errors, [], `${sample.schema}/${sample.name} should be valid`);
    } else {
      assert.ok(errors.length > 0, `${sample.schema}/${sample.name} should be invalid`);
    }
  }
});

test('date-time format rejects impossible and malformed timestamps', () => {
  assert.equal(isValidDateTime('2026-11-30T10:15:30Z'), true);
  assert.equal(isValidDateTime('2026-11-30T10:15:30.123+01:00'), true);
  assert.equal(isValidDateTime('2026-02-30T10:15:30Z'), false);
  assert.equal(isValidDateTime('2026-11-30T25:15:30Z'), false);
  assert.equal(isValidDateTime('2026-11-30T10:15:30+25:00'), false);
  assert.equal(isValidDateTime('yesterday'), false);
});

test('unsupported schema keywords fail fast instead of being silently ignored', () => {
  assert.throws(
    () => assertSupportedSchema({ type: 'object', exclusiveMinimum: 0 }),
    /unsupported keyword 'exclusiveMinimum'/,
  );
  assert.throws(
    () => assertSupportedSchema({ type: 'string', format: 'email' }),
    /unsupported format 'email'/,
  );
});
