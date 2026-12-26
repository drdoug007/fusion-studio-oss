import { type LensProfile, usableProfile, usableAbsoluteProfile } from './lensCalibration.ts';

export type McpLensModelState = {
    selected: 'nominal' | 'metadata_radial' | 'metadata_absolute';
    effective: 'nominal' | 'metadata_radial' | 'metadata_absolute';
    metadataAvailable: boolean;
    metadataUsable: boolean;
    absoluteMetadataUsable: boolean;
    maxFovDeg: number | null;
    experimental: true;
};

export function mcpLensModelState(profile: LensProfile | null, calibration: { lensMode: number; lensFovDeg: number }): McpLensModelState {
    const maxFovDeg = profile?.available && profile.front && profile.back
        ? 2 * Math.min(profile.front.maxHalfFovDeg, profile.back.maxHalfFovDeg) : null;
    const metadataAvailable = maxFovDeg !== null;
    const metadataUsable = usableProfile(profile, calibration.lensFovDeg);
    const absoluteMetadataUsable = usableAbsoluteProfile(profile, calibration.lensFovDeg);
    const selected = calibration.lensMode === 2 ? 'metadata_absolute' : calibration.lensMode === 1 ? 'metadata_radial' : 'nominal';
    return {
        selected,
        effective: selected === 'metadata_absolute' ? (absoluteMetadataUsable ? selected : 'nominal') : (selected === 'metadata_radial' && metadataUsable ? selected : 'nominal'),
        metadataAvailable,
        metadataUsable,
        absoluteMetadataUsable,
        maxFovDeg,
        experimental: true,
    };
}

/** Validate the final combined mode/FOV so a queued command cannot bypass the
 * profile's angular domain or leave the renderer silently using its fallback. */
export function validMcpLensChange(patch: Record<string, number>, current: { lensMode: number; lensFovDeg: number }, profile: LensProfile | null): boolean {
    if ('lensMode' in patch && ![0, 1, 2].includes(patch.lensMode)) return false;
    if (!('lensMode' in patch) && !('lensFovDeg' in patch)) return true;
    const mode = patch.lensMode ?? current.lensMode;
    const fov = patch.lensFovDeg ?? current.lensFovDeg;
    return mode === 0 || (Number.isFinite(fov) && (mode === 2 ? usableAbsoluteProfile(profile, fov) : mode === 1 && usableProfile(profile, fov)));
}
