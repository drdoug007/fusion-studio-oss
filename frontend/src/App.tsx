import { mcpLensModelState, validMcpLensChange } from './mcpLensModel';
import { configureSidecar, sidecarFetch } from './sidecarApi';
import { McpControlPanel } from './components/McpControlPanel';
import { type LensProfile, usableProfile, usableAbsoluteProfile } from './lensCalibration';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Command, type Child } from '@tauri-apps/plugin-shell';
import { open, save } from '@tauri-apps/plugin-dialog';
import {
  FusionViewport,
  SyncOffsetControl,
  DEFAULT_CALIBRATION,
  type CalibrationParams,
  type CameraKeyframe,
  type OrientationSample,
  type TelemetryData,
  type FusionViewportHandle,
  type TrimRange,
} from './components/FusionViewport';

/** A paired GPFR/GPBK clip returned by the sidecar's /scan endpoint. */
interface Clip {
  id: string;
  front: string;
  back: string;
  /** True when the sidecar holds a saved per-clip calibration preset. */
  hasConfig?: boolean;
  /** True when a fully encoded prepared (enhanced) pair exists on disk. */
  hasPrepared?: boolean;
  /** Absolute paths of the prepared pair, returned by /preprocess (or
   *  recovered from the sidecar's on-disk layout) for use as rendering
   *  sources when "use prepared sources" is enabled. */
  preparedFront?: string;
  preparedBack?: string;
}

interface DetectedDevices {
  frontVolumes: string[];
  backVolumes: string[];
  usbCameraDetected: boolean;
  gphoto2Available?: boolean;
  clipCount: number;
  totalBytes: number;
}

/** Enhancement options applied per lens by the sidecar's /preprocess endpoint:
 *  hqdn3d temporal/spatial denoise, CAS detail sharpening, auto exposure/color
 *  balance, and the square master resolution (2704×2704 or 2048×2048). */
interface PreprocessOptions {
  denoise: boolean;
  sharpen: boolean;
  autoBalance: boolean;
  resolution: 2704 | 2048;
}

/** Shape of the sidecar's /telemetry response. */
interface TelemetryResponse {
  count: number;
  /** Automatic tmcd start-frame offset of GPBK relative to GPFR, in seconds
   *  (0.0 when either file lacks a tmcd track). */
  backOffsetSec?: number;
  samples: OrientationSample[];
}

/** Active AI vision model reported by the sidecar's /ai-config endpoint. The
 *  raw API key never leaves the sidecar; only a boolean "is a key configured"
 *  flag is exposed to the UI. */
interface AiConfig {
  model: string;
  hasApiKey: boolean;
}

/** Numeric calibration fields the sidecar's /auto-align endpoint is allowed to
 *  propose. Projection-center/radius params are left to manual tuning. */
const AUTO_ALIGN_KEYS = [
  'lensFovDeg',
  'featherDeg',
  'backYawDeg',
  'backPitchDeg',
  'backRollDeg',
  'frontGain',
  'backGain',
  'backRedGain',
  'backGreenGain',
  'backBlueGain',
  'frontSat',
  'backSat',
] as const satisfies readonly (keyof CalibrationParams)[];

type AutoAlignKey = (typeof AUTO_ALIGN_KEYS)[number];

/** Geometric fields the VLM refines in both auto-align modes. */
const GEOMETRY_ALIGN_KEYS = [
  'lensFovDeg',
  'featherDeg',
  'backYawDeg',
  'backPitchDeg',
  'backRollDeg',
] as const satisfies readonly AutoAlignKey[];

/** Meet-in-the-middle color fields matched deterministically from the measured
 *  seam metrics when the user gives no feedback: the exposure ratio and
 *  saturation are split symmetrically across both lenses (front + back gains
 *  and sats), those measured values become the color baseline, and the VLM only
 *  refines geometry on top. */
const COLOR_MATCH_KEYS = [
  'frontGain',
  'backGain',
  'backRedGain',
  'backGreenGain',
  'backBlueGain',
  'frontSat',
  'backSat',
] as const satisfies readonly AutoAlignKey[];

/** Shape of the sidecar's /auto-align response: the AI-proposed calibration
 *  numbers plus a short human-readable explanation. */
interface AutoAlignResponse extends Partial<Record<(typeof AUTO_ALIGN_KEYS)[number], number>> {
  notes?: string;
  error?: string;
}

/** One turn of the natural-language AI seam refinement chat shown in the
 *  calibration panel. */
interface AiChatMessage {
  role: 'user' | 'assistant';
  text: string;
}

type SidecarStatus = 'starting' | 'ready' | 'error';
type ViewMode = 'equirect' | 'overcapture';

/** One selectable export resolution and its toolbar label. */
interface ResolutionPreset {
  label: string;
  width: number;
  height: number;
}

/** Resolution presets per view mode. Equirect 360 output is 2:1; OverCapture
 *  reframes are 16:9. Each mode keeps its own selected preset. */
const RESOLUTION_PRESETS: Record<ViewMode, ResolutionPreset[]> = {
  equirect: [
    { label: '5.2K (5120×2560)', width: 5120, height: 2560 },
    { label: '4K (3840×1920)', width: 3840, height: 1920 },
    { label: '2.7K (2720×1360)', width: 2720, height: 1360 },
  ],
  overcapture: [
    { label: '4K (3840×2160)', width: 3840, height: 2160 },
    { label: '1440p (2560×1440)', width: 2560, height: 1440 },
    { label: '1080p (1920×1080)', width: 1920, height: 1080 },
  ],
};

const CALIBRATION_STORAGE_KEY = 'fusionstudio.calibration.v1';

/** Load persisted calibration from localStorage, merging over defaults so
 *  schemas added in later versions don't leave gaps. */
function migrateSyncCalibration(raw: Partial<CalibrationParams>): CalibrationParams {
  const legacy = typeof raw.syncOffsetSec === 'number' && Number.isFinite(raw.syncOffsetSec) ? raw.syncOffsetSec : 0;
  const bounded = (value: number | undefined, fallback: number) =>
    Math.max(0, Math.min(1, typeof value === 'number' && Number.isFinite(value) ? value : fallback));
  return { ...DEFAULT_CALIBRATION, ...raw,
    frontSyncSec: bounded(raw.frontSyncSec, Math.max(0, -legacy)),
    backSyncSec: bounded(raw.backSyncSec, Math.max(0, legacy)),
  };
}

function loadCalibration(): CalibrationParams {
  try {
    const stored = localStorage.getItem(CALIBRATION_STORAGE_KEY);
    if (stored) {
      return migrateSyncCalibration(JSON.parse(stored));
    }
  } catch {
    // Ignore corrupt/missing storage and fall back to defaults
  }
  return DEFAULT_CALIBRATION;
}

/** [min, max] range for each calibration field, mirroring the slider bounds
 *  in the Calibration panel. Used to clamp pasted JSON values. */
const CALIBRATION_LIMITS: Record<keyof CalibrationParams, [number, number]> = {
  lensMode: [0, 2],
  syncOffsetSec: [-1, 1],
  frontSyncSec: [0, 1],
  backSyncSec: [0, 1],
  lensFovDeg: [150, 220],
  featherDeg: [0, 30],
  backYawDeg: [-15, 15],
  backPitchDeg: [-15, 15],
  backRollDeg: [-15, 15],
  edgeLift: [0.0, 0.5],
  backGain: [0.5, 1.5],
  backRedGain: [0.7, 1.3],
  backGreenGain: [0.7, 1.3],
  backBlueGain: [0.7, 1.3],
  backSat: [0.7, 1.4],
  frontGain: [0.5, 1.5],
  frontRedGain: [0.7, 1.3],
  frontGreenGain: [0.7, 1.3],
  frontBlueGain: [0.7, 1.3],
  frontSat: [0.7, 1.4],
  frontCenterX: [0.45, 0.55],
  frontCenterY: [0.45, 0.55],
  backCenterX: [0.45, 0.55],
  backCenterY: [0.45, 0.55],
  frontRadius: [0.1, 0.6],
  backRadius: [0.1, 0.6],
};

/** Parse pasted calibration JSON into clamped overrides. Accepts either a
 *  full preset ({ calibration: {...} }) or a flat calibration object; only
 *  finite numeric keys matching CalibrationParams are kept, clamped to the
 *  panel's slider bounds. Returns null when no valid field is present. */
function parseCalibrationJson(raw: string): Partial<CalibrationParams> | null {
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return null;
  }
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) return null;
  const obj = parsed as Record<string, unknown>;
  const source =
    typeof obj.calibration === 'object' && obj.calibration !== null && !Array.isArray(obj.calibration)
      ? (obj.calibration as Record<string, unknown>)
      : obj;
  const overrides: Partial<CalibrationParams> = {};
  for (const key of Object.keys(CALIBRATION_LIMITS)) {
    const value = source[key];
    if (typeof value !== 'number' || !Number.isFinite(value)) continue;
    const [min, max] = CALIBRATION_LIMITS[key as keyof CalibrationParams];
    overrides[key as keyof CalibrationParams] = Math.min(max, Math.max(min, value));
  }
  return Object.keys(overrides).length > 0 ? overrides : null;
}

/** Easing curves an OverCapture keyframe may declare in the preset; the curve
 *  applies from this key to the following one. 'smoothstep' (the viewport
 *  default) eases in/out, 'linear' moves at constant speed, and 'hold' cuts
 *  instantly at the next key. */
type PresetKeyframeEasing = 'smoothstep' | 'linear' | 'hold';

/** Serialized form of a CameraKeyframe inside the per-clip preset JSON. The
 *  expanded spellings (timeSec/yawDeg/…) make the file self-describing; `id`
 *  gives each key a stable identity and `easing` selects the curve into the
 *  following key. */
interface PresetKeyframe {
  id: string;
  timeSec: number;
  yawDeg: number;
  pitchDeg: number;
  rollDeg: number;
  fovDeg: number;
  easing: PresetKeyframeEasing;
  /** Optional per-key horizon (roll) lock; defaults to true in the viewport. */
  horizonLock?: boolean;
}

/** Full per-clip preset: the stitch calibration plus the OverCapture keyframe
 *  move and the in/out trim range. */
interface ClipPreset {
  calibration: CalibrationParams;
  keyframes: CameraKeyframe[];
  trimRange: TrimRange;
}

/** Validate the persisted trim range; a null end means "to the end of the
 *  clip". Returns null when the field is absent or malformed. */
function parsePresetTrimRange(raw: unknown): TrimRange | null {
  if (typeof raw !== 'object' || raw === null) return null;
  const t = raw as Record<string, unknown>;
  const start = t.start;
  const end = t.end;
  if (typeof start !== 'number' || !Number.isFinite(start) || start < 0) return null;
  if (end !== null && typeof end !== 'number') return null;
  if (typeof end === 'number' && !Number.isFinite(end)) return null;
  return { start, end };
}

/** Validate the persisted keyframe array, coercing each well-formed entry into
 *  the in-memory CameraKeyframe shape. Entries missing any required field are
 *  dropped; survivors are re-sorted by time to match the timeline invariant. */
function parsePresetKeyframes(raw: unknown): CameraKeyframe[] {
  if (!Array.isArray(raw)) return [];
  const kfs: CameraKeyframe[] = [];
  for (const entry of raw) {
    if (typeof entry !== 'object' || entry === null) continue;
    const k = entry as Record<string, unknown>;
    const timeSec = k.timeSec;
    const yawDeg = k.yawDeg;
    const pitchDeg = k.pitchDeg;
    const rollDeg = k.rollDeg;
    const fovDeg = k.fovDeg;
    if (
      typeof k.id !== 'string' ||
      k.id === '' ||
      typeof timeSec !== 'number' || !Number.isFinite(timeSec) ||
      typeof yawDeg !== 'number' || !Number.isFinite(yawDeg) ||
      typeof pitchDeg !== 'number' || !Number.isFinite(pitchDeg) ||
      typeof rollDeg !== 'number' || !Number.isFinite(rollDeg) ||
      typeof fovDeg !== 'number' || !Number.isFinite(fovDeg) ||
      (k.easing !== 'smoothstep' && k.easing !== 'linear' && k.easing !== 'hold')
    ) {
      continue;
    }
    kfs.push({
      time: timeSec,
      yaw: yawDeg,
      pitch: pitchDeg,
      roll: rollDeg,
      fovDeg,
      easing: k.easing as PresetKeyframeEasing,
      ...(typeof k.horizonLock === 'boolean' ? { horizonLock: k.horizonLock } : {}),
    });
  }
  kfs.sort((a, b) => a.time - b.time);
  return kfs;
}

/** Serialize the in-memory keyframes into the preset's on-disk shape. Ids are
 *  derived from the time-sorted order so repeated saves of the same move are
 *  byte-stable; easing defaults to the viewport's smoothstep curve. */
function toPresetKeyframes(kfs: CameraKeyframe[]): PresetKeyframe[] {
  return [...kfs]
    .sort((a, b) => a.time - b.time)
    .map((k, i): PresetKeyframe => ({
      id: `kf-${i}`,
      timeSec: k.time,
      yawDeg: k.yaw,
      pitchDeg: k.pitch,
      rollDeg: k.roll,
      fovDeg: k.fovDeg,
      easing: k.easing ?? 'smoothstep',
      ...(k.horizonLock !== undefined ? { horizonLock: k.horizonLock } : {}),
    }));
}

/** Parse a raw /clip-config payload into a full clip preset. Accepts both the
 *  legacy flat preset (calibration fields at the top level) and the current
 *  nested { calibration, keyframes, trimRange } form. Returns null for the
 *  {"configured":false} sentinel or when the payload carries no usable state. */
function parseClipConfig(raw: unknown): ClipPreset | null {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) return null;
  const data = raw as Record<string, unknown>;
  if (data.configured === false) return null;

  // Calibration fields may be nested under `calibration` (current format) or
  // flat at the top level (legacy presets written before keyframes existed).
  const nested = data.calibration;
  const source =
    typeof nested === 'object' && nested !== null && !Array.isArray(nested)
      ? (nested as Record<string, unknown>)
      : data;
  const calibration: CalibrationParams = { ...DEFAULT_CALIBRATION };
  let hasCalibration = false;
  for (const key of Object.keys(DEFAULT_CALIBRATION) as (keyof CalibrationParams)[]) {
    const value = source[key];
    if (typeof value === 'number' && Number.isFinite(value)) {
      calibration[key] = value;
      hasCalibration = true;
    }
  }

  const keyframes = parsePresetKeyframes(data.keyframes);
  const trimRange = parsePresetTrimRange(data.trimRange);
  if (!hasCalibration && keyframes.length === 0 && trimRange === null) return null;

  return {
    calibration: migrateSyncCalibration({ ...calibration,
      frontSyncSec: typeof source.frontSyncSec === 'number' ? source.frontSyncSec : undefined,
      backSyncSec: typeof source.backSyncSec === 'number' ? source.backSyncSec : undefined,
    }),
    keyframes,
    trimRange: trimRange ?? { start: 0, end: null },
  };
}

/** Mirror of the sidecar's preparedPaths() layout: the prepared pair lives at
 *  <two levels up from the front file>/.fusionstudio/prepared/<hash>_front.mp4
 *  (and …_back.mp4), where <hash> is the first 12 hex chars of
 *  SHA-256(front + "|" + back). Recovered client-side after an app restart
 *  because /scan reports hasPrepared without the paths. Returns null when the
 *  front path has no grandparent directory (the sidecar's user-home fallback
 *  case, which the webview cannot resolve). */
async function derivePreparedPaths(
  front: string,
  back: string,
): Promise<{ front: string; back: string } | null> {
  try {
    const digest = await crypto.subtle.digest(
      'SHA-256',
      new TextEncoder().encode(`sync-v4|${front}|${back}`),
    );
    const hex = Array.from(new Uint8Array(digest).slice(0, 6))
      .map((b) => (b & 0xff).toString(16).padStart(2, '0'))
      .join('');
    const parent = front.replace(/[/\\][^/\\]*$/, '');
    const root = parent.replace(/[/\\][^/\\]*$/, '');
    if (!root) return null;
    const dir = `${root}/.fusionstudio/prepared`;
    return { front: `${dir}/${hex}_front.mp4`, back: `${dir}/${hex}_back.mp4` };
  } catch {
    return null;
  }
}

