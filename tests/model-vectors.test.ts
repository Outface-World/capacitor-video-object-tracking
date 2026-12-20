import { describe, expect, it } from 'vitest';

import type { DetectRefusalReason, LoadRefusalReason } from '../src/definitions';
import detectVectors from '../test-vectors/detect-refusals.json';
import modelVectors from '../test-vectors/models.json';
import yoloxVectors from '../test-vectors/yolox.json';

// The reasons decided from the options alone, before a frame is read. The rest
// (`interrupted`, `failed`) come from a run, and are checked on devices.
const DETECT_REASONS: Exclude<DetectRefusalReason, 'UNAVAILABLE' | 'interrupted' | 'failed'>[] = [
  'invalid-options',
  'network-url',
  'unknown-model',
  'unknown-label',
  'confidence-outside-range',
  'max-results-below-one',
  'unreadable-video',
  'time-outside-video',
  'not-equirectangular',
];

// The reasons decided from the options, the description and the tensors. The rest (`no-file`,
// `not-a-model`, `load-failed`) need a file, and are checked on devices.
const REQUEST_REASONS: LoadRefusalReason[] = ['invalid-options', 'network-url'];
const DESCRIPTION_REASONS: LoadRefusalReason[] = ['invalid-options', 'missing-description', 'unsupported-output-type'];
const FIT_REASONS: LoadRefusalReason[] = ['model-mismatch'];

function distinct(names: string[]): void {
  expect(new Set(names).size).toBe(names.length);
}

function covers(codes: (string | null)[], reasons: string[]): void {
  const seen = new Set(codes);
  for (const code of codes) if (code !== null) expect(reasons).toContain(code);
  for (const reason of reasons) expect(seen, reason).toContain(reason);
  expect(seen).toContain(null);
}

describe('the detect() cases the native tests share', () => {
  it('name only reasons the API defines, and cover each with an accepted request', () => {
    covers(
      detectVectors.cases.map((c) => c.code),
      DETECT_REASONS,
    );
  });

  it('list the reasons in the order the API checks them, after the accepted requests', () => {
    const order = detectVectors.cases.map((c) => c.code).filter((c): c is string => c !== null);
    const firsts = DETECT_REASONS.map((r) => order.indexOf(r));
    expect([...firsts].sort((a, b) => a - b)).toEqual(firsts);
  });

  it('have distinct names', () => {
    distinct(detectVectors.cases.map((c) => c.name));
  });
});

describe('the loadModel() cases the native tests share', () => {
  it('name only reasons the API defines, and cover each', () => {
    covers(
      modelVectors.requests.map((c) => c.code),
      REQUEST_REASONS,
    );
    covers(
      modelVectors.descriptions.map((c) => c.code),
      DESCRIPTION_REASONS,
    );
    covers(
      modelVectors.fits.map((c) => c.code),
      FIT_REASONS,
    );
  });

  it('say what a mismatch expected and found, and which fields are missing', () => {
    for (const c of modelVectors.fits) if (c.code !== null) expect(c.says?.length, c.name).toBeGreaterThan(0);
    for (const c of modelVectors.descriptions) {
      if (c.code === 'missing-description') expect(c.missing?.length, c.name).toBeGreaterThan(0);
    }
  });

  it('have distinct names', () => {
    distinct([...modelVectors.requests, ...modelVectors.descriptions, ...modelVectors.fits].map((c) => c.name));
  });
});

describe('the decoding cases the native tests share', () => {
  it('expect boxes inside the frame, the most confident first, with labels the model names', () => {
    for (const c of yoloxVectors.cases) {
      const confidences = c.expected.map((d) => d.confidence);
      expect(
        [...confidences].sort((a, b) => b - a),
        c.name,
      ).toEqual(confidences);
      for (const d of c.expected) {
        expect(c.labels, c.name).toContain(d.label);
        expect(d.confidence, c.name).toBeGreaterThan(0);
        expect(d.confidence, c.name).toBeLessThanOrEqual(1);
        expect(d.box.x + d.box.width, c.name).toBeLessThanOrEqual(1 + 1e-9);
        expect(d.box.y + d.box.height, c.name).toBeLessThanOrEqual(1 + 1e-9);
        expect(Math.min(d.box.x, d.box.y, d.box.width, d.box.height), c.name).toBeGreaterThanOrEqual(0);
      }
    }
  });

  it('include a frame with nothing in it', () => {
    expect(yoloxVectors.cases.some((c) => c.expected.length === 0)).toBe(true);
  });

  it('have distinct names', () => {
    distinct(yoloxVectors.cases.map((c) => c.name));
  });
});
