import type { McpLensModelState } from '../mcpLensModel';
import { copyText } from '../clipboard';
import type { McpPreviewCapture } from '../mcpPreview';
import { useEffect, useRef, useState } from 'react';
import { sidecarFetch } from '../sidecarApi';
import type { PreviewPatch, PreviewState } from '../previewControl';

type Patch = Record<string, number>;
type Props = {
  baseUrl: string;
  clip: string;
  calibration: object;
  lensModel: McpLensModelState;
  busy: boolean;
  apply: (patch: Patch) => boolean;
  capture: () => McpPreviewCapture;
  preview: () => PreviewState | null;
  controlPreview: (patch: PreviewPatch) => Promise<boolean>;
};

/** Mounted per selected clip: capabilities are revoked when its scope changes. */
export function McpControlPanel({ baseUrl, clip, calibration, lensModel, busy, apply, capture, preview, controlPreview }: Props) {
  const [connection, setConnection] = useState<{ url: string; token: string } | null>(null);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const [reveal, setReveal] = useState(false);
  const [copyStatus, setCopyStatus] = useState<'idle' | 'copying' | 'copied' | 'error'>('idle');
  useEffect(() => { setCopyStatus('idle'); }, [connection]);
  const latest = useRef({ clip, calibration, lensModel, busy, apply, capture, preview, controlPreview });
  latest.current = { clip, calibration, lensModel, busy, apply, capture, preview, controlPreview };
  const alive = useRef(true);
  const session = useRef<string | null>(null);
  const post = async (body: object) => {
    const response = await sidecarFetch(`${baseUrl}/mcp-control`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    });
    if (!response.ok) throw new Error(`MCP control failed (${response.status})`);
    return response.json();
  };
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
      if (session.current) void post({ action: 'disable', session: session.current }).catch(() => {});
    };
  }, [baseUrl]); // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    if (!connection) return;
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout>;
    let result: object | undefined;
    let previewCapture: object | undefined;
    const poll = async () => {
      try {
        const { clip: currentClip, calibration: currentCalibration, lensModel: currentLensModel, busy: currentBusy } = latest.current;
        const data = await post({ action: 'poll', session: connection.token,
          state: { clip: currentClip, calibration: currentCalibration, lensModel: currentLensModel, busy: currentBusy, preview: latest.current.preview() }, result, capture: previewCapture });
        if (cancelled || !alive.current) return;
        result = undefined;
        previewCapture = undefined;
        if (data.command) {
          const command = data.command;
          const fresh = typeof command.createdAt === 'number' && Date.now() - command.createdAt < 5000;
          if (command.type === 'capture_previews') {
            try {
              if (!fresh || latest.current.busy) throw new Error('Capture is stale or app is busy');
              const snapshot = latest.current;
              const captured = snapshot.capture();
              previewCapture = { id: command.id, ...captured,
                state: { clip: snapshot.clip, calibration: snapshot.calibration, lensModel: snapshot.lensModel, busy: snapshot.busy, preview: snapshot.preview() } };
              result = { commandId: command.id, applied: true, message: 'Previews captured' };
            } catch {
              previewCapture = { id: command.id, error: 'Preview unavailable' };
              result = { commandId: command.id, applied: false, message: 'Capture unavailable; wait for seeking to finish and retry' };
            }
          } else if (command.type === 'set_preview') {
            let applied = false;
            try { applied = fresh && !latest.current.busy && await latest.current.controlPreview(command.patch); } catch { /* Rejected below. */ }
            if (cancelled || !alive.current) return;
            result = { commandId: command.id, applied, message: applied ? 'Preview controls applied; wait for seeking=false before capturing' : 'Rejected: stale, busy, or unavailable preview controls' };
          } else if (command.type === 'set_calibration') {
            const applied = fresh && !latest.current.busy && latest.current.apply(command.patch);
            result = { commandId: command.id, applied, message: applied ? 'Calibration applied' : 'Rejected: stale, busy, or invalid controls' };
          }
        }
        timer = setTimeout(poll, 750);
      } catch (e) {
        if (!cancelled) {
          setError(String(e)); setConnection(null);
          void post({ action: 'disable', session: connection.token }).catch(() => {});
          session.current = null;
        }
      }
    };
    void poll();
    return () => { cancelled = true; clearTimeout(timer); };
  }, [connection]); // eslint-disable-line react-hooks/exhaustive-deps

  const toggle = async () => {
    setPending(true); setError('');
    try {
      if (connection) {
        await post({ action: 'disable', session: connection.token });
        session.current = null; setConnection(null); setReveal(false);
      } else {
        const { clip: currentClip, calibration: currentCalibration, lensModel: currentLensModel, busy: currentBusy } = latest.current;
        const data = await post({ action: 'enable', state: { clip: currentClip, calibration: currentCalibration, lensModel: currentLensModel, busy: currentBusy, preview: latest.current.preview() } });
        if (!alive.current) { await post({ action: 'disable', session: data.token }); return; }
        session.current = data.token; setConnection(data);
      }
    } catch (e) { if (alive.current) setError(String(e)); }
    finally { if (alive.current) setPending(false); }
  };
  const copyConfig = async () => {
    if (!connection) return;
    const copiedSession = connection.token;
    setCopyStatus('copying');
    const config = {
      mcpServers: {
        fusionstudio: {
          type: 'http',
          url: connection.url,
          headers: { Authorization: `Bearer ${connection.token}` },
        },
      },
      fusionStudio: {
        transport: 'streamable-http',
        scope: { selectedClip: clip, localhostOnly: true },
        capabilities: {
          tools: [
            { name: 'get_state', description: 'Read selected clip calibration, busy status, and last command result.' },
            { name: 'capture_previews', description: 'Capture Front, Back, and equirectangular stitched JPEG previews with source times and calibration.' },
            { name: 'set_preview', description: 'Seek within this clip (pauses), play/pause, or toggle Adaptive Seams preview. Does not save calibration or change exports. Seek and play are separate commands.' },
            { name: 'set_lens_mode', description: 'Select nominal, metadata_radial, or metadata_absolute (experimental) for this clip. Metadata geometry and supported FOV are checked.' },
            { name: 'set_calibration', description: 'Apply bounded calibration changes to the selected clip; changes auto-save.' },
          ],
          lensModels: latest.current.lensModel,
          arbitraryFileAccess: false,
          shellAccess: false,
          import: false,
          export: false,
        },
        session: 'Revoked when disabled, switching clips, opening a folder, closing the app, or losing the frontend heartbeat. Re-enabling creates new credentials.',
      },
    };
    try {
      await copyText(JSON.stringify(config, null, 2));
      if (alive.current && session.current === copiedSession) setCopyStatus('copied');
    } catch {
      if (alive.current && session.current === copiedSession) setCopyStatus('error');
    }
  };
  return <div className="border-b border-zinc-800 px-4 py-3 text-xs">
    <div className="flex items-center justify-between gap-2">
      <span>AI control · MCP</span>
      <button onClick={() => void toggle()} disabled={pending || (!connection && busy)}
        className={`rounded px-2 py-1 disabled:opacity-50 ${connection ? 'bg-emerald-800 text-emerald-100' : 'bg-zinc-800 text-zinc-300'}`}>
        {pending ? 'Working…' : connection ? 'Disable' : 'Enable'}
      </button>
    </div>
    {connection && <div className="mt-2 space-y-2 text-[11px] text-zinc-400">
      <p>Localhost only. AI can seek, play/pause, toggle Adaptive Seams and capture this clip’s previews. Calibration edits auto-save; preview controls do not. Switching clips revokes access.</p>
      <input aria-label="MCP URL" readOnly value={connection.url} className="w-full rounded bg-zinc-900 p-1 font-mono" />
      <p>Client authentication: Bearer token</p>
      <input aria-label="MCP bearer token" readOnly type={reveal ? 'text' : 'password'} value={connection.token} className="w-full rounded bg-zinc-900 p-1 font-mono" />
      <div className="flex items-center justify-between gap-2">
        <button className="underline" onClick={() => setReveal(!reveal)}>{reveal ? 'Hide token' : 'Reveal token'}</button>
        <button onClick={() => void copyConfig()} disabled={pending || copyStatus === 'copying'}
          className="rounded bg-zinc-800 px-2 py-1 text-zinc-200 hover:bg-zinc-700 disabled:opacity-50">
          {copyStatus === 'copying' ? 'Copying…' : 'Copy MCP Config'}
        </button>
      </div>
      <p>Copies JSON with this session’s credentials and available tools.</p>
      <p role="status" aria-live="polite">
        {copyStatus === 'copied' ? 'MCP JSON copied to clipboard.' : copyStatus === 'error' ? 'Could not copy. Clipboard access is unavailable.' : ''}
      </p>
    </div>}
    {error && <p role="alert" className="mt-2 text-red-400">{error}</p>}
  </div>;
}
