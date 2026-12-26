import { inverseRadial, radialValue, usableProfile, usableAbsoluteProfile, absoluteBackMatrix, type LensProfile } from './lensCalibration.ts';
export type MarkerUv = readonly [number, number];
export interface AlignmentPair { front: MarkerUv; back: MarkerUv }
export interface MarkerGeometry {
    lensMode?: number;
    lensFovDeg: number;
    backYawDeg: number;
    backPitchDeg: number;
    backRollDeg: number;
    frontCenterX: number;
    frontCenterY: number;
    backCenterX: number;
    backCenterY: number;
    frontRadius: number;
    backRadius: number;
}
export type GeometryFitPatch = Pick<MarkerGeometry, 'lensFovDeg' | 'backYawDeg' | 'backPitchDeg' | 'backRollDeg'>;
export interface MarkerFitResult {
    calibration: GeometryFitPatch;
    applied: boolean;
    beforeDeg: number;
    afterDeg: number;
    pairErrors: { beforeDeg: number; afterDeg: number }[];
}
type Vec3 = [number, number, number];
const RAD = Math.PI / 180;
const KEYS = ['backYawDeg', 'backPitchDeg', 'backRollDeg', 'lensFovDeg'] as const;
const dot = (a: Vec3, b: Vec3) => a.reduce((sum, v, i) => sum + v * b[i], 0);

/** Same picked source features under two projection hypotheses; no fitting or
 * geometry changes. Angular RMS is independent of preview resolution. */
export function markerRmsDeg(pairs: readonly AlignmentPair[], cal: MarkerGeometry, aspect: number, profile: LensProfile | null = null): number {
    if (pairs.length === 0) throw new Error('No complete marker pairs.');
    const squared = pairs.map((pair) => {
        const a = markerRay(pair.front, false, cal, aspect, profile);
        const b = markerRay(pair.back, true, cal, aspect, profile);
        const cross: Vec3 = [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]];
        return (Math.atan2(Math.hypot(...cross), dot(a, b)) / RAD) ** 2;
    });
    return Math.sqrt(squared.reduce((a, b) => a + b, 0) / pairs.length);
}

/** Inverse of fusionStitch.frag.glsl's equidistant UV map and column-major
 * Y*X*Z back rotation. Shared gyro rotation cancels from angular pair error.
 * This measures picked points only; image projection remains on the GPU. */
export function markerRay(uv: MarkerUv, back: boolean, cal: MarkerGeometry, aspect: number, profile: LensProfile | null = null): Vec3 {
    const absolute = cal.lensMode === 2;
    if (absolute && !usableAbsoluteProfile(profile, cal.lensFovDeg)) throw new Error('Absolute metadata geometry unavailable at this FOV.');
    if (absolute && usableAbsoluteProfile(profile, cal.lensFovDeg)) {
        const lens = back ? profile.back : profile.front;
        const radiusScale = (back ? cal.backRadius : cal.frontRadius) / 0.453;
        const x = (uv[0] - (back ? cal.backCenterX : cal.frontCenterX)) * profile.geometry.CAPW[0] / radiusScale;
        const y = ((uv[1] - (back ? cal.backCenterY : cal.frontCenterY)) * profile.geometry.CAPH[0] - lens.centerY) / radiusScale;
        const r = Math.hypot(x, y), halfFov = cal.lensFovDeg * RAD / 2;
        const alpha = inverseRadial(r / radialValue(halfFov, lens.polynomial), halfFov, lens);
        const scale = r > 0 ? Math.sin(alpha) / r : 0;
        let local: Vec3 = [x * scale, y * scale, Math.cos(alpha)];
        if (!back) return local;
        const m = absoluteBackMatrix(profile);
        local = [0, 1, 2].map(i => m[i] * local[0] + m[3 + i] * local[1] + m[6 + i] * local[2]) as Vec3;
        return undoBackCorrection(local, cal, false);
    }
    const x = uv[0] - (back ? cal.backCenterX : cal.frontCenterX);
    const y = (uv[1] - (back ? cal.backCenterY : cal.frontCenterY)) / aspect;
    const r = Math.hypot(x, y);
    const fraction = r / (back ? cal.backRadius : cal.frontRadius);
    const alpha = usableProfile(profile, cal.lensFovDeg)
        ? inverseRadial(fraction, cal.lensFovDeg * RAD / 2, back ? profile.back : profile.front)
        : fraction * cal.lensFovDeg * RAD / 2;
    const scale = r > 0 ? Math.sin(alpha) / r : 0;
    const local: Vec3 = [x * scale, y * scale, Math.cos(alpha)];
    if (!back) return local;
    return undoBackCorrection(local, cal, true);
}

function undoBackCorrection(local: Vec3, cal: MarkerGeometry, nominal: boolean): Vec3 {
    const yaw = ((nominal ? 180 : 0) + cal.backYawDeg) * RAD;
    const pitch = cal.backPitchDeg * RAD;
    const roll = cal.backRollDeg * RAD;
    const xx = Math.cos(yaw) * local[0] + Math.sin(yaw) * local[2];
    const zz = -Math.sin(yaw) * local[0] + Math.cos(yaw) * local[2];
    const yy = Math.cos(pitch) * local[1] - Math.sin(pitch) * zz;
    const z = Math.sin(pitch) * local[1] + Math.cos(pitch) * zz;
    return [Math.cos(roll) * xx - Math.sin(roll) * yy, Math.sin(roll) * xx + Math.cos(roll) * yy, z];
}