export default function App() {
  // --- Sidecar / API state ---
  const [apiBaseUrl, setApiBaseUrl] = useState<string | null>(null);
  const [sidecarStatus, setSidecarStatus] = useState<SidecarStatus>('starting');
  const [sidecarError, setSidecarError] = useState<string | null>(null);

  // --- Library state ---
  const [folderPath, setFolderPath] = useState<string | null>(null);
  const [loadingTestPattern, setLoadingTestPattern] = useState(false);
  const [detectedDevices, setDetectedDevices] = useState<DetectedDevices | null>(null);
  const [showImportModal, setShowImportModal] = useState(false);
  const [importingDevice, setImportingDevice] = useState(false);
  const [deviceError, setDeviceError] = useState<string | null>(null);

  const refreshDevices = useCallback(async (signal?: AbortSignal) => {
    if (!apiBaseUrl) return;
    try {
      const response = await sidecarFetch(`${apiBaseUrl}/devices`, { signal });
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      const devices: DetectedDevices = await response.json();
      if (signal?.aborted) return;
      setDetectedDevices(devices);
      setDeviceError(null);
    } catch (error) {
      if (signal?.aborted) return;
      setDeviceError(`Device scan failed: ${error instanceof Error ? error.message : String(error)}`);
    }
  }, [apiBaseUrl]);

  useEffect(() => {
    setDetectedDevices(null);
    const controller = new AbortController();
    let pending = false;
    const poll = async () => {
      if (pending) return;
      pending = true;
      try { await refreshDevices(controller.signal); }
      finally { pending = false; }
    };
    void poll();
    const timer = window.setInterval(() => { void poll(); }, 8000);
    return () => {
      controller.abort();
      window.clearInterval(timer);
    };
  }, [refreshDevices]);
  const [clips, setClips] = useState<Clip[]>([]);
  const [selectedClip, setSelectedClip] = useState<Clip | null>(null);
  const selectedClipIdRef = useRef<string | null>(null);
  selectedClipIdRef.current = selectedClip?.id ?? null;
  const selectedClipScopeRef = useRef('');
  selectedClipScopeRef.current = selectedClip ? JSON.stringify([selectedClip.front, selectedClip.back]) : '';
  const [telemetry, setTelemetry] = useState<TelemetryData | null>(null);
  // Lightweight preview proxies (1024×1024 yuv420p transcodes) generated by the
  // sidecar's /proxy endpoint. The viewport plays these instead of the full-res
  // source files; exports still use selectedClip.front/back directly.
  const [proxyPaths, setProxyPaths] = useState<{ front: string; back: string; frontStartSec: number; backStartSec: number } | null>(null);
  // Non-null when the last /proxy attempt for the selected clip failed: the
  // viewport overlay shows the message + a Retry button instead of an endless
  // spinner. `proxyAttempt` is bumped by Retry to re-run the /proxy effect.
  const [proxyError, setProxyError] = useState<string | null>(null);
  const [proxyAttempt, setProxyAttempt] = useState(0);
  // --- Hardware proxy cache readout: total disk usage of the sidecar's
  // cached 1024×1024 preview proxies (${TMPDIR}/fusion_proxies) ---
  const [proxyCache, setProxyCache] = useState<{ bytes: number; files: number } | null>(null);
  const [clearingProxyCache, setClearingProxyCache] = useState(false);
  // --- Prepared cache readout: total disk usage of the sidecar's prepared
  // (enhanced) clip pairs under <folder>/.fusionstudio/prepared ---
  const [preparedCache, setPreparedCache] = useState<{ bytes: number; files: number } | null>(
    null,
  );
  const [clearingPreparedCache, setClearingPreparedCache] = useState(false);

  // --- OverCapture keyframe timeline (per selected clip; reset when switching clips) ---
  const [keyframes, setKeyframes] = useState<CameraKeyframe[]>([]);

  // --- In/Out trim range (per selected clip; reset when switching clips) ---
  const [trimRange, setTrimRange] = useState<TrimRange>({ start: 0, end: null });

  // --- Toolbar controls ---
  const [stabilize, setStabilize] = useState(true);
  const [viewMode, setViewMode] = useState<ViewMode>('equirect');
  const [seamGuides, setSeamGuides] = useState(false);
  const [adaptiveSeams, setAdaptiveSeams] = useState(false);
  useEffect(() => { setAdaptiveSeams(false); }, [selectedClip?.id]);

  // --- Export resolution (per view mode; each mode keeps its own selection) ---
  const [resolutions, setResolutions] = useState<Record<ViewMode, { width: number; height: number }>>({
    equirect: { width: 3840, height: 1920 },
    overcapture: { width: 1920, height: 1080 },
  });

  // --- Stitch calibration (lens/feather/extrinsic/projection params) ---
  const [calibrationOpen, setCalibrationOpen] = useState(false);
  const [calibration, setCalibration] = useState<CalibrationParams>(
    loadCalibration,
  );

  // --- AI seam calibration (vision model config + auto-align run state) ---
  const [lensProfile, setLensProfile] = useState<LensProfile | null>(null);
  const [aiConfig, setAiConfig] = useState<AiConfig | null>(null);
  const [autoAligning, setAutoAligning] = useState(false);
  const [aiChatHistory, setAiChatHistory] = useState<AiChatMessage[]>([]);
  const [aiPromptInput, setAiPromptInput] = useState('');

  // Persist calibration so tuned values survive app restarts.
  useEffect(() => {
    try {
      localStorage.setItem(CALIBRATION_STORAGE_KEY, JSON.stringify(calibration));
    } catch {
      // Ignore storage errors (e.g. private browsing or quota exceeded)
    }
  }, [calibration]);

  // Surface uncaught UI or async promise errors in the status bar so issues
  // never fail silently.
  useEffect(() => {
    const onErr = (e: ErrorEvent) => setStatusMessage(`UI Error: ${e.message}`);
    const onRej = (e: PromiseRejectionEvent) =>
        setStatusMessage(`Async Error: ${e.reason instanceof Error ? e.reason.message : String(e.reason)}`);
    window.addEventListener('error', onErr);
    window.addEventListener('unhandledrejection', onRej);
    return () => {
      window.removeEventListener('error', onErr);
      window.removeEventListener('unhandledrejection', onRej);
    };
  }, []);


  const updateCalibration = (key: keyof CalibrationParams, value: number) => {
    calibrationDirtyRef.current = true;
    dirtyClipIdRef.current = selectedClip?.id ?? null;
    setCalibration((prev) => ({ ...prev, [key]: value }));
  };

  // Resetting to factory defaults also clears the AI refinement conversation,
  // since its proposals were derived from the params being discarded.
  const resetCalibration = () => {
    calibrationDirtyRef.current = false;
    dirtyClipIdRef.current = null;
    setCalibration(DEFAULT_CALIBRATION);
    setAiChatHistory([]);
    setAiPromptInput('');
    // The before/after snapshot was derived from the params being discarded.
    lastAiSnapshotRef.current = null;
    lastStitchedImageRef.current = null;
    lastMetricsRef.current = null;
    // Drop the selected clip's saved preset so the next auto-align starts clean.
    if (selectedClip && apiBaseUrl) {
      const clip = selectedClip;
      setClips((prev) =>
        prev.map((c) => (c.id === clip.id ? { ...c, hasConfig: false } : c)),
      );
      const params = new URLSearchParams({
        front: clip.front,
        back: clip.back,
      });
      sidecarFetch(`${apiBaseUrl}/clip-config?${params.toString()}`, {
        method: 'DELETE',
      }).catch(() => {
        // Non-fatal: a stale preset on disk will be overwritten by the next save.
      });
    }
  };

  // Copy the current calibration as pretty-printed JSON to the clipboard so a
  // tuned preset can be shared or re-applied to another clip.
  const copyCalibrationJson = async () => {
    try {
      await navigator.clipboard.writeText(JSON.stringify(calibration, null, 2));
      setStatusMessage('Copied calibration JSON to clipboard.');
    } catch {
      setStatusMessage('Could not copy calibration JSON to clipboard.');
    }
  };

  // Paste a calibration preset: read the clipboard first (falling back to a
  // prompt), then merge any valid CalibrationParams fields onto the current
  // calibration so the debounced auto-save persists the result.
  const pasteCalibrationJson = async () => {
    let raw = '';
    try {
      raw = await navigator.clipboard.readText();
    } catch {
      // Clipboard read was denied or unsupported; fall through to the prompt.
    }
    if (!raw.trim()) {
      raw =
        window.prompt(
          'Paste calibration JSON (full preset or raw calibration object):',
        ) ?? '';
    }
    if (!raw.trim()) return;
    const overrides = parseCalibrationJson(raw);
    if (!overrides) {
      setStatusMessage('Invalid calibration JSON.');
      return;
    }
    calibrationDirtyRef.current = true;
    dirtyClipIdRef.current = selectedClip?.id ?? null;
    setCalibration((prev) => ({ ...prev, ...overrides }));
    setStatusMessage('Applied calibration JSON.');
  };

  // Keyframe edits (add/overwrite/clear) and trim-range changes are user
  // interactions too: mark the preset dirty so the debounced auto-save
  // persists them alongside the calibration. Programmatic resets use the raw
  // setters and stay clean.
  const handleKeyframesChange = (next: CameraKeyframe[]) => {
    calibrationDirtyRef.current = true;
    dirtyClipIdRef.current = selectedClip?.id ?? null;
    setKeyframes(next);
  };

  const handleTrimRangeChange = (next: TrimRange) => {
    calibrationDirtyRef.current = true;
    dirtyClipIdRef.current = selectedClip?.id ?? null;
    setTrimRange(next);
  };

  // Refresh the active AI model badge whenever the sidecar becomes reachable.
  useEffect(() => {
    if (!apiBaseUrl) return;
    let cancelled = false;
    (async () => {
      try {
        const res = await sidecarFetch(`${apiBaseUrl}/ai-config`);
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const data: AiConfig = await res.json();
        if (!cancelled) setAiConfig(data);
      } catch {
        if (!cancelled) setAiConfig(null);
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [apiBaseUrl]);

  // --- Async / UI state ---
  const [scanning, setScanning] = useState(false);
  const [exporting, setExporting] = useState(false);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);

  // --- Batch (folder-wide) export state ---
  const [batchProgress, setBatchProgress] = useState<{
    current: number;
    total: number;
    clipId: string;
  } | null>(null);
  // Pre-flight confirmation for "Export All" when some clips lack a saved
  // calibration preset; null while no prompt is showing.
  const [batchConfirm, setBatchConfirm] = useState<{
    total: number;
    configured: number;
  } | null>(null);

  // --- Preprocess (Topaz-style enhancement) state ---
  // The Enhance Footage modal, the per-lens enhancement options, and the
  // sequential /preprocess queue that encodes the prepared clip pairs.
  const [showPreprocessModal, setShowPreprocessModal] = useState(false);
  // When true, clips with a prepared pair render and export from the enhanced
  // files instead of the raw GPFR/GPBK masters.
  const [usePreparedSources, setUsePreparedSources] = useState(true);
  const [preprocessOptions, setPreprocessOptions] = useState<PreprocessOptions>({
    denoise: true,
    sharpen: true,
    autoBalance: true,
    resolution: 2704,
  });
  // Clip ids queued for the next preprocess run (a fresh Set per change).
  const [preprocessSelectedIds, setPreprocessSelectedIds] = useState<Set<string>>(
    new Set(),
  );
  // Live progress of the running queue; null while idle.
  const [preprocessProgress, setPreprocessProgress] = useState<{
    current: number;
    total: number;
    clipId: string;
  } | null>(null);
  // The most recent clip that failed in the queue (cleared when a new run
  // starts), surfaced in the modal footer and the status bar.
  const [preprocessFailure, setPreprocessFailure] = useState<{
    clipId: string;
    error: string;
  } | null>(null);

  const childRef = useRef<Child | null>(null);
  const viewportRef = useRef<FusionViewportHandle | null>(null);
  // Set by the batch pill's Cancel button; the loop checks it before starting each clip.
  const batchCancelRef = useRef(false);
  // Set by the preprocess modal's Cancel button; the queue checks it before
  // starting each clip.
  const preprocessCancelRef = useRef(false);
  // True whenever the active calibration was last changed by the user (slider
  // drag or auto-align) rather than by a programmatic load/reset. The
  // debounced auto-save effect skips while false so initial clip loads never
  // trigger a redundant re-save.
  const calibrationDirtyRef = useRef(false);
  // The clip the dirty flag refers to; guards against saving one clip's params
  // under another clip's preset when the selection changes mid-drag.
  const dirtyClipIdRef = useRef<string | null>(null);
  // Snapshot of the previous successful auto-align run: the calibration that was
  // active when the seam crops were captured, plus the crops themselves. Sent as
  // previousCalibration/previousImages so a second click compares Before/After.
  const lastAiSnapshotRef = useRef<{ calibration: CalibrationParams; images: [string, string] } | null>(null);
  // The stitched frame + seam metrics from the most recent auto-align run:
  // diagnostic bundles send them (previousDataUrl/metricsJson) alongside a
  // fresh capture so the sidecar can compare what the AI last saw. Cleared on
  // clip change and calibration reset.
  const lastStitchedImageRef = useRef<string | null>(null);
  const lastMetricsRef = useRef<unknown>(null);

  // The before/after snapshot belongs to the selected clip; drop it whenever the
  // clip changes so a second auto-align never compares two different clips.
  useEffect(() => {
    lastAiSnapshotRef.current = null;
    lastStitchedImageRef.current = null;
    lastMetricsRef.current = null;
  }, [selectedClip]);

  // Clip switching, single exports, and folder scanning are mutually exclusive
  // with the batch loop: lock every library control while a job is running.
  const busy = exporting || batchProgress !== null;

  // Spawn the Java sidecar and capture its READY:<port> stdout handshake.
  useEffect(() => {
    const envPort = import.meta.env.VITE_SIDECAR_PORT;
    if (envPort) {
      const token = import.meta.env.VITE_SIDECAR_TOKEN;
      if (!token) {
        setSidecarStatus('error');
        setSidecarError('VITE_SIDECAR_TOKEN is required for an external sidecar');
        return;
      }
      configureSidecar(`http://127.0.0.1:${envPort}`, token);
      setApiBaseUrl(`http://127.0.0.1:${envPort}`);
      setSidecarStatus('ready');
      return;
    }

    let cancelled = false;
    let uiToken = '';
    const command = Command.sidecar('binaries/fusion-sidecar');

    command.stdout.on('data', (line: string) => {
      const auth = line.match(/UI_AUTH:([A-Za-z0-9_-]+)/);
      if (auth) uiToken = auth[1];
      const match = line.match(/READY:(\d+)/);
      if (match && uiToken && !cancelled) {
        configureSidecar(`http://127.0.0.1:${match[1]}`, uiToken);
        setApiBaseUrl(`http://127.0.0.1:${match[1]}`);
        setSidecarStatus('ready');
      }
    });

    command.on('error', (err: string) => {
      if (!cancelled) {
        setSidecarStatus('error');
        setSidecarError(err);
      }
    });

    command
      .spawn()
      .then((child) => {
        if (cancelled) {
          child.kill();
        } else {
          childRef.current = child;
        }
      })
      .catch((err: unknown) => {
        if (!cancelled) {
          setSidecarStatus('error');
          setSidecarError(err instanceof Error ? err.message : String(err));
        }
      });

    return () => {
      cancelled = true;
      childRef.current?.kill();
      childRef.current = null;
    };
  }, []);

  // --- Proxy cache readout helper: fetch the sidecar's cached-proxy disk
  // usage and update the header pill. Called when the sidecar becomes
  // reachable and after every /proxy transcode below. ---
  const refreshProxyCache = useCallback(() => {
    if (!apiBaseUrl) return;
    sidecarFetch(`${apiBaseUrl}/proxy-cache`)
      .then((res) => (res.ok ? res.json() : null))
      .then((data: { bytes?: number; files?: number } | null) => {
        if (data && typeof data.bytes === 'number' && typeof data.files === 'number') {
          setProxyCache({ bytes: data.bytes, files: data.files });
        }
      })
      .catch(() => {
        // Non-fatal: keep the last successful readout (or the empty default).
      });
  }, [apiBaseUrl]);

  // Resolve the effective front/back rendering sources for a clip: the
  // prepared (denoised/sharpened) pair when "use prepared sources" is enabled
  // and both prepared paths are known, otherwise the raw GPFR/GPBK masters.
  // Used only for the rendering endpoints (/proxy, /export, /export-overcapture,
  // batch export) — telemetry and clip-config must keep using the raw paths,
  // since the sidecar derives the preset key from them and the prepared files
  // no longer carry the GPMF metadata track.
  const resolveClipSources = useCallback(
    (clip: Clip) =>
      usePreparedSources && clip.hasPrepared && clip.preparedFront && clip.preparedBack
        ? { front: clip.preparedFront, back: clip.preparedBack }
        : { front: clip.front, back: clip.back },
    [usePreparedSources],
  );

  // True when the clip's prepared pair is the active render source. The
  // sidecar frame-aligns the pair at encode time, so the raw pair's tmcd
  // start-frame offset must not be applied again: the viewport gets
  // backOffsetSec zeroed and the export endpoints get skipTimecodeSync=true,
  // or the clip would be time-shifted twice.
  const isPreparedActive = useCallback(
    (clip: Clip) =>
      usePreparedSources &&
      clip.hasPrepared === true &&
      !!clip.preparedFront &&
      !!clip.preparedBack,
    [usePreparedSources],
  );

  // Source proxies and prepared files retain their original clocks. The manual
  // per-clip sync setting drives the viewport; tmcd is diagnostic only.
  const effectiveTelemetry = useMemo<TelemetryData | null>(() => {
    if (!telemetry) return { samples: [], backOffsetSec: 0 };
    return { samples: telemetry.samples, backOffsetSec: 0 };
  }, [telemetry]);

  useEffect(() => {
    setLensProfile(null);
    if (!selectedClip || !apiBaseUrl) return;
    let cancelled = false;
    const query = new URLSearchParams({ front: selectedClip.front, back: selectedClip.back });
    void sidecarFetch(`${apiBaseUrl}/lens-calibration?${query}`).then(async (res) => {
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      return await res.json() as LensProfile;
    }).then((profile) => { if (!cancelled) setLensProfile(profile); })
      .catch((error) => { if (!cancelled) setLensProfile({ available: false, status: String(error) }); });
    return () => { cancelled = true; };
  }, [selectedClip?.front, selectedClip?.back, apiBaseUrl]);

  // --- Preview proxy: ask the sidecar for a lightweight 1024×1024 transcode of
  // the selected clip's effective sources so the viewport scrubs/precues fast.
  // With "use prepared sources" enabled the enhanced pair is transcoded instead,
  // so the preview shows the denoised/sharpened image. ---
  useEffect(() => {
    if (!selectedClip || !apiBaseUrl) return;
    let cancelled = false;
    setProxyPaths(null);
    setProxyError(null);
    setStatusMessage('Generating fast preview proxy…');
    const sources = resolveClipSources(selectedClip);
    (async () => {
      try {
        const params = new URLSearchParams({
          front: sources.front,
          back: sources.back,
          sourceFront: selectedClip.front,
          sourceBack: selectedClip.back,
          skipTimecodeSync: String(isPreparedActive(selectedClip)),
        });
        const res = await sidecarFetch(`${apiBaseUrl}/proxy?${params.toString()}`);
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const data = await res.json();
        if (!cancelled) {
          setProxyPaths({ front: data.front, back: data.back, frontStartSec: data.frontStartSec ?? 0, backStartSec: data.backStartSec ?? 0 });
          setProxyError(null);
          setStatusMessage(null);
          refreshProxyCache();
        }
      } catch (e) {
        if (!cancelled) {
          setProxyPaths(null);
          setProxyError(e instanceof Error ? e.message : String(e));
          setStatusMessage(
            `Preview proxy failed: ${e instanceof Error ? e.message : String(e)}`,
          );
        }
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [selectedClip, apiBaseUrl, refreshProxyCache, resolveClipSources, isPreparedActive, proxyAttempt]);

  // Refresh the readout whenever the sidecar becomes reachable.
  useEffect(() => {
    refreshProxyCache();
  }, [refreshProxyCache]);

  // --- Delete every cached preview proxy from disk via the sidecar ---
  const clearProxyCache = async () => {
    if (!apiBaseUrl || clearingProxyCache) return;
    setClearingProxyCache(true);
    try {
      const res = await sidecarFetch(`${apiBaseUrl}/proxy-cache`, { method: 'DELETE' });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      setProxyCache({ bytes: 0, files: 0 });
      setStatusMessage('Proxy cache cleared.');
    } catch (e) {
      setStatusMessage(
        `Proxy cache clear failed: ${e instanceof Error ? e.message : String(e)}`,
      );
    } finally {
      setClearingProxyCache(false);
    }
  };

  // --- Prepared cache readout: fetch the sidecar's prepared-pair disk usage
  // for the current footage folder. Refreshed when the Enhance Footage modal
  // opens and after each preprocess queue run. ---
  const refreshPreparedCache = useCallback(() => {
    if (!apiBaseUrl || !folderPath) return;
    sidecarFetch(`${apiBaseUrl}/preprocess-cache?dir=${encodeURIComponent(folderPath)}`)
      .then((res) => (res.ok ? res.json() : null))
      .then((data: { bytes?: number; files?: number } | null) => {
        if (data && typeof data.bytes === 'number' && typeof data.files === 'number') {
          setPreparedCache({ bytes: data.bytes, files: data.files });
        }
      })
      .catch(() => {
        // Sidecar hiccup: leave the last known readout in place.
      });
  }, [apiBaseUrl, folderPath]);

  useEffect(() => {
    if (showPreprocessModal) refreshPreparedCache();
  }, [showPreprocessModal, refreshPreparedCache]);

  // --- Delete every prepared (enhanced) pair from disk via the sidecar, then
  // drop the prepared paths from every clip so previews/exports fall back to
  // the raw GPFR/GPBK masters. ---
  const clearPreparedCache = async () => {
    if (!apiBaseUrl || !folderPath || clearingPreparedCache) return;
    setClearingPreparedCache(true);
    try {
      const res = await sidecarFetch(
        `${apiBaseUrl}/preprocess-cache?dir=${encodeURIComponent(folderPath)}`,
        { method: 'DELETE' },
      );
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      setPreparedCache({ bytes: 0, files: 0 });
      setClips((prev) =>
        prev.map((c) => ({
          ...c,
          hasPrepared: false,
          preparedFront: undefined,
          preparedBack: undefined,
        })),
      );
      setSelectedClip((prev) =>
        prev
          ? {
              ...prev,
              hasPrepared: false,
              preparedFront: undefined,
              preparedBack: undefined,
            }
          : prev,
      );
      setStatusMessage('Prepared footage cache cleared.');
    } catch (e) {
      setStatusMessage(
        `Prepared cache clear failed: ${e instanceof Error ? e.message : String(e)}`,
      );
    } finally {
      setClearingPreparedCache(false);
    }
  };

  // --- Per-clip preset auto-load: fetch the selected clip's saved preset when
  // it is selected and restore its calibration, OverCapture keyframes, and
  // trim range (each falling back to its default when absent). Anything else
  // ({"configured":false}, corrupt data) resets all three to defaults. Either
  // way the dirty flag is cleared so the load itself never schedules a
  // redundant re-save. ---
  useEffect(() => {
    if (!selectedClip || !apiBaseUrl) return;
    let cancelled = false;
    (async () => {
      try {
        const params = new URLSearchParams({
          front: selectedClip.front,
          back: selectedClip.back,
        });
        const res = await sidecarFetch(`${apiBaseUrl}/clip-config?${params.toString()}`);
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const data = (await res.json()) as Record<string, unknown>;
        if (cancelled) return;
        const saved = parseClipConfig(data);
        calibrationDirtyRef.current = false;
        dirtyClipIdRef.current = null;
        setCalibration(saved?.calibration ?? DEFAULT_CALIBRATION);
        // Restore the OverCapture move and trim range with the calibration;
        // presets that predate them fall back to the full-clip defaults.
        setKeyframes(saved?.keyframes ?? []);
        setTrimRange(saved?.trimRange ?? { start: 0, end: null });
        if (saved) {
          setClips((prev) =>
            prev.map((c) =>
              c.id === selectedClip.id ? { ...c, hasConfig: true } : c,
            ),
          );
        }
      } catch {
        // Sidecar hiccup: keep the currently active calibration and leave the
        // clip unmarked (there is nothing new to save yet).
        if (!cancelled) {
          calibrationDirtyRef.current = false;
          dirtyClipIdRef.current = null;
        }
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [selectedClip, apiBaseUrl]);

  // --- Per-clip preset auto-save: 400ms after the last user-driven change
  // (calibration, keyframes, or trim range), POST the full preset to the
  // selected clip's preset file. The cleanup cancels the pending timer on
  // every re-run, which is what produces the debounce; the dirty-flag/clip
  // checks skip programmatic loads. ---
  useEffect(() => {
    const dirtyClipId = dirtyClipIdRef.current;
    if (!calibrationDirtyRef.current || dirtyClipId === null) return;
    if (!selectedClip || !apiBaseUrl || selectedClip.id !== dirtyClipId) return;
    const clip = selectedClip;
    const base = apiBaseUrl;
    const timer = window.setTimeout(async () => {
      try {
        const params = new URLSearchParams({
          front: clip.front,
          back: clip.back,
        });
        const res = await sidecarFetch(`${base}/clip-config?${params.toString()}`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            calibration,
            keyframes: toPresetKeyframes(keyframes),
            trimRange,
          }),
        });
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        setClips((prev) =>
          prev.map((c) => (c.id === clip.id ? { ...c, hasConfig: true } : c)),
        );
      } catch {
        setStatusMessage('Clip preset save failed.');
      }
    }, 400);
    return () => {
      window.clearTimeout(timer);
    };
  }, [calibration, keyframes, trimRange, selectedClip, apiBaseUrl]);

  // --- Sidebar: pick a footage folder and scan it for paired clips ---
  const selectFolder = async () => {
    if (!apiBaseUrl) {
      setStatusMessage('Sidecar is not running yet.');
      return;
    }
    const dir = await open({ directory: true, multiple: false });
    if (!dir) return; // user cancelled
    await loadFolder(dir);
  };

  const loadFolder = async (dir: string) => {
    if (!apiBaseUrl) return;
    await sidecarFetch(`${apiBaseUrl}/mcp-control`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action: 'disable' }),
    });
    setFolderPath(dir);
    setScanning(true);
    try {
      const res = await sidecarFetch(`${apiBaseUrl}/scan?dir=${encodeURIComponent(dir)}`);
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data: Clip[] = await res.json();
      // /scan already reports the prepared pair's paths; only fall back to
      // mirroring the sidecar's on-disk layout when a field is missing (older
      // sidecar builds) so clips enhanced in a previous session keep using
      // their prepared sources automatically.
      const enriched = await Promise.all(
        data.map(async (c) => {
          if (!c.hasPrepared || (c.preparedFront && c.preparedBack)) return c;
          const derived = await derivePreparedPaths(c.front, c.back);
          return derived
            ? { ...c, preparedFront: derived.front, preparedBack: derived.back }
            : c;
        }),
      );
      setClips(enriched);
      setSelectedClip(null);
      setPreprocessSelectedIds(new Set());
      setTelemetry(null);
      setKeyframes([]);
      setTrimRange({ start: 0, end: null });
      setStatusMessage(
        data.length === 0
          ? 'No GPFR/GPBK pairs found in this folder.'
          : `Found ${data.length} clip${data.length === 1 ? '' : 's'}.`,
      );
    } catch (e) {
      setClips([]);
      setStatusMessage(`Scan failed: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setScanning(false);
    }
  };

  const loadTestPattern = async () => {
    if (!apiBaseUrl || loadingTestPattern) return;
    setLoadingTestPattern(true);
    setStatusMessage('Generating test pattern…');
    try {
      const res = await sidecarFetch(`${apiBaseUrl}/test-pattern`);
      const data: { dir?: unknown; error?: string } = await res.json();
      if (!res.ok) throw new Error(data.error ?? `HTTP ${res.status}`);
      if (typeof data.dir !== 'string' || !data.dir) throw new Error('Missing test pattern directory');
      await loadFolder(data.dir);
    } catch (e) {
      setStatusMessage(`Test pattern failed: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setLoadingTestPattern(false);
    }
  };

  const importDevice = async (frontDir: string, backDir: string, destDir: string, useMtp = false) => {
    if (!apiBaseUrl || importingDevice) return;
    setImportingDevice(true);
    try {
      const response = await sidecarFetch(`${apiBaseUrl}/import-device`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(useMtp ? { useMtp: true, destDir } : { frontDir, backDir, destDir }),
      });
      const data: { dir: string; copiedFiles: number; bytes: number; error?: string } = await response.json();
      if (!response.ok) throw new Error(data.error ?? `HTTP ${response.status}`);
      await loadFolder(data.dir);
      setStatusMessage(`Imported ${data.copiedFiles} files (${(data.bytes / 1e9).toFixed(2)} GB)`);
      setShowImportModal(false);
    } finally {
      setImportingDevice(false);
    }
  };

  // --- Select a clip and load its gyro telemetry ---
  const selectClip = async (clip: Clip) => {
    // Keyframes and the trim range belong to the selected clip; drop them when
    // switching to a different clip, but keep them if the user re-clicks the same one.
    if (selectedClip?.id !== clip.id) {
      setKeyframes([]);
      setTrimRange({ start: 0, end: null });
    }
    setSelectedClip(clip);
    if (!apiBaseUrl) return;
    try {
      // Pass both lens paths so the sidecar can compute the automatic tmcd
      // start-frame offset (backOffsetSec) between GPFR and GPBK.
      const res = await sidecarFetch(
        `${apiBaseUrl}/telemetry?front=${encodeURIComponent(clip.front)}&back=${encodeURIComponent(clip.back)}&beta=0.05`,
      );
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data: TelemetryResponse = await res.json();
      setTelemetry({ samples: data.samples ?? [], backOffsetSec: data.backOffsetSec });
      setStatusMessage(null);
    } catch (e) {
      setTelemetry(null);
      setStatusMessage(
        `Telemetry load failed: ${e instanceof Error ? e.message : String(e)}`,
      );
    }
  };

  const calibrationQueryParams = (params: CalibrationParams) => ({
    lensMode: String(params.lensMode),
    frontSyncSec: String(params.frontSyncSec),
    backSyncSec: String(params.backSyncSec),
    lensFovDeg: String(params.lensFovDeg),
    featherDeg: String(params.featherDeg),
    backYawDeg: String(params.backYawDeg),
    backPitchDeg: String(params.backPitchDeg),
    backRollDeg: String(params.backRollDeg),
    backGain: String(params.backGain),
    backRedGain: String(params.backRedGain),
    backGreenGain: String(params.backGreenGain),
    backBlueGain: String(params.backBlueGain),
    edgeLift: String(params.edgeLift),
    frontGain: String(params.frontGain),
    frontRedGain: String(params.frontRedGain),
    frontGreenGain: String(params.frontGreenGain),
    frontBlueGain: String(params.frontBlueGain),
    frontSat: String(params.frontSat),
    backSat: String(params.backSat),
    frontCenterX: String(params.frontCenterX),
    frontCenterY: String(params.frontCenterY),
    backCenterX: String(params.backCenterX),
    backCenterY: String(params.backCenterY),
    frontRadius: String(params.frontRadius),
    backRadius: String(params.backRadius),
  });
  // --- Export the stitched 360° MP4 via the sidecar's ffmpeg endpoint ---
  const export360 = async () => {
    if (!selectedClip || !apiBaseUrl || preprocessProgress !== null) return;
    const out = await save({
      filters: [{ name: 'MP4 Video', extensions: ['mp4'] }],
      defaultPath: `${selectedClip.id}_360.mp4`,
    });
    if (!out) return; // user cancelled
    setExporting(true);
    setStatusMessage('Exporting 360° MP4…');
    try {
      const sources = resolveClipSources(selectedClip);
      const params = new URLSearchParams({
        front: sources.front,
        back: sources.back,
        sourceFront: selectedClip.front,
        sourceBack: selectedClip.back,
        out,
        width: String(resolutions.equirect.width),
        height: String(resolutions.equirect.height),
        stabilize: String(stabilize),
        ...calibrationQueryParams(calibration),
      });
      // Forward the in/out trim range only when it actually narrows the clip.
      if (trimRange.start > 0) {
        params.append('startSec', String(trimRange.start));
      }
      if (trimRange.end !== null && trimRange.end > trimRange.start) {
        params.append('endSec', String(trimRange.end));
      }
      // Prepared pairs are already frame-aligned at encode time; skip the tmcd
      // -itsoffset so the back lens is not time-shifted a second time.
      if (isPreparedActive(selectedClip)) {
        params.append('skipTimecodeSync', 'true');
      }
      const res = await sidecarFetch(`${apiBaseUrl}/export?${params.toString()}`);
      const data = (await res.json()) as {
        status?: string;
        output?: string;
        error?: string;
      };
      if (!res.ok || data.error) {
        throw new Error(data.error ?? `HTTP ${res.status}`);
      }
      setStatusMessage(`Export complete: ${data.output ?? out}`);
    } catch (e) {
      setStatusMessage(`Export failed: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setExporting(false);
    }
  };

  // --- Export the 16:9 OverCapture reframe via the sidecar's ffmpeg endpoint ---
  const exportOvercapture = async () => {
    if (!selectedClip || !apiBaseUrl || preprocessProgress !== null) return;
    const out = await save({
      filters: [{ name: 'MP4 Video', extensions: ['mp4'] }],
      defaultPath: `${selectedClip.id}_overcapture_16x9.mp4`,
    });
    if (!out) return; // user cancelled
    setExporting(true);
    setStatusMessage('Exporting 16:9 OverCapture MP4…');
    try {
      const viewport = viewportRef.current;
      // Manual framing without keyframes: bake the on-screen camera as a single
      // t=0 keyframe so the export matches the exact view the user is seeing
      // (sampleKeyframes holds a lone key's framing for the whole clip).
      let curveKeyframes = keyframes;
      if (curveKeyframes.length === 0) {
        const cam = viewport?.getCameraState();
        if (cam) curveKeyframes = [{ time: 0, ...cam }];
      }
      const curve = viewport?.buildOvercaptureCurve(30, curveKeyframes) ?? '';
      if (!curve) {
        throw new Error('No video duration available to build the export curve.');
      }
      const sources = resolveClipSources(selectedClip);
      const params = new URLSearchParams({
        front: sources.front,
        back: sources.back,
        sourceFront: selectedClip.front,
        sourceBack: selectedClip.back,
        out,
        width: String(resolutions.overcapture.width),
        height: String(resolutions.overcapture.height),
        ...calibrationQueryParams(calibration),
      });
      // Forward the in/out trim range only when it actually narrows the clip.
      if (trimRange.start > 0) {
        params.append('startSec', String(trimRange.start));
      }
      if (trimRange.end !== null && trimRange.end > trimRange.start) {
        params.append('endSec', String(trimRange.end));
      }
      // Prepared pairs are already frame-aligned; skip the tmcd -itsoffset.
      if (isPreparedActive(selectedClip)) {
        params.append('skipTimecodeSync', 'true');
      }
      const res = await sidecarFetch(`${apiBaseUrl}/export-overcapture?${params.toString()}`, {
        method: 'POST',
        headers: { 'Content-Type': 'text/csv' },
        body: curve,
      });
      const data = (await res.json()) as {
        status?: string;
        output?: string;
        error?: string;
      };
      if (!res.ok || data.error) {
        throw new Error(data.error ?? `HTTP ${res.status}`);
      }
      setStatusMessage(`Export complete: ${data.output ?? out}`);
    } catch (e) {
      setStatusMessage(`Export failed: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setExporting(false);
    }
  };

  // --- Batch export pre-flight: when some clips lack a saved calibration
  // preset, ask whether to export only the configured clips or export
  // everything with the active calibration as fallback. ---
  const exportAll360 = async () => {
    if (busy || preprocessProgress !== null || !apiBaseUrl) return;
    const unconfigured = clips.filter((c) => !c.hasConfig);
    if (unconfigured.length > 0) {
      setBatchConfirm({
        total: clips.length,
        configured: clips.length - unconfigured.length,
      });
      return;
    }
    await runBatchExport(clips);
  };

  // Run the 360° pipeline sequentially over the given clips into a single
  // output directory. Each clip uses its own saved CalibrationParams when a
  // preset exists, falling back to the active calibration otherwise. A failing
  // clip is skipped and counted so one bad file never aborts the whole batch.
  const runBatchExport = async (queue: Clip[]) => {
    if (busy || preprocessProgress !== null || !apiBaseUrl) return;
    const outDir = await open({
      directory: true,
      title: 'Select Output Folder for Batch 360° Export',
    });
    if (!outDir) return; // user cancelled the folder picker
    setBatchConfirm(null);
    let succeeded = 0;
    let failed = 0;
    let cancelled = false;
    try {
      for (let i = 0; i < queue.length; i += 1) {
        if (batchCancelRef.current) {
          cancelled = true;
          setStatusMessage('Batch export cancelled.');
          break;
        }
        const clip = queue[i];
        setBatchProgress({ current: i + 1, total: queue.length, clipId: clip.id });
        setStatusMessage(`Batch exporting ${i + 1}/${queue.length}: ${clip.id}…`);
        try {
          // Fetch this clip's saved preset; fall back to the active calibration
          // when the clip has none (or the fetch fails). The preset lookup must
          // use the raw GPFR/GPBK paths — the sidecar hashes those for the
          // preset key, which the prepared outputs would not match.
          let clipCalibration = calibration;
          try {
            const cfgParams = new URLSearchParams({
              front: clip.front,
              back: clip.back,
            });
            const cfgRes = await sidecarFetch(
              `${apiBaseUrl}/clip-config?${cfgParams.toString()}`,
            );
            if (cfgRes.ok) {
              // parseClipConfig accepts both the legacy flat calibration JSON
              // and the nested { calibration, keyframes, trimRange } preset.
              const cfgData = (await cfgRes.json()) as unknown;
              const saved = parseClipConfig(cfgData);
              if (saved) clipCalibration = saved.calibration;
            }
          } catch {
            // No preset / transient error: keep the active calibration fallback.
          }
          const sources = resolveClipSources(clip);
          const params = new URLSearchParams({
            front: sources.front,
            back: sources.back,
            sourceFront: clip.front,
            sourceBack: clip.back,
            out: `${outDir}/${clip.id}_360.mp4`,
            width: String(resolutions.equirect.width),
            height: String(resolutions.equirect.height),
            stabilize: String(stabilize),
            ...calibrationQueryParams(clipCalibration),
          });
          // Same double-sync guard as the single-clip exports.
          if (isPreparedActive(clip)) {
            params.append('skipTimecodeSync', 'true');
          }
          const res = await sidecarFetch(`${apiBaseUrl}/export?${params.toString()}`);
          const data = (await res.json()) as { error?: string };
          if (!res.ok || data.error) {
            throw new Error(data.error ?? `HTTP ${res.status}`);
          }
          succeeded += 1;
        } catch {
          // Record the failure and keep going so one bad file can't stall the batch.
          failed += 1;
        }
      }
    } finally {
      setBatchProgress(null);
      batchCancelRef.current = false;
      setStatusMessage(
        cancelled
          ? `Batch export cancelled: ${succeeded} succeeded, ${failed} failed.`
          : `Batch complete: ${succeeded} succeeded, ${failed} failed.`,
      );
    }
  };

  // --- Preprocess (Topaz-style enhancement) queue controls ---
  // Toggle one clip in the queue selection (a fresh Set per change — the
  // stored Set must never be mutated in place).
  const togglePreprocessClip = (id: string) => {
    setPreprocessSelectedIds((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  const selectAllPreprocessClips = () =>
    setPreprocessSelectedIds(new Set(clips.map((c) => c.id)));

  const selectUnpreparedPreprocessClips = () =>
    setPreprocessSelectedIds(
      new Set(clips.filter((c) => !c.hasPrepared).map((c) => c.id)),
    );

  // Run the enhancement queue: POST /preprocess sequentially for every
  // selected clip (the sidecar encodes both lenses concurrently per clip).
  // Each success stores the returned prepared paths on the clip — and on the
  // selection if the clip is the active one — so "use prepared sources"
  // picks them up immediately. Failing clips are skipped and counted; Cancel
  // stops the queue before the next clip starts.
  const runPreprocessQueue = async () => {
    if (!apiBaseUrl || preprocessProgress !== null) return;
    if (exporting || batchProgress !== null) return;
    const queue = clips.filter((c) => preprocessSelectedIds.has(c.id));
    if (queue.length === 0) return;
    let succeeded = 0;
    let failed = 0;
    let cancelled = false;
    let lastFailure: { clipId: string; error: string } | null = null;
    preprocessCancelRef.current = false;
    setPreprocessFailure(null);
    try {
      for (let i = 0; i < queue.length; i += 1) {
        if (preprocessCancelRef.current) {
          cancelled = true;
          break;
        }
        const clip = queue[i];
        setPreprocessProgress({
          current: i + 1,
          total: queue.length,
          clipId: clip.id,
        });
        setStatusMessage(`Enhancing ${i + 1}/${queue.length}: ${clip.id}…`);
        try {
          let syncCalibration = clip.id === selectedClip?.id ? calibration : DEFAULT_CALIBRATION;
          if (clip.id !== selectedClip?.id) {
            const query = new URLSearchParams({ front: clip.front, back: clip.back });
            const configRes = await sidecarFetch(`${apiBaseUrl}/clip-config?${query}`);
            if (!configRes.ok) throw new Error('Could not load clip sync setting');
            syncCalibration = parseClipConfig(await configRes.json())?.calibration ?? DEFAULT_CALIBRATION;
          }
          const res = await sidecarFetch(`${apiBaseUrl}/preprocess`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              front: clip.front,
              back: clip.back,
              ...preprocessOptions,
              frontSyncSec: syncCalibration.frontSyncSec,
              backSyncSec: syncCalibration.backSyncSec,
            }),
          });
          const data = (await res.json()) as {
            front?: string;
            back?: string;
            error?: string;
          };
          if (!res.ok || data.error || !data.front || !data.back) {
            throw new Error(data.error ?? `HTTP ${res.status}`);
          }
          const preparedPaths = {
            hasPrepared: true,
            preparedFront: data.front,
            preparedBack: data.back,
          };
          setClips((prev) =>
            prev.map((c) => (c.id === clip.id ? { ...c, ...preparedPaths } : c)),
          );
          // Refresh the active clip object too, so the /proxy effect re-runs
          // and the viewport switches to the enhanced pair without a re-select.
          setSelectedClip((prev) =>
            prev && prev.id === clip.id ? { ...prev, ...preparedPaths } : prev,
          );
          succeeded += 1;
        } catch (e) {
          failed += 1;
          // Remember which clip broke and why so the modal + status bar can
          // show the user something actionable instead of a bare count.
          lastFailure = {
            clipId: clip.id,
            error: e instanceof Error ? e.message : String(e),
          };
          setPreprocessFailure(lastFailure);
        }
      }
    } finally {
      setPreprocessProgress(null);
      preprocessCancelRef.current = false;
      // The queue may have created or failed to create prepared pairs: refresh
      // the disk-usage readout shown in the modal.
      refreshPreparedCache();
      const failureNote = lastFailure
        ? ` Last error — ${lastFailure.clipId}: ${lastFailure.error}.`
        : '';
      if (cancelled) {
        setStatusMessage(
          `Preprocess cancelled: ${succeeded} enhanced, ${failed} failed.${failureNote}`,
        );
      } else {
        setStatusMessage(
          failed === 0
            ? `Preprocess complete: ${succeeded} clip${succeeded === 1 ? '' : 's'} enhanced.`
            : `Preprocess complete: ${succeeded} enhanced, ${failed} failed.${failureNote}`,
        );
      }
    }
  };

  // --- AI seam auto-alignment: snapshot the seam crops + luma/shift metrics,
  // send them (plus any typed feedback and prior chat turns) to the sidecar's
  // /auto-align vision endpoint, and merge the proposed calibration numbers back
  // into the active params. ---
  const autoAlignSeam = async (userFeedback?: string, alignMarkers = false) => {
    if (autoAligning) return;
    if (!apiBaseUrl) {
      setStatusMessage('Sidecar is not running yet.');
      return;
    }
    setAutoAligning(true);
    setStatusMessage('Running AI seam calibration…');
    const feedback = (userFeedback ?? '').trim();
    const requestClipId = selectedClip?.id;
    try {
      const markerCapture = alignMarkers ? viewportRef.current?.captureMarkerAlignment() : null;
      if (alignMarkers && !markerCapture) throw new Error('Viewport is not ready to capture markers.');
      const analysis = await viewportRef.current?.analyzeSeamMetrics();
      if (!analysis) {
        throw new Error('Viewport is not ready to analyze seam metrics.');
      }
      // Remember what this run sent to the AI — the current stitched frame plus
      // the measured seam metrics — so the next diagnostic bundle can report
      // the last auto-align's inputs next to a fresh capture.
      const runFrames = viewportRef.current?.captureDiagnosticFrames();
      lastStitchedImageRef.current = runFrames?.stitchedDataUrl ?? null;
      lastMetricsRef.current = analysis.metrics;
      const res = await sidecarFetch(`${apiBaseUrl}/auto-align`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          calibration,
          // Previous run's state is sent only for button-click auto-align (no
          // explicit feedback) so the regression check can compare Before vs.
          // After; explicit user chat instructions apply directly without a
          // rollback being able to veto them.
          ...(feedback || alignMarkers
            ? {}
            : {
                previousCalibration: lastAiSnapshotRef.current?.calibration,
                previousImages: lastAiSnapshotRef.current?.images,
              }),
          metrics: analysis.metrics,
          images: markerCapture?.images ?? analysis.images,
          markerAlignment: alignMarkers,
          markerPairs: markerCapture?.markerPairs,
          userFeedback: alignMarkers
            ? 'Align corresponding user-picked marker pairs using geometry only. Keep all color values and featherDeg unchanged.'
            : feedback,
          history: aiChatHistory.map(({ role, text }) => ({ role, content: text })),
        }),
      });
      const data = (await res.json()) as AutoAlignResponse;
      if (!res.ok || data.error) {
        throw new Error(data.error ?? `HTTP ${res.status}`);
      }
      if (selectedClipIdRef.current !== requestClipId) {
        setStatusMessage('AI result discarded because the selected clip changed.');
        return;
      }
      // Remember this run's calibration + seam crops so the next auto-align
      // click sends them back as the Before side of the comparison.
      lastAiSnapshotRef.current = {
        calibration: { ...calibration },
        images: analysis.images,
      };
      // Merge: with no user feedback (button click) the deterministic color
      // match from the measured seam metrics is the baseline and only the
      // VLM's geometry adjustments apply; with explicit feedback the VLM's own
      // color and geometry values apply directly. The auto-save effect
      // persists this to the clip's preset (debounced).
      calibrationDirtyRef.current = true;
      dirtyClipIdRef.current = selectedClip?.id ?? null;
      setCalibration((prev) => {
        const next = { ...prev };
        // Deterministic meet-in-the-middle color baseline measured from the
        // seam metrics (exposure + saturation split across both lenses); used
        // only for the button-click run (no explicit user feedback).
        const measuredColor: Partial<Record<AutoAlignKey, number>> | undefined = feedback
          ? undefined
          : {
              frontGain: analysis.metrics.recommendedFrontGain,
              backGain: analysis.metrics.recommendedBackGain,
              backRedGain: analysis.metrics.recommendedBackRedGain,
              backGreenGain: analysis.metrics.recommendedBackGreenGain,
              backBlueGain: analysis.metrics.recommendedBackBlueGain,
              frontSat: analysis.metrics.recommendedFrontSat,
              backSat: analysis.metrics.recommendedBackSat,
            };
        for (const key of GEOMETRY_ALIGN_KEYS) {
          if (alignMarkers && key === 'featherDeg') continue;
          const value = data[key];
          if (typeof value === 'number' && Number.isFinite(value)) {
            next[key] = value;
          }
        }
        for (const key of COLOR_MATCH_KEYS) {
          if (alignMarkers) continue;
          const value = measuredColor ? measuredColor[key] : data[key];
          if (typeof value === 'number' && Number.isFinite(value)) {
            next[key] = value;
          }
        }
        return next;
      });
      // Record this turn in the chat log so the next request can carry it back
      // to the model as context.
      setAiChatHistory((prev) => [
        ...prev,
        { role: 'user', text: alignMarkers ? 'Match picked marker pairs' : feedback || 'Auto-align seam' },
        { role: 'assistant', text: data.notes || 'AI seam calibration applied.' },
      ]);
      setAiPromptInput('');
      setStatusMessage(data.notes || 'AI seam calibration applied.');
    } catch (e) {
      setStatusMessage(`Auto-align failed: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setAutoAligning(false);
    }
  };

  // --- Diagnostic bundle: capture full frames of both raw lenses plus the
  // current stitched render and POST them — with the active calibration and
  // the last auto-align's stitched frame/metrics — to the sidecar's
  // /save-diagnostics endpoint, which writes the bundle to
  // Desktop/fusion-diag-… for offline inspection. ---
  const captureDiagnosticBundle = useCallback(async () => {
    if (!apiBaseUrl) {
      setStatusMessage('Sidecar is not running yet.');
      return;
    }
    if (!selectedClip) {
      setStatusMessage('Select a clip before saving a diagnostic bundle.');
      return;
    }
    setStatusMessage('Saving diagnostic bundle…');
    try {
      const frames = viewportRef.current?.captureDiagnosticFrames();
      if (!frames) {
        throw new Error('Viewport is not ready to capture diagnostic frames.');
      }
      const res = await sidecarFetch(`${apiBaseUrl}/save-diagnostics`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          clipId: selectedClip.id,
          frontDataUrl: frames.frontDataUrl,
          backDataUrl: frames.backDataUrl,
          stitchedDataUrl: frames.stitchedDataUrl,
          previousDataUrl: lastStitchedImageRef.current,
          calibrationJson: JSON.stringify(calibration, null, 2),
          metricsJson: JSON.stringify(lastMetricsRef.current ?? {}, null, 2),
        }),
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      setStatusMessage('Saved diagnostic bundle to Desktop/fusion-diag-…');
    } catch (e) {
      setStatusMessage(`Diagnostic bundle failed: ${e instanceof Error ? e.message : String(e)}`);
    }
  }, [apiBaseUrl, selectedClip, calibration]);

  // Global Cmd+Shift+D / Ctrl+Shift+D shortcut for the diagnostic bundle.
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.shiftKey && e.key.toLowerCase() === 'd') {
        e.preventDefault();
        void captureDiagnosticBundle();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [captureDiagnosticBundle]);

  const statusDot =
    sidecarStatus === 'ready'
      ? 'bg-emerald-500'
      : sidecarStatus === 'error'
        ? 'bg-red-500'
        : 'bg-amber-500';

  const statusText =
    sidecarStatus === 'ready'
      ? 'Sidecar connected'
      : sidecarStatus === 'error'
        ? `Sidecar error${sidecarError ? `: ${sidecarError}` : ''}`
        : 'Starting sidecar…';

  // Count of clips that already have a prepared (enhanced) pair on disk;
  // shown on the toolbar's Preprocess button.
  const preparedCount = clips.filter((c) => c.hasPrepared).length;

  return (
    <div className="flex h-full w-full overflow-hidden bg-zinc-950 text-zinc-100">
      {/* ================= Sidebar ================= */}
      <aside className="flex w-80 shrink-0 flex-col border-r border-zinc-800 bg-zinc-950">
        {/* Header */}
        <div className="border-b border-zinc-800 px-4 py-3">
          <div className="flex items-center gap-2.5">
            <div className="flex h-9 w-9 items-center justify-center rounded-lg bg-blue-600 text-lg font-bold text-white">
              F
            </div>
            <div className="min-w-0">
              <h1 className="truncate text-sm font-semibold leading-tight">
                FusionStudio
              </h1>
              <p className="text-[10px] uppercase tracking-wider text-zinc-500">
                Open 360° Suite
              </p>
            </div>
          </div>
          <div className="mt-2.5 flex items-center gap-1.5 text-[11px] text-zinc-400">
            <span className={`h-2 w-2 shrink-0 rounded-full ${statusDot}`} />
            <span className="truncate">{statusText}</span>
          </div>
        </div>

        {apiBaseUrl && selectedClip && <McpControlPanel
          key={selectedClip.front + '|' + selectedClip.back}
          baseUrl={apiBaseUrl} clip={selectedClip.id} calibration={calibration}
          lensModel={mcpLensModelState(lensProfile, calibration)}
          preview={() => viewportRef.current?.getPreviewState() ?? null}
          controlPreview={async (patch) => {
            const viewport = viewportRef.current;
            const scope = JSON.stringify([selectedClip.front, selectedClip.back]);
            if (!viewport || !await viewport.controlPreview(patch) || viewportRef.current !== viewport || selectedClipScopeRef.current !== scope) return false;
            if (patch.adaptiveSeams !== undefined) setAdaptiveSeams(patch.adaptiveSeams);
            return true;
          }}
          busy={busy || scanning || loadingTestPattern || importingDevice || autoAligning || preprocessProgress !== null || !proxyPaths}
          capture={() => {
            const viewport = viewportRef.current;
            if (!viewport) throw new Error('Preview is unavailable');
            return viewport.captureMcpPreviews();
          }}
          apply={(patch) => {
            if (!patch || typeof patch !== 'object' || Array.isArray(patch)) return false;
            const entries = Object.entries(patch);
            const allowed = new Set(['lensMode', 'lensFovDeg', 'featherDeg', 'backYawDeg', 'backPitchDeg', 'backRollDeg', 'frontSyncSec', 'backSyncSec', 'frontGain', 'backGain']);
            if (!entries.length || entries.some(([key, value]) => {
              const bounds = CALIBRATION_LIMITS[key as keyof CalibrationParams];
              return !allowed.has(key) || !bounds || typeof value !== 'number' || !Number.isFinite(value) || value < bounds[0] || value > bounds[1];
            })) return false;
            if (!validMcpLensChange(patch, calibration, lensProfile)) return false;
            for (const [key, value] of entries) updateCalibration(key as keyof CalibrationParams, value);
            return true;
          }}
        />}

        {/* Folder picker */}
        <div className="border-b border-zinc-800 p-4">
          <div className="flex flex-wrap items-stretch gap-2">
          <button
            onClick={selectFolder}
            disabled={scanning || loadingTestPattern || busy || !apiBaseUrl}
            className="flex min-w-0 flex-1 items-center justify-center gap-2 rounded-lg bg-blue-600 px-2 py-2.5 text-xs font-medium text-white transition-colors hover:bg-blue-500 disabled:cursor-not-allowed disabled:bg-zinc-800 disabled:text-zinc-500"
          >
            {scanning ? (
              <>
                <Spinner /> Scanning…
              </>
            ) : (
              <>
                <FolderIcon /> Select Footage Folder
              </>
            )}
          </button>
          <button
            onClick={loadTestPattern}
            disabled={scanning || loadingTestPattern || busy || !apiBaseUrl}
            className="shrink-0 rounded-lg bg-zinc-800 px-2 py-2 text-[11px] font-medium text-zinc-200 hover:bg-zinc-700 disabled:cursor-not-allowed disabled:text-zinc-500"
          >
            {loadingTestPattern ? 'Generating…' : 'Test Pattern'}
          </button>
          <button
            onClick={() => setShowImportModal(true)}
            disabled={scanning || loadingTestPattern || busy || importingDevice || !apiBaseUrl}
            className="flex items-center justify-center gap-1.5 rounded-lg bg-zinc-800 px-2 py-2 text-[11px] font-medium text-zinc-200 hover:bg-zinc-700 disabled:opacity-50"
          >
            {!!detectedDevices && (detectedDevices.frontVolumes.length > 0 || detectedDevices.backVolumes.length > 0 || detectedDevices.usbCameraDetected) && (
              <span className="h-2 w-2 rounded-full bg-emerald-400" aria-label="GoPro detected" />
            )}
            Import from GoPro
          </button>
          </div>
          {folderPath && (
            <p
              className="mt-2 truncate text-[11px] text-zinc-500"
              title={folderPath}
            >
              {folderPath}
            </p>
          )}
        </div>

        {/* Clip library */}
        <div className="flex-1 overflow-y-auto">
          <div className="sticky top-0 bg-zinc-950 px-4 pb-1.5 pt-3 text-[11px] font-medium uppercase tracking-wider text-zinc-500">
            Clips ({clips.length})
          </div>
          {clips.length === 0 ? (
            <p className="px-4 py-8 text-center text-xs leading-relaxed text-zinc-600">
              {apiBaseUrl
                ? 'No clips found. Select a folder containing GPFR/GPBK pairs.'
                : 'Waiting for sidecar…'}
            </p>
          ) : (
            <ul className="space-y-1 px-2 pb-3">
              {clips.map((clip) => {
                const active = selectedClip?.id === clip.id;
                return (
                  <li key={clip.id}>
                    <button
                      onClick={() => selectClip(clip)}
                      disabled={busy}
                      className={`w-full rounded-lg px-3 py-2 text-left transition-colors disabled:cursor-not-allowed disabled:opacity-60 ${
                        active
                          ? 'bg-blue-600/20 ring-1 ring-blue-500'
                          : 'hover:bg-zinc-900'
                      }`}
                    >
                      <div className="flex items-center gap-2">
                        <FilmIcon />
                        <span className="truncate text-sm font-medium">
                          {clip.id}
                        </span>
                        <span className="ml-auto flex shrink-0 items-center gap-1">
                          {clip.hasConfig && (
                            <span
                              title="Saved calibration preset"
                              className="flex items-center gap-1 rounded-full bg-emerald-500/15 px-1.5 py-0.5 text-[9px] font-semibold text-emerald-400 ring-1 ring-emerald-500/40"
                            >
                              <CheckIcon className="h-2.5 w-2.5" />
                              Saved
                            </span>
                          )}
                          {clip.hasPrepared && (
                            <span
                              title="Enhanced (preprocessed) source available"
                              className="flex items-center gap-1 rounded-full bg-cyan-500/15 px-1.5 py-0.5 text-[9px] font-semibold text-cyan-300 ring-1 ring-cyan-500/40"
                            >
                              <SparklesIcon className="h-2.5 w-2.5" />
                              Prepared
                            </span>
                          )}
                        </span>
                      </div>
                      <div
                        className="mt-0.5 truncate text-[10px] text-zinc-500"
                        title={clip.front}
                      >
                        F: {basename(clip.front)}
                      </div>
                      <div
                        className="truncate text-[10px] text-zinc-500"
                        title={clip.back}
                      >
                        B: {basename(clip.back)}
                      </div>
                    </button>
                  </li>
                );
              })}
            </ul>
          )}
        </div>

        {/* Status / error line */}
        {statusMessage && (
          <div className="border-t border-zinc-800 px-4 py-2 text-[11px] leading-snug text-zinc-400">
            {statusMessage}
          </div>
        )}
      </aside>

      {/* ================= Main ================= */}
      <main className="flex flex-1 flex-col overflow-hidden">
        {/* Toolbar */}
        <div className="flex items-center gap-3 border-b border-zinc-800 bg-zinc-900/60 px-4 py-2.5">
          {/* Gyro stabilization toggle */}
          <button
            onClick={() => setStabilize((s) => !s)}
            className={`flex items-center gap-2 rounded-lg px-3 py-1.5 text-xs font-medium transition-colors ${
              stabilize
                ? 'bg-blue-600/20 text-blue-300 ring-1 ring-blue-500'
                : 'bg-zinc-800 text-zinc-400 hover:bg-zinc-700'
            }`}
            title="Toggle gyro stabilization"
          >
            <GyroIcon />
            Gyro Stabilization
            <span
              className={`ml-1 rounded px-1.5 py-0.5 text-[10px] font-semibold ${
                stabilize ? 'bg-blue-500 text-white' : 'bg-zinc-700 text-zinc-300'
              }`}
            >
              {stabilize ? 'ON' : 'OFF'}
            </span>
          </button>

          {/* View mode toggle */}
          <div className="flex items-center rounded-lg bg-zinc-800 p-0.5">
            <button
              onClick={() => setViewMode('equirect')}
              className={`rounded px-3 py-1 text-xs font-medium transition-colors ${
                viewMode === 'equirect'
                  ? 'bg-zinc-700 text-white'
                  : 'text-zinc-400 hover:text-zinc-200'
              }`}
            >
              360° Equirect
            </button>
            <button
              onClick={() => setViewMode('overcapture')}
              className={`rounded px-3 py-1 text-xs font-medium transition-colors ${
                viewMode === 'overcapture'
                  ? 'bg-zinc-700 text-white'
                  : 'text-zinc-400 hover:text-zinc-200'
              }`}
            >
              OverCapture
            </button>
          </div>

          {/* Calibration panel toggle */}
          <button
            onClick={() => setCalibrationOpen((o) => !o)}
            className={`flex items-center gap-2 rounded-lg px-3 py-1.5 text-xs font-medium transition-colors ${
              calibrationOpen
                ? 'bg-blue-600/20 text-blue-300 ring-1 ring-blue-500'
                : 'bg-zinc-800 text-zinc-400 hover:bg-zinc-700'
            }`}
            title="Toggle stitch calibration"
          >
            <CalibrationIcon />
            Calibration
          </button>

          <button
            onClick={() => setSeamGuides((visible) => !visible)}
            aria-pressed={seamGuides}
            disabled={!selectedClip}
            title="Preview source-frame seam grid and crosshairs; excluded from exports and AI captures"
            className={`rounded-lg px-2.5 py-1.5 text-xs font-medium transition-colors disabled:opacity-50 ${seamGuides ? 'bg-cyan-600/20 text-cyan-300 ring-1 ring-cyan-500' : 'bg-zinc-800 text-zinc-400 hover:bg-zinc-700'}`}
          >
            Seam Guides
          </button>

          <button type="button" aria-pressed={adaptiveSeams}
            disabled={!selectedClip || calibration.lensMode !== 2 || !usableAbsoluteProfile(lensProfile, calibration.lensFovDeg)}
            onClick={() => setAdaptiveSeams(value => !value)}
            title="Experimental adaptive seam paths with temporal smoothing. Preview and MCP captures only; exports keep fixed seams. Uses the metadata projection."
            className={`rounded-lg px-2.5 py-1.5 text-xs font-medium disabled:opacity-40 ${adaptiveSeams ? 'bg-amber-600/20 text-amber-200 ring-1 ring-amber-500' : 'bg-zinc-800 text-zinc-400 hover:bg-zinc-700'}`}>
            Adaptive Seams (preview)
          </button>

          {/* Diagnostic bundle capture (also bound to Cmd/Ctrl+Shift+D) */}
          <button
            onClick={() => void captureDiagnosticBundle()}
            disabled={!selectedClip || !apiBaseUrl}
            className="rounded-lg bg-zinc-800 px-2.5 py-1.5 font-mono text-[11px] font-semibold text-zinc-400 transition-colors hover:bg-zinc-700 hover:text-zinc-200 disabled:cursor-not-allowed disabled:opacity-50"
            title="Save a diagnostic bundle (Cmd+Shift+D)"
          >
            Diag
          </button>

          {/* Preprocess: open the Enhance Footage modal; the pill counts the
              clips that already have a prepared (enhanced) pair on disk.
              Stays enabled while the queue runs so progress can be watched
              and cancelled from the toolbar. */}
          <button
            onClick={() => setShowPreprocessModal(true)}
            disabled={busy || !apiBaseUrl || clips.length === 0}
            className="flex items-center gap-2 rounded-lg bg-zinc-800 px-3 py-1.5 text-xs font-medium text-zinc-300 transition-colors hover:bg-zinc-700 disabled:cursor-not-allowed disabled:text-zinc-500"
            title="Preprocess: denoise, sharpen, and enhance the footage"
          >
            <SparklesIcon />
            Preprocess
            <span
              title={`${preparedCount} of ${clips.length} clips prepared`}
              className="rounded-full bg-cyan-500/20 px-1.5 py-0.5 text-[10px] font-semibold tabular-nums text-cyan-300 ring-1 ring-cyan-500/40"
            >
              {preparedCount}
            </span>
          </button>

          {/* Active source readout for the selected clip: whether the enhanced
              prepared pair or the raw GPFR/GPBK masters drive the preview and
              exports right now. */}
          {selectedClip && (
            <button type="button"
              onClick={() => setUsePreparedSources(value => !value)}
              disabled={busy || preprocessProgress !== null || !selectedClip.hasPrepared}
              className={`rounded-full px-2 py-0.5 text-[10px] font-semibold ring-1 ${
                isPreparedActive(selectedClip)
                  ? 'bg-cyan-500/15 text-cyan-300 ring-cyan-500/40'
                  : 'bg-zinc-700/50 text-zinc-300 ring-zinc-600/60'
              }`}
              title={
                isPreparedActive(selectedClip)
                  ? 'Preview and exports use the enhanced pair. Click to compare the original sources.'
                  : 'Preview and exports use the raw GPFR/GPBK masters. Click to use the prepared pair when available.'
              }
            >
              {isPreparedActive(selectedClip) ? 'Using Prepared' : 'Using Raw'}
            </button>
          )}

          <div className="flex-1" />

          {/* Proxy cache readout + clear control: compact pill showing the
              sidecar's cached preview proxy disk usage next to a "Clear
              Cache" button. The button is disabled while a clear is in
              flight or when the cache is already empty. */}
          <div
            className="flex items-center gap-2 rounded-lg bg-zinc-800 px-2.5 py-1.5"
            title={`${proxyCache?.files ?? 0} cached preview proxies on disk`}
          >
            <span className="text-[10px] font-medium uppercase tracking-wider text-zinc-500">
              Proxy Cache
            </span>
            <span className="font-mono text-[11px] font-medium tabular-nums text-zinc-300">
              {formatBytesMB(proxyCache?.bytes ?? 0)}
            </span>
            <button
              onClick={clearProxyCache}
              disabled={clearingProxyCache || (proxyCache?.bytes ?? 0) === 0}
              className="rounded bg-zinc-700 px-2 py-0.5 text-[11px] font-semibold text-zinc-300 transition-colors hover:bg-red-600/20 hover:text-red-300 disabled:cursor-not-allowed disabled:opacity-40"
            >
              {clearingProxyCache ? 'Clearing…' : 'Clear Cache'}
            </button>
          </div>

          {/* Batch export controls: "Export All (N)" while idle; a compact
              progress pill with Cancel while the loop runs */}
          {clips.length > 1 && (
            batchProgress === null ? (
              <button
                onClick={exportAll360}
                disabled={busy || preprocessProgress !== null || !apiBaseUrl}
                title="Export every clip in the folder as 360° MP4s"
                className="flex items-center gap-2 rounded-lg bg-zinc-800 px-3 py-1.5 text-xs font-medium text-zinc-300 transition-colors hover:bg-zinc-700 disabled:cursor-not-allowed disabled:text-zinc-500"
              >
                <DownloadIcon /> Export All ({clips.length})
              </button>
            ) : (
              <div className="flex items-center gap-2 rounded-lg bg-blue-600/15 px-3 py-1.5 ring-1 ring-blue-500/60">
                <Spinner />
                <span className="whitespace-nowrap font-mono text-[11px] font-medium text-blue-200">
                  Batch {batchProgress.current}/{batchProgress.total}:{' '}
                  {batchProgress.clipId}
                </span>
                <button
                  onClick={() => {
                    batchCancelRef.current = true;
                  }}
                  className="rounded bg-zinc-800 px-2 py-0.5 text-[11px] font-semibold text-zinc-300 transition-colors hover:bg-red-600/20 hover:text-red-300"
                >
                  Cancel
                </button>
              </div>
            )
          )}

          {/* Export resolution */}
          <select
            value={`${resolutions[viewMode].width}x${resolutions[viewMode].height}`}
            disabled={!selectedClip || busy}
            onChange={(e) => {
              const [w, h] = e.target.value.split('x').map(Number);
              setResolutions((prev) => ({ ...prev, [viewMode]: { width: w, height: h } }));
            }}
            title="Export resolution"
            className="rounded-lg bg-zinc-800 px-2.5 py-1.5 text-xs font-medium text-zinc-300 transition-colors hover:bg-zinc-700 disabled:cursor-not-allowed disabled:text-zinc-500"
          >
            {RESOLUTION_PRESETS[viewMode].map((p) => (
              <option key={`${p.width}x${p.height}`} value={`${p.width}x${p.height}`}>
                {p.label}
              </option>
            ))}
          </select>

          {/* Export */}
          <button
            onClick={viewMode === 'overcapture' ? exportOvercapture : export360}
            disabled={!selectedClip || busy || preprocessProgress !== null}
            className="flex items-center gap-2 rounded-lg bg-emerald-600 px-4 py-1.5 text-xs font-medium text-white transition-colors hover:bg-emerald-500 disabled:cursor-not-allowed disabled:bg-zinc-800 disabled:text-zinc-500"
          >
            {exporting ? (
              <>
                <Spinner /> Exporting…
              </>
            ) : (
              <>
                <DownloadIcon />
                {viewMode === 'overcapture' ? 'Export 16:9 MP4' : 'Export 360° MP4'}
              </>
            )}
          </button>
        </div>

        {/* Viewport + Calibration panel */}
        <div className="flex flex-1 overflow-hidden">
          <div className="relative flex-1 overflow-hidden">
            {selectedClip ? (
              <FusionViewport
                  key={selectedClip.id}
                ref={viewportRef}
                frontFilePath={proxyPaths?.front ?? null}
                backFilePath={proxyPaths?.back ?? null}
                sourceClockOffsets={{ front: proxyPaths?.frontStartSec ?? 0, back: proxyPaths?.backStartSec ?? 0 }}
                telemetry={effectiveTelemetry}
                lensProfile={lensProfile}
                stabilize={stabilize}
                mode={viewMode}
                seamGuides={seamGuides}
                adaptiveSeams={adaptiveSeams && calibration.lensMode === 2}
                onAlignMarkers={apiBaseUrl && !autoAligning ? () => void autoAlignSeam(undefined, true) : undefined}
                aligningMarkers={autoAligning}
                onSyncOffsetChange={updateCalibration}
                onFitCalibration={(patch) => {
                  calibrationDirtyRef.current = true;
                  dirtyClipIdRef.current = selectedClip?.id ?? null;
                  setCalibration((previous) => ({ ...previous, ...patch }));
                  setStatusMessage('Numerical marker fit applied; calibration auto-saved.');
                }}
                calibration={calibration}
                keyframes={keyframes}
                onKeyframesChange={handleKeyframesChange}
                trimRange={trimRange}
                onTrimRangeChange={handleTrimRangeChange}
              />
            ) : (
              <div className="flex h-full flex-col items-center justify-center gap-2 px-6 text-center">
                <FilmIcon className="h-10 w-10 text-zinc-700" />
                <p className="text-sm text-zinc-500">
                  Select a clip from the library to start the 360° preview.
                </p>
              </div>
            )}
            {selectedClip && !proxyPaths && !proxyError && (
              <div className="pointer-events-none absolute inset-0 z-30 flex items-center justify-center bg-black/60">
                <div className="flex items-center gap-2.5 rounded-lg border border-zinc-800 bg-zinc-950/90 px-4 py-3 shadow-lg">
                  <Spinner className="h-4 w-4 text-blue-400" />
                  <span className="text-xs font-medium text-zinc-300">
                    Generating fast preview proxy…
                  </span>
                </div>
              </div>
            )}
            {selectedClip && !proxyPaths && proxyError && (
              <div className="absolute inset-0 z-30 flex items-center justify-center bg-black/60">
                <div className="flex max-w-sm flex-col items-center gap-3 rounded-lg border border-red-900/60 bg-zinc-950/90 px-5 py-4 shadow-lg">
                  <span className="text-center text-xs font-medium leading-snug text-red-300">
                    Preview proxy failed: {proxyError}
                  </span>
                  <button
                    onClick={() => setProxyAttempt((a) => a + 1)}
                    className="rounded-lg bg-blue-600 px-4 py-1.5 text-xs font-medium text-white transition-colors hover:bg-blue-500"
                  >
                    Retry
                  </button>
                </div>
              </div>
            )}
          </div>

          {calibrationOpen && (
            <CalibrationPanel
              calibration={calibration}
              lensProfile={lensProfile}
              onChange={updateCalibration}
              onReset={resetCalibration}
              onCopyJson={copyCalibrationJson}
              onPasteJson={pasteCalibrationJson}
              onClose={() => setCalibrationOpen(false)}
              aiConfig={aiConfig}
              autoAligning={autoAligning}
              onAutoAlign={autoAlignSeam}
              aiChatHistory={aiChatHistory}
              aiPromptInput={aiPromptInput}
              onPromptChange={setAiPromptInput}
              selectedClip={selectedClip}
            />
          )}
        </div>
      </main>

      {/* ================= Batch export pre-flight confirmation ================= */}
      {batchConfirm && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/60 p-4">
          <div className="w-full max-w-sm rounded-xl border border-zinc-800 bg-zinc-900 p-5 shadow-2xl">
            <h2 className="text-sm font-semibold text-zinc-100">
              Batch 360° Export
            </h2>
            <p className="mt-2 text-xs leading-relaxed text-zinc-400">
              {batchConfirm.total - batchConfirm.configured} of{' '}
              {batchConfirm.total} clip
              {batchConfirm.total - batchConfirm.configured === 1 ? '' : 's'} has
              no saved calibration preset. Each exported clip uses its own saved
              preset when available, otherwise the active calibration is used as
              a fallback.
            </p>
            <div className="mt-4 flex flex-col gap-2">
              {batchConfirm.configured > 0 && (
                <button
                  onClick={() => {
                    const onlyConfigured = clips.filter((c) => c.hasConfig);
                    setBatchConfirm(null);
                    void runBatchExport(onlyConfigured);
                  }}
                  className="rounded-lg bg-emerald-600 px-4 py-2 text-xs font-medium text-white transition-colors hover:bg-emerald-500"
                >
                  Export Configured Only (
                  {batchConfirm.configured} clip
                  {batchConfirm.configured === 1 ? '' : 's'})
                </button>
              )}
              <button
                onClick={() => {
                  setBatchConfirm(null);
                  void runBatchExport(clips);
                }}
                className={`rounded-lg px-4 py-2 text-xs font-medium text-white transition-colors ${
                  batchConfirm.configured > 0
                    ? 'bg-blue-600 hover:bg-blue-500'
                    : 'bg-emerald-600 hover:bg-emerald-500'
                }`}
              >
                Export All ({batchConfirm.total} clips, fallback for
                unconfigured)
              </button>
              <button
                onClick={() => setBatchConfirm(null)}
                className="rounded-lg bg-zinc-800 px-4 py-2 text-xs font-medium text-zinc-300 transition-colors hover:bg-zinc-700"
              >
                Cancel
              </button>
            </div>
          </div>
        </div>
      )}

      {showImportModal && (
        <ImportDeviceModal
          devices={detectedDevices}
          scanError={deviceError}
          importing={importingDevice}
          onRefresh={() => refreshDevices()}
          onImport={importDevice}
          onClose={() => setShowImportModal(false)}
        />
      )}

      {/* ================= Preprocess / Enhance Footage screen ================= */}
      {showPreprocessModal && (
        <PreprocessModal
          onClose={() => setShowPreprocessModal(false)}
          usePreparedSources={usePreparedSources}
          onUsePreparedSourcesChange={setUsePreparedSources}
          options={preprocessOptions}
          onOptionsChange={setPreprocessOptions}
          clips={clips}
          selectedIds={preprocessSelectedIds}
          onToggleClip={togglePreprocessClip}
          onSelectAll={selectAllPreprocessClips}
          onSelectUnprepared={selectUnpreparedPreprocessClips}
          progress={preprocessProgress}
          failure={preprocessFailure}
          preparedCache={preparedCache}
          clearingPreparedCache={clearingPreparedCache}
          onClearPreparedCache={() => void clearPreparedCache()}
          onRun={() => void runPreprocessQueue()}
          onCancel={() => {
            preprocessCancelRef.current = true;
          }}
        />
      )}
    </div>
  );
}

/** Format a byte count as a whole-megabyte readout for the proxy cache pill
 *  (e.g. 428 MB, 0 MB). */
function formatBytesMB(bytes: number): string {
  return `${Math.round(bytes / 1048576)} MB`;
}

function ImportDeviceModal({ devices, scanError, importing, onRefresh, onImport, onClose }: {
  devices: DetectedDevices | null;
  scanError: string | null;
  importing: boolean;
  onRefresh: () => Promise<void>;
  onImport: (frontDir: string, backDir: string, destDir: string, useMtp?: boolean) => Promise<void>;
  onClose: () => void;
}) {
  const [frontChoice, setFrontChoice] = useState('');
  const [backChoice, setBackChoice] = useState('');
  const [destination, setDestination] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [refreshing, setRefreshing] = useState(false);
  const frontVolumes = devices?.frontVolumes ?? [];
  const backVolumes = devices?.backVolumes ?? [];
  const usbOnly = frontVolumes.length === 0 && backVolumes.length === 0 && devices?.usbCameraDetected === true;
  const mtpReady = usbOnly && devices?.gphoto2Available === true;
  const front = frontVolumes.includes(frontChoice) ? frontChoice : (frontVolumes[0] ?? '');
  const back = backVolumes.includes(backChoice) ? backChoice : (backVolumes[0] ?? '');
  const chooseDestination = async () => {
    try {
      const folder = await open({ directory: true, multiple: false });
      if (!folder) return;
      const now = new Date();
      const date = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-${String(now.getDate()).padStart(2, '0')}`;
      setDestination(`${folder.replace(/\/$/, '')}/${date}`);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  };
  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4">
      <div role="dialog" aria-modal="true" aria-labelledby="import-device-title" className="max-h-[90vh] w-full max-w-lg space-y-4 overflow-y-auto rounded-xl border border-zinc-700 bg-zinc-950 p-5 shadow-xl">
        <div className="flex items-center justify-between gap-3">
          <h2 id="import-device-title" className="text-sm font-semibold">Import from GoPro</h2>
          <button autoFocus onClick={onClose} disabled={importing} className="text-xs text-zinc-400 hover:text-white disabled:opacity-40">Close</button>
        </div>
        {([['Front SD card', frontVolumes, front, setFrontChoice], ['Back SD card', backVolumes, back, setBackChoice]] as const).map(([label, volumes, value, setValue]) => (
          <label key={label} className="block space-y-1 text-xs text-zinc-400">
            <span>{label}</span>
            <select value={value} onChange={(event) => setValue(event.target.value)} disabled={importing || volumes.length === 0} className="w-full rounded border border-zinc-700 bg-zinc-900 p-2 text-zinc-200 disabled:opacity-50">
              {volumes.length === 0 && <option value="">No card detected</option>}
              {volumes.map((path) => <option key={path} value={path}>{path}</option>)}
            </select>
          </label>
        ))}
        <div className="flex items-center justify-between gap-3 text-xs text-zinc-400">
          <span>{devices ? `${devices.clipCount} clips · ${(devices.totalBytes / 1e9).toFixed(2)} GB` : 'Scanning devices…'}</span>
          <button disabled={refreshing || importing} className="rounded bg-zinc-800 px-3 py-2 text-zinc-200 disabled:opacity-40" onClick={async () => {
            setRefreshing(true);
            try { await onRefresh(); } finally { setRefreshing(false); }
          }}>{refreshing ? 'Refreshing…' : 'Refresh Devices'}</button>
        </div>
        {usbOnly && (
          <p className="rounded bg-emerald-500/10 p-3 text-xs leading-relaxed text-emerald-300">
            {mtpReady
              ? 'GoPro Fusion connected via USB-C (MTP mode ready via gphoto2).'
              : 'GoPro Fusion detected via USB-C. Install gphoto2 (brew install gphoto2) for cable-only MTP transfer, or insert the microSD cards into a reader.'}
          </p>
        )}
        <label className="block space-y-1 text-xs text-zinc-400">
          <span>Destination workspace</span>
          <div className="flex gap-2">
            <input value={destination} onChange={(event) => setDestination(event.target.value)} placeholder="Choose a folder for a dated workspace" disabled={importing} className="min-w-0 flex-1 rounded border border-zinc-700 bg-zinc-900 p-2 text-zinc-200" />
            <button type="button" onClick={chooseDestination} disabled={importing} className="rounded bg-zinc-800 px-3 text-zinc-200 disabled:opacity-40">Choose…</button>
          </div>
        </label>
        {(error || scanError) && <p role="alert" className="break-words text-xs text-red-400">{error ?? scanError}</p>}
        <button disabled={importing || (!mtpReady && (!front || !back)) || !destination.trim() || !!scanError} className="w-full rounded-lg bg-blue-600 px-4 py-2.5 text-sm font-medium hover:bg-blue-500 disabled:cursor-not-allowed disabled:bg-zinc-800 disabled:text-zinc-500" onClick={async () => {
          setError(null);
          try { await onImport(front, back, destination.trim(), mtpReady); }
          catch (e) { setError(e instanceof Error ? e.message : String(e)); }
        }}>{importing ? 'Importing files…' : 'Import & Open Folder'}</button>
      </div>
    </div>
  );
}

/** Return the last path segment of a file path (handles / and \ separators). */
function basename(path: string): string {
  const parts = path.split(/[/\\]/);
  return parts[parts.length - 1] || path;
}

/** A single labeled range slider for one calibration parameter. The optional
 *  `accent` class color-codes the thumb (used by the color-group sliders). */
function CalibrationSlider({
  label,
  value,
  min,
  max,
  step,
  unit,
  decimals = 2,
  accent = 'accent-blue-500',
  onChange,
}: {
  label: string;
  value: number;
  min: number;
  max: number;
  step: number;
  unit?: string;
  decimals?: number;
  accent?: string;
  onChange: (value: number) => void;
}) {
  return (
    <div className="space-y-1.5">
      <div className="flex items-center justify-between text-[11px]">
        <span className="font-medium text-zinc-300">{label}</span>
        <span className="font-mono text-zinc-400">
          {value.toFixed(decimals)}
          {unit}
        </span>
      </div>
      <input
        type="range"
        min={min}
        max={max}
        step={step}
        value={value}
        onChange={(e) => onChange(parseFloat(e.target.value))}
        className={`h-1.5 w-full cursor-pointer appearance-none rounded-lg bg-zinc-700 ${accent}`}
      />
    </div>
  );
}

/** A single vertical, color-coded range slider for one lens color channel.
 *  Label on top, the colored track in the middle (bottom = min, top = max),
 *  and the live value below. The `color` variant selects the track/thumb CSS
 *  classes defined in index.css (.v-slider-*). */
function VerticalColorSlider({
  label,
  value,
  min,
  max,
  step,
  color,
  onChange,
}: {
  label: string;
  value: number;
  min: number;
  max: number;
  step: number;
  color: 'neutral' | 'red' | 'green' | 'blue' | 'amber';
  onChange: (value: number) => void;
}) {
  return (
    <div className="flex flex-col items-center gap-1.5">
      <span className="text-[10px] font-medium text-zinc-300">{label}</span>
      <input
        type="range"
        min={min}
        max={max}
        step={step}
        value={value}
        onChange={(e) => onChange(parseFloat(e.target.value))}
        className={`v-slider v-slider-${color} h-24`}
      />
      <span className="font-mono text-[10px] tabular-nums text-zinc-400">
        {value.toFixed(2)}
      </span>
    </div>
  );
}

/** Small uppercase heading that labels one calibration section. */
function CalibrationSectionHeading({ label }: { label: string }) {
  return (
    <h3 className="mb-2 text-[10px] font-semibold uppercase tracking-wider text-zinc-500">
      {label}
    </h3>
  );
}

/** Collapsible right-side panel with sliders for the stitch calibration params. */
function CalibrationPanel({
  calibration,
  lensProfile,
  onChange,
  onReset,
  onCopyJson,
  onPasteJson,
  onClose,
  aiConfig,
  autoAligning,
  onAutoAlign,
  aiChatHistory,
  aiPromptInput,
  onPromptChange,
  selectedClip,
}: {
  calibration: CalibrationParams;
  lensProfile: LensProfile | null;
  onChange: (key: keyof CalibrationParams, value: number) => void;
  onReset: () => void;
  onCopyJson: () => void;
  onPasteJson: () => void;
  onClose: () => void;
  aiConfig: AiConfig | null;
  autoAligning: boolean;
  onAutoAlign: (userFeedback?: string) => void;
  aiChatHistory: AiChatMessage[];
  aiPromptInput: string;
  onPromptChange: (value: string) => void;
  selectedClip: Clip | null;
}) {
  return (
    <div className="flex w-80 shrink-0 flex-col border-l border-zinc-800 bg-zinc-950">
      {/* Header */}
      <div className="flex items-center justify-between border-b border-zinc-800 px-4 py-3">
        <h2 className="text-[11px] font-semibold uppercase tracking-wider text-zinc-400">
          Stitch Calibration
        </h2>
        <button
          onClick={onClose}
          className="rounded p-1 text-zinc-500 transition-colors hover:bg-zinc-800 hover:text-zinc-200"
          title="Close calibration"
          aria-label="Close calibration"
        >
          <svg
            className="h-3.5 w-3.5"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="2"
            strokeLinecap="round"
            aria-hidden="true"
          >
            <path d="M6 6l12 12M18 6L6 18" />
          </svg>
        </button>
      </div>

      {/* Sliders, grouped into compact visual sections */}
      <div className="flex-1 space-y-5 overflow-y-auto p-4">
        <section className="space-y-2">
          <CalibrationSectionHeading label="Lens Model Comparison" />
          <div className="flex gap-2">
            <button type="button" aria-pressed={calibration.lensMode === 0} className={`rounded border px-2 py-1 text-xs ${calibration.lensMode === 0 ? 'border-blue-400 text-blue-200' : 'border-zinc-700 text-zinc-400'}`} onClick={() => onChange('lensMode', 0)}>Current model</button>
            <button type="button" disabled={!usableProfile(lensProfile, calibration.lensFovDeg)} aria-pressed={calibration.lensMode === 1} className={`rounded border px-2 py-1 text-xs disabled:opacity-40 ${calibration.lensMode === 1 ? 'border-amber-400 text-amber-200' : 'border-zinc-700 text-zinc-400'}`} onClick={() => onChange('lensMode', 1)}>Metadata radial (experimental)</button>
            <button type="button" disabled={!usableAbsoluteProfile(lensProfile, calibration.lensFovDeg)} aria-pressed={calibration.lensMode === 2} className={`rounded border px-2 py-1 text-xs disabled:opacity-40 ${calibration.lensMode === 2 ? 'border-amber-400 text-amber-200' : 'border-zinc-700 text-zinc-400'}`} onClick={() => onChange('lensMode', 2)}>Metadata absolute (experimental)</button>
          </div>
          <p className="text-[10px] text-zinc-400">{lensProfile?.status ?? 'Reading original lens metadata…'}</p>
          {calibration.lensMode === 2 && <p className="text-[10px] text-zinc-400">Fixed capture-pixel scale and factory Back rotation. FOV sets the cutoff only. Center, radius and Back rotation controls remain corrections; prior manual adjustments may need resetting for comparison.</p>}
          {calibration.lensMode > 0 && !(calibration.lensMode === 2 ? usableAbsoluteProfile : usableProfile)(lensProfile, calibration.lensFovDeg) && <p role="alert" className="text-xs text-amber-300">Metadata mode unavailable at this FOV. Preview uses the current model; select Current model before exporting.</p>}
          <p className="text-[10px] text-zinc-500">Radial curve only. Keeps your current centers, radius, rotation and timing. Compare stationary features at both seams; no automatic geometry change.</p>
        </section>
        <div className="space-y-2">
          <SyncOffsetControl label="Front" value={calibration.frontSyncSec} onChange={(value) => onChange('frontSyncSec', value)} />
          <SyncOffsetControl label="Back" value={calibration.backSyncSec} onChange={(value) => onChange('backSyncSec', value)} />
        </div>
        {/* Stitch Geometry */}
        <section>
          <CalibrationSectionHeading label="Stitch Geometry" />
          <div className="mb-3">
            <p className="mb-1.5 text-[11px] text-zinc-400">Subject Distance (Parallax)</p>
            <div className="flex gap-1">
              {[
                { label: 'Distant (∞)', lensFovDeg: 195, backYawDeg: 0, featherDeg: 12 },
                { label: 'Medium (~5–10 m)', lensFovDeg: 191.5, backYawDeg: -0.8, featherDeg: 8 },
                { label: 'Close (~2 m)', lensFovDeg: 188.5, backYawDeg: -1.8, featherDeg: 6 },
              ].map((preset) => {
                const active = calibration.lensFovDeg === preset.lensFovDeg
                  && calibration.backYawDeg === preset.backYawDeg
                  && calibration.featherDeg === preset.featherDeg;
                return (
                  <button
                    key={preset.label}
                    aria-pressed={active}
                    className={`flex-1 rounded px-1 py-1.5 text-[10px] ${active ? 'bg-blue-600 text-white' : 'bg-zinc-800 text-zinc-300 hover:bg-zinc-700'}`}
                    onClick={() => {
                      onChange('lensFovDeg', preset.lensFovDeg);
                      onChange('backYawDeg', preset.backYawDeg);
                      onChange('featherDeg', preset.featherDeg);
                    }}
                  >
                    {preset.label}
                  </button>
                );
              })}
            </div>
          </div>
          <div className="grid grid-cols-2 gap-x-3 gap-y-3">
            <CalibrationSlider
              label="Lens FOV"
              value={calibration.lensFovDeg}
              min={150}
              max={220}
              step={0.1}
              unit="°"
              onChange={(v) => onChange('lensFovDeg', v)}
            />
            <CalibrationSlider
              label="Feather"
              value={calibration.featherDeg}
              min={0}
              max={30}
              step={0.1}
              unit="°"
              onChange={(v) => onChange('featherDeg', v)}
            />
            <CalibrationSlider
              label="Back Yaw"
              value={calibration.backYawDeg}
              min={-15}
              max={15}
              step={0.1}
              unit="°"
              onChange={(v) => onChange('backYawDeg', v)}
            />
            <CalibrationSlider
              label="Back Pitch"
              value={calibration.backPitchDeg}
              min={-15}
              max={15}
              step={0.1}
              unit="°"
              onChange={(v) => onChange('backPitchDeg', v)}
            />
            <CalibrationSlider
              label="Back Roll"
              value={calibration.backRollDeg}
              min={-15}
              max={15}
              step={0.1}
              unit="°"
              onChange={(v) => onChange('backRollDeg', v)}
            />
            <CalibrationSlider
              label="Edge Lift"
              value={calibration.edgeLift}
              min={0.0}
              max={0.5}
              step={0.01}
              onChange={(v) => onChange('edgeLift', v)}
            />
          </div>
        </section>

        {/* Front Color */}
        <section>
          <CalibrationSectionHeading label="Front Color" />
          <div className="grid grid-cols-5 gap-1">
            <VerticalColorSlider
              label="Exp"
              color="neutral"
              value={calibration.frontGain}
              min={0.5}
              max={1.5}
              step={0.01}
              onChange={(v) => onChange('frontGain', v)}
            />
            <VerticalColorSlider
              label="R"
              color="red"
              value={calibration.frontRedGain}
              min={0.70}
              max={1.30}
              step={0.01}
              onChange={(v) => onChange('frontRedGain', v)}
            />
            <VerticalColorSlider
              label="G"
              color="green"
              value={calibration.frontGreenGain}
              min={0.70}
              max={1.30}
              step={0.01}
              onChange={(v) => onChange('frontGreenGain', v)}
            />
            <VerticalColorSlider
              label="B"
              color="blue"
              value={calibration.frontBlueGain}
              min={0.70}
              max={1.30}
              step={0.01}
              onChange={(v) => onChange('frontBlueGain', v)}
            />
            <VerticalColorSlider
              label="Sat"
              color="amber"
              value={calibration.frontSat}
              min={0.70}
              max={1.40}
              step={0.01}
              onChange={(v) => onChange('frontSat', v)}
            />
          </div>
        </section>

        {/* Back Color */}
        <section>
          <CalibrationSectionHeading label="Back Color" />
          <div className="grid grid-cols-5 gap-1">
            <VerticalColorSlider
              label="Exp"
              color="neutral"
              value={calibration.backGain}
              min={0.5}
              max={1.5}
              step={0.01}
              onChange={(v) => onChange('backGain', v)}
            />
            <VerticalColorSlider
              label="R"
              color="red"
              value={calibration.backRedGain}
              min={0.70}
              max={1.30}
              step={0.01}
              onChange={(v) => onChange('backRedGain', v)}
            />
            <VerticalColorSlider
              label="G"
              color="green"
              value={calibration.backGreenGain}
              min={0.70}
              max={1.30}
              step={0.01}
              onChange={(v) => onChange('backGreenGain', v)}
            />
            <VerticalColorSlider
              label="B"
              color="blue"
              value={calibration.backBlueGain}
              min={0.70}
              max={1.30}
              step={0.01}
              onChange={(v) => onChange('backBlueGain', v)}
            />
            <VerticalColorSlider
              label="Sat"
              color="amber"
              value={calibration.backSat}
              min={0.70}
              max={1.40}
              step={0.01}
              onChange={(v) => onChange('backSat', v)}
            />
          </div>
        </section>

        {/* Sensor Circles */}
        <section>
          <CalibrationSectionHeading label="Sensor Circles" />
          <div className="grid grid-cols-2 gap-x-3 gap-y-3">
            <CalibrationSlider
              label="Front X"
              value={calibration.frontCenterX}
              min={0.45}
              max={0.55}
              step={0.001}
              decimals={3}
              onChange={(v) => onChange('frontCenterX', v)}
            />
            <CalibrationSlider
              label="Front Y"
              value={calibration.frontCenterY}
              min={0.45}
              max={0.55}
              step={0.001}
              decimals={3}
              onChange={(v) => onChange('frontCenterY', v)}
            />
            <CalibrationSlider
              label="Front R"
              value={calibration.frontRadius}
              min={0.1}
              max={0.6}
              step={0.01}
              onChange={(v) => onChange('frontRadius', v)}
            />
            <CalibrationSlider
              label="Back X"
              value={calibration.backCenterX}
              min={0.45}
              max={0.55}
              step={0.001}
              decimals={3}
              onChange={(v) => onChange('backCenterX', v)}
            />
            <CalibrationSlider
              label="Back Y"
              value={calibration.backCenterY}
              min={0.45}
              max={0.55}
              step={0.001}
              decimals={3}
              onChange={(v) => onChange('backCenterY', v)}
            />
            <CalibrationSlider
              label="Back R"
              value={calibration.backRadius}
              min={0.1}
              max={0.6}
              step={0.01}
              onChange={(v) => onChange('backRadius', v)}
            />
          </div>
        </section>
      </div>

      {/* AI seam auto-alignment + reset */}
      <div className="space-y-3 border-t border-zinc-800 p-4">
        <div className="flex items-center justify-between gap-2 text-[10px]">
          <span className="uppercase tracking-wider text-zinc-500">AI Vision Model</span>
          <span
            className={`truncate rounded px-1.5 py-0.5 font-mono ${
              aiConfig
                ? 'bg-blue-600/20 text-blue-300 ring-1 ring-blue-500'
                : 'bg-zinc-800 text-zinc-500'
            }`}
            title={aiConfig ? aiConfig.model : 'No AI vision model configured'}
          >
            {aiConfig
              ? `${aiConfig.model}${aiConfig.hasApiKey ? ' (Key OK)' : ' (No Key)'}`
              : 'AI Offline'}
          </span>
        </div>
        <button
          onClick={() => onAutoAlign()}
          disabled={!selectedClip || autoAligning || !aiConfig}
          className="flex w-full items-center justify-center gap-2 rounded-lg bg-blue-600 px-4 py-2 text-xs font-medium text-white transition-colors hover:bg-blue-500 disabled:cursor-not-allowed disabled:bg-zinc-800 disabled:text-zinc-500"
        >
          {autoAligning && <Spinner />}
          Auto-Align Seam (AI)
        </button>

        {/* Natural-language seam refinement: scrollable chat log + prompt input */}
        <div className="max-h-28 overflow-y-auto rounded-lg border border-zinc-800 bg-zinc-900/50 p-2">
          {aiChatHistory.length === 0 ? (
            <p className="px-1 py-0.5 text-[10px] italic text-zinc-600">
              No refinement messages yet.
            </p>
          ) : (
            aiChatHistory.map((msg, index) => (
              <div key={index} className="px-1 py-0.5 text-[11px] leading-snug">
                <span
                  className={`mr-1.5 font-mono text-[9px] font-semibold uppercase tracking-wider ${
                    msg.role === 'user' ? 'text-blue-400' : 'text-emerald-400'
                  }`}
                >
                  {msg.role === 'user' ? 'You' : 'AI'}
                </span>
                <span className="text-zinc-300">{msg.text}</span>
              </div>
            ))
          )}
        </div>
        <div className="flex items-center gap-1.5">
          <input
            type="text"
            value={aiPromptInput}
            onChange={(e) => onPromptChange(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') {
                e.preventDefault();
                onAutoAlign(aiPromptInput);
              }
            }}
            placeholder="e.g. Slight horizontal gap on rock..."
            disabled={autoAligning}
            className="min-w-0 flex-1 rounded-lg border border-zinc-700 bg-zinc-900 px-2.5 py-1.5 text-[11px] text-zinc-200 placeholder:text-zinc-600 focus:border-blue-500 focus:outline-none disabled:cursor-not-allowed disabled:opacity-50"
          />
          <button
            onClick={() => onAutoAlign(aiPromptInput)}
            disabled={!selectedClip || autoAligning || !aiConfig}
            className="shrink-0 rounded-lg bg-blue-600 px-3 py-1.5 text-[11px] font-medium text-white transition-colors hover:bg-blue-500 disabled:cursor-not-allowed disabled:bg-zinc-800 disabled:text-zinc-500"
          >
            Send
          </button>
        </div>

        <div className="flex items-center gap-2">
          <button
            onClick={onCopyJson}
            className="flex-1 rounded-lg bg-zinc-800 px-3 py-2 text-xs font-medium text-zinc-300 transition-colors hover:bg-zinc-700"
            title="Copy the current calibration as JSON to the clipboard"
          >
            Copy JSON
          </button>
          <button
            onClick={onPasteJson}
            className="flex-1 rounded-lg bg-zinc-800 px-3 py-2 text-xs font-medium text-zinc-300 transition-colors hover:bg-zinc-700"
            title="Paste calibration JSON (full preset or raw object) from the clipboard"
          >
            Paste JSON
          </button>
        </div>
        <button
          onClick={onReset}
          className="w-full rounded-lg bg-zinc-800 px-4 py-2 text-xs font-medium text-zinc-300 transition-colors hover:bg-zinc-700"
        >
          Reset to Defaults
        </button>
      </div>
    </div>
  );
}

/** One labeled on/off row in the Preprocess modal: title, one-line hint, and
 *  a small slide switch on the right. */
function PreprocessOptionRow({
  label,
  hint,
  checked,
  onChange,
  disabled = false,
}: {
  label: string;
  hint: string;
  checked: boolean;
  onChange: (value: boolean) => void;
  disabled?: boolean;
}) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      disabled={disabled}
      onClick={() => onChange(!checked)}
      className={`flex w-full items-center justify-between gap-3 rounded-lg border border-zinc-800 bg-zinc-900/50 px-3 py-2 text-left transition-colors ${
        disabled ? 'cursor-not-allowed opacity-60' : 'hover:border-zinc-700'
      }`}
    >
      <span className="min-w-0">
        <span className="block truncate text-xs font-medium text-zinc-200">
          {label}
        </span>
        <span className="block truncate text-[10px] text-zinc-500">{hint}</span>
      </span>
      <span
        className={`relative h-4 w-7 shrink-0 rounded-full transition-colors ${
          checked ? 'bg-cyan-500' : 'bg-zinc-700'
        }`}
      >
        <span
          className={`absolute top-0.5 h-3 w-3 rounded-full bg-white transition-all ${
            checked ? 'left-3.5' : 'left-0.5'
          }`}
        />
      </span>
    </button>
  );
}

/** Preprocess / Enhance Footage screen: enhancement option toggles, the
 *  per-clip selection list, and the sequential /preprocess queue runner.
 *  Rendered as a fixed overlay above the editor. */
function PreprocessModal({
  onClose,
  usePreparedSources,
  onUsePreparedSourcesChange,
  options,
  onOptionsChange,
  clips,
  selectedIds,
  onToggleClip,
  onSelectAll,
  onSelectUnprepared,
  progress,
  failure,
  preparedCache,
  clearingPreparedCache,
  onClearPreparedCache,
  onRun,
  onCancel,
}: {
  onClose: () => void;
  usePreparedSources: boolean;
  onUsePreparedSourcesChange: (value: boolean) => void;
  options: PreprocessOptions;
  onOptionsChange: (next: PreprocessOptions) => void;
  clips: Clip[];
  selectedIds: Set<string>;
  onToggleClip: (id: string) => void;
  onSelectAll: () => void;
  onSelectUnprepared: () => void;
  progress: { current: number; total: number; clipId: string } | null;
  /** Last clip that failed in the queue (clip id + sidecar error message). */
  failure: { clipId: string; error: string } | null;
  /** Disk usage of the sidecar's prepared-pair cache (null until first fetch). */
  preparedCache: { bytes: number; files: number } | null;
  /** True while the "Clear Prepared" DELETE request is in flight. */
  clearingPreparedCache: boolean;
  onClearPreparedCache: () => void;
  onRun: () => void;
  onCancel: () => void;
}) {
  const selectedCount = selectedIds.size;
  const running = progress !== null;
  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/60 p-4">
      <div className="flex max-h-[85vh] w-full max-w-md flex-col rounded-xl border border-zinc-800 bg-zinc-900 shadow-2xl">
        {/* Header */}
        <div className="flex items-center justify-between border-b border-zinc-800 px-5 py-3">
          <div className="flex items-center gap-2">
            <SparklesIcon className="h-4 w-4 text-cyan-400" />
            <h2 className="text-sm font-semibold text-zinc-100">
              Preprocess — Enhance Footage
            </h2>
          </div>
          <button
            onClick={onClose}
            className="rounded p-1 text-zinc-500 transition-colors hover:bg-zinc-800 hover:text-zinc-200"
            title="Close preprocess"
            aria-label="Close preprocess"
          >
            <svg
              className="h-3.5 w-3.5"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              aria-hidden="true"
            >
              <path d="M6 6l12 12M18 6L6 18" />
            </svg>
          </button>
        </div>

        {/* Body */}
        <div className="flex-1 space-y-5 overflow-y-auto p-5">
          <PreprocessOptionRow
            label="Use Prepared Sources"
            hint="Preview and exports automatically use the enhanced pair"
            checked={usePreparedSources}
            onChange={onUsePreparedSourcesChange}
            disabled={running}
          />

          {/* Prepared cache disk usage + clear control */}
          <div className="flex items-center justify-between rounded-lg border border-zinc-800 bg-zinc-900/60 px-3 py-2">
            <div>
              <p className="text-xs font-semibold text-zinc-200">Prepared Cache</p>
              <p className="text-[11px] text-zinc-500">
                {preparedCache
                  ? `${formatBytesMB(preparedCache.bytes)} across ${preparedCache.files} file${
                      preparedCache.files === 1 ? '' : 's'
                    }`
                  : 'Measuring…'}
              </p>
            </div>
            <button
              onClick={onClearPreparedCache}
              disabled={
                clearingPreparedCache || running || (preparedCache?.bytes ?? 0) === 0
              }
              className="rounded bg-zinc-700 px-2 py-0.5 text-[11px] font-semibold text-zinc-300 transition-colors hover:bg-red-600/20 hover:text-red-300 disabled:cursor-not-allowed disabled:opacity-40"
            >
              {clearingPreparedCache ? 'Clearing…' : 'Clear Prepared'}
            </button>
          </div>

          {/* Enhancement options */}
          <section>
            <CalibrationSectionHeading label="Enhancement Pipeline" />
            <div className="space-y-1.5">
              <PreprocessOptionRow
                label="Temporal/Spatial Denoise (hqdn3d)"
                hint="hqdn3d spatial + temporal noise reduction"
                checked={options.denoise}
                onChange={(v) => onOptionsChange({ ...options, denoise: v })}
                disabled={running}
              />
              <PreprocessOptionRow
                label="Detail & Edge Sharpening"
                hint="CAS contrast adaptive sharpening (Topaz-style)"
                checked={options.sharpen}
                onChange={(v) => onOptionsChange({ ...options, sharpen: v })}
                disabled={running}
              />
              <PreprocessOptionRow
                label="Auto Lens Exposure / Color Match"
                hint="Balance the back lens exposure & white point to the front"
                checked={options.autoBalance}
                onChange={(v) => onOptionsChange({ ...options, autoBalance: v })}
                disabled={running}
              />
              {/* Target resolution: two mutually exclusive square masters */}
              <div className="flex items-center justify-between gap-3 rounded-lg border border-zinc-800 bg-zinc-900/50 px-3 py-2">
                <span className="min-w-0">
                  <span className="block truncate text-xs font-medium text-zinc-200">
                    Target Resolution
                  </span>
                  <span className="block truncate text-[10px] text-zinc-500">
                    Square master size for the prepared pair
                  </span>
                </span>
                <div className="flex shrink-0 items-center rounded-lg bg-zinc-800 p-0.5">
                  <button
                    type="button"
                    onClick={() => onOptionsChange({ ...options, resolution: 2704 })}
                    disabled={running}
                    className={`rounded px-2.5 py-1 text-[11px] font-medium transition-colors disabled:cursor-not-allowed ${
                      options.resolution === 2704
                        ? 'bg-zinc-700 text-white'
                        : 'text-zinc-400 hover:text-zinc-200'
                    }`}
                  >
                    2704×2704 Master
                  </button>
                  <button
                    type="button"
                    onClick={() => onOptionsChange({ ...options, resolution: 2048 })}
                    disabled={running}
                    className={`rounded px-2.5 py-1 text-[11px] font-medium transition-colors disabled:cursor-not-allowed ${
                      options.resolution === 2048
                        ? 'bg-zinc-700 text-white'
                        : 'text-zinc-400 hover:text-zinc-200'
                    }`}
                  >
                    2048×2048 Fast
                  </button>
                </div>
              </div>
            </div>
          </section>

          {/* Clip selection */}
          <section>
            <CalibrationSectionHeading label="Clip Selection" />
            <div className="mb-2 flex items-center justify-between">
              <span className="text-[10px] text-zinc-500">
                {selectedCount} of {clips.length} selected
              </span>
              <div className="flex gap-1.5">
                <button
                  type="button"
                  onClick={onSelectAll}
                  disabled={running || clips.length === 0}
                  className="rounded bg-zinc-800 px-2 py-0.5 text-[10px] font-semibold text-zinc-300 transition-colors hover:bg-zinc-700 disabled:cursor-not-allowed disabled:opacity-40"
                >
                  Select All
                </button>
                <button
                  type="button"
                  onClick={onSelectUnprepared}
                  disabled={running || clips.length === 0}
                  className="rounded bg-zinc-800 px-2 py-0.5 text-[10px] font-semibold text-zinc-300 transition-colors hover:bg-zinc-700 disabled:cursor-not-allowed disabled:opacity-40"
                >
                  Select Unprepared
                </button>
              </div>
            </div>
            {clips.length === 0 ? (
              <p className="rounded-lg border border-zinc-800 px-3 py-4 text-center text-[11px] text-zinc-600">
                No clips in the folder yet.
              </p>
            ) : (
              <ul className="max-h-52 space-y-1 overflow-y-auto pr-1">
                {clips.map((clip) => {
                  const selected = selectedIds.has(clip.id);
                  const isCurrent = progress?.clipId === clip.id;
                  return (
                    <li key={clip.id}>
                      <button
                        type="button"
                        onClick={() => onToggleClip(clip.id)}
                        disabled={running}
                        className={`flex w-full items-center gap-2.5 rounded-lg px-2.5 py-1.5 text-left transition-colors disabled:cursor-not-allowed ${
                          selected
                            ? 'bg-cyan-500/10 ring-1 ring-cyan-500/50'
                            : 'hover:bg-zinc-900'
                        }`}
                      >
                        <span
                          className={`flex h-4 w-4 shrink-0 items-center justify-center rounded border ${
                            selected
                              ? 'border-cyan-500 bg-cyan-500 text-zinc-950'
                              : 'border-zinc-600'
                          }`}
                        >
                          {selected && <CheckIcon className="h-3 w-3" />}
                        </span>
                        <span className="min-w-0 flex-1 truncate text-xs font-medium text-zinc-200">
                          {clip.id}
                        </span>
                        {isCurrent && (
                          <Spinner className="h-3 w-3 shrink-0 text-cyan-400" />
                        )}
                        {clip.hasPrepared && (
                          <span
                            title="Enhanced (preprocessed) pair exists"
                            className="flex shrink-0 items-center gap-1 rounded-full bg-cyan-500/15 px-1.5 py-0.5 text-[9px] font-semibold text-cyan-300 ring-1 ring-cyan-500/40"
                          >
                            <SparklesIcon className="h-2.5 w-2.5" />
                            Prepared
                          </span>
                        )}
                      </button>
                    </li>
                  );
                })}
              </ul>
            )}
          </section>
        </div>

        {/* Footer: run the queue, or live progress + Cancel while it runs */}
        <div className="border-t border-zinc-800 p-4">
          {failure && (
            <div className="mb-2 rounded-lg border border-red-900/60 bg-red-950/40 px-3 py-1.5 text-[11px] leading-snug text-red-300">
              <span className="font-mono font-semibold">{failure.clipId}</span>
              {' — '}
              {failure.error}
            </div>
          )}
          <div className="flex items-center gap-2">
          {running ? (
            <>
              <div className="flex flex-1 items-center gap-2 rounded-lg bg-cyan-600/15 px-3 py-1.5 ring-1 ring-cyan-500/60">
                <Spinner className="shrink-0 text-cyan-400" />
                <span className="whitespace-nowrap font-mono text-[11px] font-medium text-cyan-200">
                  Enhancing {progress.current}/{progress.total}:{' '}
                  {progress.clipId}
                </span>
              </div>
              <button
                type="button"
                onClick={onCancel}
                className="shrink-0 rounded-lg bg-zinc-800 px-3 py-1.5 text-[11px] font-semibold text-zinc-300 transition-colors hover:bg-red-600/20 hover:text-red-300"
              >
                Cancel
              </button>
            </>
          ) : (
            <>
              <button
                type="button"
                onClick={onRun}
                disabled={selectedCount === 0}
                className="flex flex-1 items-center justify-center gap-2 rounded-lg bg-cyan-600 px-4 py-2 text-xs font-medium text-white transition-colors hover:bg-cyan-500 disabled:cursor-not-allowed disabled:bg-zinc-800 disabled:text-zinc-500"
              >
                <SparklesIcon />
                Run Preprocess Queue ({selectedCount})
              </button>
              <button
                type="button"
                onClick={onClose}
                className="shrink-0 rounded-lg bg-zinc-800 px-4 py-2 text-xs font-medium text-zinc-300 transition-colors hover:bg-zinc-700"
              >
                Close
              </button>
            </>
          )}
          </div>
        </div>
      </div>
    </div>
  );
}

