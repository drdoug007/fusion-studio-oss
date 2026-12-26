import { v360SamplingAngles } from '../stabilization';
import { boundedPreviewSize, previewJpeg, type McpPreviewCapture, type McpPreviewImage } from '../mcpPreview';
import { type LensProfile, usableProfile, usableAbsoluteProfile, absoluteBackMatrix } from '../lensCalibration';
import React, { forwardRef, useEffect, useImperativeHandle, useRef, useState } from 'react';
import * as THREE from 'three';
import { convertFileSrc } from '@tauri-apps/api/core';
import fragmentShader from '../shaders/fusionStitch.frag.glsl?raw';
import { fitMarkerPairs, markerRmsDeg, type GeometryFitPatch, type MarkerFitResult } from '../markerAlignment';
import { GpuAdaptiveSeams } from '../gpuAdaptiveSeams';
import { applyPreviewTransport, validPreviewChange, type PreviewPatch, type PreviewState } from '../previewControl';

export interface OrientationSample {
    t: number;
    w: number;
    x: number;
    y: number;
    z: number;
}

/** Gyro telemetry for a clip: the sampled orientation quaternions plus the
 *  automatic tmcd start-frame offset of the back lens relative to the front.
 *  `backOffsetSec` is optional and defaults to 0 (no offset) when absent. */
export interface TelemetryData {
    samples: OrientationSample[];
    /** Front-start minus Back-start timecode, in seconds (negative when Back
     *  starts later). An untrimmed Back lens is synced to
     *  `frontTime + backOffsetSec` during playback and scrubbing. Synced proxies use zero. */
    backOffsetSec?: number;
}

/** Easing curve applied from one keyframe to the following one.
 *  'smoothstep' (the default) eases in/out, 'linear' moves at constant speed,
 *  and 'hold' freezes this key's framing until an instant cut at the next key. */
export type KeyframeEasing = 'smoothstep' | 'linear' | 'hold';

/** A single virtual-camera keyframe for an OverCapture reframing move.
 *  All angular values are in degrees; `time` is seconds into the clip. */
export interface CameraKeyframe {
    time: number;
    yaw: number;
    pitch: number;
    roll: number;
    fovDeg: number;
    /** Transition curve into the next keyframe; defaults to 'smoothstep'. */
    easing?: KeyframeEasing;
    /** When true (the default) the horizon stays level at this key: roll is
     *  pinned to 0° while capturing/updating it. Set false to allow a
     *  deliberately rolled (Dutch-angle) framing. */
    horizonLock?: boolean;
}

/** Virtual-camera orientation without a timestamp — the shape returned by the
 *  viewport's imperative handle. */
export type CameraState = Pick<CameraKeyframe, 'yaw' | 'pitch' | 'roll' | 'fovDeg'>;

/** An in/out trim range on the timeline, in seconds into the clip. A `null` end
 *  means "to the end of the clip". */
export interface TrimRange {
    start: number;
    end: number | null;
}

export interface CalibrationParams {
    lensMode: number;
    syncOffsetSec: number; // Legacy preset migration only.
    frontSyncSec: number;
    backSyncSec: number;
    lensFovDeg: number;
    featherDeg: number;
    backYawDeg: number;
    backPitchDeg: number;
    backRollDeg: number;
    backGain: number;
    backRedGain: number;
    backGreenGain: number;
    backBlueGain: number;
    frontGain: number;
    frontRedGain: number;
    frontGreenGain: number;
    frontBlueGain: number;
    frontSat: number;
    frontCenterX: number;
    frontCenterY: number;
    backCenterX: number;
    backCenterY: number;
    frontRadius: number;
    backRadius: number;
    edgeLift: number;
    backSat: number;
}

/** Numeric seam diagnostics + crop snapshots returned by analyzeSeamMetrics().
 *  The per-seam luma ratios are front/back luma medians measured within the
 *  20-pixel band adjacent to each vertical stitch seam, over the lower 70% of
 *  crop rows (horizon/ground) and well-exposed (18 < luma < 185) pixels only,
 *  so blown-out sky/sun glare can never skew the medians; the shift values are
 *  the best vertical alignment offset in pixels (searched over [-12, +12]) for
 *  the front vs. back lens columns on either side of the seam. The recommended
 *  fields convert the pooled front/back medians — which ignore a handful of
 *  blown-out sun-flare edge pixels entirely, unlike a mean — into full-strength
 *  meet-in-the-middle corrections: the exposure ratio is split symmetrically
 *  (sqrt) across both lenses' gains, and saturation is matched the same way, so
 *  the bright and dark hemispheres converge on a shared middle exposure without
 *  clipping highlights on the brighter lens. */
export interface SeamAnalysis {
    metrics: {
        leftLumaRatio: number;
        rightLumaRatio: number;
        leftVerticalShiftPx: number;
        rightVerticalShiftPx: number;
        recommendedFrontGain: number;
        recommendedBackGain: number;
        recommendedBackRedGain: number;
        recommendedBackGreenGain: number;
        recommendedBackBlueGain: number;
        recommendedFrontSat: number;
        recommendedBackSat: number;
        recommendedPitchDeltaDeg: number;
    };
    /** Data URLs for the left-seam and right-seam crops, in that order. */
    images: [string, string];
}

/** Pixel width/height of each seam crop read back from the GL canvas. */
const SEAM_CROP_PX = 256;
/** Vertical offsets (in pixels) probed when searching for the best seam alignment. */
const SEAM_SHIFT_RANGE = 12;
/** Width (in pixels) of the band on each side of the crop centerline whose
 *  well-exposed (18 < luma < 185) pixels are measured (x = 108..127 and
 *  128..147 for the 256px crop), so that only the pixels actually touching the
 *  stitch seam count and vignette/black or blown-out glare regions can never
 *  skew the ratios. */
const SEAM_EDGE_BAND_PX = 20;

/** Rec. 601 luma from raw 8-bit RGB, matching the sidecar's perception of
 *  "brightness" so the AI's luma-ratio diagnostics line up with the render. */
function lumaAt(data: Uint8ClampedArray, idx: number): number {
    return 0.299 * data[idx] + 0.587 * data[idx + 1] + 0.114 * data[idx + 2];
}

/** A single seam crop read back from the GL canvas, with its RGBA pixels and a
 *  PNG data URL for the sidecar's vision endpoint. */
interface SeamCrop {
    data: Uint8ClampedArray;
    dataUrl: string;
}

/** Copy a SEAM_CROP_PX x SEAM_CROP_PX region centered on (uCenter, vCenter) out of
 *  the live WebGL canvas into an offscreen 2D context and return its pixels + a
 *  data URL. The canvas must have preserveDrawingBuffer enabled for the readback to
 *  be valid after the synchronous render. */
function readSeamCrop(renderer: THREE.WebGLRenderer, uCenter: number, vCenter: number): SeamCrop {
    const gl = renderer.domElement;
    const cx = uCenter * gl.width;
    const cy = (1 - vCenter) * gl.height; // GL v=0 is bottom; canvas 2D y=0 is top
    const off = document.createElement('canvas');
    off.width = SEAM_CROP_PX;
    off.height = SEAM_CROP_PX;
    const ctx = off.getContext('2d', { willReadFrequently: true });
    if (!ctx) {
        throw new Error('Failed to acquire a 2D context for seam crop readback.');
    }
    ctx.drawImage(gl, cx - SEAM_CROP_PX / 2, cy - SEAM_CROP_PX / 2, SEAM_CROP_PX, SEAM_CROP_PX, 0, 0, SEAM_CROP_PX, SEAM_CROP_PX);
    const imageData = ctx.getImageData(0, 0, SEAM_CROP_PX, SEAM_CROP_PX);
    return { data: imageData.data, dataUrl: off.toDataURL('image/png') };
}

/** Per-sample values (Rec. 601 luma, raw red/green/blue, and chroma
 *  saturation = max(R,G,B) - min(R,G,B)) for every well-exposed pixel in the
 *  SEAM_EDGE_BAND_PX-wide column band on one side of a seam crop's centerline,
 *  i.e. the pixels actually touching the stitch seam. Only the lower 70% of
 *  rows (y >= floor(height * 0.3)) are sampled — the horizon/ground — so
 *  blown-out sky/sun glare in the top of the crop can never skew the medians.
 *  Pixels with luma <= 18 (vignette/black) or luma >= 185 (blown-out glare)
 *  are skipped, and the arrays are consumed by median(), so a few extreme
 *  flare pixels are ignored entirely rather than skewing a per-channel mean. */
interface BandSamples {
    luma: number[];
    red: number[];
    green: number[];
    blue: number[];
    saturation: number[];
}

function halfBandSamples(crop: SeamCrop, side: 'left' | 'right'): BandSamples {
    const { data } = crop;
    const xStart = side === 'left'
        ? SEAM_CROP_PX / 2 - SEAM_EDGE_BAND_PX
        : SEAM_CROP_PX / 2;
    const samples: BandSamples = { luma: [], red: [], green: [], blue: [], saturation: [] };
    // Horizon/ground rows only (lower 70% of the crop): blown-out sky/sun
    // glare in the top rows must not pollute the seam medians.
    for (let y = Math.floor(SEAM_CROP_PX * 0.3); y < SEAM_CROP_PX; y++) {
        const rowBase = y * SEAM_CROP_PX * 4;
        for (let x = xStart; x < xStart + SEAM_EDGE_BAND_PX; x++) {
            const idx = rowBase + x * 4;
            const luma = lumaAt(data, idx);
            if (!(luma > 18 && luma < 185)) continue; // black or blown-out glare pixels
            const r = data[idx];
            const g = data[idx + 1];
            const b = data[idx + 2];
            samples.luma.push(luma);
            samples.red.push(r);
            samples.green.push(g);
            samples.blue.push(b);
            samples.saturation.push(Math.max(r, g, b) - Math.min(r, g, b));
        }
    }
    return samples;
}

/** 50th percentile (median) of a numeric array — robust to a handful of
 *  extreme flare/black samples, unlike the mean. Returns 0 for an empty array. */
function median(values: number[]): number {
    if (values.length === 0) return 0;
    const sorted = [...values].sort((a, b) => a - b);
    const mid = sorted.length >> 1;
    return sorted.length % 2 === 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) * 0.5;
}

/** Concatenate one field (e.g. 'luma') across a group of sample sets, i.e. pool
 *  the front side of both seams (or the back side of both seams) before taking
 *  the median. */
function poolField(field: keyof BandSamples, sets: BandSamples[]): number[] {
    const out: number[] = [];
    for (const set of sets) out.push(...set[field]);
    return out;
}

/** Clamp a value into [lo, hi]. */
function clamp(v: number, lo: number, hi: number): number {
    return Math.min(hi, Math.max(lo, v));
}

/** Mean luma of each row within the SEAM_EDGE_BAND_PX-wide column band on one
 *  side of a seam crop's centerline — the 1D vertical profile used to find the
 *  best front/back alignment offset from the pixels actually touching the seam. */
