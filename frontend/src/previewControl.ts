export interface PreviewState {
    timeSec: number;
    durationSec: number;
    ready: boolean;
    seeking: boolean;
    playing: boolean;
    adaptiveSeams: boolean;
    adaptiveActive: boolean;
    adaptiveAvailable: boolean;
}
export interface PreviewPatch { timeSec?: number; playing?: boolean; adaptiveSeams?: boolean; }

export function validPreviewChange(value: unknown, state: PreviewState): value is PreviewPatch {
    if (!value || typeof value !== 'object' || Array.isArray(value) || !state.ready) return false;
    const patch = value as Record<string, unknown>;
    const entries = Object.entries(patch);
    return entries.length > 0 && entries.every(([key, v]) => key === 'timeSec'
        ? typeof v === 'number' && Number.isFinite(v) && v >= 0 && v < state.durationSec
        : (key === 'playing' || key === 'adaptiveSeams') && typeof v === 'boolean')
        && !(patch.timeSec !== undefined && patch.playing === true)
        && !(patch.playing === true && state.seeking)
        && !(patch.adaptiveSeams === true && !state.adaptiveAvailable);
}

type PreviewVideo = Pick<HTMLVideoElement, 'currentTime' | 'pause' | 'play'>;

/** Seeking deliberately pauses both sources. Clients wait for seeking=false
 * before capturing or issuing a separate play command. No calibration changes. */
export async function applyPreviewTransport(front: PreviewVideo, back: PreviewVideo,
    patch: PreviewPatch, sourceTimes?: readonly [number, number]): Promise<boolean> {
    if (patch.timeSec !== undefined) {
        if (!sourceTimes || sourceTimes.some(t => !Number.isFinite(t) || t < 0)) return false;
        front.pause(); back.pause();
        front.currentTime = sourceTimes[0]; back.currentTime = sourceTimes[1];
    }
    if (patch.playing === false) { front.pause(); back.pause(); }
    if (patch.playing === true) {
        let timer: ReturnType<typeof setTimeout> | undefined;
        try {
            await Promise.race([Promise.all([front.play(), back.play()]), new Promise<never>((_, reject) => {
                timer = setTimeout(() => reject(new Error('Preview playback timed out')), 2000);
            })]);
        } catch { front.pause(); back.pause(); return false; }
        finally { if (timer !== undefined) clearTimeout(timer); }
    }
    return true;
}
