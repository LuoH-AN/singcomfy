import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import brandIconUrl from '../../../build/icons/64x64.png'
import type { ExportAspectRatio, PipCorner, RecorderLayout, VisualizerPalette } from '@shared/types'
import {
  createAudioBufferFromStem,
  createReverbBank,
  preset,
  startMixPlayback,
  type LiveMixHandle,
  type MixSettings,
  type ReverbBank,
} from '../recorder/mixEngine'
import { applyCustomPreset, suggest } from '../recorder/smartMix'
import { findCustomPreset, isBuiltInStyle, isCustomStyle } from '../recorder/mixPresets'
import {
  ASPECT_RATIO_OPTIONS,
  PIP_CORNER_OPTIONS,
  RECORDING_STYLE_OPTIONS,
  exportRecordedTake,
  getAspectDimensions,
  isSameOutputConfig,
  renderCompositorFrame,
  type OutputStyleConfig,
  type RecordedTake,
} from '../recorder/recorderEngine'
import { CameraBackground, defaultCamera } from '../recorder/cameraEffects'
import { VISUALIZER_OPTIONS, VISUALIZER_PALETTES, type VisualizerStyle } from '../recorder/visualizers'
import { OfflineSpectrumAnalyzer } from '../recorder/fft'
import { cameraTiming } from '../recorder/profiles'
import { StudioMixer, StemTimeline, useLevels } from './StudioMixer'
import { Icon } from './Icons'
import { RangeSlider } from './RangeSlider'
import { fmtSec } from './SoundStudioDock'

interface RecorderReviewModalProps {
  checkResult?: (mix: MixSettings) => void
  take: RecordedTake
  onClose: () => void
  onToast: (message: string, tone?: 'info' | 'warning' | 'error', savedPath?: string) => void
}

// Each queued job owns a copy of encoded packets after review closes.
let exportQueue = Promise.resolve()

