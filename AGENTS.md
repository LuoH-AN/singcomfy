# AGENTS.md

SingComfy is a cross-platform karaoke player and key changer (Android, Windows, Linux) plus its static GitHub Pages website.

## Repo Layout

| Path | What it is |
| --- | --- |
| `app/` | Android app (Kotlin, Jetpack Compose, Media3/ExoPlayer, WebView Web Audio DSP) |
| `desktop/` | Desktop app (Electron, electron-vite, React, TypeScript, Signalsmith Stretch WASM) |
| `docs/` | Static website (`singcomfy.winthiha.com`) deployed to GitHub Pages, plus hosted donation config |
| `.github/workflows/` | CD pipelines for Android APK (`v*`), Desktop (`desktop-v*`), and GitHub Pages |
| `guides/` | Maintainer setup, signing, Play Store, and troubleshooting docs |
| `.agents/skills/singcomfy-release/` | Release checklist skill for version bumps, tags, and verification |

## Android (`app/`)

- **Toolchain & SDK:** JDK 17+, Kotlin `2.0.21`, AGP `8.10.1`, Compose BOM `2024.12.01`, Media3 `1.10.1`, CameraX `1.4.2`, MediaPipe Tasks Vision `0.10.35`, OkHttp `4.12.0`. `compileSdk = 36`, `targetSdk = 36`, `minSdk = 29`. Code style: `kotlin.code.style=official`.
- **Flavors (`distribution` dimension):**
  - `play`: Google Play-safe build. Uses no-op stubs in `app/src/play/java/com/singcomfy/app/FlavorFeature.kt`. Must NOT include Live FX (`AccessibilityService`, `MediaProjection`, `RECORD_AUDIO`), broad `READ_MEDIA_VIDEO`, GitHub self-updater, or in-app donation UI/links.
  - `github`: Full sideload build. Adds `LiveFxService`, `OverlayController`, `VolumeA11yService`, `LiveTileService`, `UpdateChecker`, and `LiveScreen` / `DonateDialog` under `app/src/github/`.
- **Keep `FlavorFeature` in sync:** Whenever adding or changing a method/property on `FlavorFeature`, update both `app/src/play/` and `app/src/github/`.
- **Source map (`app/src/main/`):**
  - `java/com/singcomfy/app/dsp/`: `FxState`, `DspChain`, `SongMemoryStore`
  - `java/com/singcomfy/app/player/`: `FxAudioProcessor`, `PlaybackService`, `PlayerHolder`
  - `java/com/singcomfy/app/recorder/`: 9:16 Recorder Mode (CameraX, MediaPipe effects, stem mixer, Smart Mix, device profiles/calibration, clap check, vocal sync, AAC delay, MP4 export)
  - `java/com/singcomfy/app/ui/`: `WebScreen`, `LibraryScreen`, `SongbookScreen`, `PlayerScreen`, `MediaThumbnails`, `FxControls`
  - `java/com/singcomfy/app/net/Http.kt`: Shared `OkHttpClient` (`followSslRedirects(false)`)
  - `assets/`: `web_dsp_worklet.js`, `web_dsp_bridge.js`, and MediaPipe models (`vision/`: face, hand, selfie segmentation)
- **Commands (run from repo root; use `.\gradlew.bat` on Windows):**
  ```bash
  ./gradlew :app:compilePlayDebugKotlin :app:compileGithubDebugKotlin --console=plain  # fast type/compile check for both flavors
  ./gradlew assemblePlayDebug assembleGithubDebug                                      # debug APKs
  ./gradlew assemblePlayRelease -PsignWithDebug                                        # local debug-signed release APK test
  ./gradlew assemblePlayRelease assembleGithubRelease                                  # signed release APKs (needs keystore.properties)
  ./gradlew bundlePlayRelease                                                          # signed Play Store AAB (needs keystore.properties)
  ./gradlew :app:connectedPlayDebugAndroidTest                                         # instrumented tests (requires device/emulator; also connectedGithubDebugAndroidTest)
  ```
- **Version source:** `versionCode` and `versionName` live in `app/build.gradle.kts`.

## Desktop (`desktop/`)

