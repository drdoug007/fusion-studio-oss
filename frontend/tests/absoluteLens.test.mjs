import assert from 'node:assert/strict';
import test from 'node:test';
import { readFileSync } from 'node:fs';
import { Matrix3, Matrix4, Vector3 } from 'three';
import { absoluteBackMatrix, radialValue } from '../src/lensCalibration.ts';
import { markerRay, fitMarkerPairs } from '../src/markerAlignment.ts';

const fixture = JSON.parse(readFileSync(new URL('../../tools/calibration/data/0640-absolute-rays.json', import.meta.url), 'utf8'));
const profile = fixture.profile;
const base = { lensMode: 2, lensFovDeg: 200, backYawDeg: 0, backPitchDeg: 0, backRollDeg: 0,
    frontCenterX: .5, frontCenterY: .5, backCenterX: .5, backCenterY: .5, frontRadius: .453, backRadius: .453 };
const rad = Math.PI / 180;

// Independent Three.js matrices model the shader's column-major constructors.
function shaderUv(body, back, cal) {
    const ray = new Vector3(...body);
    if (back) {
        const correction = new Matrix4().makeRotationY(-cal.backYawDeg * rad)
            .multiply(new Matrix4().makeRotationX(-cal.backPitchDeg * rad))
            .multiply(new Matrix4().makeRotationZ(-cal.backRollDeg * rad));
        const factory = new Matrix4().makeRotationX(profile.geometry.ANGX[0] * rad)
            .multiply(new Matrix4().makeRotationY(profile.geometry.ANGY[0] * rad))
            .multiply(new Matrix4().makeRotationZ(profile.geometry.ANGZ[0] * rad));
        ray.applyMatrix4(correction).applyMatrix4(factory.invert());
    }
    const lens = back ? profile.back : profile.front;
    const r = radialValue(Math.acos(Math.max(-1, Math.min(1, ray.z))), lens.polynomial)
        * (back ? cal.backRadius : cal.frontRadius) / .453;
    const phi = Math.atan2(ray.y, ray.x);
    return [(back ? cal.backCenterX : cal.frontCenterX) + r * Math.cos(phi) / profile.geometry.CAPW[0],
        (back ? cal.backCenterY : cal.frontCenterY) + lens.centerY / profile.geometry.CAPH[0] + r * Math.sin(phi) / profile.geometry.CAPH[0]];
}

test('preview lookup and marker inverse agree with independent SciPy frozen-candidate rays', () => {
    for (const sample of fixture.samples) {
        const uv = [sample.uvTopDown[0], 1 - sample.uvTopDown[1]];
        const projected = shaderUv(sample.bodyRay, sample.back, base);
        projected.forEach((v, i) => assert.ok(Math.abs(v - uv[i]) < 1e-8));
        const ray = markerRay(uv, sample.back, base, 2704 / 2624, profile);
        ray.forEach((v, i) => assert.ok(Math.abs(v - sample.bodyRay[i]) < 1e-8));
    }
    const actual = new Matrix3().set(...absoluteBackMatrix(profile));
    const expected = new Matrix4().makeRotationX(profile.geometry.ANGX[0] * rad)
        .multiply(new Matrix4().makeRotationY(profile.geometry.ANGY[0] * rad))
        .multiply(new Matrix4().makeRotationZ(profile.geometry.ANGZ[0] * rad)).invert();
    assert.ok(new Vector3(.3, -.4, .5).applyMatrix3(actual).distanceTo(new Vector3(.3, -.4, .5).applyMatrix4(expected)) < 1e-12);
});

test('absolute manual corrections round-trip and numerical fitting only applies improvement', () => {
    const truth = { ...base, backYawDeg: 1.2, backPitchDeg: -1.7, backRollDeg: .6,
        frontRadius: .45, backRadius: .455, frontCenterY: .502, backCenterX: .499 };
    const pairs = [-89, 89].flatMap(lon => [-28, 0, 27].map(lat => {
        const body = [Math.cos(lat * rad) * Math.sin(lon * rad), Math.sin(lat * rad), Math.cos(lat * rad) * Math.cos(lon * rad)];
        const pair = { front: shaderUv(body, false, truth), back: shaderUv(body, true, truth) };
        for (const back of [false, true]) markerRay(pair[back ? 'back' : 'front'], back, truth, 2704 / 2624, profile)
            .forEach((value, i) => assert.ok(Math.abs(value - body[i]) < 1e-12));
        return pair;
    }));
    const current = { ...truth, backYawDeg: 0, backPitchDeg: 0, backRollDeg: 0 };
    const result = fitMarkerPairs(pairs, current, 2704 / 2624, false, profile);
    assert.ok(result.applied && result.afterDeg < 1e-5 && result.afterDeg < result.beforeDeg);
    assert.equal(fitMarkerPairs(pairs, truth, 2704 / 2624, false, profile).applied, false);
    assert.throws(() => fitMarkerPairs(pairs, current, 2704 / 2624, true, profile), /cutoff/);
    assert.throws(() => markerRay([1, 1], false, base, 2704 / 2624, profile), /outside/);
});