// ================= Inline icons (no external icon dependency) =================

function FolderIcon({ className = 'h-4 w-4' }: { className?: string }) {
  return (
    <svg
      className={className}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7z" />
    </svg>
  );
}

function FilmIcon({ className = 'h-3.5 w-3.5' }: { className?: string }) {
  return (
    <svg
      className={className}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <rect x="2" y="4" width="20" height="16" rx="2" />
      <path d="M2 9h20M2 15h20M7 4v16M17 4v16" />
    </svg>
  );
}

function GyroIcon({ className = 'h-4 w-4' }: { className?: string }) {
  return (
    <svg
      className={className}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <circle cx="12" cy="12" r="9" />
      <ellipse cx="12" cy="12" rx="9" ry="4" />
      <ellipse cx="12" cy="12" rx="4" ry="9" />
    </svg>
  );
}

function DownloadIcon({ className = 'h-4 w-4' }: { className?: string }) {
  return (
    <svg
      className={className}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d="M12 3v12m0 0 4-4m-4 4-4-4" />
      <path d="M3 17v2a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-2" />
    </svg>
  );
}

function CheckIcon({ className = 'h-3 w-3' }: { className?: string }) {
  return (
    <svg
      className={className}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2.5"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d="M20 6L9 17l-5-5" />
    </svg>
  );
}

