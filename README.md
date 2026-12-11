# Click

A fast, ultra-responsive, iOS 26-inspired Android camera app written in **Kotlin** with a
**100% programmatic UI** (plain `Activity` + custom `View`s, no XML layouts, no Jetpack Compose)
and **Jetpack CameraX 1.3.4** (`camera-core`, `camera-camera2`, `camera-lifecycle`,
`camera-video`, `camera-view`).

- **App name:** Click
- **Package:** `zx.offical.click`
- **No Material icon packs**: every icon is a hand-made vector drawable.
- **Look:** pitch-black viewfinder, translucent "glass" controls, `#FFD60A` accents, haptics.

## Features

| Area | Implementation |
|---|---|
| **Viewfinder** | Black bars, glass pills, haptic feedback on shutter/mode changes, instant shutter blink. Optional rule-of-thirds grid. |
| **Mode scroller** | Glass PHOTO / VIDEO capsule: tap, drag or swipe the viewfinder. Labels counter-rotate in landscape. |
| **Shutter** | Canvas-drawn iOS shutter: white ring for photo, red circle that morphs into a rounded square while recording. **Hold in Photo mode for burst**. |
| **Tap to focus + exposure** | Yellow focus square with a vertical sun slider (`setExposureCompensationIndex`). |
| **AE/AF lock** | **Long-press** the viewfinder: focus is held (`disableAutoCancel`), exposure and white balance are frozen (`CONTROL_AE_LOCK` / `CONTROL_AWB_LOCK`) and a yellow **AE/AF LOCK** pill appears. Tap anywhere to release. |
| **Pro controls** | Settings sheet rows for **ISO**, **Shutter speed** (1/1000 s to 1 s), and **White balance** (Auto, Daylight, Cloudy, Tungsten, Fluorescent), all through Camera2 interop. Only options the sensor really supports are listed. |
| **Photo** | Rear/front, flash off/on/auto (white screen flash for selfies), 4:3 / 16:9 / 1:1 (true ViewPort crop), Quality or Speed priority (`CAPTURE_MODE_MAXIMIZE_QUALITY` / `MINIMIZE_LATENCY`), self-timer 3s/10s. |
| **Burst** | Press and hold the shutter in Photo mode: back-to-back captures with a live counter, up to 100 shots. Flash is disabled for the burst. Use *Photo priority: Speed* for the fastest rate. |
| **Video** | Hardware-probed resolution (`QualitySelector.getSupportedQualities`) and fps (`getSupportedFrameRateRanges`), torch, pinch zoom while recording, MediaStore output. |
| **Pause / resume** | A pause button appears left of the shutter while recording (`Recording.pause()` / `resume()`); the timer pill turns yellow while paused. |
| **Microphone mute** | A mic button sits right of the shutter in Video mode. Toggle before or *during* a recording (`Recording.mute()`); the choice is remembered. |
| **Video stabilization** | *Standard* (electronic, `CONTROL_VIDEO_STABILIZATION_MODE`) and *Optical* (OIS, `LENS_OPTICAL_STABILIZATION_MODE`) when the camera supports them. |
| **Zoom** | Pill stops (0.5x / 1x / 2x / 4x) reflecting the real zoom range, plus pinch-to-zoom. |
| **Landscape-aware UI** | Icons, record timer, pause/mute buttons, zoom labels and mode labels turn to stay upright when the phone is rotated. |
| **Album** | Photos/videos go straight to `MediaStore` (DCIM/Camera); the thumbnail opens the latest item. |
| **Default camera** | `IMAGE_CAPTURE` and `VIDEO_CAPTURE` intent filters let Click be set as the system camera. |

### How manual exposure works

ISO and shutter are independent. If you set **only one**, the other is derived from the
brightness auto-exposure had just chosen (`ISO × shutter` stays constant), so the picture
does not jump. Set both for full manual control. Choose **Auto** on both rows to hand control
back to auto exposure. In video, shutter choices are capped at one frame (`1/fps`).

## Performance & architecture

