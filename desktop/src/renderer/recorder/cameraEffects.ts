// Bundled MediaPipe models, loaded only for the requested effect.
// https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_segmenter/float16/1/selfie_segmenter.tflite
// https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/1/face_landmarker.task
import VisionWorker from './cameraWorker?worker'
import type { VisionRequest, VisionResult } from './cameraWorker'
import loaderUrl from '@mediapipe/tasks-vision/vision_wasm_module_internal.js?url'
import binaryUrl from '@mediapipe/tasks-vision/vision_wasm_module_internal.wasm?url'
import personUrl from './vision/selfie_segmenter.tflite?url'
import faceUrl from './vision/face_landmarker.task?url'
import { CameraGlPipeline, type DepthLayerSpec } from './cameraGl'
import { applyLutToThumbnail, looks, type CameraLook } from './cameraLut'

export { applyLutToThumbnail, looks, type CameraLook, type DepthLayerSpec }

export interface CameraEffects {
  look: CameraLook
  strength: number
  beautify: number
  smoothing: number
  tone: number
  lighting: number
  eyes: number
  glow: number
  lipTint: number
  teeth: number
  slim: number
  light: number
  background: 'None' | 'Blur' | 'Replace'
}

export const defaultCamera: CameraEffects = {
  look: 'Original',
  strength: 80,
  beautify: 0,
  smoothing: 65,
  tone: 45,
  lighting: 55,
  eyes: 50,
  glow: 30,
  lipTint: 25,
  teeth: 25,
  slim: 0,
  light: 0,
  background: 'None',
}

function surface(willReadFrequently = false) {
  return document.createElement('canvas').getContext('2d', { willReadFrequently })!
}

const absolute = (url: string) => new URL(url, document.baseURI).href

class Tracker {
  private worker?: Worker
  private sample = new OffscreenCanvas(1, 1)
  busy = false
  private timeout?: number
  result?: VisionResult

  constructor(private task: VisionRequest['task'], notify: (message: string) => void) {
    const fail = (reason: string) => {
      console.error('Camera tracking', task, reason)
      this.stop()
      notify(task === 'face' ? 'Beautify unavailable. Turn it off and on to retry.' :
        'Person detection unavailable. Turn background off and on to retry.')
    }
    try {
      this.worker = new VisionWorker()
    } catch (error) {
      fail(String(error))
      return
    }
    this.timeout = window.setTimeout(() => fail('No camera result within 15 seconds'), 15000)
    this.worker.onerror = event => fail(event.message)
    this.worker.onmessage = ({ data }: MessageEvent<VisionResult>) => {
      if (data.error) return fail(data.error)
      if (!this.result) {
        window.clearTimeout(this.timeout)
        notify('')
      }
      this.result = data
      this.busy = false
    }
  }

  update(source: HTMLVideoElement, timestamp: number) {
    if (!this.worker || this.busy) return
    const vw = source.videoWidth
    const vh = source.videoHeight
    if (vw <= 0 || vh <= 0) return
    const scale = Math.min(1, 384 / Math.max(vw, vh))
    const width = Math.max(1, Math.round(vw * scale))
    const height = Math.max(1, Math.round(vh * scale))
    if (this.sample.width !== width || this.sample.height !== height) {
      this.sample.width = width
      this.sample.height = height
    }
    this.sample.getContext('2d')!.drawImage(source, 0, 0, width, height)
    const frame = this.sample.transferToImageBitmap()
    const request: VisionRequest = {
      task: this.task, timestamp, frame,
      modelAssetPath: absolute(this.task === 'face' ? faceUrl : personUrl),
      wasm: { wasmLoaderPath: absolute(loaderUrl), wasmBinaryPath: absolute(binaryUrl) },
    }
    this.busy = true
    this.worker.postMessage(request, [frame])
  }

  stop() {
    window.clearTimeout(this.timeout)
    this.worker?.terminate()
    this.worker = undefined
    this.busy = false
    this.result = undefined
  }
}

export class CameraBackground {
  private gl = new CameraGlPipeline()
  // Lightweight 2D fallback surfaces used only when WebGL2 is unavailable or context-lost
  private mask = surface()
  private foreground = surface()
  private backdrop = surface()
  private person?: Tracker
  private face?: Tracker
  private lastVision = -Infinity
  private ready2d = false

  /** True when the WebGL2 pipeline handles full composite + 3D LUT + fill light in GPU. */
  get usesGpu(): boolean {
    return this.gl.available
  }

