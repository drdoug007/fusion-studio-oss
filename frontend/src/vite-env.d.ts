/// <reference types="vite/client" />

interface ImportMetaEnv {
  /** Optional: point the frontend at an already-running sidecar (fast dev mode). */
  readonly VITE_SIDECAR_PORT?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}