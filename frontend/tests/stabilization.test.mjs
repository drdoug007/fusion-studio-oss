import assert from 'node:assert/strict';
import test from 'node:test';
import * as THREE from 'three';
import { v360SamplingAngles } from '../src/stabilization.ts';

test('OverCapture v360 rays match the shader camera and inverse gyro composition', () => {
    for (const [yaw, pitch, roll] of [[0, 0, 0], [25, -30, 12], [-140, 70, -15], [20, 90, 0]]) {
        const d = Math.PI / 180;
        // Independent matrices follow GLSL's column-major constructor literals.
        const cy = Math.cos(yaw*d), sy = Math.sin(yaw*d), cp = Math.cos(pitch*d), sp = Math.sin(pitch*d), cr = Math.cos(roll*d), sr = Math.sin(roll*d);
        const camera = new THREE.Matrix4().set(cy,0,-sy,0, 0,1,0,0, sy,0,cy,0, 0,0,0,1)
            .multiply(new THREE.Matrix4().set(1,0,0,0, 0,cp,sp,0, 0,-sp,cp,0, 0,0,0,1))
            .multiply(new THREE.Matrix4().set(cr,sr,0,0, -sr,cr,0,0, 0,0,1,0, 0,0,0,1));
        for (const gyro of [new THREE.Quaternion(), new THREE.Quaternion().setFromEuler(new THREE.Euler(-0.45,0.3,0.1,'YXZ'))]) {
            const sampling = gyro.clone().invert().multiply(new THREE.Quaternion().setFromEuler(new THREE.Euler(-pitch*d,-yaw*d,-roll*d,'YXZ')));
            const [vy,vp,vr] = v360SamplingAngles(sampling);
            const v360 = new THREE.Quaternion().setFromEuler(new THREE.Euler(vp*d,vy*d,vr*d,'YXZ'));
            for (const ray of [new THREE.Vector3(1,0,0),new THREE.Vector3(0,1,0),new THREE.Vector3(0,0,1)]) {
                const expected=ray.clone(); expected.y *= -1;
                expected.applyMatrix4(camera).applyQuaternion(gyro.clone().invert()); expected.y *= -1;
                assert.ok(ray.clone().applyQuaternion(v360).distanceTo(expected)<1e-6);
            }
        }
    }
});
