import { describe, expect, it } from 'vitest';

import type { TrackRefusalReason } from '../src/definitions';
import vectors from '../test-vectors/refusals.json';

// Every reason track() refuses with on a device. The native unit tests run the same cases.
const NATIVE_REASONS: Exclude<TrackRefusalReason, 'UNAVAILABLE'>[] = [
  'invalid-options',
  'network-url',
  'no-subject',
  'box-and-points',
  'too-many-points',
  'position-outside-frame',
  'empty-range',
  'start-outside-range',
  'range-outside-video',
  'not-equirectangular',
  'find-again-with-points',
  'unknown-model',
  'threshold-outside-range',
  'max-gap-not-positive',
];

describe('the refusal cases the native tests share', () => {
  it('name only reasons the API defines', () => {
    for (const { name, code } of vectors.cases) {
      if (code !== null) expect(NATIVE_REASONS, name).toContain(code);
    }
  });

  it('cover every reason, and requests that are accepted', () => {
    const seen = new Set(vectors.cases.map((c) => c.code));
    for (const reason of NATIVE_REASONS) expect(seen, reason).toContain(reason);
    expect(seen).toContain(null);
  });

  it('have distinct names', () => {
    const names = vectors.cases.map((c) => c.name);
    expect(new Set(names).size).toBe(names.length);
  });
});
