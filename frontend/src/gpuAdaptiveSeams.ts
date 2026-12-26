import * as THREE from 'three';
import { solveSeam, smoothSeam, seamSceneChanged, type SeamHistory } from './adaptiveSeam.ts';

/** Fixed-size GPU readback only: 2 * 33 * 96 RGBA bytes at <= 5 Hz.
 * Source image projection and the final blending stay in fusionStitch.glsl. */
export class GpuAdaptiveSeams {
    readonly rows = 96;
    readonly columns = 33;
    private target = new THREE.WebGLRenderTarget(this.columns, this.rows, { depthBuffer: false, stencilBuffer: false });
    private pixels = new Uint8Array(this.columns * this.rows * 4);
    private data = new Uint8Array(this.rows * 4).fill(128);
    readonly texture = new THREE.DataTexture(this.data, 1, this.rows, THREE.RGBAFormat);
    private history: (SeamHistory | undefined)[] = [];
    private previousPixels: (Uint8Array | undefined)[] = [];
    private lastTime = NaN;
    private revision = -1;

    constructor() {
        this.texture.minFilter = this.texture.magFilter = THREE.LinearFilter;
        this.texture.generateMipmaps = false;
        this.texture.needsUpdate = true;
    }

    reset() { this.history = []; this.previousPixels = []; this.lastTime = NaN; }

    update(renderer: THREE.WebGLRenderer, scene: THREE.Scene, camera: THREE.Camera,
        material: THREE.ShaderMaterial, time: number, revision: number): void {
        if (revision !== this.revision) { this.reset(); this.revision = revision; }
        if (Number.isFinite(this.lastTime) && time >= this.lastTime && time - this.lastTime < .2) return;
        const uniforms = material.uniforms;
        const range = uniforms.uSeamSearchRad.value as number;
        const saved = { mode: uniforms.uMode.value, guides: uniforms.uSeamGuides.value,
            markers: uniforms.uAlignmentMarkers.value, adaptive: uniforms.uAdaptiveSeam.value, target: renderer.getRenderTarget() };
        const nextHistory: SeamHistory[] = [];
        const nextPixels: Uint8Array[] = [];
        try {
            uniforms.uMode.value = 4;
            uniforms.uSeamGuides.value = false;
            uniforms.uAlignmentMarkers.value = false;
            uniforms.uAdaptiveSeam.value = false;
            renderer.setRenderTarget(this.target);
            for (let seam = 0; seam < 2; seam++) {
                uniforms.uSeamAnalysisSign.value = seam === 0 ? -1 : 1;
                renderer.render(scene, camera);
                renderer.readRenderTargetPixels(this.target, 0, 0, this.columns, this.rows, this.pixels);
                const costs = Float32Array.from({ length: this.columns * this.rows }, (_, i) => this.pixels[i * 4 + 1] > 127 ? this.pixels[i * 4] / 255 : Infinity);
                const old = this.history[seam];
                const continuous = old && time >= old.time && time - old.time <= .75
                    && !seamSceneChanged(this.previousPixels[seam], this.pixels) ? old : undefined;
                const path = solveSeam({ width: this.columns, height: this.rows, costs }, range, continuous?.offsets);
                nextHistory.push(smoothSeam(path, time, continuous));
                nextPixels.push(this.pixels.slice());
            }
            for (let row = 0; row < this.rows; row++) {
                for (let seam = 0; seam < 2; seam++) this.data[row * 4 + seam] = Math.round((nextHistory[seam].offsets[row] / range * .5 + .5) * 255);
                this.data[row * 4 + 3] = 255;
            }
            this.history = nextHistory;
            this.previousPixels = nextPixels;
            this.lastTime = time;
            this.texture.needsUpdate = true;
        } finally {
            uniforms.uMode.value = saved.mode;
            uniforms.uSeamGuides.value = saved.guides;
            uniforms.uAlignmentMarkers.value = saved.markers;
            uniforms.uAdaptiveSeam.value = saved.adaptive;
            renderer.setRenderTarget(saved.target);
        }
    }

    dispose() { this.target.dispose(); this.texture.dispose(); }
}