function halfRowProfiles(crop: SeamCrop, side: 'left' | 'right'): Float32Array {
    const { data } = crop;
    const xStart = side === 'left'
        ? SEAM_CROP_PX / 2 - SEAM_EDGE_BAND_PX
        : SEAM_CROP_PX / 2;
    const profile = new Float32Array(SEAM_CROP_PX);
    for (let y = 0; y < SEAM_CROP_PX; y++) {
        const rowBase = y * SEAM_CROP_PX * 4;
        let sum = 0;
        for (let x = xStart; x < xStart + SEAM_EDGE_BAND_PX; x++) {
            sum += lumaAt(data, rowBase + x * 4);
        }
        profile[y] = sum / SEAM_EDGE_BAND_PX;
    }
    return profile;
}

/** Search vertical offsets in [-SEAM_SHIFT_RANGE, +SEAM_SHIFT_RANGE] for the one
 *  that best aligns two 1D row profiles (minimum sum of absolute differences).
 *  Returns the winning offset in pixels. */
function bestVerticalShift(a: Float32Array, b: Float32Array): number {
    let bestShift = 0;
    let bestError = Infinity;
    for (let shift = -SEAM_SHIFT_RANGE; shift <= SEAM_SHIFT_RANGE; shift++) {
        let error = 0;
        for (let y = 0; y < SEAM_CROP_PX; y++) {
            const by = y + shift;
            if (by < 0 || by >= SEAM_CROP_PX) continue;
            error += Math.abs(a[y] - b[by]);
        }
        if (error < bestError) {
            bestError = error;
            bestShift = shift;
        }
    }
    return bestShift;
}

export const DEFAULT_CALIBRATION: CalibrationParams = {
    lensMode: 0,
    syncOffsetSec: 0,
    frontSyncSec: 0,
    backSyncSec: 0,
    lensFovDeg: 195.0,
    featherDeg: 12.0,
    backYawDeg: 0.0,
    backPitchDeg: 0.0,
    backRollDeg: 0.0,
    backGain: 1.0,
    backRedGain: 1.0,
    backGreenGain: 1.0,
    backBlueGain: 1.0,
    frontGain: 1.0,
    frontRedGain: 1.0,
    frontGreenGain: 1.0,
    frontBlueGain: 1.0,
    frontSat: 1.0,
    frontCenterX: 0.5,
    frontCenterY: 0.5,
    backCenterX: 0.5,
    backCenterY: 0.5,
    frontRadius: 0.453,
    backRadius: 0.453,
    edgeLift: 0.0,
    backSat: 1.0,
};

export function SyncOffsetControl({ label, value, onChange }: { label: string; value: number; onChange: (value: number) => void }) {
    return <div className="space-y-1 rounded border border-zinc-700 bg-zinc-950/95 p-2 text-xs text-zinc-200" onClick={(event) => event.stopPropagation()}>
        <div className="flex items-center justify-between gap-4">
            <span>{label} Sync</span>
            <span className="font-mono">{value > 0 ? '+' : ''}{value.toFixed(3)} s</span>
            <button type="button" className="rounded bg-zinc-700 px-2 py-1" onClick={() => onChange(0)}>Zero</button>
        </div>
        <input aria-label={`${label} sync offset in seconds`} className="w-full" type="range" min={0} max={1} step={0.001} value={value} onChange={(event) => onChange(Number(event.target.value))} />
        <div className="flex justify-between text-[10px] text-zinc-400"><span>0 · original time</span><span>+1 s · advance {label}</span></div>
        <div className="flex items-center justify-center gap-2">
            <button type="button" className="rounded bg-zinc-800 px-2 py-1" onClick={() => onChange(Math.max(0, value - 1001 / 30000))}>−1 frame</button>
            <span className="text-[10px] text-zinc-500">29.97 fps</span>
            <button type="button" className="rounded bg-zinc-800 px-2 py-1" onClick={() => onChange(Math.min(1, value + 1001 / 30000))}>+1 frame</button>
        </div>
    </div>;
}

/** Imperative handle exposed by FusionViewport so the parent can read the live
 *  virtual camera (e.g. to snapshot it into a keyframe) or bake the camera
 *  timeline into an export curve. */
export interface FusionViewportHandle {
    getPreviewState(): PreviewState;
    controlPreview(patch: PreviewPatch): Promise<boolean>;
    /** The live virtual camera (manual drag/wheel state) in the same shape a
     *  keyframe carries — the parent bakes it into an export when the keyframe
     *  timeline is empty so the manual framing on screen is what gets encoded. */
    getCameraState(): CameraState;
    /** Sample the combined gyro + keyframe camera path at `fps` samples per
     *  second and return a "t,yawDeg,pitchDeg,rollDeg,fovDeg" CSV for the
     *  sidecar's /export-overcapture endpoint. `overrideKeyframes` bakes a
     *  keyframe list other than the live timeline (the parent passes a single
     *  t=0 frame of the manual camera when the timeline is empty). */
    buildOvercaptureCurve(fps?: number, overrideKeyframes?: CameraKeyframe[]): string;
    /** Freeze the feather, force an unfeathered equirectangular render, read two
     *  256x256 crops centered on the left (u=0.25) and right (u=0.75) vertical
     *  stitch seams, and return numeric luma/vertical-shift diagnostics plus the
     *  crops as data URLs for the sidecar's /auto-align endpoint. */
    analyzeSeamMetrics(): Promise<SeamAnalysis>;
    captureMarkerAlignment(): {
        images: string[];
        markerPairs: { id: number; color: string; frontUv: [number, number]; backUv: [number, number] }[];
    };
    /** Full-frame diagnostic capture: PNG data URLs of both raw lens videos
     *  (drawn at their native videoWidth×videoHeight) plus one frame of the
     *  current stitched render. Returns null while the GL pipeline is not
     *  initialized. */
    captureMcpPreviews(): McpPreviewCapture;
    captureDiagnosticFrames(): {
        frontDataUrl: string;
        backDataUrl: string;
        stitchedDataUrl: string;
    } | null;
}

const MARKER_COLORS = ['#00ffff', '#ffcc00', '#ff66cc', '#66ff66', '#ff8844', '#aa88ff', '#ffffff', '#66aaff'];
interface MarkerPair {
    front: [number, number] | null;
    back: [number, number] | null;
    color: number;
}
const emptyMarkerPair = (color = 0): MarkerPair => ({ front: null, back: null, color });

interface FusionViewportProps {
    frontFilePath: string | null;
    backFilePath: string | null;
    sourceClockOffsets?: { front: number; back: number };
    /** Gyro telemetry for the selected clip; null while it is loading or if the
     *  load failed. */
    telemetry?: TelemetryData | null;
    stabilize: boolean;
    mode: 'equirect' | 'overcapture';
    seamGuides?: boolean;
    adaptiveSeams?: boolean;
    onAlignMarkers?: () => void;
    aligningMarkers?: boolean;
    onFitCalibration?: (patch: GeometryFitPatch) => void;
    onSyncOffsetChange?: (key: 'frontSyncSec' | 'backSyncSec', value: number) => void;
    calibration?: CalibrationParams;
    lensProfile?: LensProfile | null;
    keyframes: CameraKeyframe[];
    onKeyframesChange?: (next: CameraKeyframe[]) => void;
    onTimeUpdate?: (currentTime: number, duration: number) => void;
    trimRange?: TrimRange;
    onTrimRangeChange?: (next: TrimRange) => void;
}

const DEFAULT_FOV_DEG = 95;
/** Keyframes within this many seconds of the playhead count as "the keyframe at
 *  the current time" and get overwritten instead of duplicated. */
const KEYFRAME_MERGE_TOL_SEC = 0.02;
/** The keyframe lane highlights the marker — and the OverCapture HUD shows the
 *  inline Keyframe Inspector — while the playhead is within this many seconds
 *  of a keyframe. */
const KEYFRAME_ACTIVE_TOL_SEC = 0.15;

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
 *  Each segment eases from its start key `a` toward the following key `b` using
 *  the curve declared on `a` ('hold' keeps `a`'s exact framing until the instant
 *  cut at `b`, 'linear' interpolates at constant speed, and the default
 *  'smoothstep' eases in/out). Yaw always follows the shortest angular path. */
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

    // 'hold' freezes `a`'s framing for the whole segment; the camera cuts to
    // `b` exactly at b.time, so the next segment starts from there.
    if ((a.easing ?? 'smoothstep') === 'hold') {
        return { yaw: a.yaw, pitch: a.pitch, roll: a.roll, fovDeg: a.fovDeg };
    }
    const eased = a.easing === 'linear' ? t : smoothstep(t);

    return {
        yaw: shortestAngleLerp(a.yaw, b.yaw, eased),
        pitch: a.pitch + (b.pitch - a.pitch) * eased,
        roll: a.roll + (b.roll - a.roll) * eased,
        fovDeg: a.fovDeg + (b.fovDeg - a.fovDeg) * eased,
    };
}

