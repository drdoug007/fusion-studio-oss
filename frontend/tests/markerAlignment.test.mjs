import assert from 'node:assert/strict';
import test from 'node:test';
import { Matrix4, Vector3 } from 'three';
import { fitMarkerPairs, markerRay } from '../src/markerAlignment.ts';

const base = {
    lensFovDeg: 195, backYawDeg: 0, backPitchDeg: 0, backRollDeg: 0,
    frontCenterX: 0.5, frontCenterY: 0.5, backCenterX: 0.5, backCenterY: 0.5,
    frontRadius: 0.453, backRadius: 0.453,
};
const rad = Math.PI / 180;
const aspect = 2704 / 2624;
// Generate measured UVs with independent Three.js matrices matching GLSL's
// column-major Y*X*Z matrices, rather than using the fitter's inverse mapping.
function pairsFor(cal) {
    const matrix = new Matrix4().makeRotationY(-(180 + cal.backYawDeg) * rad)
        .multiply(new Matrix4().makeRotationX(-cal.backPitchDeg * rad))
        .multiply(new Matrix4().makeRotationZ(-cal.backRollDeg * rad));
    const uv = (ray, back) => {
        const r = Math.acos(Math.max(-1, Math.min(1, ray.z))) / (cal.lensFovDeg * rad / 2)
            * (back ? cal.backRadius : cal.frontRadius);
        const phi = Math.atan2(ray.y, ray.x);
        return [(back ? cal.backCenterX : cal.frontCenterX) + r * Math.cos(phi),
            (back ? cal.backCenterY : cal.frontCenterY) + r * Math.sin(phi) * aspect];
    };
    return [-88, 88].flatMap((lon) => [-32, 0, 29].map((lat) => {
        const world = new Vector3(Math.cos(lat * rad) * Math.sin(lon * rad), Math.sin(lat * rad), Math.cos(lat * rad) * Math.cos(lon * rad));
        return { front: uv(world, false), back: uv(world.clone().applyMatrix4(matrix), true) };
    }));
}

test('inverse marker projection agrees with independent shader matrices', () => {
    const cal = { ...base, backYawDeg: 2, backPitchDeg: -3, backRollDeg: 1.5 };
    for (const pair of pairsFor(cal)) {
        const front = new Vector3(...markerRay(pair.front, false, cal, aspect));
        const back = new Vector3(...markerRay(pair.back, true, cal, aspect));
        assert.ok(front.distanceTo(back) < 1e-10);
    }
});

test('recovers signed rotation and applies a lower angular RMS', () => {
    const truth = { ...base, backYawDeg: 2.2, backPitchDeg: -3.1, backRollDeg: 1.4 };
    const result = fitMarkerPairs(pairsFor(truth), base, aspect);
    assert.equal(result.applied, true);
    assert.ok(result.afterDeg < 1e-4);
    assert.ok(result.afterDeg < result.beforeDeg);
    for (const key of ['backYawDeg', 'backPitchDeg', 'backRollDeg']) assert.ok(Math.abs(result.calibration[key] - truth[key]) < 0.001);
    assert.equal(result.calibration.lensFovDeg, base.lensFovDeg);
});

test('optional FOV fitting recovers scale and rotation with distributed pairs', () => {
    const truth = { ...base, lensFovDeg: 191.5, backYawDeg: -1.8, backPitchDeg: 2, backRollDeg: -0.9 };
    const result = fitMarkerPairs(pairsFor(truth), base, aspect, true);
    assert.equal(result.applied, true);
    assert.ok(result.afterDeg < 1e-4);
    assert.ok(Math.abs(result.calibration.lensFovDeg - truth.lensFovDeg) < 0.001);
});

test('aligned pairs do not apply a change', () => {
    const result = fitMarkerPairs(pairsFor(base), base, aspect);
    assert.equal(result.applied, false);
    assert.equal(result.calibration.backYawDeg, 0);
});

test('rejects underconstrained, invalid, and duplicate picks', () => {
    const pairs = pairsFor(base);
    assert.throws(() => fitMarkerPairs(pairs.slice(0, 1), base, aspect), /two complete/);
    assert.throws(() => fitMarkerPairs(pairs.slice(0, 2), base, aspect, true), /four pairs/);
    assert.throws(() => fitMarkerPairs([pairs[0], pairs[0]], base, aspect), /too close/);
    assert.throws(() => fitMarkerPairs(pairs, base, NaN), /Invalid/);
});
