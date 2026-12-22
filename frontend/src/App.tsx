import { useEffect, useRef, useState } from 'react';
import { Command, type Child } from '@tauri-apps/plugin-shell';
import { open, save } from '@tauri-apps/plugin-dialog';
import {
  FusionViewport,
  DEFAULT_CALIBRATION,
  type CalibrationParams,
  type CameraKeyframe,
  type OrientationSample,
  type FusionViewportHandle,
  type TrimRange,
} from './components/FusionViewport';

/** A paired GPFR/GPBK clip returned by the sidecar's /scan endpoint. */
interface Clip {
  id: string;
  front: string;
  back: string;
}

/** Shape of the sidecar's /telemetry response. */
interface TelemetryResponse {
  count: number;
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
  'backGain',
] as const satisfies readonly (keyof CalibrationParams)[];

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
function loadCalibration(): CalibrationParams {
  try {
    const stored = localStorage.getItem(CALIBRATION_STORAGE_KEY);
    if (stored) {
      return { ...DEFAULT_CALIBRATION, ...JSON.parse(stored) };
    }
  } catch {
    // Ignore corrupt/missing storage and fall back to defaults
  }
  return DEFAULT_CALIBRATION;
}

export default function App() {
  // --- Sidecar / API state ---
  const [apiBaseUrl, setApiBaseUrl] = useState<string | null>(null);
  const [sidecarStatus, setSidecarStatus] = useState<SidecarStatus>('starting');
  const [sidecarError, setSidecarError] = useState<string | null>(null);

  // --- Library state ---
  const [folderPath, setFolderPath] = useState<string | null>(null);
  const [clips, setClips] = useState<Clip[]>([]);
  const [selectedClip, setSelectedClip] = useState<Clip | null>(null);
  const [telemetry, setTelemetry] = useState<OrientationSample[]>([]);

  // --- OverCapture keyframe timeline (per selected clip; reset when switching clips) ---
  const [keyframes, setKeyframes] = useState<CameraKeyframe[]>([]);

  // --- In/Out trim range (per selected clip; reset when switching clips) ---
  const [trimRange, setTrimRange] = useState<TrimRange>({ start: 0, end: null });

  // --- Toolbar controls ---
  const [stabilize, setStabilize] = useState(true);
  const [viewMode, setViewMode] = useState<ViewMode>('equirect');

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

  const updateCalibration = (key: keyof CalibrationParams, value: number) =>
    setCalibration((prev) => ({ ...prev, [key]: value }));

  const resetCalibration = () => setCalibration(DEFAULT_CALIBRATION);

  // Refresh the active AI model badge whenever the sidecar becomes reachable.
  useEffect(() => {
    if (!apiBaseUrl) return;
    let cancelled = false;
    (async () => {
      try {
        const res = await fetch(`${apiBaseUrl}/ai-config`);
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

  const childRef = useRef<Child | null>(null);
  const viewportRef = useRef<FusionViewportHandle | null>(null);
  // Set by the batch pill's Cancel button; the loop checks it before starting each clip.
  const batchCancelRef = useRef(false);

  // Clip switching, single exports, and folder scanning are mutually exclusive
  // with the batch loop: lock every library control while a job is running.
  const busy = exporting || batchProgress !== null;

  // Spawn the Java sidecar and capture its READY:<port> stdout handshake.
  useEffect(() => {
    const envPort = import.meta.env.VITE_SIDECAR_PORT;
    if (envPort) {
      // Fast dev mode: attach to an already-running sidecar instead of spawning.
      setApiBaseUrl(`http://127.0.0.1:${envPort}`);
      setSidecarStatus('ready');
      return;
    }

    let cancelled = false;
    const command = Command.sidecar('binaries/fusion-sidecar');

    command.stdout.on('data', (line: string) => {
      const match = line.match(/READY:(\d+)/);
      if (match && !cancelled) {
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

  // --- Sidebar: pick a footage folder and scan it for paired clips ---
  const selectFolder = async () => {
    if (!apiBaseUrl) {
      setStatusMessage('Sidecar is not running yet.');
      return;
    }
    const dir = await open({ directory: true, multiple: false });
    if (!dir) return; // user cancelled
    setFolderPath(dir);
    setScanning(true);
    try {
      const res = await fetch(`${apiBaseUrl}/scan?dir=${encodeURIComponent(dir)}`);
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data: Clip[] = await res.json();
      setClips(data);
      setSelectedClip(null);
      setTelemetry([]);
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
      const res = await fetch(
        `${apiBaseUrl}/telemetry?file=${encodeURIComponent(clip.front)}&beta=0.05`,
      );
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data: TelemetryResponse = await res.json();
      setTelemetry(data.samples ?? []);
      setStatusMessage(null);
    } catch (e) {
      setTelemetry([]);
      setStatusMessage(
        `Telemetry load failed: ${e instanceof Error ? e.message : String(e)}`,
      );
    }
  };

  const calibrationQueryParams = () => ({
    lensFovDeg: String(calibration.lensFovDeg),
    featherDeg: String(calibration.featherDeg),
    backYawDeg: String(calibration.backYawDeg),
    backPitchDeg: String(calibration.backPitchDeg),
    backRollDeg: String(calibration.backRollDeg),
    backGain: String(calibration.backGain),
    frontCenterX: String(calibration.frontCenterX),
    frontCenterY: String(calibration.frontCenterY),
    backCenterX: String(calibration.backCenterX),
    backCenterY: String(calibration.backCenterY),
    frontRadius: String(calibration.frontRadius),
    backRadius: String(calibration.backRadius),
  });
  // --- Export the stitched 360° MP4 via the sidecar's ffmpeg endpoint ---
  const export360 = async () => {
    if (!selectedClip || !apiBaseUrl) return;
    const out = await save({
      filters: [{ name: 'MP4 Video', extensions: ['mp4'] }],
      defaultPath: `${selectedClip.id}_360.mp4`,
    });
    if (!out) return; // user cancelled
    setExporting(true);
    setStatusMessage('Exporting 360° MP4…');
    try {
      const params = new URLSearchParams({
        front: selectedClip.front,
        back: selectedClip.back,
        out,
        width: String(resolutions.equirect.width),
        height: String(resolutions.equirect.height),
        ...calibrationQueryParams(),
      });
      // Forward the in/out trim range only when it actually narrows the clip.
      if (trimRange.start > 0) {
        params.append('startSec', String(trimRange.start));
      }
      if (trimRange.end !== null && trimRange.end > trimRange.start) {
        params.append('endSec', String(trimRange.end));
      }
      const res = await fetch(`${apiBaseUrl}/export?${params.toString()}`);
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
    if (!selectedClip || !apiBaseUrl) return;
    const out = await save({
      filters: [{ name: 'MP4 Video', extensions: ['mp4'] }],
      defaultPath: `${selectedClip.id}_overcapture_16x9.mp4`,
    });
    if (!out) return; // user cancelled
    setExporting(true);
    setStatusMessage('Exporting 16:9 OverCapture MP4…');
    try {
      const curve = viewportRef.current?.buildOvercaptureCurve(30) ?? '';
      if (!curve) {
        throw new Error('No video duration available to build the export curve.');
      }
      const params = new URLSearchParams({
        front: selectedClip.front,
        back: selectedClip.back,
        out,
        width: String(resolutions.overcapture.width),
        height: String(resolutions.overcapture.height),
        ...calibrationQueryParams(),
      });
      // Forward the in/out trim range only when it actually narrows the clip.
      if (trimRange.start > 0) {
        params.append('startSec', String(trimRange.start));
      }
      if (trimRange.end !== null && trimRange.end > trimRange.start) {
        params.append('endSec', String(trimRange.end));
      }
      const res = await fetch(`${apiBaseUrl}/export-overcapture?${params.toString()}`, {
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

  // --- Batch export: run the 360° pipeline sequentially over every clip in the
  // scanned folder into a single output directory. A failing clip is skipped and
  // counted so one bad file never aborts the whole overnight batch. ---
  const exportAll360 = async () => {
    if (busy || !apiBaseUrl) return;
    const outDir = await open({
      directory: true,
      title: 'Select Output Folder for Batch 360° Export',
    });
    if (!outDir) return; // user cancelled the folder picker
    let succeeded = 0;
    let failed = 0;
    let cancelled = false;
    try {
      for (let i = 0; i < clips.length; i += 1) {
        if (batchCancelRef.current) {
          cancelled = true;
          setStatusMessage('Batch export cancelled.');
          break;
        }
        const clip = clips[i];
        setBatchProgress({ current: i + 1, total: clips.length, clipId: clip.id });
        setStatusMessage(`Batch exporting ${i + 1}/${clips.length}: ${clip.id}…`);
        try {
          const params = new URLSearchParams({
            front: clip.front,
            back: clip.back,
            out: `${outDir}/${clip.id}_360.mp4`,
            width: String(resolutions.equirect.width),
            height: String(resolutions.equirect.height),
            ...calibrationQueryParams(),
          });
          const res = await fetch(`${apiBaseUrl}/export?${params.toString()}`);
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

  // --- AI seam auto-alignment: snapshot the seam crops + luma/shift metrics,
  // send them (plus any typed feedback and prior chat turns) to the sidecar's
  // /auto-align vision endpoint, and merge the proposed calibration numbers back
  // into the active params. ---
  const autoAlignSeam = async (userFeedback?: string) => {
    if (!apiBaseUrl) {
      setStatusMessage('Sidecar is not running yet.');
      return;
    }
    setAutoAligning(true);
    setStatusMessage('Running AI seam calibration…');
    const feedback = (userFeedback ?? '').trim();
    try {
      const analysis = await viewportRef.current?.analyzeSeamMetrics();
      if (!analysis) {
        throw new Error('Viewport is not ready to analyze seam metrics.');
      }
      const res = await fetch(`${apiBaseUrl}/auto-align`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          calibration,
          metrics: analysis.metrics,
          images: analysis.images,
          userFeedback: feedback,
          history: aiChatHistory.map(({ role, text }) => ({ role, content: text })),
        }),
      });
      const data = (await res.json()) as AutoAlignResponse;
      if (!res.ok || data.error) {
        throw new Error(data.error ?? `HTTP ${res.status}`);
      }
      // Merge only the valid finite numeric proposals the sidecar returned.
      setCalibration((prev) => {
        const next = { ...prev };
        for (const key of AUTO_ALIGN_KEYS) {
          const value = data[key];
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
        { role: 'user', text: feedback || 'Auto-align seam' },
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

        {/* Folder picker */}
        <div className="border-b border-zinc-800 p-4">
          <button
            onClick={selectFolder}
            disabled={scanning || busy || !apiBaseUrl}
            className="flex w-full items-center justify-center gap-2 rounded-lg bg-blue-600 px-4 py-2.5 text-sm font-medium text-white transition-colors hover:bg-blue-500 disabled:cursor-not-allowed disabled:bg-zinc-800 disabled:text-zinc-500"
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

          <div className="flex-1" />

          {/* Batch export controls: "Export All (N)" while idle; a compact
              progress pill with Cancel while the loop runs */}
          {clips.length > 1 && (
            batchProgress === null ? (
              <button
                onClick={exportAll360}
                disabled={busy || !apiBaseUrl}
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
            disabled={!selectedClip || busy}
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
                frontFilePath={selectedClip.front}
                backFilePath={selectedClip.back}
                telemetry={telemetry}
                stabilize={stabilize}
                mode={viewMode}
                calibration={calibration}
                keyframes={keyframes}
                onKeyframesChange={setKeyframes}
                trimRange={trimRange}
                onTrimRangeChange={setTrimRange}
              />
            ) : (
              <div className="flex h-full flex-col items-center justify-center gap-2 px-6 text-center">
                <FilmIcon className="h-10 w-10 text-zinc-700" />
                <p className="text-sm text-zinc-500">
                  Select a clip from the library to start the 360° preview.
                </p>
              </div>
            )}
          </div>

          {calibrationOpen && (
            <CalibrationPanel
              calibration={calibration}
              onChange={updateCalibration}
              onReset={resetCalibration}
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
    </div>
  );
}

/** Return the last path segment of a file path (handles / and \ separators). */
function basename(path: string): string {
  const parts = path.split(/[/\\]/);
  return parts[parts.length - 1] || path;
}

/** A single labeled range slider for one calibration parameter. */
function CalibrationSlider({
  label,
  value,
  min,
  max,
  step,
  unit,
  decimals = 2,
  onChange,
}: {
  label: string;
  value: number;
  min: number;
  max: number;
  step: number;
  unit?: string;
  decimals?: number;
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
        className="h-1.5 w-full cursor-pointer appearance-none rounded-lg bg-zinc-700 accent-blue-500"
      />
    </div>
  );
}

/** Collapsible right-side panel with sliders for the stitch calibration params. */
function CalibrationPanel({
  calibration,
  onChange,
  onReset,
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
  onChange: (key: keyof CalibrationParams, value: number) => void;
  onReset: () => void;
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

      {/* Sliders */}
      <div className="flex-1 space-y-4 overflow-y-auto p-4">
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
          label="Back Exposure"
          value={calibration.backGain}
          min={0.5}
          max={1.5}
          step={0.01}
          onChange={(v) => onChange('backGain', v)}
        />
        <CalibrationSlider
          label="Front Center X"
          value={calibration.frontCenterX}
          min={0.45}
          max={0.55}
          step={0.001}
          decimals={3}
          onChange={(v) => onChange('frontCenterX', v)}
        />
        <CalibrationSlider
          label="Front Center Y"
          value={calibration.frontCenterY}
          min={0.45}
          max={0.55}
          step={0.001}
          decimals={3}
          onChange={(v) => onChange('frontCenterY', v)}
        />
        <CalibrationSlider
          label="Front Radius"
          value={calibration.frontRadius}
          min={0.1}
          max={0.6}
          step={0.01}
          onChange={(v) => onChange('frontRadius', v)}
        />
        <CalibrationSlider
          label="Back Center X"
          value={calibration.backCenterX}
          min={0.45}
          max={0.55}
          step={0.001}
          decimals={3}
          onChange={(v) => onChange('backCenterX', v)}
        />
        <CalibrationSlider
          label="Back Center Y"
          value={calibration.backCenterY}
          min={0.45}
          max={0.55}
          step={0.001}
          decimals={3}
          onChange={(v) => onChange('backCenterY', v)}
        />
        <CalibrationSlider
          label="Back Radius"
          value={calibration.backRadius}
          min={0.1}
          max={0.6}
          step={0.01}
          onChange={(v) => onChange('backRadius', v)}
        />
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