function SparklesIcon({ className = 'h-4 w-4' }: { className?: string }) {
  return (
    <svg
      className={className}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d="M12 3l1.9 5.1L19 10l-5.1 1.9L12 17l-1.9-5.1L5 10l5.1-1.9L12 3z" />
      <path d="M19 15l.9 2.1L22 18l-2.1.9L19 21l-.9-2.1L16 18l2.1-.9L19 15z" />
    </svg>
  );
}

function Spinner({ className = 'h-3.5 w-3.5' }: { className?: string }) {
  return (
    <svg
      className={`animate-spin ${className}`}
      viewBox="0 0 24 24"
      fill="none"
      aria-hidden="true"
    >
      <circle
        className="opacity-25"
        cx="12"
        cy="12"
        r="10"
        stroke="currentColor"
        strokeWidth="4"
      />
      <path
        className="opacity-90"
        fill="currentColor"
        d="M4 12a8 8 0 0 1 8-8v4a4 4 0 0 0-4 4H4z"
      />
    </svg>
  );
}

function CalibrationIcon({ className = 'h-4 w-4' }: { className?: string }) {
  return (
    <svg
      className={className}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d="M4 21v-7M4 10V3M12 21v-9M12 8V3M20 21v-5M20 12V3M1 14h6M9 8h6M17 16h6" />
    </svg>
  );
}
