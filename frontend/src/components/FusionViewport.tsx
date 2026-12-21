import React, { forwardRef, useEffect, useImperativeHandle, useRef, useState } from 'react';
import * as THREE from 'three';
import { convertFileSrc } from '@tauri-apps/api/core';
import fragmentShader from '../shaders/fusionStitch.frag.glsl?raw';

export interface OrientationSample {
    t: number;
    w: number;
    x: number;
    y: number;
    z: number;
}

/** A single virtual-camera keyframe for an OverCapture reframing move.
 *  All angular values are in degrees; `time` is seconds into the clip. */
export interface CameraKeyframe {
    time: number;
    yaw: number;
    pitch: number;
    roll: number;
    fovDeg: number;
}

/** Virtual-camera orientation without a timestamp — the shape returned by the
 *  viewport's imperative handle. */
export type CameraState = Omit<CameraKeyframe, 'time'>;

export interface CalibrationParams {
    lensFovDeg: number;
    featherDeg: number;
    backYawDeg: number;
    backPitchDeg: number;
    backRollDeg: number;
    backGain: number;
    frontCenterX: number;
    frontCenterY: number;
    backCenterX: number;
    backCenterY: number;
    frontRadius: number;
    backRadius: number;
}

export const DEFAULT_CALIBRATION: CalibrationParams = {
    lensFovDeg: 195.0,
    featherDeg: 12.0,
    backYawDeg: 0.0,
    backPitchDeg: 0.0,
    backRollDeg: 0.0,
    backGain: 1.0,
    frontCenterX: 0.5,
    frontCenterY: 0.5,
    backCenterX: 0.5,
    backCenterY: 0.5,
    frontRadius: 0.5,
    backRadius: 0.5,
};

/** Imperative handle exposed by FusionViewport so the parent can read the live
 *  virtual camera (e.g. to snapshot it into a keyframe) or bake the camera
 *  timeline into an export curve. */
export interface FusionViewportHandle {
    getCurrentCameraState(): CameraState;
    /** Sample the combined gyro + keyframe camera path at `fps` samples per
     *  second and return a "t,yawDeg,pitchDeg,rollDeg,fovDeg" CSV for the
     *  sidecar's /export-overcapture endpoint. */
    buildOvercaptureCurve(fps?: number): string;
}

interface FusionViewportProps {
    frontFilePath: string | null;
    backFilePath: string | null;
    telemetry: OrientationSample[];
    stabilize: boolean;
    mode: 'equirect' | 'overcapture';
    calibration?: CalibrationParams;
    keyframes: CameraKeyframe[];
    onKeyframesChange?: (next: CameraKeyframe[]) => void;
    onTimeUpdate?: (currentTime: number, duration: number) => void;
}

const DEFAULT_FOV_DEG = 95;
/** Keyframes within this many seconds of the playhead count as "the keyframe at
 *  the current time" and get overwritten instead of duplicated. */
const KEYFRAME_MERGE_TOL_SEC = 0.02;

const VERTEX_SHADER = `
  varying vec2 vUv;
  void main() {
    vUv = uv;
    gl_Position = vec4(position, 1.0);
  }
`;

/** Smoothstep (cubic Hermite) easing — zero velocity at both endpoints. */
function smoothstep(t: number): number {
    return t * t * (3 - 2 * t);
}

/** Linear interpolation along the shortest angular path so yaw never takes the
 *  long way around the 360° circle. */
function shortestAngleLerp(a: number, b: number, t: number): number {
    const diff = b - a;
    const wrapped = ((diff % 360) + 540) % 360 - 180; // shortest signed delta in [-180, 180)
    return a + wrapped * t;
}

/** Sample the virtual camera from a time-sorted keyframe list at a video timestamp.
 *  Yaw follows the shortest angular path; pitch/roll/FOV use smoothstep easing. */
