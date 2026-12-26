# Local AI control through MCP

Select a clip, then enable **AI control · MCP** in the sidebar. Add the displayed
URL to an MCP client that supports Streamable HTTP and an `Authorization: Bearer
<TOKEN>` header. Reveal the token to copy it into the client's secret settings.
**Copy MCP Config** copies JSON containing an `mcpServers.fusionstudio` HTTP
connection (URL and Authorization header), plus a `fusionStudio` section describing
the available tools, selected-clip scope, and restrictions. The latter is
informational metadata; clients that only accept server configurations can use
just the `mcpServers` section. Clipboard export includes the bearer credentials.

The URL and token change each time access is enabled. No connection is enabled
at startup, and tokens are kept in memory only.

The initial tools are:

- `get_state`: selected clip identifier, bounded calibration values, busy status,
  and the last command result. `state.lensModel` reports `selected`, `effective`,
  `metadataAvailable`, `metadataUsable`, `maxFovDeg` and `experimental`. This makes
  a nominal fallback visible when a saved metadata selection cannot be rendered.
- `capture_previews`: returns labeled MCP image blocks for the current Front,
  Back, and complete equirectangular stitched view, with source timestamps and
  the calibration used. Front/Back are raw preview pixels; stitched includes the
  current calibration and stabilization. Guides and markers are excluded.
  Playback and viewport settings are preserved. Keep the app visible and wait
  for videos to load and finish seeking. Captures time out after four seconds.
- `set_lens_mode`: `{"mode":"nominal"}` selects the equidistant model;
  `{"mode":"metadata_radial"}` selects the experimental normalized metadata
  polynomial. Metadata mode requires a usable profile at the current FOV. The
  backend checks availability before queuing, and the frontend rechecks the
  latest profile before applying. Switching back to nominal is always supported
  when the app is ready. This changes only the lens model and auto-saves it for
  the selected clip. Confirm `lastCommandResult.applied` before capturing.
- `set_calibration`: patch FOV, feather, Back yaw/pitch/roll, independent Front/Back
  timing offsets, and Front/Back exposure gains within the app's slider limits.
  While metadata mode is selected, FOV changes must remain within its domain.
  Use `set_lens_mode` for model selection; numeric `lensMode` patches are not
  accepted by `set_calibration`.
  Changes are queued and auto-save through the existing per-clip calibration
  workflow. Poll `get_state` to confirm `lastCommandResult.applied`.

The AI controls the selected clip only. Switching clips or opening another folder
revokes access. Disable the toggle to revoke immediately. A disconnected frontend
stops accepting tools after five seconds and expires the listener after ten.
Only one calibration command may wait in the queue; commands older than five
seconds are rejected by the frontend.

No tools accept paths, URLs, filenames, shell commands, or export destinations.
MCP cannot open folders, import files, read file contents, run programs, or export.
Only current preview images can be shared through `capture_previews`; arbitrary
files and screenshots outside the viewport are inaccessible. Calibration saving is limited to the
normal app workflow for the user-selected clip. Use the app to choose footage
and inspect the result of changes.

The MCP listener binds to literal `127.0.0.1` with an ephemeral port. It requires a
fresh random bearer capability, validates Host, and rejects browser Origin
headers. The app's broader HTTP API requires a separate private UI capability;
an MCP token cannot authorize it. MCP JSON requests are limited to 64 KiB and nesting
to 16 levels. The separate authenticated UI capture bridge accepts at most 2 MiB.
Front/Back images fit within 640×640; stitched is 1280×640. Each JPEG is capped at
512 KiB of base64. Captures exist in memory only for the pending response and
are cleared on completion, timeout, or revocation; they are never saved to disk.
The server serializes captures and calibration commands so they cannot overlap. This is capability isolation within FusionStudio, not an operating
system sandbox for an AI client that already has independent filesystem or shell
access. Give the token only to a trusted client.

For external-sidecar frontend development, set `VITE_SIDECAR_PORT` and
`VITE_SIDECAR_TOKEN` to the port and `UI_AUTH` value printed by that process. This
UI credential grants broader app access; never give it to the MCP client or commit
it into configuration. Normal Tauri startup supplies it automatically.

Verification without the GUI: the native Maven build runs `McpServerTest`, covering
credential separation, invalid paths/controls, protocol initialization, scope
redaction, queued commands, token rotation, Origin rejection, and revocation.

A seam inspection workflow: call `capture_previews`, inspect both seams, make a
small bounded `set_calibration` adjustment, confirm its command result through
`get_state`, then capture again. The model should compare the before/after images
and revert changes that do not improve alignment. Capture itself never changes
calibration. Existing export and Auto-Align capture paths are unchanged.

For lens-model comparison: save the starting `state.lensModel.selected`, capture
both modes at the same paused source time, and restore the starting mode if
there is no clear improvement at both seams. Metadata radial remains experimental;
selecting it does not apply the unverified factory centers or extrinsics.
**Copy MCP Config** includes this tool and current lens-model availability.

`set_lens_mode` also accepts `metadata_absolute` (experimental, mode `2`). This
uses the fixed capture-pixel candidate validated numerically on clip 0640,
including vertical centers and factory Back rotation. Availability is reported
as `state.lensModel.absoluteMetadataUsable`; incomplete geometry or unsupported
FOV rejects the command. Absolute FOV sets cutoff only. Nominal remains the
default, and mode `1` retains the normalized radial convention. Compare both
seams at the same paused time and restore the starting mode if it is worse.

Stitched capture metadata now includes `adaptiveSeamPreview`. A true value means
the user enabled experimental adaptive preview blending; it does not change the
lens projection or imply that exports use that path. Auto-Align diagnostics keep
fixed seams. MCP does not gain filesystem or export access.

## Selected-clip preview controls

`set_preview` accepts only `timeSec`, `playing`, and `adaptiveSeams`. These affect
the current preview, do not auto-save calibration, and cannot open files, choose
another clip, change sync offsets or affect exports. Numeric times must be finite,
nonnegative and strictly inside the current clip duration. Unknown fields and
incorrect boolean types are rejected by both the server and frontend. Adaptive
enablement requires the available Metadata absolute preview. Busy/stale commands
are rejected; changing clip/folder revokes access, including folders containing a
different clip with the same numeric ID.

`get_state` includes `state.preview`: time/duration in seconds, readiness,
seeking/playback flags, adaptive availability, requested state and actual active
state. The bridge publishes only those fields, never preview file paths.

For a reproducible paused comparison:

1. Save starting preview and calibration state using `get_state`.
2. Call `set_preview({"timeSec":180,"playing":false,"adaptiveSeams":false})`.
   A seek always pauses both sources using their existing independent sync values.
3. Confirm the command succeeded and `preview.seeking` is false before capturing.
4. Capture fixed seams, call `set_preview({"adaptiveSeams":true})`, then confirm
   `preview.adaptiveActive` and capture the same paused time again.
5. Repeat at supported times inside the reported duration. To inspect motion,
   call `set_preview({"playing":true})` separately, then pause after observing.
   A combined seek-and-play command is rejected so clients cannot race decoding.
6. Restore the starting preview mode/time/playback when finished unless asked
   to keep an improvement. Sparse still captures alone cannot prove absence of
   frame-to-frame flicker.

Playback start failures/timeouts pause both sources. These controls are included
in **Copy MCP Config** after restarting the rebuilt sidecar and enabling MCP again.
