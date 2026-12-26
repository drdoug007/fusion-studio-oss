/** Convert a shader output->input ray quaternion into FFmpeg v360's Y-down
 * coordinate system and explicit Ry(yaw)Rx(pitch)Rz(roll) rotation order. */
export function v360SamplingAngles(q: { w: number; x: number; y: number; z: number }): [number, number, number] {
    const n = Math.hypot(q.w, q.x, q.y, q.z);
    if (!Number.isFinite(n) || n < 1e-12) throw new Error('Invalid sampling quaternion');
    const w = q.w / n, x = -q.x / n, y = q.y / n, z = -q.z / n;
    const sp = Math.max(-1, Math.min(1, 2 * (w * x - y * z)));
    const pitch = Math.asin(sp);
    const yaw = Math.abs(sp) < 0.9999999
        ? Math.atan2(2 * (x * z + w * y), 1 - 2 * (x * x + y * y))
        : Math.atan2(2 * (w * y - x * z), 1 - 2 * (y * y + z * z));
    const roll = Math.abs(sp) < 0.9999999 ? Math.atan2(2 * (x * y + w * z), 1 - 2 * (x * x + z * z)) : 0;
    return [yaw, pitch, roll].map(v => v * 180 / Math.PI) as [number, number, number];
}