  track(task: VisionRequest['task'], notify: (message: string) => void) {
    notify(task === 'face' ? 'Starting Beautify…' : 'Finding people…')
    const tracker = new Tracker(task, notify)
    this[task] = tracker
    this.ready2d = false
    return () => {
      tracker.stop()
      this[task] = undefined
      this.ready2d = false
      notify('')
    }
  }

  get blurSource() {
    return this.ready2d ? this.backdrop.canvas : null
  }

  compose(
    video: HTMLVideoElement,
    fx: CameraEffects,
    backdropMedia?: HTMLImageElement | HTMLVideoElement | null,
    depthLayer?: DepthLayerSpec | null,
  ): HTMLVideoElement | HTMLCanvasElement | null {
    const segmented = fx.background !== 'None' || Boolean(depthLayer)
    const hasBeauty = fx.beautify > 0
    const hasGrade = fx.look !== 'Original' || fx.light > 0
    if (!segmented && !hasBeauty && !hasGrade) return video

    // Schedule non-blocking MediaPipe inference at ~30Hz while GPU renders every frame at 30-60fps
    const now = performance.now()
    if ((segmented || hasBeauty) && now - this.lastVision >= 32) {
      this.lastVision = now
      if (segmented) this.person?.update(video, now)
      if (hasBeauty) this.face?.update(video, now)
    }

    const mask = segmented ? this.person?.result?.mask : undefined
    const facePoints = hasBeauty ? this.face?.result?.face : undefined

    // Primary path: WebGL2 GPU pipeline (3D LUT, filmic fill light, bilateral beauty, joint-bilateral matte, disc bokeh, depth layer)
    if (this.gl.available) {
      const rendered = this.gl.render(video, fx, mask, facePoints, backdropMedia, depthLayer)
      if (rendered) return rendered
    }

    // Graceful 2D fallback if WebGL2 is unavailable or context is lost
    if (!segmented) return video
    if (!this.person) return null
    if (!mask) return null
    const w = video.videoWidth
    const h = video.videoHeight
    if (w <= 0 || h <= 0) return null
    if (this.foreground.canvas.width !== w || this.foreground.canvas.height !== h) {
      this.foreground.canvas.width = w
      this.foreground.canvas.height = h
      this.backdrop.canvas.width = Math.max(1, Math.round(w / 4))
      this.backdrop.canvas.height = Math.max(1, Math.round(h / 4))
    }
    this.backdrop.drawImage(video, 0, 0, this.backdrop.canvas.width, this.backdrop.canvas.height)
    const fg = this.foreground
    fg.globalCompositeOperation = 'source-over'
    fg.filter = 'none'
    fg.drawImage(video, 0, 0, w, h)
    if (this.mask.canvas.width !== mask.width || this.mask.canvas.height !== mask.height) {
      this.mask.canvas.width = mask.width
      this.mask.canvas.height = mask.height
    }
    this.mask.putImageData(mask, 0, 0)
    fg.save()
    fg.globalCompositeOperation = 'destination-in'
    fg.filter = 'blur(' + Math.max(1, w / mask.width * 0.6) + 'px)'
    fg.drawImage(this.mask.canvas, 0, 0, w, h)
    fg.restore()
    this.ready2d = true
    return this.foreground.canvas
  }

  dispose(): void {
    this.person?.stop()
    this.face?.stop()
    this.gl.dispose()
  }
}

/**
 * CSS filter approximation used only as a graceful fallback when WebGL2 is unavailable.
 * When WebGL2 is active, all color looks & fill light run via hardware 3D LUT in cameraGl.ts.
 */
export function cameraFilter(settings: CameraEffects): string {
  const p = settings.strength / 100
  const look = {
    Original: '',
    'Clean Portrait': `contrast(${1 + 0.06 * p}) saturate(${1 + 0.08 * p}) brightness(${1 + 0.03 * p})`,
    'Warm Film': `sepia(${0.28 * p}) contrast(${1 + 0.06 * p}) saturate(${1 + 0.14 * p})`,
    'Bright Pop': `brightness(${1 + 0.10 * p}) contrast(${1 + 0.10 * p}) saturate(${1 + 0.22 * p})`,
    'Soft Glow': `contrast(${1 - 0.12 * p}) brightness(${1 + 0.10 * p}) saturate(${1 - 0.08 * p})`,
    'Stage Neon': `contrast(${1 + 0.16 * p}) saturate(${1 + 0.40 * p})`,
    'Moody Noir': `grayscale(${p}) contrast(${1 + 0.24 * p})`,
  }[settings.look]
  return (look + (settings.light ? ` brightness(${1 + settings.light / 220})` : '')).trim() || 'none'
}