function solve(matrix: number[][], rhs: number[]): number[] | null {
    const rows = matrix.map((row, i) => [...row, rhs[i]]);
    for (let col = 0; col < rhs.length; col++) {
        let pivot = col;
        for (let i = col + 1; i < rhs.length; i++) if (Math.abs(rows[i][col]) > Math.abs(rows[pivot][col])) pivot = i;
        [rows[col], rows[pivot]] = [rows[pivot], rows[col]];
        const divisor = rows[col][col];
        if (Math.abs(divisor) < 1e-14) return null;
        for (let j = col; j <= rhs.length; j++) rows[col][j] /= divisor;
        for (let i = 0; i < rhs.length; i++) {
            if (i === col) continue;
            const factor = rows[i][col];
            for (let j = col; j <= rhs.length; j++) rows[i][j] -= factor * rows[col][j];
        }
    }
    return rows.map((row) => row[rhs.length]);
}

/** Bounded damped least squares on unit-ray residuals. Accept only if the actual
 * angular RMS decreases; no AI request, color change, or feather compensation. */
export function fitMarkerPairs(pairs: readonly AlignmentPair[], current: MarkerGeometry, aspect: number, fitFov = false, profile: LensProfile | null = null): MarkerFitResult {
    if (current.lensMode === 2 && fitFov) throw new Error('Absolute metadata uses fixed polynomial scale; FOV controls only the image cutoff.');
    if (profile && !usableProfile(profile, current.lensFovDeg)) throw new Error('Metadata radial mode is unavailable at this FOV.');
    if (pairs.length < 2) throw new Error('Pick at least two complete pairs on separated stationary features.');
    if (fitFov && pairs.length < 4) throw new Error('FOV fitting needs at least four pairs spread across both seams.');
    if (!Number.isFinite(aspect) || aspect <= 0 || !Object.values(current).every(Number.isFinite)
        || current.frontRadius <= 0 || current.backRadius <= 0 || current.lensFovDeg <= 0
        || pairs.some((p) => [...p.front, ...p.back].some((v) => !Number.isFinite(v) || v < 0 || v > 1))) {
        throw new Error('Invalid marker coordinates or lens calibration.');
    }
    const rays = pairs.map((p) => markerRay(p.front, false, current, aspect, profile));
    const crossLength = (a: Vec3, b: Vec3) => Math.sqrt(Math.max(0, 1 - dot(a, b) ** 2));
    if (!rays.some((a) => rays.some((b) => crossLength(a, b) > Math.sin(5 * RAD)))) {
        throw new Error('Marker pairs are too close or opposite; spread them across different heights and seams.');
    }
    const keys = fitFov ? KEYS : KEYS.slice(0, 3);
    const patch = (values: number[]): MarkerGeometry => ({ ...current, ...Object.fromEntries(keys.map((key, i) => [key, values[i]])) });
    const residual = (values: number[]) => {
        const cal = patch(values);
        return pairs.flatMap((p) => {
            const f = markerRay(p.front, false, cal, aspect, profile);
            const b = markerRay(p.back, true, cal, aspect, profile);
            return f.map((value, i) => value - b[i]);
        });
    };
    const cost = (r: number[]) => r.reduce((sum, value) => sum + value * value, 0);
    let values = keys.map((key) => current[key]);
    let lambda = 1e-5;
    for (let iteration = 0; iteration < 100; iteration++) {
        const r = residual(values);
        const derivatives = keys.map((_, i) => {
            const perturbed = [...values];
            perturbed[i] += 0.001;
            return residual(perturbed).map((value, j) => (value - r[j]) / 0.001);
        });
        const normal = keys.map((_, i) => keys.map((_, j) => derivatives[i].reduce((sum, v, k) => sum + v * derivatives[j][k], 0) + (i === j ? lambda : 0)));
        const rhs = derivatives.map((d) => -d.reduce((sum, v, k) => sum + v * r[k], 0));
        const step = solve(normal, rhs);
        if (!step || !step.every(Number.isFinite)) break;
        const next = values.map((value, i) => Math.max(keys[i] === 'lensFovDeg' ? 185 : -10,
            Math.min(keys[i] === 'lensFovDeg' ? (profile?.front && profile.back ? Math.min(205, 2 * profile.front.maxHalfFovDeg, 2 * profile.back.maxHalfFovDeg) : 205) : 10, value + Math.max(-2, Math.min(2, step[i])))));
        if (cost(residual(next)) < cost(r)) {
            values = next;
            lambda = Math.max(1e-10, lambda / 3);
            if (Math.max(...step.map(Math.abs)) < 1e-7) break;
        } else {
            lambda *= 10;
            if (lambda > 1e6) break;
        }
    }
    const errors = (cal: MarkerGeometry) => pairs.map((p) => {
        const a = markerRay(p.front, false, cal, aspect, profile);
        const b = markerRay(p.back, true, cal, aspect, profile);
        // atan2 remains accurate when the rays nearly coincide.
        const cross: Vec3 = [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]];
        return Math.atan2(Math.hypot(...cross), dot(a, b)) / RAD;
    });
    const before = errors(current);
    const candidate = patch(values);
    const after = errors(candidate);
    const rms = (numbers: number[]) => Math.sqrt(numbers.reduce((sum, n) => sum + n * n, 0) / numbers.length);
    const beforeDeg = rms(before);
    const afterDeg = rms(after);
    const applied = Number.isFinite(afterDeg) && beforeDeg - afterDeg > Math.max(1e-5, beforeDeg * 1e-6);
    const selected = applied ? candidate : current;
    return {
        calibration: { lensFovDeg: selected.lensFovDeg, backYawDeg: selected.backYawDeg, backPitchDeg: selected.backPitchDeg, backRollDeg: selected.backRollDeg },
        applied, beforeDeg, afterDeg,
        pairErrors: before.map((value, i) => ({ beforeDeg: value, afterDeg: after[i] })),
    };
}
