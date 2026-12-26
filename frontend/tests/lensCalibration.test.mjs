import assert from 'node:assert/strict';
import test from 'node:test';
import { radialFraction, inverseRadial, usableProfile } from '../src/lensCalibration.ts';
import { markerRay, markerRmsDeg } from '../src/markerAlignment.ts';

const front = { polynomial: [1097.605377594686, -66.334574276357, 22.838836935347, -34.405092495184], centerX: -249, centerY: 3.58, maxHalfFovDeg: 100 };
const back = { ...front, polynomial: [1097.052571093273, -68.099489445275, 24.686870932192, -34.881764127917] };
const profile = { available: true, front, back, status: 'experimental' };
const half = 97.5 * Math.PI / 180;

test('normalized radial curve has fixed center/rim and a reversible monotonic interior', () => {
    for (const lens of [front, back]) {
        assert.equal(radialFraction(0, half, lens), 0);
        assert.equal(radialFraction(half, half, lens), 1);
        let previous = -1;
        for (let i = 0; i <= 100; i++) {
            const angle = half * i / 100, r = radialFraction(angle, half, lens);
            assert.ok(r > previous); previous = r;
            assert.ok(Math.abs(inverseRadial(r, half, lens) - angle) < 1e-12);
        }
    }
    assert.ok(!usableProfile(profile, 201));
    assert.ok(!usableProfile(null, 195));
    assert.throws(() => inverseRadial(1.1, half, front));
});

test('marker inverse uses calibrated curve with Y-up UV and the existing aspect convention', () => {
    const cal = { lensFovDeg: 195, backYawDeg: 0, backPitchDeg: 0, backRollDeg: 0,
        frontCenterX: 0.5, frontCenterY: 0.5, backCenterX: 0.5, backCenterY: 0.5, frontRadius: 0.453, backRadius: 0.453 };
    const alpha = 1.1, phi = 0.4, aspect = 2704 / 2624;
    const r = radialFraction(alpha, half, front) * 0.453;
    const ray = markerRay([0.5 + r * Math.cos(phi), 0.5 + r * Math.sin(phi) * aspect], false, cal, aspect, profile);
    const expected = [Math.sin(alpha) * Math.cos(phi), Math.sin(alpha) * Math.sin(phi), Math.cos(alpha)];
    ray.forEach((v, i) => assert.ok(Math.abs(v - expected[i]) < 1e-12));
    const nominal = markerRay([0.5 + r * Math.cos(phi), 0.5 + r * Math.sin(phi) * aspect], false, cal, aspect);
    assert.ok(Math.abs(nominal[2] - ray[2]) > 0.01);
    assert.throws(() => markerRmsDeg([], cal, aspect));
    assert.equal(markerRmsDeg([{ front: [0.5, 0.5], back: [0.5, 0.5] }], { ...cal, backYawDeg: -180 }, aspect, profile), 0);
});