export const FusionViewport = forwardRef<FusionViewportHandle, FusionViewportProps>((props, ref) => {
    const {
        frontFilePath,
        backFilePath,
        sourceClockOffsets = { front: 0, back: 0 },
        telemetry,
        stabilize,
        mode,
        seamGuides = false,
        adaptiveSeams = false,
        onAlignMarkers,
        aligningMarkers = false,
        onFitCalibration,
        onSyncOffsetChange,
        calibration = DEFAULT_CALIBRATION,
        lensProfile = null,
        keyframes,
        onKeyframesChange,
        onTimeUpdate,
        trimRange,
        onTrimRangeChange,
    } = props;

    const containerRef = useRef<HTMLDivElement | null>(null);
    const adaptiveEnabledRef = useRef(adaptiveSeams);
    adaptiveEnabledRef.current = adaptiveSeams;
    const adaptiveRevisionRef = useRef(0);
    const [adaptiveError, setAdaptiveError] = useState('');
    const adaptiveFailedRef = useRef(false);
    useEffect(() => {
        adaptiveRevisionRef.current++;
        adaptiveFailedRef.current = false;
        setAdaptiveError('');
    }, [adaptiveSeams, calibration, lensProfile, frontFilePath, backFilePath]);
    const frontVideoRef = useRef<HTMLVideoElement | null>(null);
    const backVideoRef = useRef<HTMLVideoElement | null>(null);
    const frontTexRef = useRef<THREE.VideoTexture | null>(null);
    const backTexRef = useRef<THREE.VideoTexture | null>(null);
    const materialRef = useRef<THREE.ShaderMaterial | null>(null);
    const frontGuideCanvasRef = useRef<HTMLCanvasElement | null>(null);
    const backGuideCanvasRef = useRef<HTMLCanvasElement | null>(null);
    // Held so the imperative handle can force a synchronous unfeathered render
    // (for seam-crop capture) without re-creating the GL pipeline.
    const rendererRef = useRef<THREE.WebGLRenderer | null>(null);
    const sceneRef = useRef<THREE.Scene | null>(null);
    const cameraRef = useRef<THREE.OrthographicCamera | null>(null);

    const [isPlaying, setIsPlaying] = useState(false);
    const [currentTime, setCurrentTime] = useState(0);
    const [backCurrentTime, setBackCurrentTime] = useState(0);
    const [duration, setDuration] = useState(0);
    // Toggles the floating front/back lens preview strip. When hidden, both <video>
    // elements stay mounted inside the collapsed card so WKWebView keeps decoding.
    const [showSources, setShowSources] = useState(true);
    // Expands the floating PiP into a full-window side-by-side comparison of both
    // lenses; hiding the sources or pressing Escape collapses it again.
    const [expandedSources, setExpandedSources] = useState(false);
    const [pickingMarkers, setPickingMarkers] = useState(false);
    const [markerPairs, setMarkerPairs] = useState<MarkerPair[]>([emptyMarkerPair()]);
    const [activeMarkerPair, setActiveMarkerPair] = useState(0);
    const frontMarker = markerPairs[activeMarkerPair]?.front;
    const backMarker = markerPairs[activeMarkerPair]?.back;
    const hasMarkers = markerPairs.some((pair) => pair.front !== null || pair.back !== null);
    const lensComparison = (() => {
        const pairs = markerPairs.flatMap((pair) => pair.front && pair.back ? [{ front: pair.front, back: pair.back }] : []);
        const video = frontVideoRef.current;
        if (!pairs.length || !video?.videoWidth || !usableProfile(lensProfile, calibration.lensFovDeg)) return null;
        try {
            const aspect = video.videoWidth / video.videoHeight;
            return { current: markerRmsDeg(pairs, { ...calibration, lensMode: 0 }, aspect), metadata: markerRmsDeg(pairs, { ...calibration, lensMode: 1 }, aspect, lensProfile) };
        } catch { return null; }
    })();
    const [markerTime, setMarkerTime] = useState<number | null>(null);
    const [fitFov, setFitFov] = useState(false);
    const [markerFit, setMarkerFit] = useState<{ result: MarkerFitResult; ids: number[] } | null>(null);
    const [fitError, setFitError] = useState<string | null>(null);
    // Error reports describe the picked points at the time of the fit.
    useEffect(() => { setMarkerFit(null); setFitError(null); }, [markerPairs, fitFov]);

    const fitMarkers = () => {
        setFitError(null);
        try {
            const video = frontVideoRef.current;
            if (!video?.videoWidth || !video.videoHeight || !onFitCalibration) throw new Error('Viewport is not ready.');
            if (markerTime === null || Math.abs(timelineTime(video.currentTime) - markerTime) > 0.1) throw new Error('Frame changed; pick the marker pairs again.');
            frontVideoRef.current?.pause();
            backVideoRef.current?.pause();
            setIsPlaying(false);
            const complete = markerPairs.flatMap((pair, index) => pair.front && pair.back
                ? [{ front: pair.front, back: pair.back, id: index + 1 }] : []);
            const result = fitMarkerPairs(complete, calibration, video.videoWidth / video.videoHeight, fitFov && calibration.lensMode !== 2, calibration.lensMode > 0 ? lensProfile : null);
            setMarkerFit({ result, ids: complete.map((p) => p.id) });
            if (result.applied) onFitCalibration(result.calibration);
        } catch (error) {
            setMarkerFit(null);
            setFitError(error instanceof Error ? error.message : String(error));
        }
    };
    const showSourceOverlays = seamGuides || pickingMarkers || hasMarkers;

    useEffect(() => {
        if (markerTime !== null && Math.abs(currentTime - markerTime) > 0.1) {
            setMarkerPairs([emptyMarkerPair()]);
            setActiveMarkerPair(0);
            setMarkerTime(null);
        }
    }, [currentTime, markerTime]);

    const pickSourceMarker = (event: React.MouseEvent<HTMLDivElement>, back: boolean) => {
        event.stopPropagation();
        if (!pickingMarkers && !showExpanded) {
            setExpandedSources(true);
            return;
        }
        // Expanded sources are a picking surface; only Shrink/Escape closes it.
        setPickingMarkers(true);
        frontVideoRef.current?.pause();
        backVideoRef.current?.pause();
        setIsPlaying(false);
        const video = back ? backVideoRef.current : frontVideoRef.current;
        if (!video || !video.videoWidth || !video.videoHeight) return;
        const rect = video.getBoundingClientRect();
        const scale = (showExpanded ? Math.min : Math.max)(rect.width / video.videoWidth, rect.height / video.videoHeight);
        const width = video.videoWidth * scale;
        const height = video.videoHeight * scale;
        const u = (event.clientX - rect.left - (rect.width - width) / 2) / width;
        const v = 1 - (event.clientY - rect.top - (rect.height - height) / 2) / height;
        if (u < 0 || u > 1 || v < 0 || v > 1) return;
        setMarkerPairs((pairs) => pairs.map((pair, index) => index === activeMarkerPair
            ? { ...pair, [back ? 'back' : 'front']: [u, v] as [number, number] } : pair));
        setMarkerTime(timelineTime(frontVideoRef.current?.currentTime ?? 0));
    };

    // Escape collapses the expanded side-by-side source view.
    useEffect(() => {
        const onKeyDown = (e: KeyboardEvent) => {
            if (e.key === 'Escape') setExpandedSources(false);
        };
        window.addEventListener('keydown', onKeyDown);
        return () => window.removeEventListener('keydown', onKeyDown);
    }, []);

    // The expanded comparison view is only shown while the source strip itself
    // is visible, so hiding the Sources strip always collapses it.
    const showExpanded = showSources && expandedSources;

    const formatTime = (sec: number) => {
        if (!Number.isFinite(sec) || sec < 0) return '00:00';
        const m = Math.floor(sec / 60);
        const s = Math.floor(sec % 60);
        return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
    };
    const formatSourceTime = (seconds: number) => {
        const ms = Math.max(0, Math.round(seconds * 1000));
        return `${String(Math.floor(ms / 3600000)).padStart(2, '0')}:${String(Math.floor(ms / 60000) % 60).padStart(2, '0')}:${String(Math.floor(ms / 1000) % 60).padStart(2, '0')}.${String(ms % 1000).padStart(3, '0')}`;
    };

    const handleSeek = (e: React.ChangeEvent<HTMLInputElement>) => {
        const newTime = parseFloat(e.target.value);
        setCurrentTime(newTime);
        if (frontVideoRef.current) frontVideoRef.current.currentTime = frontSourceTime(newTime);
        if (backVideoRef.current) backVideoRef.current.currentTime = targetBackTime(newTime);
    };

    // --- In/Out trim range (seconds into the clip; a null end means "to the end") ---
    const trimStart = trimRange?.start ?? 0;
    const trimEnd = trimRange?.end ?? null;

    /** Commit the playhead as the in-point. An existing out-point is kept only
     *  if it still lies after the new in-point, so the range never inverts. */
    const setTrimIn = () => {
        onTrimRangeChange?.({
            start: currentTime,
            end: trimEnd !== null && trimEnd > currentTime ? trimEnd : null,
        });
    };

    /** Commit the playhead as the out-point; an existing in-point at or after it
     *  is dropped so the range never inverts. */
    const setTrimOut = () => {
        onTrimRangeChange?.({
            start: trimStart < currentTime ? trimStart : 0,
            end: currentTime,
        });
    };

    /** Clear the trim range and export the full clip. */
    const clearTrim = () => {
        onTrimRangeChange?.({ start: 0, end: null });
    };

    const trimActive = trimStart > 0 || trimEnd !== null;
    const trimVisible = duration > 0 && trimActive;
    const trimLeftPct = duration > 0 ? (trimStart / duration) * 100 : 0;
    const trimWidthPct = duration > 0 ? (((trimEnd ?? duration) - trimStart) / duration) * 100 : 0;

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

    // Latest-value refs so the animation loop (built once on mount) always sees
    // the current keyframe list, mode, and telemetry without re-creating the GL
    // pipeline.
    const keyframesRef = useRef(keyframes);
    keyframesRef.current = keyframes;
    const modeRef = useRef(mode);
    modeRef.current = mode;
    const telemetryRef = useRef(telemetry);
    telemetryRef.current = telemetry;
    const lastTimeRef = useRef(-1);

    /** The back-lens timestamp matching a front-lens timestamp, applying the
     *  tmcd start-frame offset so both lenses show the same instant. Reads the
     *  ref so the mount-once render loop always sees the current telemetry. */
    const syncRef = useRef(calibration);
    syncRef.current = calibration;
    const frontTrim = () => syncRef.current.frontSyncSec;
    const backTrim = () => syncRef.current.backSyncSec;
    const timelineTime = (frontTime: number) => Math.max(0, frontTime - frontTrim());
    const frontSourceTime = (time: number) => time + frontTrim();
    const targetBackTime = (time: number) => time + backTrim();

    // Seek both existing proxies immediately when the manual offset changes.
    useEffect(() => {
        const f = frontVideoRef.current;
        const b = backVideoRef.current;
        if (!f || !b) return;
        f.pause();
        b.pause();
        setIsPlaying(false);
        f.currentTime = frontSourceTime(currentTime);
        b.currentTime = targetBackTime(currentTime);
        setMarkerPairs([emptyMarkerPair()]);
        setActiveMarkerPair(0);
        setMarkerTime(null);
        setMarkerFit(null);
    }, [calibration.frontSyncSec, calibration.backSyncSec]);


    const getPreviewState = (): PreviewState => {
        const front = frontVideoRef.current, back = backVideoRef.current;
        const total = front && back ? Math.min(front.duration - frontTrim(), back.duration - backTrim()) : 0;
        const mat = materialRef.current;
        return {
            timeSec: front ? timelineTime(front.currentTime) : 0,
            durationSec: Number.isFinite(total) ? Math.max(0, total) : 0,
            ready: !!(front && back && front.readyState >= 2 && back.readyState >= 2 && Number.isFinite(total) && total > 0),
            seeking: !!(front?.seeking || back?.seeking),
            playing: !!(front && back && !front.paused && !back.paused),
            adaptiveSeams: adaptiveEnabledRef.current,
            adaptiveActive: !!mat?.uniforms.uAdaptiveSeam.value,
            adaptiveAvailable: !!(mat?.uniforms.uAbsolute.value && mat.uniforms.uSeamSearchRad.value > 0 && !adaptiveFailedRef.current),
        };
    };

    useImperativeHandle(ref, () => ({
        getPreviewState,
        controlPreview: async (patch: PreviewPatch) => {
            const front = frontVideoRef.current, back = backVideoRef.current;
            if (!front || !back || !validPreviewChange(patch, getPreviewState())) return false;
            const result = await applyPreviewTransport(front, back, patch, patch.timeSec === undefined ? undefined
                : [frontSourceTime(patch.timeSec), targetBackTime(patch.timeSec)]);
            if (frontVideoRef.current !== front || backVideoRef.current !== back) return false;
            if (patch.timeSec !== undefined) setCurrentTime(patch.timeSec);
            setIsPlaying(!front.paused && !back.paused);
            return result;
        },
        getCameraState: (): CameraState => ({
            yaw: THREE.MathUtils.radToDeg(camStateRef.current.yaw),
            pitch: THREE.MathUtils.radToDeg(camStateRef.current.pitch),
            roll: THREE.MathUtils.radToDeg(camStateRef.current.roll),
            fovDeg: THREE.MathUtils.radToDeg(camStateRef.current.fovRad),
        }),
        // Bake the gyro-stabilized virtual camera path into a CSV
        // ("t,yawDeg,pitchDeg,rollDeg,fovDeg" per line) that the sidecar feeds to
        // ffmpeg's v360@cam sendcmd for 16:9 OverCapture export.
        buildOvercaptureCurve: (fps = 30, overrideKeyframes?: CameraKeyframe[]): string => {
            const duration = frontVideoRef.current?.duration ?? 0;
            if (!Number.isFinite(duration) || duration <= 0) return '';
            const step = 1 / Math.max(fps, 1);
            const qGyro = new THREE.Quaternion();
            const qKey = new THREE.Quaternion();
            const euler = new THREE.Euler();
            const lines: string[] = [];
            const kfs = overrideKeyframes ?? keyframes;
            for (let t = 0; t <= duration; t += step) {
                const kf = sampleKeyframes(kfs, t);
                qKey.setFromEuler(
                    euler.set(
                        -THREE.MathUtils.degToRad(kf.pitch),
                        -THREE.MathUtils.degToRad(kf.yaw),
                        -THREE.MathUtils.degToRad(kf.roll),
                        'YXZ',
                    ),
                );
                // Match shader: rotateByQuatInv(eulerToMat3(uCamEuler) * rayCam, uGyroQuat)
                sampleGyroQuaternion(frontSourceTime(t), qGyro);
                qGyro.invert().multiply(qKey);
                const [yawDeg, pitchDeg, rollDeg] = v360SamplingAngles(qGyro);
                lines.push(
                    `${t.toFixed(6)},${yawDeg.toFixed(4)},${pitchDeg.toFixed(4)},${rollDeg.toFixed(4)},${kf.fovDeg.toFixed(4)}`,
                );
            }
            return lines.join('\n');
        },
        // Freeze the feather + mode, force one raw equirectangular frame, read the
        // two seam crops off the GL canvas, then restore the uniforms. The numeric
        // diagnostics + PNG data URLs feed the sidecar's /auto-align endpoint.
        analyzeSeamMetrics: async (): Promise<SeamAnalysis> => {
            const mat = materialRef.current;
            const renderer = rendererRef.current;
            const scene = sceneRef.current;
            const camera = cameraRef.current;
            if (!mat || !renderer || !scene || !camera) {
                throw new Error('Viewport renderer is not initialized.');
            }

            const savedFeather = mat.uniforms.uFeatherDeg.value as number;
            const savedEdgeLift = mat.uniforms.uEdgeLift.value as number;
            const savedMode = mat.uniforms.uMode.value as number;
            const savedMarkers = mat.uniforms.uAlignmentMarkers.value as boolean;
            const savedGuides = mat.uniforms.uSeamGuides.value as boolean;
            const savedAdaptive = mat.uniforms.uAdaptiveSeam.value as boolean;

            // Unfeathered, un-lifted equirectangular frame so each crop shows a
            // single lens with no blend across the seam and no edge brightness
            // correction contaminating the measured luma and channel means.
            mat.uniforms.uFeatherDeg.value = 0.0;
            mat.uniforms.uEdgeLift.value = 0.0;
            mat.uniforms.uMode.value = 0;
            mat.uniforms.uAlignmentMarkers.value = false;
            mat.uniforms.uSeamGuides.value = false;
            mat.uniforms.uAdaptiveSeam.value = false;
            let leftCrop: SeamCrop;
            let rightCrop: SeamCrop;
            try {
                renderer.render(scene, camera);
                leftCrop = readSeamCrop(renderer, 0.25, 0.5);
                rightCrop = readSeamCrop(renderer, 0.75, 0.5);
            } finally {
                mat.uniforms.uFeatherDeg.value = savedFeather;
                mat.uniforms.uEdgeLift.value = savedEdgeLift;
                mat.uniforms.uMode.value = savedMode;
                mat.uniforms.uAlignmentMarkers.value = savedMarkers;
                mat.uniforms.uSeamGuides.value = savedGuides;
                mat.uniforms.uAdaptiveSeam.value = savedAdaptive;
                renderer.render(scene, camera);
            }

            // Left seam: left half = back lens, right half = front lens.
            const leftBack = halfBandSamples(leftCrop, 'left');
            const leftFront = halfBandSamples(leftCrop, 'right');
            // Right seam: left half = front lens, right half = back lens.
            const rightFront = halfBandSamples(rightCrop, 'left');
            const rightBack = halfBandSamples(rightCrop, 'right');

            const leftShift = bestVerticalShift(
                halfRowProfiles(leftCrop, 'left'),
                halfRowProfiles(leftCrop, 'right'),
            );
            const rightShift = bestVerticalShift(
                halfRowProfiles(rightCrop, 'left'),
                halfRowProfiles(rightCrop, 'right'),
            );

            // Per-seam front/back luma ratio (median) as a diagnostic for the AI.
            const leftLumaRatio = median(leftBack.luma) > 0
                ? median(leftFront.luma) / median(leftBack.luma)
                : 0;
            const rightLumaRatio = median(rightBack.luma) > 0
                ? median(rightFront.luma) / median(rightBack.luma)
                : 0;

            // Pool the front side of both seams and the back side of both seams,
            // then take the median of each channel. The median ignores a handful
            // of blown-out sun-flare edge pixels entirely, unlike the old means.
            const frontMedLuma = median(poolField('luma', [leftFront, rightFront]));
            const backMedLuma = median(poolField('luma', [leftBack, rightBack]));
            const frontMedR = median(poolField('red', [leftFront, rightFront]));
            const backMedR = median(poolField('red', [leftBack, rightBack]));
            const frontMedG = median(poolField('green', [leftFront, rightFront]));
            const backMedG = median(poolField('green', [leftBack, rightBack]));
            const frontMedB = median(poolField('blue', [leftFront, rightFront]));
            const backMedB = median(poolField('blue', [leftBack, rightBack]));
            const frontMedSat = median(poolField('saturation', [leftFront, rightFront]));
            const backMedSat = median(poolField('saturation', [leftBack, rightBack]));

            // Meet-in-the-middle exposure: split the front/back luma ratio
            // symmetrically (sqrt) between both lenses — the front is pulled down
            // by 1/sqrt(ratio) and the back lifted by sqrt(ratio) — so the bright
            // and dark hemispheres converge on a shared middle exposure instead
            // of pushing the brighter lens into clipping.
            const ratio = backMedLuma > 0 ? frontMedLuma / backMedLuma : 1;
            const sqrtRatio = Math.sqrt(ratio);
            const recommendedFrontGain = Number(clamp(1 / sqrtRatio, 0.75, 1.25).toFixed(2));
            const recommendedBackGain = Number(clamp(sqrtRatio, 0.75, 1.35).toFixed(2));
            // Per-channel gains remove only the color-temperature difference: each
            // front/back channel ratio is divided by the back's new exposure
            // factor (sqrtRatio), so absolute brightness is carried by backGain
            // alone and the RGB gains stay close to 1.
            const recommendedBackRedGain = Number(
                clamp((frontMedR / Math.max(backMedR, 1)) / sqrtRatio, 0.88, 1.12).toFixed(2));
            const recommendedBackGreenGain = Number(
                clamp((frontMedG / Math.max(backMedG, 1)) / sqrtRatio, 0.92, 1.08).toFixed(2));
            const recommendedBackBlueGain = Number(
                clamp((frontMedB / Math.max(backMedB, 1)) / sqrtRatio, 0.88, 1.12).toFixed(2));
            // Saturation matching, split the same way: each lens moves halfway
            // toward the other's chroma. The wider 1.40 ceiling compensates for
            // the slight hue fade a sub-1.0 gain introduces.
            const recommendedFrontSat = Number(
                clamp(Math.sqrt(backMedSat / Math.max(frontMedSat, 1)), 0.85, 1.40).toFixed(2));
            const recommendedBackSat = Number(
                clamp(Math.sqrt(frontMedSat / Math.max(backMedSat, 1)), 0.85, 1.40).toFixed(2));
            const recommendedPitchDeltaDeg = Number((
                ((leftShift - rightShift) * 0.5) * (180 / renderer.domElement.height)
            ).toFixed(2));

            return {
                metrics: {
                    leftLumaRatio,
                    rightLumaRatio,
                    leftVerticalShiftPx: leftShift,
                    rightVerticalShiftPx: rightShift,
                    recommendedFrontGain,
                    recommendedBackGain,
                    recommendedBackRedGain,
                    recommendedBackGreenGain,
                    recommendedBackBlueGain,
                    recommendedFrontSat,
                    recommendedBackSat,
                    recommendedPitchDeltaDeg,
                },
                images: [leftCrop.dataUrl, rightCrop.dataUrl],
            };
        },
        // Full-frame diagnostic capture for the sidecar's /save-diagnostics
        // endpoint: each raw lens frame plus the current stitched render. The
        // renderer is created with preserveDrawingBuffer, so the synchronous
        // readback right after render() is valid (same trick as readSeamCrop).
        captureMarkerAlignment: () => {
            const mat = materialRef.current;
            const renderer = rendererRef.current;
            const scene = sceneRef.current;
            const camera = cameraRef.current;
            const pairs = markerPairs.flatMap((pair, index) => pair.front && pair.back
                ? [{ id: index + 1, color: MARKER_COLORS[pair.color], frontUv: pair.front, backUv: pair.back }] : []);
            if (!mat || !renderer || !scene || !camera || pairs.length === 0) {
                throw new Error('Pick at least one complete Front/Back marker pair first.');
            }
            frontVideoRef.current?.pause();
            backVideoRef.current?.pause();
            setIsPlaying(false);
            const savedMode = mat.uniforms.uMode.value;
            const savedGuides = mat.uniforms.uSeamGuides.value;
            const savedMarkers = mat.uniforms.uAlignmentMarkers.value;
            const savedAdaptive = mat.uniforms.uAdaptiveSeam.value;
            const size = renderer.getSize(new THREE.Vector2());
            try {
                mat.uniforms.uAdaptiveSeam.value = false;
                mat.uniforms.uSeamGuides.value = false;
                mat.uniforms.uAlignmentMarkers.value = true;
                const images: string[] = [];
                for (const mode of [0, 2, 3]) {
                    mat.uniforms.uMode.value = mode;
                    renderer.setSize(mode === 0 ? 2048 : 1024, mode === 0 ? 1024 : Math.round(1024 / mat.uniforms.uTexAspect.value), false);
                    renderer.render(scene, camera);
                    images.push(renderer.domElement.toDataURL('image/png'));
                }
                return { images, markerPairs: pairs };
            } finally {
                mat.uniforms.uMode.value = savedMode;
                mat.uniforms.uSeamGuides.value = savedGuides;
                mat.uniforms.uAlignmentMarkers.value = savedMarkers;
                mat.uniforms.uAdaptiveSeam.value = savedAdaptive;
                renderer.setSize(size.x, size.y, false);
                renderer.render(scene, camera);
            }
        },
        captureMcpPreviews: () => {
            const mat = materialRef.current;
            const renderer = rendererRef.current;
            const scene = sceneRef.current;
            const camera = cameraRef.current;
            const front = frontVideoRef.current;
            const back = backVideoRef.current;
            if (!mat || !renderer || !scene || !camera || !front || !back ||
                front.readyState < 2 || back.readyState < 2 || front.seeking || back.seeking) {
                throw new Error('Wait for both preview videos to load and finish seeking');
            }
            // All three readbacks occur in one JS task; no playback, timing,
            // camera, calibration, or export settings are changed.
            const images: McpPreviewImage[] = [];
            const canvas = document.createElement('canvas');
            const ctx = canvas.getContext('2d');
            if (!ctx) throw new Error('Preview capture is unavailable');
            for (const [view, video, offset] of [
                ['front', front, sourceClockOffsets.front],
                ['back', back, sourceClockOffsets.back],
            ] as const) {
                const [width, height] = boundedPreviewSize(video.videoWidth, video.videoHeight);
                canvas.width = width; canvas.height = height;
                ctx.drawImage(video, 0, 0, width, height);
                images.push({ view, width, height, sourceTimeSec: video.currentTime + offset, data: previewJpeg(canvas) });
            }
            const size = renderer.getSize(new THREE.Vector2());
            const pixelRatio = renderer.getPixelRatio();
            const savedMode = mat.uniforms.uMode.value;
            const savedGuides = mat.uniforms.uSeamGuides.value;
            const savedMarkers = mat.uniforms.uAlignmentMarkers.value;
            try {
                mat.uniforms.uMode.value = 0;
                mat.uniforms.uSeamGuides.value = false;
                mat.uniforms.uAlignmentMarkers.value = false;
                // Force the current decoded frames into the GPU textures.
                if (frontTexRef.current) frontTexRef.current.needsUpdate = true;
                if (backTexRef.current) backTexRef.current.needsUpdate = true;
                renderer.setPixelRatio(1);
                renderer.setSize(1280, 640, false);
                renderer.render(scene, camera);
                canvas.width = 1280; canvas.height = 640;
                ctx.drawImage(renderer.domElement, 0, 0, 1280, 640);
                images.push({ view: 'stitched', width: 1280, height: 640,
                    sourceTimeSec: front.currentTime + sourceClockOffsets.front, data: previewJpeg(canvas) });
                return { images, adaptiveSeamPreview: !!mat.uniforms.uAdaptiveSeam.value };
            } finally {
                mat.uniforms.uMode.value = savedMode;
                mat.uniforms.uSeamGuides.value = savedGuides;
                mat.uniforms.uAlignmentMarkers.value = savedMarkers;
                renderer.setPixelRatio(pixelRatio);
                renderer.setSize(size.x, size.y, false);
                renderer.render(scene, camera);
            }
        },
        captureDiagnosticFrames: () => {
            const mat = materialRef.current;
            const frontVid = frontVideoRef.current;
            const backVid = backVideoRef.current;
            const renderer = rendererRef.current;
            const scene = sceneRef.current;
            const camera = cameraRef.current;
            if (!mat || !frontVid || !backVid || !renderer || !scene || !camera) {
                return null;
            }
            const captureLens = (video: HTMLVideoElement): string => {
                const width = video.videoWidth > 0 ? video.videoWidth : 1;
                const height = video.videoHeight > 0 ? video.videoHeight : 1;
                const canvas = document.createElement('canvas');
                canvas.width = width;
                canvas.height = height;
                const ctx = canvas.getContext('2d', { willReadFrequently: true });
                if (!ctx) {
                    throw new Error('Failed to acquire a 2D context for diagnostic capture.');
                }
                ctx.drawImage(video, 0, 0, width, height);
                return canvas.toDataURL('image/png');
            };

            const frontDataUrl = captureLens(frontVid);
            const backDataUrl = captureLens(backVid);

            const savedMarkers = mat.uniforms.uAlignmentMarkers.value as boolean;
            mat.uniforms.uAlignmentMarkers.value = false;
            const savedGuides = mat.uniforms.uSeamGuides.value as boolean;
            mat.uniforms.uSeamGuides.value = false;
            const savedAdaptive = mat.uniforms.uAdaptiveSeam.value as boolean;
            mat.uniforms.uAdaptiveSeam.value = false;
            try {
                renderer.render(scene, camera);
                const stitchedDataUrl = renderer.domElement.toDataURL('image/png');
                return { frontDataUrl, backDataUrl, stitchedDataUrl };
            } finally {
                mat.uniforms.uAlignmentMarkers.value = savedMarkers;
                mat.uniforms.uSeamGuides.value = savedGuides;
                mat.uniforms.uAdaptiveSeam.value = savedAdaptive;
                renderer.render(scene, camera);
            }
        },
    }));

    // Binary search + SLERP quaternion lookup for current video timestamp.
    // Reads the telemetry through the ref so the mount-once render loop always
    // sees the clip's actual samples, not the empty list from first mount.
    const sampleGyroQuaternion = (timeSec: number, out: THREE.Quaternion): THREE.Quaternion => {
        const samples = telemetryRef.current?.samples ?? [];
        if (!stabilize || samples.length === 0) {
            return out.identity();
        }
        if (timeSec <= samples[0].t) {
            const s = samples[0];
            return out.set(s.x, s.y, s.z, s.w).normalize();
        }
        const last = samples[samples.length - 1];
        if (timeSec >= last.t) {
            return out.set(last.x, last.y, last.z, last.w).normalize();
        }

        let lo = 0;
        let hi = samples.length - 1;
        while (lo + 1 < hi) {
            const mid = (lo + hi) >> 1;
            if (samples[mid].t <= timeSec) lo = mid;
            else hi = mid;
        }

        const a = samples[lo];
        const b = samples[hi];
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

        // The lens elements are mounted declaratively and live for the component's
        // lifetime; the GL pipeline just samples them as textures.
        const frontVid = frontVideoRef.current;
        const backVid = backVideoRef.current;
        if (!frontVid || !backVid) return;

        // preserveDrawingBuffer keeps the framebuffer valid for the synchronous
        // readbacks that analyzeSeamMetrics() performs right after a forced render.
        const renderer = new THREE.WebGLRenderer({
            antialias: false,
            powerPreference: 'high-performance',
            preserveDrawingBuffer: true,
        });
        renderer.setPixelRatio(Math.min(window.devicePixelRatio, 2));
        renderer.setSize(container.clientWidth, container.clientHeight);
        container.appendChild(renderer.domElement);
        rendererRef.current = renderer;

        const scene = new THREE.Scene();
        const camera = new THREE.OrthographicCamera(-1, 1, 1, -1, 0, 1);
        sceneRef.current = scene;
        cameraRef.current = camera;

        // Configure the media elements once on mount. The front lens carries the
        // master preview audio track, so only it stays unmuted.
        [frontVid, backVid].forEach((v) => {
            v.crossOrigin = 'anonymous';
            v.playsInline = true;
            v.muted = true;
            v.preload = 'auto';
        });
        frontVid.muted = true;

        const frontTex = new THREE.VideoTexture(frontVid);
        const backTex = new THREE.VideoTexture(backVid);
        frontTexRef.current = frontTex;
        backTexRef.current = backTex;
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
                uSeamGuides: { value: seamGuides },
                uAlignmentMarkers: { value: false },
                uAdaptiveSeam: { value: false },
                uSeamOffsets: { value: null },
                uSeamSearchRad: { value: THREE.MathUtils.degToRad(4) },
                uSeamMarginRad: { value: THREE.MathUtils.degToRad(1) },
                uSeamAnalysisSign: { value: -1 },
                uFrontMarkers: { value: Array.from({ length: 8 }, () => new THREE.Vector2(-1, -1)) },
                uBackMarkers: { value: Array.from({ length: 8 }, () => new THREE.Vector2(-1, -1)) },
                uMarkerColors: { value: MARKER_COLORS.map((color) => new THREE.Color(color)) },
                uCamEuler: { value: new THREE.Vector3(0, 0, 0) },
                uCamFovRad: { value: camStateRef.current.fovRad },
                uAspect: { value: container.clientWidth / Math.max(container.clientHeight, 1) },
                uCalibrated: { value: false },
                uAbsolute: { value: false },
                uCaptureSize: { value: new THREE.Vector2(3104, 3000) },
                uFactoryCenterY: { value: new THREE.Vector2() },
                uFactoryBack: { value: new THREE.Matrix3() },
                uFrontPoly: { value: new THREE.Vector4(1, 0, 0, 0) },
                uBackPoly: { value: new THREE.Vector4(1, 0, 0, 0) },
                uLensFovRad: { value: THREE.MathUtils.degToRad(calibration.lensFovDeg) },
                uFeatherDeg: { value: calibration.featherDeg },
                uBackEulerOffset: { value: new THREE.Vector3(0, 0, 0) },
                uFrontCenter: { value: new THREE.Vector2(calibration.frontCenterX, calibration.frontCenterY) },
                uBackCenter: { value: new THREE.Vector2(calibration.backCenterX, calibration.backCenterY) },
                uFrontRadius: { value: calibration.frontRadius },
                uBackRadius: { value: calibration.backRadius },
                uTexAspect: { value: 2704.0 / 2624.0 },
                uBackGain: { value: calibration.backGain },
                uBackRgbGain: { value: new THREE.Vector3(calibration.backRedGain, calibration.backGreenGain, calibration.backBlueGain) },
                uEdgeLift: { value: calibration.edgeLift },
                uBackSat: { value: calibration.backSat },
                uFrontGain: { value: calibration.frontGain },
                uFrontRgbGain: { value: new THREE.Vector3(calibration.frontRedGain, calibration.frontGreenGain, calibration.frontBlueGain) },
                uFrontSat: { value: calibration.frontSat },
            },
        });
        materialRef.current = material;
        const adaptive = new GpuAdaptiveSeams();
        material.uniforms.uSeamOffsets.value = adaptive.texture;

        const planeGeo = new THREE.PlaneGeometry(2, 2);
        const quad = new THREE.Mesh(planeGeo, material);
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
            // Keep GPBK synced without repeatedly resetting the decoder while
            // seeking; the tmcd start-frame offset shifts the target so both
            // lenses show the same instant.
            const targetBack = targetBackTime(timelineTime(frontVid.currentTime));
            if (!frontVid.paused && !backVid.seeking && Math.abs(backVid.currentTime - targetBack) > 0.08) {
                backVid.currentTime = targetBack;
            }

            if (frontVid.videoWidth > 0 && frontVid.videoHeight > 0) {
                material.uniforms.uTexAspect.value = frontVid.videoWidth / frontVid.videoHeight;
            }

            sampleGyroQuaternion(frontVid.currentTime, tempQuat);
            material.uniforms.uGyroQuat.value.set(tempQuat.x, tempQuat.y, tempQuat.z, tempQuat.w);

            // Drive the virtual camera from the keyframe timeline while the clip is
            // playing or the playhead is being scrubbed. When paused and untouched the
            // camera stays wherever the user left it (manual drag/wheel takes over).
            const kfs = keyframesRef.current;
            const currentMode = modeRef.current;
            const t = timelineTime(frontVid.currentTime);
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
                const commonDuration = Number.isFinite(backVid.duration) ? Math.min(frontVid.duration - frontTrim(), backVid.duration - backTrim()) : frontVid.duration - frontTrim();
                if (!frontVid.paused && timelineTime(frontVid.currentTime) >= commonDuration) {
                    frontVid.pause();
                    backVid.pause();
                    setIsPlaying(false);
                }
                setDuration(commonDuration);
                setCurrentTime(timelineTime(frontVid.currentTime));
                setBackCurrentTime(backVid.currentTime);
                onTimeUpdate?.(timelineTime(frontVid.currentTime), commonDuration);
            }

            const readyForSeams = adaptiveEnabledRef.current && !adaptiveFailedRef.current
                && frontVid.readyState >= 2 && backVid.readyState >= 2 && !frontVid.seeking && !backVid.seeking
                && Math.abs(backVid.currentTime - targetBack) < .08
                && material.uniforms.uSeamSearchRad.value > 0;
            material.uniforms.uAdaptiveSeam.value = false;
            if (readyForSeams) {
                try {
                    adaptive.update(renderer, scene, camera, material, frontVid.currentTime, adaptiveRevisionRef.current);
                    material.uniforms.uAdaptiveSeam.value = true;
                } catch {
                    adaptiveFailedRef.current = true;
                    adaptive.reset();
                    setAdaptiveError('Adaptive seam analysis unavailable; using fixed seams.');
                }
            } else if (frontVid.seeking || backVid.seeking) adaptive.reset();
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
            planeGeo.dispose();
            material.dispose();
            adaptive.dispose();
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

        let cancelled = false;

        // Stop the old stream and reset the transport clocks for the new clip pair.
        frontVid.pause();
        backVid.pause();

        const onLoadedData = () => {
            if (cancelled) return;
            // Map shared timeline zero to each untrimmed source clock.
            frontVid.currentTime = frontSourceTime(0);
            backVid.currentTime = targetBackTime(0);
        };

        const onSeeked = () => {
            if (cancelled) return;
            // Push the freshly decoded frame into both GL textures.
            if (frontTexRef.current) frontTexRef.current.needsUpdate = true;
            if (backTexRef.current) backTexRef.current.needsUpdate = true;
        };

        frontVid.addEventListener('loadeddata', onLoadedData, { once: true });
        backVid.addEventListener('loadeddata', onLoadedData, { once: true });
        frontVid.addEventListener('seeked', onSeeked);
        backVid.addEventListener('seeked', onSeeked);

        frontVid.src = convertFileSrc(frontFilePath);
        backVid.src = convertFileSrc(backFilePath);
        frontVid.load();
        backVid.load();

        return () => {
            cancelled = true;
            frontVid.removeEventListener('loadeddata', onLoadedData);
            backVid.removeEventListener('loadeddata', onLoadedData);
            frontVid.removeEventListener('seeked', onSeeked);
            backVid.removeEventListener('seeked', onSeeked);
        };
    }, [frontFilePath, backFilePath]);

    // Sync mode and calibration uniforms reactively
    useEffect(() => {
        const mat = materialRef.current;
        if (!mat) return;
        mat.uniforms.uMode.value = mode === 'equirect' ? 0 : 1;
        mat.uniforms.uSeamGuides.value = seamGuides;
        const absoluteActive = calibration.lensMode === 2 && usableAbsoluteProfile(lensProfile, calibration.lensFovDeg);
        const metadataActive = absoluteActive || (calibration.lensMode === 1 && usableProfile(lensProfile, calibration.lensFovDeg));
        mat.uniforms.uCalibrated.value = metadataActive;
        mat.uniforms.uAbsolute.value = absoluteActive;
        if (absoluteActive && usableAbsoluteProfile(lensProfile, calibration.lensFovDeg)) {
            mat.uniforms.uCaptureSize.value.set(lensProfile.geometry.CAPW[0], lensProfile.geometry.CAPH[0]);
            mat.uniforms.uFactoryCenterY.value.set(lensProfile.front.centerY, lensProfile.back.centerY);
            mat.uniforms.uFactoryBack.value.set(...absoluteBackMatrix(lensProfile) as [number, number, number, number, number, number, number, number, number]);
        }
        if (metadataActive && lensProfile?.front && lensProfile.back) {
            mat.uniforms.uFrontPoly.value.fromArray(lensProfile.front.polynomial);
            mat.uniforms.uBackPoly.value.fromArray(lensProfile.back.polynomial);
        }
        mat.uniforms.uLensFovRad.value = THREE.MathUtils.degToRad(calibration.lensFovDeg);
        const factoryMargin = absoluteActive ? .6 : 0;
        const seamMargin = THREE.MathUtils.degToRad(.5 + factoryMargin
            + Math.hypot(calibration.backYawDeg, calibration.backPitchDeg, calibration.backRollDeg));
        mat.uniforms.uSeamMarginRad.value = seamMargin;
        mat.uniforms.uSeamSearchRad.value = Math.max(0, Math.min(THREE.MathUtils.degToRad(4),
            THREE.MathUtils.degToRad(calibration.lensFovDeg / 2 - 90) - seamMargin - THREE.MathUtils.degToRad(.25)));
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
        mat.uniforms.uBackRgbGain.value.set(calibration.backRedGain, calibration.backGreenGain, calibration.backBlueGain);
        mat.uniforms.uEdgeLift.value = calibration.edgeLift;
        mat.uniforms.uBackSat.value = calibration.backSat;
        mat.uniforms.uFrontGain.value = calibration.frontGain;
        mat.uniforms.uFrontRgbGain.value.set(calibration.frontRedGain, calibration.frontGreenGain, calibration.frontBlueGain);
        mat.uniforms.uFrontSat.value = calibration.frontSat;
    }, [mode, calibration, seamGuides, lensProfile]);

    useEffect(() => {
        const mat = materialRef.current;
        if (!mat) return;
        mat.uniforms.uAlignmentMarkers.value = hasMarkers;
        for (let i = 0; i < 8; i++) {
            const pair = markerPairs[i];
            mat.uniforms.uFrontMarkers.value[i].set(pair?.front?.[0] ?? -1, pair?.front?.[1] ?? -1);
            mat.uniforms.uBackMarkers.value[i].set(pair?.back?.[0] ?? -1, pair?.back?.[1] ?? -1);
            mat.uniforms.uMarkerColors.value[i].set(MARKER_COLORS[pair?.color ?? 0]);
        }
    }, [markerPairs, hasMarkers]);

    // Source previews use the same GPU guide projection as the stitch shader.
    // The underlying videos remain untouched for telemetry/color captures.
    useEffect(() => {
        if (!showSourceOverlays) return;
        const material = materialRef.current;
        if (!material) return;
        const previews = [frontGuideCanvasRef.current, backGuideCanvasRef.current].map((canvas, index) => {
            const video = index === 0 ? frontVideoRef.current : backVideoRef.current;
            if (!canvas || !video) return null;
            const renderer = new THREE.WebGLRenderer({ canvas });
            renderer.setSize(676, 656, false);
            const previewMaterial = material.clone();
            previewMaterial.uniforms.uMode.value = index + 2;
            const geometry = new THREE.PlaneGeometry(2, 2);
            const scene = new THREE.Scene();
            scene.add(new THREE.Mesh(geometry, previewMaterial));
            return { renderer, material: previewMaterial, geometry, scene, video, canvas };
        });
        const camera = new THREE.OrthographicCamera(-1, 1, 1, -1, 0, 1);
        let frame = 0;
        const draw = () => {
            for (const preview of previews) {
                if (!preview) continue;
                const { video, canvas, renderer } = preview;
                const width = video.videoWidth;
                const height = video.videoHeight;
                if (!width || !height) continue;
                // Match both the video element's box and its intrinsic aspect.
                // The expanded tile is taller than the max-height video; using
                // the tile bounds shifted the overlay relative to click picks.
                if (canvas.width !== width || canvas.height !== height) {
                    renderer.setSize(width, height, false);
                }
                const box = video.getBoundingClientRect();
                const parent = canvas.parentElement!.getBoundingClientRect();
                canvas.style.inset = 'auto';
                canvas.style.left = `${box.left - parent.left}px`;
                canvas.style.top = `${box.top - parent.top}px`;
                canvas.style.width = `${box.width}px`;
                canvas.style.height = `${box.height}px`;
                canvas.style.objectFit = getComputedStyle(video).objectFit;
                preview.material.uniforms.uTexAspect.value = material.uniforms.uTexAspect.value;
                preview.material.uniforms.uSeamGuides.value = material.uniforms.uSeamGuides.value;
                preview.material.uniforms.uAlignmentMarkers.value = material.uniforms.uAlignmentMarkers.value;
                for (let i = 0; i < 8; i++) {
                    preview.material.uniforms.uFrontMarkers.value[i].copy(material.uniforms.uFrontMarkers.value[i]);
                    preview.material.uniforms.uBackMarkers.value[i].copy(material.uniforms.uBackMarkers.value[i]);
                    preview.material.uniforms.uMarkerColors.value[i].copy(material.uniforms.uMarkerColors.value[i]);
                }
                preview.renderer.render(preview.scene, camera);
            }
            frame = requestAnimationFrame(draw);
        };
        draw();
        return () => {
            cancelAnimationFrame(frame);
            for (const preview of previews) {
                preview?.geometry.dispose();
                preview?.material.dispose();
                preview?.renderer.dispose();
            }
        };
    }, [showSourceOverlays]);

    const togglePlay = async () => {
        const f = frontVideoRef.current;
        const b = backVideoRef.current;
        if (!f || !b) return;
        if (f.paused) {
            f.muted = false;
            b.currentTime = targetBackTime(timelineTime(f.currentTime));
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
        // Wide 155° ceiling for Tiny Planet / wide-angle transitions.
        cam.fovRad = THREE.MathUtils.clamp(
            cam.fovRad + e.deltaY * 0.001,
            THREE.MathUtils.degToRad(30),
            THREE.MathUtils.degToRad(155)
        );
    };

    // Jump the playhead to a keyframe's timestamp; the render loop then snaps the
    // camera to that keyframe's framing (the time change re-engages keyframe drive).
    const seekToKeyframe = (time: number) => {
        setCurrentTime(time);
        if (frontVideoRef.current) frontVideoRef.current.currentTime = frontSourceTime(time);
        if (backVideoRef.current) backVideoRef.current.currentTime = targetBackTime(time);
    };

    // Capture the current camera into a keyframe at the playhead, overwriting any
    // existing key within KEYFRAME_MERGE_TOL_SEC so keys never stack on top of each other.
    // While the key being (re)placed has the horizon lock engaged (the default),
    // its roll is pinned to 0° so the horizon stays level at that key.
    const addKeyframe = () => {
        const cam = camStateRef.current;
        const time = frontVideoRef.current ? timelineTime(frontVideoRef.current.currentTime) : currentTime;
        const existing = keyframes.find((k) => Math.abs(k.time - time) < KEYFRAME_MERGE_TOL_SEC);
        const horizonLocked = (existing?.horizonLock ?? true) === true;
        const next: CameraKeyframe = {
            time,
            yaw: THREE.MathUtils.radToDeg(cam.yaw),
            pitch: THREE.MathUtils.radToDeg(cam.pitch),
            roll: horizonLocked ? 0 : THREE.MathUtils.radToDeg(cam.roll),
            fovDeg: THREE.MathUtils.radToDeg(cam.fovRad),
            ...(existing?.easing !== undefined ? { easing: existing.easing } : {}),
            ...(existing?.horizonLock !== undefined ? { horizonLock: existing.horizonLock } : {}),
        };
        const merged = keyframes.filter((k) => Math.abs(k.time - time) >= KEYFRAME_MERGE_TOL_SEC);
        merged.push(next);
        merged.sort((a, b) => a.time - b.time);
        onKeyframesChange?.(merged);
    };

    /** Drag a keyframe's marker: re-time the key (clamped to the clip) and
     *  re-sort the lane so keys stay in chronological order. */
    const moveKeyframe = (index: number, time: number) => {
        const clamped = THREE.MathUtils.clamp(time, 0, duration || 0);
        onKeyframesChange?.(
            keyframes
                .map((k, i) => (i === index ? { ...k, time: clamped } : k))
                .sort((a, b) => a.time - b.time),
        );
    };

    /** Toggle the per-key horizon (roll) lock. */
    const setKeyframeHorizonLock = (index: number, locked: boolean) => {
        onKeyframesChange?.(
            keyframes.map((k, i) => (i === index ? { ...k, horizonLock: locked } : k)),
        );
    };

    // ---- Draggable keyframe markers -------------------------------------------------
    // The lane's DOM node gives us the pixel<->seconds mapping; the drag ref
    // tracks which marker is being moved and whether the gesture turned into a
    // drag (>= 4px) or stays a plain click (jump straight to the key).
    const keyframeLaneRef = useRef<HTMLDivElement>(null);
    // The dragged key is tracked by a camera-signature (yaw/pitch/fov/easing/
    // horizonLock never change while dragging, only `time` does), so the drag
    // keeps following the right key even after the lane re-sorts mid-gesture.
    const keyDragRef = useRef<{ sig: string; startX: number; moved: boolean } | null>(null);

    const keyframeSig = (kf: CameraKeyframe): string =>
        `${kf.yaw}|${kf.pitch}|${kf.fovDeg}|${kf.easing ?? ''}|${kf.horizonLock ?? true}`;

    const keyframeTimeFromClientX = (clientX: number): number | null => {
        const lane = keyframeLaneRef.current;
        if (!lane || !duration) return null;
        const rect = lane.getBoundingClientRect();
        if (rect.width <= 0) return null;
        return ((clientX - rect.left) / rect.width) * duration;
    };

    const handleKeyframePointerDown = (e: React.PointerEvent<HTMLButtonElement>, index: number) => {
        e.preventDefault();
        e.currentTarget.setPointerCapture(e.pointerId);
        const kf = keyframes[index];
        if (!kf) return;
        keyDragRef.current = { sig: keyframeSig(kf), startX: e.clientX, moved: false };
    };

    const handleKeyframePointerMove = (e: React.PointerEvent<HTMLButtonElement>) => {
        const drag = keyDragRef.current;
        if (!drag) return;
        if (!drag.moved && Math.abs(e.clientX - drag.startX) < 4) return;
        drag.moved = true;
        const time = keyframeTimeFromClientX(e.clientX);
        if (time === null) return;
        const clamped = THREE.MathUtils.clamp(time, 0, duration || 0);
        const index = keyframes.findIndex((k) => keyframeSig(k) === drag.sig);
        if (index >= 0) moveKeyframe(index, clamped);
        // Live-scrub while dragging so the user sees the exact frame at the
        // marker's new position.
        seekToKeyframe(clamped);
    };

    const handleKeyframePointerUp = () => {
        const drag = keyDragRef.current;
        keyDragRef.current = null;
        if (!drag) return;
        // Pointer never moved past the 4px threshold: treat it as a click and
        // jump straight to that keyframe.
        if (!drag.moved) {
            const index = keyframes.findIndex((k) => keyframeSig(k) === drag.sig);
            if (index >= 0) seekToKeyframe(keyframes[index].time);
        }
    };

    /** Switch the transition curve (into the following key) of one keyframe. */
    const setKeyframeEasing = (index: number, easing: KeyframeEasing) => {
        onKeyframesChange?.(
            keyframes.map((k, i) => (i === index ? { ...k, easing } : k)),
        );
    };

    /** Delete a single keyframe by index. */
    const deleteKeyframe = (index: number) => {
        onKeyframesChange?.(keyframes.filter((_, i) => i !== index));
    };

    const clearKeyframes = () => {
        onKeyframesChange?.([]);
    };

    // --- Keyframe lane: the key within KEYFRAME_ACTIVE_TOL_SEC of the playhead
    // (closest one wins) is "active" and gets its marker highlighted in amber ---
    const activeKeyframeIndex = (() => {
        let best = -1;
        let bestDist = Infinity;
        for (let i = 0; i < keyframes.length; i++) {
            const dist = Math.abs(keyframes[i].time - currentTime);
            if (dist <= KEYFRAME_ACTIVE_TOL_SEC && dist < bestDist) {
                bestDist = dist;
                best = i;
            }
        }
        return best;
    })();

    return (
        <div className="relative w-full h-full bg-black select-none overflow-hidden">
            {adaptiveSeams && <div role="status" className="pointer-events-none absolute right-3 top-3 z-20 max-w-xs rounded bg-black/80 px-2 py-1 text-[11px] text-amber-200">
                {adaptiveError || 'Adaptive seams · experimental preview only · exports use fixed seams'}
            </div>}
            <div
                ref={containerRef}
                onPointerDown={handlePointerDown}
                onPointerMove={handlePointerMove}
                onPointerUp={handlePointerUp}
                onPointerLeave={handlePointerUp}
                onWheel={handleWheel}
                className="w-full h-full cursor-grab active:cursor-grabbing"
            />

            {/* Click a source tile to expand, then pick matching source features.
                Shrink or Escape returns to the stitched view. */}
            <div className={showExpanded
                ? 'fixed inset-4 z-50 flex items-center justify-center gap-4 rounded-xl border border-zinc-700 bg-zinc-950/95 p-4 shadow-2xl backdrop-blur-sm transition-all duration-200'
                : `absolute top-3 left-3 z-20 flex gap-1.5 rounded-lg border border-zinc-800 bg-zinc-950/90 p-1.5 shadow-lg transition-all duration-200 ${showSources ? '' : 'opacity-0 pointer-events-none w-4 h-4'}`}>
                {showExpanded && <div className="absolute bottom-10 left-1/2 z-20 w-96 max-w-[90%] -translate-x-1/2">
                    <SyncOffsetControl label="Front" value={calibration.frontSyncSec} onChange={(value) => onSyncOffsetChange?.('frontSyncSec', value)} />
                    <SyncOffsetControl label="Back" value={calibration.backSyncSec} onChange={(value) => onSyncOffsetChange?.('backSyncSec', value)} />
                </div>}
                {(pickingMarkers || showExpanded) && (
                    <div className={showExpanded
                        ? 'absolute left-3 top-3 z-10 max-w-[65%] rounded bg-black/80 px-2 py-1 text-xs text-zinc-200'
                        : 'absolute left-0 top-full mt-1 w-64 rounded bg-black/90 px-2 py-1 text-xs text-zinc-200'}>
                        Pick the same feature for pair {activeMarkerPair + 1}. Front (+): {frontMarker ? 'set' : 'pick'}; Back (×): {backMarker ? 'set' : 'pick'}.
                        {showExpanded ? ' Shrink to compare in the stitch. Click a source again to replace its marker.' : ' Markers follow calibration; changing frames clears them.'}
                        {lensComparison && <p className="mt-1 font-mono text-amber-200">Same-pair RMS: Current {lensComparison.current.toFixed(3)}° · Metadata radial {lensComparison.metadata.toFixed(3)}° (lower is better)</p>}
                        <div className="mt-2 flex flex-wrap items-center gap-1">
                            {markerPairs.map((pair, index) => (
                                <button key={pair.color} aria-pressed={index === activeMarkerPair}
                                    onClick={() => setActiveMarkerPair(index)}
                                    style={{ color: MARKER_COLORS[pair.color] }}
                                    className={`rounded border px-2 py-1 ${index === activeMarkerPair ? 'border-white bg-zinc-700' : 'border-zinc-600 bg-zinc-900'}`}>
                                    {index + 1}{pair.front && pair.back ? ' ✓' : ' …'}
                                </button>
                            ))}
                            <button disabled={markerPairs.length >= 8} className="rounded bg-zinc-700 px-2 py-1 disabled:opacity-40" onClick={() => {
                                const color = MARKER_COLORS.findIndex((_, index) => !markerPairs.some((pair) => pair.color === index));
                                if (color < 0) return;
                                setMarkerPairs((pairs) => [...pairs, emptyMarkerPair(color)]);
                                setActiveMarkerPair(markerPairs.length);
                            }}>+ Pair</button>
                            <button className="rounded bg-zinc-700 px-2 py-1" onClick={() => {
                                setMarkerPairs((pairs) => pairs.length === 1 ? [emptyMarkerPair()] : pairs.filter((_, index) => index !== activeMarkerPair));
                                setActiveMarkerPair(0);
                            }}>Remove Pair</button>
                        </div>
                        <label className="mt-2 flex items-center gap-1">
                            <input type="checkbox" disabled={calibration.lensMode === 2} checked={fitFov && calibration.lensMode !== 2} onChange={(event) => setFitFov(event.target.checked)} />
                            Fit lens FOV too (4+ pairs across both seams)
                        </label>
                        <p className="mt-1 text-zinc-400">Parallax cannot be disabled. Pick distant, stationary features at varied heights.</p>
                        {fitError && <p role="alert" className="mt-1 text-red-300">{fitError}</p>}
                        {markerFit && (
                            <div role="status" className="mt-2 space-y-1">
                                <p>Angular RMS: {markerFit.result.beforeDeg.toFixed(3)}° → {markerFit.result.afterDeg.toFixed(3)}° · {markerFit.result.applied ? 'Applied' : 'Not applied: no improvement'}</p>
                                <p className="text-zinc-400">Last fit: {markerFit.result.pairErrors.map((error, index) => `Pair ${markerFit.ids[index]}: ${error.beforeDeg.toFixed(2)}° → ${error.afterDeg.toFixed(2)}°`).join('; ')}</p>
                                {markerFit.result.afterDeg > 0.5 && <p className="text-amber-300">Residual mismatch remains. Check pair placement, timing, lens distortion, or parallax; a rotation may not align every depth.</p>}
                            </div>
                        )}
                    </div>
                )}
                {showExpanded && (
                    <button
                        onClick={() => setExpandedSources(false)}
                        title="Shrink back to the compact preview strip (Esc)"
                        className="absolute right-3 top-3 z-10 rounded-md border border-zinc-600 bg-zinc-900/80 px-2.5 py-1 text-xs font-medium text-zinc-200 hover:bg-zinc-800"
                    >
                        Shrink (Esc)
                    </button>
                )}
                <div
                    className={showExpanded ? 'relative flex h-full flex-1 cursor-pointer' : 'relative shrink-0 cursor-pointer'}
                    onClick={(event) => pickSourceMarker(event, false)}
                >
                    <video
                        ref={frontVideoRef}
                        className={showExpanded
                            ? 'flex-1 h-full max-h-[85vh] object-contain rounded-lg bg-black'
                            : 'block w-28 h-28 object-cover rounded'}
                        onError={(e) => {
                            const err = e.currentTarget.error;
                            console.error('Front video load error:', err);
                        }}
                    />
                    {showSourceOverlays && <canvas ref={frontGuideCanvasRef} className={`pointer-events-none absolute inset-0 h-full w-full rounded ${showExpanded ? 'object-contain' : 'object-cover'}`} />}
                    <span className={`absolute left-1 ${showExpanded ? 'bottom-1' : 'top-1'} rounded bg-black/70 px-1.5 py-px text-xs font-semibold tracking-wider text-zinc-300`}>
                        FRONT
                        {showExpanded && <span className="ml-2 font-mono font-normal normal-case">Source {formatSourceTime(frontSourceTime(currentTime) + sourceClockOffsets.front)} · Preview {formatSourceTime(currentTime)}</span>}
                    </span>
                </div>
                <div
                    className={showExpanded ? 'relative flex h-full flex-1 cursor-pointer' : 'relative shrink-0 cursor-pointer'}
                    onClick={(event) => pickSourceMarker(event, true)}
                >
                    <video
                        ref={backVideoRef}
                        className={showExpanded
                            ? 'flex-1 h-full max-h-[85vh] object-contain rounded-lg bg-black'
                            : 'block w-28 h-28 object-cover rounded'}
                        onError={(e) => {
                            const err = e.currentTarget.error;
                            console.error('Back video load error:', err);
                        }}
                    />
                    {showSourceOverlays && <canvas ref={backGuideCanvasRef} className={`pointer-events-none absolute inset-0 h-full w-full rounded ${showExpanded ? 'object-contain' : 'object-cover'}`} />}
                    <span className={`absolute left-1 ${showExpanded ? 'bottom-1' : 'top-1'} rounded bg-black/70 px-1.5 py-px text-xs font-semibold tracking-wider text-zinc-300`}>
                        BACK
                        {showExpanded && <span className="ml-2 font-mono font-normal normal-case">Source {formatSourceTime(backCurrentTime + sourceClockOffsets.back)} · Preview {formatSourceTime(currentTime)}</span>}
                    </span>
                </div>
            </div>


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

                <button
                    onClick={() => {
                        const next = !showSources;
                        setShowSources(next);
                        // Hiding the strip also collapses the expanded comparison view.
                        if (!next) setExpandedSources(false);
                    }}
                    title={showSources ? 'Hide the raw lens preview strip' : 'Show the raw lens preview strip'}
                    className={`rounded px-2 py-1 font-mono text-xs transition-colors shrink-0 ${
                        showSources ? 'bg-zinc-700 text-zinc-200 hover:bg-zinc-600' : 'bg-zinc-800 text-zinc-500 hover:bg-zinc-700'
                    }`}
                >
                    Sources
                </button>

                <button
                    aria-pressed={pickingMarkers}
                    onClick={() => {
                        const next = !pickingMarkers;
                        setPickingMarkers(next);
                        if (next) {
                            frontVideoRef.current?.pause();
                            backVideoRef.current?.pause();
                            setIsPlaying(false);
                            setShowSources(true);
                            setExpandedSources(true);
                        }
                    }}
                    title="Pause and pick matching features in each source lens; each pair has its own color"
                    className={`shrink-0 rounded px-2 py-1 text-xs ${pickingMarkers ? 'bg-cyan-900 text-cyan-200' : 'bg-zinc-800 text-zinc-300'}`}
                >
                    Paired Markers
                </button>
                {hasMarkers && (
                    <button className="shrink-0 rounded bg-zinc-800 px-2 py-1 text-xs text-zinc-300" onClick={() => {
                        setMarkerPairs([emptyMarkerPair()]);
                        setActiveMarkerPair(0);
                        setMarkerTime(null);
                    }}>Clear Markers</button>
                )}

                <button onClick={fitMarkers}
                    disabled={aligningMarkers || !onFitCalibration || markerPairs.filter((pair) => pair.front && pair.back).length < 2}
                    title="Numerically fit lens rotation to complete pairs; apply only if angular RMS decreases"
                    className="shrink-0 rounded bg-emerald-700 px-2 py-1 text-xs disabled:bg-zinc-800 disabled:text-zinc-500"
                >Fit Markers</button>

                <button
                    onClick={onAlignMarkers}
                    disabled={aligningMarkers || !onAlignMarkers || !markerPairs.some((pair) => pair.front && pair.back)}
                    title="Send marked 360 and source images plus calibration to the AI vision model to align matching pairs"
                    className="shrink-0 rounded bg-blue-600 px-2 py-1 text-xs disabled:bg-zinc-800 disabled:text-zinc-500"
                >{aligningMarkers ? 'Aligning…' : 'AI Match Markers'}</button>

                <div className="relative flex-1">
                    {/* Keyframe Lane: a dedicated track above the scrubber with a
                        diamond marker per keyframe; the marker nearest the
                        playhead (within 0.15s) lights up amber. */}
                    {mode === 'overcapture' && duration > 0 && (
                        <div
                            ref={keyframeLaneRef}
                            className="absolute -top-4 left-0 right-0 h-4"
                            role="group"
                            aria-label="Keyframe lane"
                        >
                            <div className="absolute top-1/2 left-0 right-0 h-px bg-zinc-700" aria-hidden="true" />
                            {keyframes.map((kf, i) => {
                                const pct = (kf.time / duration) * 100;
                                const active = i === activeKeyframeIndex;
                                return (
                                    <button
                                        key={i}
                                        onPointerDown={(e) => handleKeyframePointerDown(e, i)}
                                        onPointerMove={handleKeyframePointerMove}
                                        onPointerUp={handleKeyframePointerUp}
                                        onPointerCancel={handleKeyframePointerUp}
                                        className={`absolute top-1/2 -translate-x-1/2 -translate-y-1/2 px-0.5 text-sm leading-none transition-colors touch-none cursor-grab active:cursor-grabbing ${
                                            active
                                                ? 'text-amber-400'
                                                : 'text-zinc-500 hover:text-amber-300'
                                        }`}
                                        style={{ left: `${pct}%` }}
                                        title={`Keyframe @ ${formatTime(kf.time)} (${kf.easing ?? 'smoothstep'}, horizon ${kf.horizonLock ?? true ? 'locked' : 'free'}) — drag to re-time`}
                                        aria-label={`Keyframe at ${formatTime(kf.time)}; drag to move, click to jump`}
                                    >
                                        ◆
                                    </button>
                                );
                            })}
                        </div>
                    )}
                    {trimVisible && (
                        <div
                            aria-hidden="true"
                            className="pointer-events-none absolute top-1/2 z-10 h-2.5 -translate-y-1/2 rounded-full bg-emerald-500/30 ring-1 ring-inset ring-blue-400/70"
                            style={{ left: `${trimLeftPct}%`, width: `${trimWidthPct}%` }}
                        />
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

                <div className="flex items-center gap-1 shrink-0">
                    <button
                        onClick={setTrimIn}
                        disabled={!duration}
                        title="Set the in-point at the current playhead"
                        className={`rounded px-2 py-1 font-mono text-xs transition-colors ${
                            trimStart > 0
                                ? 'bg-emerald-500/20 text-emerald-300 ring-1 ring-inset ring-emerald-500/60'
                                : 'bg-zinc-700 text-zinc-200 hover:bg-zinc-600'
                        } disabled:cursor-not-allowed disabled:text-zinc-500`}
                    >
                        [In
                    </button>
                    <button
                        onClick={setTrimOut}
                        disabled={!duration}
                        title="Set the out-point at the current playhead"
                        className={`rounded px-2 py-1 font-mono text-xs transition-colors ${
                            trimEnd !== null
                                ? 'bg-emerald-500/20 text-emerald-300 ring-1 ring-inset ring-emerald-500/60'
                                : 'bg-zinc-700 text-zinc-200 hover:bg-zinc-600'
                        } disabled:cursor-not-allowed disabled:text-zinc-500`}
                    >
                        Out]
                    </button>
                    <button
                        onClick={clearTrim}
                        disabled={!trimActive}
                        title="Clear the trim range and export the full clip"
                        className={`rounded px-2 py-1 font-mono text-xs transition-colors ${
                            trimActive
                                ? 'bg-zinc-700 text-zinc-200 hover:bg-zinc-600'
                                : 'bg-zinc-800 text-zinc-500'
                        } disabled:cursor-not-allowed`}
                    >
                        Full
                    </button>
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

                        {/* Keyframe Inspector: appears while the playhead sits
                            within 0.15s of a keyframe and edits that key. */}
                        {activeKeyframeIndex >= 0 && (
                            <div
                                className="flex items-center gap-1 rounded-md border border-amber-500/40 bg-amber-500/10 px-1.5 py-1 shrink-0"
                                role="group"
                                aria-label="Keyframe inspector"
                            >
                                <span className="text-xs text-amber-400" aria-hidden="true">◆</span>
                                {(
                                    [
                                        ['smoothstep', 'Smooth'],
                                        ['linear', 'Linear'],
                                        ['hold', 'Hold'],
                                    ] as [KeyframeEasing, string][]
                                ).map(([easing, label]) => (
                                    <button
                                        key={easing}
                                        onClick={() => setKeyframeEasing(activeKeyframeIndex, easing)}
                                        className={`rounded px-1.5 py-0.5 text-xs font-medium transition-colors ${
                                            (keyframes[activeKeyframeIndex].easing ?? 'smoothstep') === easing
                                                ? 'bg-amber-500 text-zinc-950'
                                                : 'bg-zinc-800 text-zinc-300 hover:bg-zinc-700'
                                        }`}
                                    >
                                        {label}
                                    </button>
                                ))}
                                {/* Per-key horizon (roll) lock: while locked the
                                    key's roll stays pinned to 0° so the horizon
                                    is level at this key; Free Roll allows a
                                    deliberately rolled framing. */}
                                <button
                                    onClick={() =>
                                        setKeyframeHorizonLock(
                                            activeKeyframeIndex,
                                            !(keyframes[activeKeyframeIndex].horizonLock ?? true),
                                        )
                                    }
                                    title={
                                        (keyframes[activeKeyframeIndex].horizonLock ?? true)
                                            ? 'Horizon locked — roll pinned to 0° at this key; click to allow free roll'
                                            : 'Free roll — click to lock the horizon level at this key'
                                    }
                                    className={`rounded px-1.5 py-0.5 text-xs font-medium transition-colors ${
                                        (keyframes[activeKeyframeIndex].horizonLock ?? true)
                                            ? 'bg-sky-500 text-zinc-950'
                                            : 'bg-zinc-800 text-zinc-300 hover:bg-zinc-700'
                                    }`}
                                >
                                    {(keyframes[activeKeyframeIndex].horizonLock ?? true)
                                        ? 'Horizon: Locked'
                                        : 'Horizon: Free Roll'}
                                </button>
                                <button
                                    onClick={() => deleteKeyframe(activeKeyframeIndex)}
                                    title="Delete this keyframe"
                                    className="rounded px-1.5 py-0.5 text-xs font-medium bg-red-600/70 text-white hover:bg-red-500 transition-colors"
                                >
                                    Delete Key
                                </button>
                            </div>
                        )}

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
