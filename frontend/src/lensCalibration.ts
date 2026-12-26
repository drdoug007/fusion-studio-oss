export interface LensMetadata {
    polynomial: [number, number, number, number];
    centerX: number;
    centerY: number;
    maxHalfFovDeg: number;
}
export interface LensProfile {
    available: boolean;
    front?: LensMetadata;
    back?: LensMetadata;
    fingerprint?: string;
    status: string;
    geometry?: Record<string, number[]>;
}

/** Experimental Fusion candidate, not the modern FOVL/POLY convention.
 * Absolute factory crop/center coordinates deliberately remain unapplied. */
export function radialValue(angle: number, p: readonly number[]): number {
    return angle * (p[0] + angle * (p[1] + angle * (p[2] + angle * p[3])));
}
export function radialFraction(angle: number, halfFov: number, lens: LensMetadata): number {
    return radialValue(angle, lens.polynomial) / radialValue(halfFov, lens.polynomial);
}
export function inverseRadial(fraction: number, halfFov: number, lens: LensMetadata): number {
    if (fraction < 0 || fraction > 1 || halfFov > lens.maxHalfFovDeg * Math.PI / 180 + 1e-8)
        throw new Error('Marker outside supported metadata radial domain.');
    let lo = 0, hi = halfFov;
    for (let i = 0; i < 48; i++) {
        const mid = (lo + hi) / 2;
        if (radialFraction(mid, halfFov, lens) < fraction) lo = mid;
        else hi = mid;
    }
    return (lo + hi) / 2;
}

export function usableProfile(profile: LensProfile | null, fullFov: number): profile is LensProfile & { front: LensMetadata; back: LensMetadata } {
    return !!(profile?.available && profile.front && profile.back
        && fullFov / 2 <= Math.min(profile.front.maxHalfFovDeg, profile.back.maxHalfFovDeg));
}

/** Fixed absolute-capture candidate validated on 0640. UVs here are Y-up,
 * matching video textures. CTRX and depth translation remain unapplied. */
export function usableAbsoluteProfile(profile: LensProfile | null, fullFov: number): profile is LensProfile & { front: LensMetadata; back: LensMetadata; geometry: Record<string, number[]> } {
    return usableProfile(profile, fullFov) && ['CAPW', 'CAPH', 'ANGX', 'ANGY', 'ANGZ'].every(key => {
        const values = profile.geometry?.[key];
        return values?.length === 1 && Number.isFinite(values[0]) && (!key.startsWith('CAP') || values[0] > 0);
    });
}

/** Row-major body-to-Back matrix: transpose(Rx(ANGX) Ry(ANGY) Rz(ANGZ)).
 * This is intrinsic XYZ, not the renderer's user-correction Euler convention. */
export function absoluteBackMatrix(profile: LensProfile): number[] {
    if (!usableAbsoluteProfile(profile, 180)) throw new Error('Absolute metadata geometry unavailable.');
    const [x, y, z] = ['ANGX', 'ANGY', 'ANGZ'].map(key => profile.geometry[key][0] * Math.PI / 180);
    const cx = Math.cos(x), sx = Math.sin(x), cy = Math.cos(y), sy = Math.sin(y), cz = Math.cos(z), sz = Math.sin(z);
    return [cy * cz, cx * sz + sx * sy * cz, sx * sz - cx * sy * cz,
        -cy * sz, cx * cz - sx * sy * sz, sx * cz + cx * sy * sz,
        sy, -sx * cy, cx * cy];
}
