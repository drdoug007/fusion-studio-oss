/** Dynamic programming on a tiny GPU-measured overlap grid. No pixels are
 * projected here. Offsets are angular corrections to the blending boundary. */
export interface SeamGrid { width: number; height: number; costs: Float32Array; }
export interface SeamHistory { time: number; offsets: Float32Array; }

export function seamSceneChanged(before: Uint8Array | undefined, after: Uint8Array): boolean {
    if (!before || before.length !== after.length) return false;
    let change = 0, count = 0;
    for (let i = 0; i < after.length; i += 4) {
        if (before[i + 1] > 127 && after[i + 1] > 127) { change += Math.abs(before[i + 2] - after[i + 2]); count++; }
    }
    return count >= after.length / 4 * .2 && change / Math.max(1, count) > 45;
}

export function solveSeam(grid: SeamGrid, maxOffsetRad: number, previous?: Float32Array): Float32Array {
    const { width, height, costs } = grid;
    if (width < 3 || !(width % 2) || height < 2 || costs.length !== width * height
        || !Number.isFinite(maxOffsetRad) || maxOffsetRad <= 0 || (previous && previous.length !== height)) throw new Error('Invalid seam grid');
    const center = (width - 1) / 2;
    const step = maxOffsetRad / center;
    const parents = new Int16Array(costs.length);
    let scores = new Float64Array(width);
    for (let y = 0; y < height; y++) {
        const next = new Float64Array(width).fill(Infinity);
        for (let x = 0; x < width; x++) {
            // Both seam halves meet at the body poles. Anchor their endpoints
            // to the same nominal boundary so independent paths cannot tear.
            if ((y === 0 || y === height - 1) && x !== center) continue;
            const value = costs[y * width + x];
            if (!Number.isFinite(value) || value < 0) continue;
            const offset = (x - center) * step;
            // Center bias breaks ties deterministically. History is a soft
            // preference, not a substitute for image agreement.
            const local = value + .015 * (offset / maxOffsetRad) ** 2
                + (previous ? .08 * ((offset - previous[y]) / maxOffsetRad) ** 2 : 0);
            if (y === 0) { next[x] = local; continue; }
            for (let px = Math.max(0, x - 1); px <= Math.min(width - 1, x + 1); px++) {
                const candidate = scores[px] + local + .02 * Math.abs(x - px);
                if (candidate < next[x]) { next[x] = candidate; parents[y * width + x] = px; }
            }
        }
        scores = next;
    }
    let column = Math.floor(center);
    for (let x = 0; x < width; x++) if (scores[x] < scores[column]) column = x;
    if (!Number.isFinite(scores[column])) return new Float32Array(height); // no supported continuous path
    const result = new Float32Array(height);
    for (let y = height - 1; y >= 0; y--) {
        result[y] = (column - center) * step;
        column = parents[y * width + column];
    }
    return result;
}

/** Time-based smoothing with a slew limit. A seek/gap or calibration change
 * starts a fresh estimate; repeated paused renders cannot make the seam drift. */
export function smoothSeam(target: Float32Array, time: number, history?: SeamHistory): SeamHistory {
    if (!Number.isFinite(time) || [...target].some(v => !Number.isFinite(v))) throw new Error('Invalid seam sample');
    const dt = history ? time - history.time : Infinity;
    if (!history || history.offsets.length !== target.length || dt < 0 || dt > .75) return { time, offsets: target.slice() };
    if (dt === 0) return history;
    const blend = 1 - Math.exp(-dt / .65);
    const maxMove = dt * Math.PI / 180 * 2; // at most 2 degrees per second
    return { time, offsets: Float32Array.from(target, (value, row) => history.offsets[row]
        + Math.max(-maxMove, Math.min(maxMove, (value - history.offsets[row]) * blend))) };
}
