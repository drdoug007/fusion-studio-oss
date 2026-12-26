export type McpPreviewImage = {
  view: 'front' | 'back' | 'stitched';
  width: number;
  height: number;
  sourceTimeSec: number;
  data: string;
};
export type McpPreviewCapture = { images: McpPreviewImage[]; adaptiveSeamPreview?: boolean };

// Fixed limits match McpPreview.java; the AI cannot request larger captures.
export function boundedPreviewSize(width: number, height: number): [number, number] {
  if (!Number.isFinite(width) || !Number.isFinite(height) || width < 1 || height < 1) {
    throw new Error('Preview video is not ready');
  }
  const scale = Math.min(1, 640 / width, 640 / height);
  return [Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale))];
}

export function previewJpeg(canvas: HTMLCanvasElement): string {
  for (const quality of [0.85, 0.65, 0.45]) {
    const url = canvas.toDataURL('image/jpeg', quality);
    if (!url.startsWith('data:image/jpeg;base64,')) throw new Error('JPEG encoding unavailable');
    const data = url.slice('data:image/jpeg;base64,'.length);
    if (data.length <= 512 * 1024) return data;
  }
  throw new Error('Preview exceeds the capture size limit');
}
