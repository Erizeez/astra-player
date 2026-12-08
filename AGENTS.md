# Astra Player — PICO Spatial SDK Project Guide

## Overview
**Astra Player** (`com.eriz.astraplayer`) is a native PICO OS 6 Spatial VR & 2D/3D video player built with **PICO Spatial SDK 6.3.4**, **Jetpack Compose SpatialUI**, and **AndroidX Media3 (ExoPlayer) + optional FFmpeg extension audio decoding**.

## Key Architecture & Modules
- `app/src/main/java/com/astra/player/Main.kt`: Registers `DefaultWindowContainer` (Planar library & playback window) and `Stage("ASTRA_IMMERSIVE_STAGE")` (Full Space / Mixed Passthrough VR dome & giant cinema).
- `app/src/main/java/com/astra/player/vfs/`: Unified 64-bit `Long` Virtual File System supporting **Local**, **SMB2/SMB3** (`smbj` + `SmbConnectionPool`), **WebDAV** (`OkHttp` PROPFIND + HTTP Range), and **DLNA/UPnP** (SSDP + SOAP Browse), wrapped with a bounded 16 MB `ReadAheadRingStream` for 20GB+ LAN files.
- `app/src/main/java/com/astra/player/vr/`: 4-layer VR auto-detection (`AstraDatabase` L0 user override → `ContainerMetadataProber` L1 64-bit MP4/MKV metadata → `FilenameVrClassifier` L2 naming rules → `VisualStereoHeuristic` L3 resolution/NCC/fisheye) and procedural `ProjectionMeshFactory` (Flat, Curved, 180°/360° Equirectangular, 180°/190°/200°/220° Fisheye).
- `app/src/main/java/com/astra/player/subtitle/`: Cross-protocol same-directory & `Subs/` subtitle matcher (`SubtitleMatcher` with strict episode-number guard), multi-charset normalizer (`CharsetNormalizer`: UTF-8/UTF-16/GB18030/Big5/Shift_JIS), fault-tolerant SRT/ASS/VTT parser (`SubtitleParser`), and `SubtitleManager`.
- `app/src/main/java/com/astra/player/player/`: `AstraPlayerEngine` (Media3 with 80 MB `DefaultLoadControl` ceiling + optional Media3 FFmpeg audio extension support + `SurfaceRenderTexture`/`VideoComponent`) and `PlayerController`.
- `app/src/main/java/com/astra/player/ui/`: 100% SpatialUI-only views (`LibraryScreen`, `AddServerDialog`, `PlanarPlayerScreen`, `ImmersiveStageScreen`, `PlayerControls`).
- `design/assets/app-icon/`: Minimalist Display P3 layered launcher icon (`icon_bg.png`, `icon_fg2.png`, `icon_preview.png`), integrated via `pico-cli project icon create`.

## Hard Rules
- **SpatialUI Only**: All 2D UI MUST use `com.pico.spatial.ui.design.*` wrapped in `PicoTheme`. Material / Material3 is forbidden.
- **64-bit Large-File Safety**: Never cast file sizes or media offsets to `Int`, never use `InputStream.skip()` on remote streams, and never cache full remote videos to disk.

## Build, Test & Run
- Unit tests: `.\gradlew.bat :app:testDebugUnitTest`
- Build APK: `.\gradlew.bat :app:assembleDebug`
- Install & run on PICO Emulator / Headset: `pico-cli app install ...` and `pico-cli app launch com.eriz.astraplayer`
