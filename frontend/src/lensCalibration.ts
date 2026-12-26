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