export function RecorderReviewModal({
  take,
  checkResult,
  onClose,
  onToast,
}: RecorderReviewModalProps): React.ReactElement {
  const levels = useLevels(take)
  const resolvedSelection = (() => {
    const raw = take.style ?? 'Studio Pop'
    if (isCustomStyle(raw)) return findCustomPreset(raw) ? raw : 'Studio Pop'
    return isBuiltInStyle(raw) ? raw : 'Studio Pop'
  })()
  const [initialAutoApplied] = useState(() => !checkResult && resolvedSelection !== 'Raw' && levels.voice.active > -52)
  const [mix, setMix] = useState<MixSettings>(() => {
    const profile = take.setup?.profile
    const camera = take.setup?.camera
    const syncOffsetMs = profile?.vocal?.ms ?? (
      !checkResult && resolvedSelection !== 'Raw' && take.listeningMode === 'headphones' && levels.sync != null
        ? levels.sync
        : 0
    )
    const audioOffsetMs = cameraTiming(profile, camera)?.ms ?? 0

    if (!checkResult && resolvedSelection !== 'Raw' && levels.voice.active > -52) {
      const custom = findCustomPreset(resolvedSelection)
      const auto = custom
        ? applyCustomPreset(custom, take.listeningMode, levels.voice, levels.music, undefined, syncOffsetMs)
        : suggest(
            isBuiltInStyle(resolvedSelection) ? resolvedSelection : 'Studio Pop',
            take.listeningMode,
            levels.voice,
            levels.music,
            undefined,
            syncOffsetMs,
          )
      auto.syncOffsetMs = syncOffsetMs
      auto.audioOffsetMs = audioOffsetMs
      return auto
    }
    const initial = preset(isBuiltInStyle(resolvedSelection) ? resolvedSelection : 'Raw', take.listeningMode)
    if (take.checkedLevel !== undefined && checkResult === undefined) initial.vocalVolume = take.checkedLevel
    initial.syncOffsetMs = syncOffsetMs
    initial.audioOffsetMs = audioOffsetMs
    return initial
  })

  // Post-record recording video style, aspect ratio, visualizer, palette & PiP corner state
  const [outputConfig, setOutputConfig] = useState<OutputStyleConfig>(() => ({ ...take.originalConfig }))
  const isModified = !checkResult && !isSameOutputConfig(outputConfig, take.originalConfig)
  const hasCameraSource = Boolean(take.cameraPreviewUrl)
  const hasKaraokeSource = Boolean(take.karaokePreviewUrl)
  const canUseStyle = useCallback((id: RecorderLayout): boolean => {
    if (id === take.originalConfig.layout) return true
    if (id === 'visualizer' || id === 'vinyl_card') return true
    if (id === 'camera' || id === 'depth_layer') return hasCameraSource
    // split, floating_card, corner_pip work whenever at least camera or karaoke was captured
    return hasCameraSource || hasKaraokeSource
  }, [take.originalConfig.layout, hasCameraSource, hasKaraokeSource])

  const [original, setOriginal] = useState(false)
  const [loop, setLoop] = useState(!!checkResult)
  const [playing, setPlaying] = useState(false)
  const [currentTime, setCurrentTime] = useState(0)
  const [exporting, setExporting] = useState(false)
  const [depthStatus, setDepthStatus] = useState('')

  const videoRef = useRef<HTMLVideoElement | null>(null)
  const camVideoRef = useRef<HTMLVideoElement | null>(null)
  const karVideoRef = useRef<HTMLVideoElement | null>(null)
  const previewCanvasRef = useRef<HTMLCanvasElement | null>(null)
  const brandImgRef = useRef<HTMLImageElement | null>(null)
  const backdropMediaRef = useRef<HTMLImageElement | HTMLVideoElement | null>(null)
  const reviewBg = useMemo(() => new CameraBackground(), [])
  const audioCtxRef = useRef<AudioContext | null>(null)
  const vocalBufRef = useRef<AudioBuffer | null>(null)
  const backingBufRef = useRef<AudioBuffer | null>(null)
  const reverbBankRef = useRef<ReverbBank | null>(null)
  const mixHandleRef = useRef<LiveMixHandle | null>(null)
  const speed = useRef(1)
  const [slow, setSlow] = useState(false)
  const generation = useRef(0)
  const requested = useRef(false)
  const audioStartRef = useRef(0)
  const mixRef = useRef(mix)
  const audition = useRef(mix)
  const currentTimeRef = useRef(currentTime)
  currentTimeRef.current = currentTime
  const outputConfigRef = useRef(outputConfig)
  outputConfigRef.current = outputConfig

  const aspectDims = getAspectDimensions(outputConfig.aspectRatio)
  const useRecomposePreview = !checkResult && isModified

  // Preload brand icon & optional backdrop snapshot from capture
  useEffect(() => {
    const img = new Image()
    img.src = brandIconUrl
    brandImgRef.current = img

    if (take.backdropSnapshotUrl) {
      if (take.backdropSnapshotType === 'video') {
        const vid = document.createElement('video')
        vid.src = take.backdropSnapshotUrl
        vid.muted = true
        vid.loop = true
        vid.playsInline = true
        void vid.play().catch(() => {})
        backdropMediaRef.current = vid
      } else {
        const bImg = new Image()
        bImg.src = take.backdropSnapshotUrl
        backdropMediaRef.current = bImg
      }
    }
    return () => {
      if (backdropMediaRef.current instanceof HTMLVideoElement) {
        backdropMediaRef.current.pause()
        backdropMediaRef.current.removeAttribute('src')
        backdropMediaRef.current.load()
      }
      backdropMediaRef.current = null
    }
  }, [take.backdropSnapshotUrl, take.backdropSnapshotType])

  // Track person matte live when previewing Depth Layer post-record
  const needLiveDepth = useRecomposePreview && outputConfig.layout === 'depth_layer' && hasCameraSource
  useEffect(() => {
    if (!needLiveDepth) return
    return reviewBg.track('person', setDepthStatus)
  }, [needLiveDepth, reviewBg])
  useEffect(() => () => reviewBg.dispose(), [reviewBg])

  // Prepare Web Audio context, decoded stem buffers, and studio reverb bank once for this take
  useEffect(() => {
    const ctx = new AudioContext()
    audioCtxRef.current = ctx
    vocalBufRef.current = take.vocalStem ? createAudioBufferFromStem(ctx, take.vocalStem) : null
    backingBufRef.current = take.backingStem ? createAudioBufferFromStem(ctx, take.backingStem) : null
    reverbBankRef.current = createReverbBank(ctx)

    return () => {
      mixHandleRef.current?.stop()
      mixHandleRef.current = null
      void ctx.close().catch(() => {})
      audioCtxRef.current = null
    }
  }, [take])

  // Render live re-composed preview canvas whenever style/aspect/visualizer/palette differs from original
  const previewAnalyzer = useMemo(() => new OfflineSpectrumAnalyzer(48000, 1024, 28), [])
  useEffect(() => {
    if (!useRecomposePreview) return
    let rafId = 0
    let lastTs = performance.now()

    const drawLoop = (now: number): void => {
      const canvas = previewCanvasRef.current
      if (canvas) {
        const ctx = canvas.getContext('2d')
        if (ctx) {
          const dtSec = Math.max(0.016, Math.min(0.08, (now - lastTs) / 1000))
          lastTs = now
          const t = currentTimeRef.current
          const cfg = outputConfigRef.current

          // Compute real FFT spectrum from stems for live visualizer / vinyl preview
          const vStem = take.vocalStem
          const bStem = take.backingStem
          const sampleRate = bStem?.sampleRate ?? vStem?.sampleRate ?? 48000
          const centerSample = Math.round(t * sampleRate)
          const leftArr = bStem?.left ?? vStem?.left ?? new Float32Array(1024)
          const rightArr = bStem?.right ?? vStem?.right ?? null
          const spec = previewAnalyzer.analyzeWindow(leftArr, rightArr, centerSample, dtSec)

          const camEl = camVideoRef.current
          const karEl = karVideoRef.current
          renderCompositorFrame(ctx, {
            layout: cfg.layout,
            aspectRatio: cfg.aspectRatio,
            pipCorner: cfg.pipCorner,
            showWatermark: cfg.showWatermark,
            showTitle: cfg.showTitle,
            songTitle: cfg.songTitle,
            effects: defaultCamera,
            background: reviewBg,
            cameraVideo: camEl,
            cameraFrame: cfg.layout !== 'depth_layer' && camEl && camEl.readyState >= 2 ? camEl : undefined,
            cameraFrameWidth: camEl?.videoWidth,
            cameraFrameHeight: camEl?.videoHeight,
            cameraAlreadyMirrored: false,
            karaokeVideo: karEl,
            karaokeFrame: karEl && karEl.readyState >= 2 ? karEl : undefined,
            karaokeFrameWidth: karEl?.videoWidth,
            karaokeFrameHeight: karEl?.videoHeight,
            karaokeCrop: null,
            backdropMedia: backdropMediaRef.current,
            visualizerStyle: cfg.visualizerStyle,
            visualizerPalette: cfg.visualizerPalette,
            visualizerBins: spec.bins,
            visualizerPeaks: spec.peaks,
            bassEnergy: spec.bass,
            timeSec: t,
            durationSec: take.durationSec,
            progressSec: t,
            brandIcon: brandImgRef.current,
          })
        }
      }
      rafId = requestAnimationFrame(drawLoop)
    }

    rafId = requestAnimationFrame(drawLoop)
    return () => cancelAnimationFrame(rafId)
  }, [useRecomposePreview, take, previewAnalyzer, reviewBg])

  const stopAudio = useCallback(() => {
    mixHandleRef.current?.stop()
    mixHandleRef.current = null
    if (videoRef.current) videoRef.current.playbackRate = 1
    if (camVideoRef.current) camVideoRef.current.pause()
    if (karVideoRef.current) karVideoRef.current.pause()
  }, [])

  const syncAudio = useCallback(() => {
    const ctx = audioCtxRef.current
    const video = videoRef.current
    if (!ctx || ctx.state !== 'running' || !video || video.paused || video.ended ||
        video.seeking || video.readyState < HTMLMediaElement.HAVE_FUTURE_DATA) return
    if (mixHandleRef.current || !requested.current) return
    const offsetSec = video.currentTime
    const start = ctx.currentTime - offsetSec / speed.current
    audioStartRef.current = start
    mixHandleRef.current = startMixPlayback(
      ctx,
      vocalBufRef.current,
      backingBufRef.current,
      audition.current,
      ctx.destination,
      offsetSec,
      reverbBankRef.current ?? undefined,
      undefined,
      levels.voice.curve,
      speed.current,
    )
    if (camVideoRef.current) {
      camVideoRef.current.currentTime = offsetSec
      void camVideoRef.current.play().catch(() => {})
    }
    if (karVideoRef.current) {
      karVideoRef.current.currentTime = offsetSec
      void karVideoRef.current.play().catch(() => {})
    }
  }, [levels.voice.curve])

  const compare = useCallback(() => {
    const nextOriginal = !original
    audition.current = nextOriginal
      ? {
          ...preset('Raw', take.listeningMode),
          syncOffsetMs: mixRef.current.syncOffsetMs,
          audioOffsetMs: mixRef.current.audioOffsetMs,
        }
      : mixRef.current
    setOriginal(nextOriginal)
    stopAudio()
    syncAudio()
  }, [original, stopAudio, syncAudio, take.listeningMode])

  const transport = useCallback(async (target: number, resume: boolean) => {
    const video = videoRef.current
    const ctx = audioCtxRef.current
    if (!video || !ctx) return
    const id = ++generation.current
    requested.current = resume
    video.pause()
    stopAudio()
    setPlaying(resume)
    const time = Math.max(0, Math.min(take.durationSec, target))
    setCurrentTime(time)
    try {
      if (resume) await ctx.resume()
      if (generation.current !== id) return
      video.currentTime = time
      if (camVideoRef.current) camVideoRef.current.currentTime = time
      if (karVideoRef.current) karVideoRef.current.currentTime = time
      while (video.seeking || video.readyState < HTMLMediaElement.HAVE_CURRENT_DATA) {
        await new Promise(requestAnimationFrame)
        if (generation.current !== id || video !== videoRef.current) return
        if (video.error) throw video.error
      }
      video.playbackRate = speed.current
      if (resume) await video.play()
    } catch {
      if (generation.current !== id) return
      requested.current = false
      setPlaying(false)
      onToast('Could not play the recording preview.', 'error')
    }
  }, [stopAudio, take.durationSec, onToast])

  const togglePlay = () => {
    const resume = !requested.current
    void transport(resume && currentTime >= take.durationSec - .15 ? 0 : currentTime, resume)
  }
  const handleSeek = (time: number) => void transport(time, requested.current)

  useEffect(() => {
    if (!playing) return
    let frame = 0
    const tick = () => {
      const ctx = audioCtxRef.current
      const video = videoRef.current
      if (ctx && video && mixHandleRef.current && !video.seeking && !video.paused) {
        const output = ctx.getOutputTimestamp().contextTime ?? ctx.currentTime
        const position = Math.max(0, (output - audioStartRef.current) * speed.current)
        const drift = video.currentTime - position
        setCurrentTime(position)
        if (Math.abs(drift) > .18 && position > 0 && output > 0) void transport(position, true)
        else video.playbackRate = speed.current * Math.max(.93, Math.min(1.07, 1 - drift))
      }
      frame = requestAnimationFrame(tick)
    }
    frame = requestAnimationFrame(tick)
    return () => cancelAnimationFrame(frame)
  }, [playing, transport])

  const updateMix = useCallback((partial: Partial<MixSettings>, restartForSync = false) => {
    const next = { ...mixRef.current, ...partial }
    mixRef.current = next
    const comparing = audition.current !== mixRef.current && original
    audition.current = next
    setOriginal(false)
    setMix(next)
    if (playing) {
      if (restartForSync || comparing) {
        stopAudio()
        syncAudio()
      } else {
        mixHandleRef.current?.update(next)
      }
    }
  }, [original, playing, stopAudio, syncAudio])

  const updateOutput = useCallback((partial: Partial<OutputStyleConfig>) => {
    setOutputConfig((prev) => ({ ...prev, ...partial }))
  }, [])

  const handleExport = useCallback(async () => {
    if (exporting) return
    setExporting(true)
    try {
      if (videoRef.current) {
        generation.current++
        requested.current = false
        videoRef.current.pause()
        stopAudio()
        setPlaying(false)
      }
      const cfg = outputConfigRef.current
      const name = (cfg.songTitle || take.songTitle) ? `${cfg.songTitle || take.songTitle} - SingComfy` : 'singcomfy-cover'
      const recorder = window.singcomfy.recorder
      const { saveId, error } = await recorder.chooseDestination(name)
      if (error) throw new Error(error)
      if (saveId === undefined) return
      const settings = mixRef.current
      const recompose = !isSameOutputConfig(cfg, take.originalConfig)
      const backdropMedia = backdropMediaRef.current
      const brandIcon = brandImgRef.current

      exportQueue = exportQueue.then(async () => {
        const data = await exportRecordedTake(take, settings, levels.voice.curve, cfg, {
          backdropMedia,
          brandIcon,
          background: null,
        }).catch(async (err) => {
          await recorder.finishSave(saveId, null)
          throw err
        })
        const result = await recorder.finishSave(saveId, data)
        if (result.error) throw new Error(result.error)
        onToast(`Saved ${name}`, 'info', result.filePath)
      }).catch((err) => {
        onToast(`${name} · ${err instanceof Error ? err.message : 'Export failed.'}`, 'error')
      })
      onToast(
        recompose
          ? 'Re-composing video style & saving in the background…'
          : 'Saving in the background. You can record again.',
        'info',
      )
      onClose()
    } catch (err) {
      onToast(err instanceof Error ? err.message : 'Export failed.', 'error')
    } finally {
      setExporting(false)
    }
  }, [exporting, onClose, onToast, stopAudio, take, levels.voice.curve])

  const previewScale = Math.min(360 / aspectDims.width, 480 / aspectDims.height)
  const previewW = Math.round(aspectDims.width * previewScale)
  const previewH = Math.round(aspectDims.height * previewScale)

  return (
    <div className="rec-review-backdrop" role="dialog" aria-modal="true" aria-label="Review and mix recording">
      <div className="rec-review-modal">
        <div className="rec-review-header">
          <div>
            <h2>Review &amp; Mix</h2>
            <p className="rec-review-sub">
              {outputConfig.songTitle || take.songTitle || 'Untitled Cover'} · {fmtSec(take.durationSec)} · {aspectDims.width}×{aspectDims.height}
            </p>
          </div>
          <button type="button" className="icon-btn" aria-label="Close review" onClick={onClose}>
            <Icon name="close" />
          </button>
        </div>

        <div className="rec-review-grid">
          <div className="rec-review-stage">
            <div
              className="rec-review-phone"
              style={{
                aspectRatio: `${aspectDims.width} / ${aspectDims.height}`,
                maxInlineSize: aspectDims.width > aspectDims.height ? '360px' : undefined,
              }}
              onClick={() => void togglePlay()}
            >
              <video
                ref={videoRef}
                src={take.previewVideoUrl}
                muted
                playsInline
                className="rec-review-video"
                style={useRecomposePreview ? { position: 'absolute', opacity: 0, pointerEvents: 'none', width: 1, height: 1 } : undefined}
                onPlay={() => setPlaying(true)}
                onPlaying={syncAudio}
                onSeeking={stopAudio}
                onSeeked={syncAudio}
                onWaiting={stopAudio}
                onPause={stopAudio}
                onEnded={() => void transport(0, loop)}
              />
              {take.cameraPreviewUrl ? (
                <video ref={camVideoRef} src={take.cameraPreviewUrl} muted playsInline style={{ display: 'none' }} />
              ) : null}
              {take.karaokePreviewUrl ? (
                <video ref={karVideoRef} src={take.karaokePreviewUrl} muted playsInline style={{ display: 'none' }} />
              ) : null}
              {useRecomposePreview ? (
                <canvas
                  ref={previewCanvasRef}
                  width={previewW}
                  height={previewH}
                  className="rec-review-video"
                />
              ) : null}
            </div>

            <StemTimeline
              levels={levels}
              mix={audition.current}
              durationSec={take.durationSec}
              progress={Math.min(1, currentTime / take.durationSec)}
              seek={(fraction) => handleSeek(fraction * take.durationSec)}
            />
            <div className="rec-review-transport">
              <button
                type="button"
                className="icon-btn"
                aria-label={playing ? 'Pause preview' : 'Play preview'}
                onClick={() => void togglePlay()}
              >
                <Icon name={playing ? 'pause' : 'play'} />
              </button>
              <span className="mono rec-time">{fmtSec(currentTime)}</span>
              <RangeSlider
                min={0}
                max={Math.max(0.1, take.durationSec)}
                step={0.05}
                value={currentTime}
                ariaLabel="Seek preview"
                onChange={handleSeek}
              />
              <span className="mono rec-time">{fmtSec(take.durationSec)}</span>
            </div>
            <div className="rec-nudge-row">
              <button className="mini-chip" onClick={() => handleSeek(currentTime - 5)}>−5s</button>
              <button className="mini-chip" aria-pressed={loop} onClick={() => setLoop(!loop)}>Loop take</button>
              <button className="mini-chip" onClick={() => handleSeek(currentTime + 5)}>+5s</button>
            </div>
          </div>

          <div className="rec-review-mixer">
            {checkResult ? <>
              <strong>{take.songTitle} · Adjust manually</strong>
              {take.setup?.camera && <button className="mini-chip" onClick={() => {
                speed.current = slow ? 1 : .5
                setSlow(!slow)
                handleSeek(currentTime)
              }}>{slow ? 'Normal speed' : 'Slow motion'}</button>}
              {(['syncOffsetMs', 'audioOffsetMs'] as const).map(k => (k === 'audioOffsetMs' && !take.setup?.camera) || (k === 'syncOffsetMs' && !take.backingStem) ? null :
                <label key={k}>{k === 'syncOffsetMs' ? 'Vocal sync' : 'Audio/video sync'} · {mix[k]} ms
                  <RangeSlider ariaLabel={k} min={-1000} max={1000} value={mix[k]} onChange={v => updateMix({ [k]: v }, true)} />
                </label>)}
              <button className="btn primary" onClick={() => checkResult(mix)}>Use timing</button>
              <button className="mini-chip" onClick={onClose}>Retry</button>
            </> : <>
              {/* Post-record Video Style, Aspect Ratio & Visualizer Switcher */}
              <div className="rec-review-style-box">
                <div className="rack-card-head">
                  <span className="rack-label">Video Style &amp; Format</span>
                  <div className="rec-aspect-strip" role="group" aria-label="Export aspect ratio">
                    {ASPECT_RATIO_OPTIONS.map((opt) => (
                      <button
                        key={opt.id}
                        type="button"
                        className="rec-mini-seg"
                        aria-pressed={outputConfig.aspectRatio === opt.id}
                        disabled={exporting}
                        onClick={() => updateOutput({ aspectRatio: opt.id as ExportAspectRatio })}
                      >
                        {opt.label}
                      </button>
                    ))}
                  </div>
                </div>

                <div className="rec-style-strip wrap" role="group" aria-label="Output recording style">
                  {RECORDING_STYLE_OPTIONS.map((opt) => {
                    const available = canUseStyle(opt.id)
                    return (
                      <button
                        key={opt.id}
                        type="button"
                        className="rec-style-chip"
                        aria-pressed={outputConfig.layout === opt.id}
                        disabled={!available || exporting}
                        title={available ? opt.label : `${opt.label} requires captured camera/karaoke source`}
                        onClick={() => updateOutput({ layout: opt.id })}
                      >
                        {opt.label}
                      </button>
                    )
                  })}
                </div>

                <div className="rec-palette-row">
                  <div className="rec-palette-swatches" role="group" aria-label="Color palette">
                    {VISUALIZER_PALETTES.map((pal) => (
                      <button
                        key={pal.id}
                        type="button"
                        className="rec-palette-dot"
                        aria-label={`${pal.label} palette`}
                        aria-pressed={outputConfig.visualizerPalette === pal.id}
                        title={pal.label}
                        style={{ background: pal.swatch }}
                        onClick={() => updateOutput({ visualizerPalette: pal.id as VisualizerPalette })}
                      />
                    ))}
                  </div>

                  {outputConfig.layout === 'corner_pip' ? (
                    <div className="rec-corner-strip" role="group" aria-label="PiP corner">
                      {PIP_CORNER_OPTIONS.map((opt) => (
                        <button
                          key={opt.id}
                          type="button"
                          className="rec-mini-seg"
                          aria-pressed={outputConfig.pipCorner === opt.id}
                          onClick={() => updateOutput({ pipCorner: opt.id as PipCorner })}
                        >
                          {opt.label}
                        </button>
                      ))}
                    </div>
                  ) : null}

                  <label className="studio-monitor compact">
                    <input
                      type="checkbox"
                      checked={outputConfig.showWatermark}
                      onChange={(e) => updateOutput({ showWatermark: e.target.checked })}
                    />
                    Badge
                  </label>
                </div>

                {outputConfig.layout === 'visualizer' ? (
                  <div className="rec-viz-grid" role="group" aria-label="Visualizer style">
                    {VISUALIZER_OPTIONS.map((opt) => (
                      <button
                        key={opt.id}
                        type="button"
                        className="rec-viz-chip"
                        aria-pressed={outputConfig.visualizerStyle === opt.id}
                        title={opt.label}
                        onClick={() => updateOutput({ visualizerStyle: opt.id as VisualizerStyle })}
                      >
                        {opt.short}
                      </button>
                    ))}
                  </div>
                ) : null}

                {(outputConfig.layout === 'visualizer' || outputConfig.layout === 'vinyl_card' || outputConfig.layout === 'depth_layer' || outputConfig.layout === 'floating_card') ? (
                  <div className="rack-footer-row">
                    <label className="studio-monitor compact">
                      <input
                        type="checkbox"
                        checked={outputConfig.showTitle}
                        onChange={(e) => updateOutput({ showTitle: e.target.checked })}
                      />
                      Title
                    </label>
                    <input
                      type="text"
                      className="rec-select compact"
                      style={{ flex: 1, maxInlineSize: 'none' }}
                      value={outputConfig.songTitle}
                      placeholder="Song title..."
                      onChange={(e) => updateOutput({ songTitle: e.target.value })}
                    />
                  </div>
                ) : null}

                {outputConfig.layout === 'depth_layer' && isModified && take.originalConfig.layout !== 'depth_layer' ? (
                  <small className="rack-subtle">
                    {depthStatus || 'Live GPU matte previews behind singer. Offline export uses stylized halo fallback when WebGL2 matte is unavailable.'}
                  </small>
                ) : isModified ? (
                  <small className="rack-subtle">
                    Output style changed: MP4 will re-compose cleanly on export.
                  </small>
                ) : null}
              </div>

              <StudioMixer
                take={take}
                levels={levels}
                mix={mix}
                change={updateMix}
                original={original}
                compare={compare}
                autoApplied={initialAutoApplied}
              />
              {!take.backingStem ? (
                <div className="rec-warn">
                  No backing track audio was captured (the song may have been paused or CORS-blocked). Your voice is still ready to export.
                </div>
              ) : null}

              <div className="rec-review-actions">
                <button type="button" className="btn" disabled={exporting} onClick={onClose}>
                  Retake
                </button>
                <button
                  type="button"
                  className="btn primary"
                  disabled={exporting}
                  onClick={() => void handleExport()}
                >
                  <Icon name="download" />
                  {exporting ? 'Choosing location…' : isModified ? 'Re-compose & Save MP4' : 'Save MP4'}
                </button>
              </div>
            </>}
          </div>
        </div>
      </div>
    </div>
  )
}