- **APK size:** `isMinifyEnabled` + `isShrinkResources` in release; only AndroidX + CameraX, about **1.1 MB**.
- **Zero background processes:** no `<service>` and no `<receiver>`. Library-injected components
  (CameraX `MetadataHolderService`, `androidx.startup`, `profileinstaller`) are stripped at merge time.
  The camera is bound to the Activity lifecycle (`bindToLifecycle`), so it is released immediately
  on minimize or close.
- **No live blur:** the "glass" look is a translucent fill + hairline + ripple, not a per-frame backdrop blur.

## Project structure

```
app/src/main/java/zx/offical/click/
├── ClickApp.kt                 # Supplies CameraXConfig (no metadata service needed)
├── MainActivity.kt             # Wires CameraScreen to CameraEngine: capture, burst, recording,
│                               #   pause/mute, AE/AF lock, settings sheet, preferences, rotation
├── PlayerActivity.kt           # Fallback video player when no gallery app is installed
├── camera/
│   └── CameraEngine.kt         # All CameraX objects; zoom, focus, AE/AF lock, ISO/shutter/WB,
│                               #   stabilization (Camera2 interop), capability probing
├── media/
│   └── MediaRepo.kt            # Permissions, MediaStore inserts/queries, thumbnails
├── ui/
│   ├── CameraScreen.kt         # Builds and lays out the whole screen in code
│   ├── FocusOverlay.kt         # Grid, tap-to-focus, exposure drag, pinch, swipe, long-press lock
│   ├── ModeScroller.kt         # PHOTO / VIDEO capsule
│   ├── SettingsSheet.kt        # Glass bottom sheet of option rows
│   ├── ShutterButton.kt        # Morphing shutter with hold-to-burst
│   └── ZoomBar.kt              # Zoom stops capsule
└── util/
    └── Ui.kt                   # dp, colours, glass drawable, haptics, timestamps

app/src/main/res/
├── drawable/                   # Vector icons (flash, flip, more, pause, play, mic, mic-off, launcher)
├── mipmap-anydpi-v26/          # Adaptive launcher icon
└── values/                     # colors, strings, themes
```

There are no XML layouts; the UI is built entirely from Kotlin `View`s.

## Build

Requirements: **JDK 17**, Android Studio Koala+ (or Gradle 8.7), Android SDK 34.

```bash
./gradlew assembleDebug      # debug APK
./gradlew assembleRelease    # minified + resource-shrunk release APK
```

> **Signing:** no keystore or password is stored in this repo. `assembleRelease` signs the APK
> only when `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` are set;
> otherwise the release APK is left unsigned.

```bash
export KEYSTORE_PATH=app/keystore/click-release.jks
export KEYSTORE_PASSWORD=...  KEY_ALIAS=click  KEY_PASSWORD=...
./gradlew :app:assembleRelease
```

## CI

`.github/workflows/build-apk.yml` builds the release APK on pull requests and manual runs
(`workflow_dispatch`) and uploads it as the **`click-release-apk`** artifact (14-day retention).
Without signing secrets the CI APK is unsigned.

## Technical notes

- **CameraX 1.3.4.** `Recording.mute()` / `pause()` / `resume()` are available; `withAudioEnabled(initialMuted)`
  and `VideoCapture.Builder.setVideoStabilizationEnabled` are CameraX 1.4+, so Click starts a muted recording
  by calling `mute(true)` right after `start()` and applies stabilization through Camera2 interop.
- **One interop pipeline.** `Camera2CameraControl.setCaptureRequestOptions` replaces the previous set, so
  `CameraEngine.applyControls()` rebuilds ISO, shutter, white balance, stabilization and AE/AWB lock in one go.
- **Front-camera flash:** CameraX 1.3.x has no screen flash, so selfies use an animated white overlay at capture time.
- **1:1 ratio** crops every use case with the `PreviewView` `ViewPort`.
- **Front preview mirroring** is done by `PreviewView`; saved selfies are mirrored via `Metadata.isReversedHorizontal`
  (photo) and `VideoCapture.Builder.setMirrorMode` (video).
- If a device exposes no frame-rate ranges, video falls back to 1080p / 30.

## Install

Download the APK, open it on your phone and allow *Install unknown apps* when asked. Optionally set Click as the
default camera in *Settings → Apps → Default apps → Camera app*.
