import React, { useEffect, useRef, useState } from 'react';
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

interface FusionViewportProps {
    frontFilePath: string | null;
    backFilePath: string | null;
    telemetry: OrientationSample[];
    stabilize: boolean;
    mode: 'equirect' | 'overcapture';
    calibration?: CalibrationParams;
    onTimeUpdate?: (currentTime: number, duration: number) => void;
}

const VERTEX_SHADER = `
  varying vec2 vUv;
  void main() {
    vUv = uv;
    gl_Position = vec4(position, 1.0);
  }
`;

export const FusionViewport: React.FC<FusionViewportProps> = ({
                                                                  frontFilePath,
                                                                  backFilePath,
                                                                  telemetry,
                                                                  stabilize,
                                                                  mode,
                                                                  calibration = DEFAULT_CALIBRATION,
                                                                  onTimeUpdate,
                                                              }) => {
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
        fovRad: THREE.MathUtils.degToRad(95),
        isDragging: false,
        lastX: 0,
        lastY: 0,
    });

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

                <span className="text-zinc-400 text-xs shrink-0 hidden md:inline">
          {mode === 'overcapture' ? 'Drag: Pan/Tilt • Wheel: Zoom' : '360° View'}
        </span>
            </div>
        </div>
    );
};