// UI capability stays in memory and is sent only to the pinned sidecar origin.
let sidecarOrigin = '';
let uiToken = '';
export function configureSidecar(origin: string, token: string) {
  sidecarOrigin = new URL(origin).origin;
  uiToken = token;
}
export function sidecarFetch(input: string, init?: RequestInit): Promise<Response> {
  if (!uiToken || new URL(input).origin !== sidecarOrigin) {
    return Promise.reject(new Error('Sidecar authentication is unavailable'));
  }
  const headers = new Headers(init?.headers);
  headers.set('X-Fusion-UI-Token', uiToken);
  return fetch(input, { ...init, headers, redirect: 'error' });
}