function sampleKeyframes(kfs: CameraKeyframe[], time: number): CameraState {
    if (kfs.length === 0) {
        return { yaw: 0, pitch: 0, roll: 0, fovDeg: DEFAULT_FOV_DEG };
    }
    if (time <= kfs[0].time) {
        return { yaw: kfs[0].yaw, pitch: kfs[0].pitch, roll: kfs[0].roll, fovDeg: kfs[0].fovDeg };
    }
    const last = kfs[kfs.length - 1];
    if (time >= last.time) {
        return { yaw: last.yaw, pitch: last.pitch, roll: last.roll, fovDeg: last.fovDeg };
    }

    // Binary search for the pair of keyframes surrounding `time`
    let lo = 0;
    let hi = kfs.length - 1;
    while (lo + 1 < hi) {
        const mid = (lo + hi) >> 1;
        if (kfs[mid].time <= time) lo = mid;
        else hi = mid;
    }

    const a = kfs[lo];
    const b = kfs[hi];
    const span = b.time - a.time;
    const t = span > 1e-6 ? (time - a.time) / span : 0;

    return {
        yaw: shortestAngleLerp(a.yaw, b.yaw, t),
        pitch: a.pitch + (b.pitch - a.pitch) * smoothstep(t),
        roll: a.roll + (b.roll - a.roll) * smoothstep(t),
        fovDeg: a.fovDeg + (b.fovDeg - a.fovDeg) * smoothstep(t),
    };
}