- **Stack:** Electron 45, `electron-vite` 5, React 19, TypeScript 5.9 (`strict: true`), `signalsmith-stretch` 1.3.2, `hls.js`, `mp4-muxer`, `@mediapipe/tasks-vision` 0.10.35, `chokidar`, `music-metadata`.
- **Package manager:** `pnpm` (CI pins `9.15.0` with Node `22` and `--frozen-lockfile`).
- **Source map (`desktop/src/`):**
  - `main/`: Electron main process (`index.ts`, `singBrowser.ts`, `library.ts`, `hotkeys.ts`, `store.ts`, `protocol.ts`, `updater.ts`, `portableUpdate.ts`)
  - `preload/`: Two entrypoints (`studio.ts`, `singBrowser.ts`) configured in `electron.vite.config.ts`
  - `dsp/`: `backingTap.ts`, `capture.js`, `webDspBridge.ts`
  - `renderer/`: React UI (`components/`, including `ProfileSetup.tsx`, `SongbookView.tsx`, `StudioMixer.tsx`), `audio/localAudioEngine.ts`, `recorder/` (camera/export workers, stem mixer, Smart Mix, mix presets, device profiles/calibration, clap check, vocal sync, MediaPipe models in `vision/`)
  - `shared/`: Shared types, constants, and song key helpers (`@shared/*` path alias)
- **Commands (run from `desktop/`):**
  ```bash
  pnpm run typecheck          # runs tsc on tsconfig.node.json and tsconfig.web.json
  pnpm run build              # electron-vite production build
  pnpm run dev                # install-electron && electron-vite dev
  pnpm run dist:win           # Windows x64 installer + zip
  pnpm run dist:linux:x64     # Linux x64 .deb, .rpm, .AppImage (needs `rpm` package for .rpm)
  pnpm run dist:linux:arm64   # Linux arm64 packages (experimental in CI)
  ```
- **Typecheck gotcha:** `desktop/tsconfig.json` has `"files": []` and uses project references, so bare `npx tsc --noEmit` does not check `src/`. Always use `pnpm run typecheck`.
- **Version source:** `"version"` in `desktop/package.json`.

## Website (`docs/`)

- Deployed automatically to GitHub Pages by `.github/workflows/deploy-pages.yml` on pushes to `main` touching `docs/**`, `.github/scripts/sync-pages-releases.mjs`, or the workflow file itself.
- `.github/scripts/sync-pages-releases.mjs` populates release metadata at deploy time into `_site`.
- `docs/donate/config.json` serves hosted donation QR metadata so updates take effect without shipping a new app release.

## Testing & Verification

- **Android:** Instrumented tests live in `app/src/androidTest/java/com/singcomfy/app/recorder/` (`MixerTest.kt`, `WebBackingTest.kt`, using `AndroidJUnitRunner`, Compose UI test, and Espresso). Run them on a device/emulator with `:app:connectedPlayDebugAndroidTest` or `:app:connectedGithubDebugAndroidTest`. There are no JVM unit tests (`app/src/test/`) yet.
- **Desktop:** No automated unit or UI test suite yet.
- Verify changes with targeted compile/typecheck/build commands (`compilePlayDebugKotlin` + `compileGithubDebugKotlin` for Android, `pnpm run typecheck` for Desktop), plus manual smoke checks when behavior changes affect audio/DSP, Recorder Mode, or flavor gating.
- Keep checks scoped to the platform(s) you touched.

## Releases

- Follow `.agents/skills/singcomfy-release/SKILL.md` for cutting releases, bumping versions (`app/build.gradle.kts`, `desktop/package.json`, `docs/index.html`), and pushing tags:
  - `v<androidVer>` triggers `.github/workflows/android-release.yml` (signed `github` APK release).
  - `desktop-v<desktopVer>` triggers `.github/workflows/desktop-release.yml` (Windows & Linux prerelease).
  - Play AAB (`bundlePlayRelease`) is built and uploaded manually to Google Play Console.

## Security & Licensing Guardrails

- **Signing secrets:** Never read, print, modify, or commit `keystore.properties`, `*.jks`, or `*.keystore`.
- **HTTPS discipline:** Preserve HTTPS-only validation on external URL opens (see `FlavorFeature.openExternalUrl` and `Http.client`).
- **Dual licensing:** Source code is GPL-3.0 (`LICENSE`). The SingComfy name, icons/logos (`docs/icon*`, `desktop/build/icon*`, Android launcher icons), and Kara mascot artwork (`docs/assets/`) are proprietary trademarks (`TRADEMARKS.md`), not GPL-3.0.
