import assert from 'node:assert/strict';
import test from 'node:test';
import { mcpLensModelState, validMcpLensChange } from '../src/mcpLensModel.ts';

const lens = { polynomial: [1097, -66, 23, -34], centerX: -249, centerY: 3.5, maxHalfFovDeg: 100 };
const profile = { available: true, front: lens, back: { ...lens, maxHalfFovDeg: 99 }, status: 'experimental' };
const current = { lensMode: 0, lensFovDeg: 195 };

test('MCP distinguishes selected metadata from a nominal fallback and exposes the common domain', () => {
    assert.deepEqual(mcpLensModelState(profile, current), {
        selected: 'nominal', effective: 'nominal', metadataAvailable: true, metadataUsable: true, absoluteMetadataUsable: false, maxFovDeg: 198, experimental: true,
    });
    const fallback = mcpLensModelState(profile, { lensMode: 1, lensFovDeg: 200 });
    assert.equal(fallback.selected, 'metadata_radial');
    assert.equal(fallback.effective, 'nominal');
    assert.equal(fallback.metadataUsable, false);
    assert.equal(mcpLensModelState(null, current).maxFovDeg, null);
});
test('absolute mode requires capture geometry and preserves explicit fallback reporting', () => {
    const absolute = { ...profile, geometry: { CAPW: [3104], CAPH: [3000], ANGX: [-.18], ANGY: [180.003], ANGZ: [.25] } };
    assert.ok(validMcpLensChange({ lensMode: 2 }, current, absolute));
    assert.ok(!validMcpLensChange({ lensMode: 2, lensFovDeg: 200 }, current, absolute));
    assert.ok(!validMcpLensChange({ lensMode: 2 }, current, { ...absolute, geometry: { ...absolute.geometry, CAPW: [0] } }));
    assert.equal(mcpLensModelState(absolute, { ...current, lensMode: 2 }).effective, 'metadata_absolute');
    assert.equal(mcpLensModelState(profile, { ...current, lensMode: 2 }).effective, 'nominal');
});
test('mode commands reject unsupported metadata, fractional modes, and combined out-of-domain FOV', () => {
    assert.ok(validMcpLensChange({ lensMode: 1 }, current, profile));
    assert.ok(!validMcpLensChange({ lensMode: 1 }, current, null));
    assert.ok(!validMcpLensChange({ lensMode: 1 }, current, { ...profile, available: false }));
    assert.ok(!validMcpLensChange({ lensMode: 0.5 }, current, profile));
    assert.ok(!validMcpLensChange({ lensMode: 2 }, current, profile));
    assert.ok(!validMcpLensChange({ lensMode: 1, lensFovDeg: 200 }, current, profile));
    assert.ok(!validMcpLensChange({ lensFovDeg: 200 }, { ...current, lensMode: 1 }, profile));
    assert.ok(validMcpLensChange({ lensMode: 0 }, { ...current, lensMode: 1 }, null));
    assert.ok(validMcpLensChange({ lensMode: 1, lensFovDeg: 190 }, { ...current, lensFovDeg: 210 }, profile));
});