export const FusionViewport = forwardRef<FusionViewportHandle, FusionViewportProps>((props, ref) => {
    const {
        frontFilePath,
        backFilePath,
        telemetry,
        stabilize,
        mode,
        calibration = DEFAULT_CALIBRATION,
        keyframes,
        onKeyframesChange,
        onTimeUpdate,
    } = props;

    const containerRef = useRef<HTMLDivElement | null>(null);
    const frontVideoRef = useRef<HTMLVideoElement | null>(null);
    const backVideoRef = useRef<HTMLVideoElement | null>(null);
    const materialRef = useRef<THREE.ShaderMaterial | null>(null);

    const [isPlaying, setIsPlaying] = useState(false);
    const [currentTime, setCurrentTime] = useState(0);
    const [duration, setDuration] = useState(0);

    const formatTime = (sec: number) => {
        if (!Number.isFinite(sec) || sec < 0) return '00:00';
        const m = Math.floor(sec / 60);
        const s = Math.floor(sec % 60);
        return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
    };

    const handleSeek = (e: React.ChangeEvent<HTMLInputElement>) => {
        const newTime = parseFloat(e.target.value);
        setCurrentTime(newTime);
        if (frontVideoRef.current) frontVideoRef.current.currentTime = newTime;
        if (backVideoRef.current) backVideoRef.current.currentTime = newTime;
    };

    // OverCapture virtual camera state (radians)
    const camStateRef = useRef({
        yaw: 0,
        pitch: 0,
        roll: 0,
        fovRad: THREE.MathUtils.degToRad(DEFAULT_FOV_DEG),
        isDragging: false,
        lastX: 0,
        lastY: 0,
    });

    // Latest-value refs so the animation loop (built once on mount) always sees the
    // current keyframe list and mode without re-creating the GL pipeline.
    const keyframesRef = useRef(keyframes);
    keyframesRef.current = keyframes;
    const modeRef = useRef(mode);
    modeRef.current = mode;
    const lastTimeRef = useRef(-1);

    useImperativeHandle(ref, () => ({
        getCurrentCameraState: (): CameraState => ({
            yaw: THREE.MathUtils.radToDeg(camStateRef.current.yaw),
            pitch: THREE.MathUtils.radToDeg(camStateRef.current.pitch),
            roll: THREE.MathUtils.radToDeg(camStateRef.current.roll),
            fovDeg: THREE.MathUtils.radToDeg(camStateRef.current.fovRad),
        }),
        // Bake the gyro-stabilized virtual camera path into a CSV
        // ("t,yawDeg,pitchDeg,rollDeg,fovDeg" per line) that the sidecar feeds to
        // ffmpeg's v360@cam sendcmd for 16:9 OverCapture export.
        buildOvercaptureCurve: (fps = 30): string => {
            const duration = frontVideoRef.current?.duration ?? 0;
            if (!Number.isFinite(duration) || duration <= 0) return '';
            const step = 1 / Math.max(fps, 1);
            const qGyro = new THREE.Quaternion();
            const qKey = new THREE.Quaternion();
            const euler = new THREE.Euler();
            const lines: string[] = [];
            for (let t = 0; t <= duration; t += step) {
                const kf = sampleKeyframes(keyframes, t);
                qKey.setFromEuler(euler.set(
                    THREE.MathUtils.degToRad(kf.pitch),
                    THREE.MathUtils.degToRad(kf.yaw),
                    THREE.MathUtils.degToRad(kf.roll),
                    'YXZ',
                ));
                // Combined orientation: inverse gyro (leveling) then keyframe move
                sampleGyroQuaternion(t, qGyro);
                qGyro.invert();
                qGyro.multiply(qKey);
                euler.setFromQuaternion(qGyro, 'YXZ');
                lines.push(
                    `${t.toFixed(6)},${THREE.MathUtils.radToDeg(euler.y).toFixed(4)},` +
                    `${THREE.MathUtils.radToDeg(euler.x).toFixed(4)},${THREE.MathUtils.radToDeg(euler.z).toFixed(4)},` +
                    `${kf.fovDeg.toFixed(4)}`,
                );
            }
            return lines.join('\n');
        },
    }));

    // Binary search + SLERP quaternion lookup for current video timestamp
    const sampleGyroQuaternion = (timeSec: number, out: THREE.Quaternion): THREE.Quaternion => {
        if (!stabilize || telemetry.length === 0) {
            return out.identity();
        }
        if (timeSec <= telemetry[0].t) {
            const s = telemetry[0];
            return out.set(s.x, s.y, s.z, s.w).normalize();
        }
        const last = telemetry[telemetry.length - 1];
        if (timeSec >= last.t) {
            return out.set(last.x, last.y, last.z, last.w).normalize();
        }

        let lo = 0;
        let hi = telemetry.length - 1;
        while (lo + 1 < hi) {
            const mid = (lo + hi) >> 1;
            if (telemetry[mid].t <= timeSec) lo = mid;
            else hi = mid;
        }

        const a = telemetry[lo];
        const b = telemetry[hi];
        const span = b.t - a.t;
        const alpha = span > 1e-6 ? (timeSec - a.t) / span : 0;

        const qa = new THREE.Quaternion(a.x, a.y, a.z, a.w).normalize();
        const qb = new THREE.Quaternion(b.x, b.y, b.z, b.w).normalize();
        return out.slerpQuaternions(qa, qb, alpha);
    };

    // Initialize Three.js WebGL/Shader pipeline
    useEffect(() => {
        const container = containerRef.current;
        if (!container) return;

        const renderer = new THREE.WebGLRenderer({ antialias: false, powerPreference: 'high-performance' });
        renderer.setPixelRatio(Math.min(window.devicePixelRatio, 2));
        renderer.setSize(container.clientWidth, container.clientHeight);
        container.appendChild(renderer.domElement);

        const scene = new THREE.Scene();
        const camera = new THREE.OrthographicCamera(-1, 1, 1, -1, 0, 1);

        const frontVid = document.createElement('video');
        const backVid = document.createElement('video');
        [frontVid, backVid].forEach((v) => {
            v.crossOrigin = 'anonymous';
            v.playsInline = true;
            v.muted = true; // Unmute frontVid if audio preview is desired
            v.preload = 'auto';
        });
        frontVid.muted = false;
        frontVideoRef.current = frontVid;
        backVideoRef.current = backVid;

        const frontTex = new THREE.VideoTexture(frontVid);
        const backTex = new THREE.VideoTexture(backVid);
        [frontTex, backTex].forEach((tex) => {
            tex.minFilter = THREE.LinearFilter;
            tex.magFilter = THREE.LinearFilter;
            tex.colorSpace = THREE.SRGBColorSpace;
        });

        const material = new THREE.ShaderMaterial({
            vertexShader: VERTEX_SHADER,
            fragmentShader,
            uniforms: {
                uFrontTex: { value: frontTex },
                uBackTex: { value: backTex },
                uGyroQuat: { value: new THREE.Vector4(0, 0, 0, 1) },
                uMode: { value: mode === 'equirect' ? 0 : 1 },
                uCamEuler: { value: new THREE.Vector3(0, 0, 0) },
                uCamFovRad: { value: camStateRef.current.fovRad },
                uAspect: { value: container.clientWidth / Math.max(container.clientHeight, 1) },
                uLensFovRad: { value: THREE.MathUtils.degToRad(calibration.lensFovDeg) },
                uFeatherDeg: { value: calibration.featherDeg },
                uBackEulerOffset: { value: new THREE.Vector3(0, 0, 0) },
                uFrontCenter: { value: new THREE.Vector2(calibration.frontCenterX, calibration.frontCenterY) },
                uBackCenter: { value: new THREE.Vector2(calibration.backCenterX, calibration.backCenterY) },
                uFrontRadius: { value: calibration.frontRadius },
                uBackRadius: { value: calibration.backRadius },
                uTexAspect: { value: 2704.0 / 2624.0 },
                uBackGain: { value: calibration.backGain },
            },
        });
        materialRef.current = material;

        const quad = new THREE.Mesh(new THREE.PlaneGeometry(2, 2), material);
        scene.add(quad);

        const handleResize = () => {
            if (!container) return;
            const w = container.clientWidth;
            const h = Math.max(container.clientHeight, 1);
            renderer.setSize(w, h);
            material.uniforms.uAspect.value = w / h;
        };
        const resizeObserver = new ResizeObserver(handleResize);
        resizeObserver.observe(container);

        let rafId = 0;
        const tempQuat = new THREE.Quaternion();

        const renderLoop = () => {
            // Keep GPBK tightly synced to GPFR master clock
            if (!frontVid.paused && Math.abs(frontVid.currentTime - backVid.currentTime) > 0.03) {
                backVid.currentTime = frontVid.currentTime;
            }

            sampleGyroQuaternion(frontVid.currentTime, tempQuat);
            material.uniforms.uGyroQuat.value.set(tempQuat.x, tempQuat.y, tempQuat.z, tempQuat.w);

            // Drive the virtual camera from the keyframe timeline while the clip is
            // playing or the playhead is being scrubbed. When paused and untouched the
            // camera stays wherever the user left it (manual drag/wheel takes over).
            const kfs = keyframesRef.current;
            const currentMode = modeRef.current;
            const t = frontVid.currentTime;
            const timeChanged = t !== lastTimeRef.current;
            lastTimeRef.current = t;

            if (currentMode === 'overcapture' && kfs.length > 0 && (timeChanged || !frontVid.paused)) {
                const interp = sampleKeyframes(kfs, t);
                const cam = camStateRef.current;
                cam.yaw = THREE.MathUtils.degToRad(interp.yaw);
                cam.pitch = THREE.MathUtils.degToRad(interp.pitch);
                cam.roll = THREE.MathUtils.degToRad(interp.roll);
                cam.fovRad = THREE.MathUtils.degToRad(interp.fovDeg);
            }

            const cam = camStateRef.current;
            material.uniforms.uCamEuler.value.set(cam.yaw, cam.pitch, cam.roll);
            material.uniforms.uCamFovRad.value = cam.fovRad;

            if (frontVid.duration) {
                setDuration(frontVid.duration);
                setCurrentTime(frontVid.currentTime);
                onTimeUpdate?.(frontVid.currentTime, frontVid.duration);
            }

            renderer.render(scene, camera);
            rafId = requestAnimationFrame(renderLoop);
        };
        rafId = requestAnimationFrame(renderLoop);

        return () => {
            cancelAnimationFrame(rafId);
            resizeObserver.disconnect();
            frontVid.pause();
            backVid.pause();
            frontTex.dispose();
            backTex.dispose();
            material.dispose();
            renderer.dispose();
            if (renderer.domElement.parentNode === container) {
                container.removeChild(renderer.domElement);
            }
        };
    }, []);

    // Load new GPFR / GPBK clip pair when selected
    useEffect(() => {
        const frontVid = frontVideoRef.current;
        const backVid = backVideoRef.current;
        if (!frontVid || !backVid || !frontFilePath || !backFilePath) return;

        frontVid.src = convertFileSrc(frontFilePath);
        backVid.src = convertFileSrc(backFilePath);
        frontVid.load();
        backVid.load();
        setIsPlaying(false);
    }, [frontFilePath, backFilePath]);

    // Sync mode and calibration uniforms reactively
    useEffect(() => {
        const mat = materialRef.current;
        if (!mat) return;
        mat.uniforms.uMode.value = mode === 'equirect' ? 0 : 1;
        mat.uniforms.uLensFovRad.value = THREE.MathUtils.degToRad(calibration.lensFovDeg);
        mat.uniforms.uFeatherDeg.value = calibration.featherDeg;
        mat.uniforms.uBackEulerOffset.value.set(
            THREE.MathUtils.degToRad(calibration.backYawDeg),
            THREE.MathUtils.degToRad(calibration.backPitchDeg),
            THREE.MathUtils.degToRad(calibration.backRollDeg)
        );
        mat.uniforms.uFrontCenter.value.set(calibration.frontCenterX, calibration.frontCenterY);
        mat.uniforms.uBackCenter.value.set(calibration.backCenterX, calibration.backCenterY);
        mat.uniforms.uFrontRadius.value = calibration.frontRadius;
        mat.uniforms.uBackRadius.value = calibration.backRadius;
        mat.uniforms.uBackGain.value = calibration.backGain;
    }, [mode, calibration]);

    const togglePlay = async () => {
        const f = frontVideoRef.current;
        const b = backVideoRef.current;
        if (!f || !b) return;
        if (f.paused) {
            b.currentTime = f.currentTime;
            await Promise.all([f.play(), b.play()]);
            setIsPlaying(true);
        } else {
            f.pause();
            b.pause();
            setIsPlaying(false);
        }
    };

    // Mouse drag & wheel zoom for OverCapture reframing
    const handlePointerDown = (e: React.PointerEvent) => {
        camStateRef.current.isDragging = true;
        camStateRef.current.lastX = e.clientX;
        camStateRef.current.lastY = e.clientY;
    };

    const handlePointerMove = (e: React.PointerEvent) => {
        const cam = camStateRef.current;
        if (!cam.isDragging || mode !== 'overcapture') return;
        const dx = e.clientX - cam.lastX;
        const dy = e.clientY - cam.lastY;
        cam.lastX = e.clientX;
        cam.lastY = e.clientY;

        cam.yaw -= dx * 0.004;
        cam.pitch = THREE.MathUtils.clamp(cam.pitch + dy * 0.004, -Math.PI * 0.48, Math.PI * 0.48);
    };

    const handlePointerUp = () => {
        camStateRef.current.isDragging = false;
    };

    const handleWheel = (e: React.WheelEvent) => {
        if (mode !== 'overcapture') return;
        const cam = camStateRef.current;
        cam.fovRad = THREE.MathUtils.clamp(
            cam.fovRad + e.deltaY * 0.001,
            THREE.MathUtils.degToRad(35),
            THREE.MathUtils.degToRad(130)
        );
    };

    // Jump the playhead to a keyframe's timestamp; the render loop then snaps the
    // camera to that keyframe's framing (the time change re-engages keyframe drive).
    const seekToKeyframe = (time: number) => {
        setCurrentTime(time);
        if (frontVideoRef.current) frontVideoRef.current.currentTime = time;
        if (backVideoRef.current) backVideoRef.current.currentTime = time;
    };

    // Capture the current camera into a keyframe at the playhead, overwriting any
    // existing key within KEYFRAME_MERGE_TOL_SEC so keys never stack on top of each other.
    const addKeyframe = () => {
        const cam = camStateRef.current;
        const time = frontVideoRef.current?.currentTime ?? currentTime;
        const next: CameraKeyframe = {
            time,
            yaw: THREE.MathUtils.radToDeg(cam.yaw),
            pitch: THREE.MathUtils.radToDeg(cam.pitch),
            roll: THREE.MathUtils.radToDeg(cam.roll),
            fovDeg: THREE.MathUtils.radToDeg(cam.fovRad),
        };
        const merged = keyframes.filter((k) => Math.abs(k.time - time) >= KEYFRAME_MERGE_TOL_SEC);
        merged.push(next);
        merged.sort((a, b) => a.time - b.time);
        onKeyframesChange?.(merged);
    };

    const clearKeyframes = () => {
        onKeyframesChange?.([]);
    };

    return (
        <div className="relative w-full h-full bg-black select-none overflow-hidden">
            <div
                ref={containerRef}
                onPointerDown={handlePointerDown}
                onPointerMove={handlePointerMove}
                onPointerUp={handlePointerUp}
                onPointerLeave={handlePointerUp}
                onWheel={handleWheel}
                className="w-full h-full cursor-grab active:cursor-grabbing"
            />
            <div className="absolute bottom-4 left-4 right-4 flex items-center gap-4 bg-zinc-900/85 backdrop-blur px-4 py-2.5 rounded-lg border border-zinc-800 text-white text-sm">
                <button
                    onClick={togglePlay}
                    disabled={!frontFilePath || !backFilePath}
                    className="px-3 py-1 bg-blue-600 hover:bg-blue-500 disabled:bg-zinc-700 rounded font-medium shrink-0"
                >
                    {isPlaying ? 'Pause' : 'Play'}
                </button>

                <span className="font-mono text-xs text-zinc-300 shrink-0">
          {formatTime(currentTime)} / {formatTime(duration)}
        </span>

                <div className="relative flex-1">
                    {mode === 'overcapture' && keyframes.length > 0 && (
                        <div className="pointer-events-none absolute -top-3 left-0 right-0 h-3">
                            {keyframes.map((kf, i) => {
                                const pct = duration > 0 ? (kf.time / duration) * 100 : 0;
                                return (
                                    <button
                                        key={`${kf.time}-${i}`}
                                        onClick={() => seekToKeyframe(kf.time)}
                                        className="pointer-events-auto absolute bottom-0 h-2 w-2 -translate-x-1/2 rotate-45 rounded-[1px] bg-amber-400 ring-1 ring-amber-200/60 transition-transform hover:scale-125"
                                        style={{ left: `${pct}%` }}
                                        title={`Keyframe @ ${formatTime(kf.time)}`}
                                        aria-label={`Jump to keyframe at ${formatTime(kf.time)}`}
                                    />
                                );
                            })}
                        </div>
                    )}
                    <input
                        type="range"
                        min={0}
                        max={duration || 0}
                        step={0.01}
                        value={currentTime}
                        onChange={handleSeek}
                        disabled={!duration}
                        className="w-full h-1.5 bg-zinc-700 rounded-lg appearance-none cursor-pointer accent-blue-500"
                    />
                </div>

                {mode === 'overcapture' && (
                    <div className="flex items-center gap-2 shrink-0">
                        <button
                            onClick={addKeyframe}
                            className="px-3 py-1 bg-amber-600 hover:bg-amber-500 rounded font-medium text-xs shrink-0"
                            title="Add or update a keyframe at the current time"
                        >
                            + Keyframe
                        </button>
                        <button
                            onClick={clearKeyframes}
                            disabled={keyframes.length === 0}
                            className="px-3 py-1 bg-zinc-700 hover:bg-zinc-600 disabled:bg-zinc-800 disabled:text-zinc-500 rounded font-medium text-xs shrink-0"
                            title="Clear all keyframes"
                        >
                            Clear Keys
                        </button>
                    </div>
                )}

                <span className="text-zinc-400 text-xs shrink-0 hidden md:inline">
          {mode === 'overcapture' ? 'Drag: Pan/Tilt • Wheel: Zoom' : '360° View'}
        </span>
            </div>
        </div>
    );
});