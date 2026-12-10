# Astra Player Dual-APK OpenXR ASTV Architecture

## 1. Module Overview

- **`:app` (`com.eriz.astraplayer`)** — Spatial Home Hall, SMB2/WebDAV/DLNA library UI, `LocalVfsHttpProxy`, and `AstvStreamBridgeService` (`BIND_IMPORTANT`). Hands off `.astv` playback via `AstvXrHandoffController` when `:astv-xr-player` is installed, keeping `AstvNativeEngine` + `AstvEglFeatherPipeline` as local fallback.
- **`:astv-core`** — Shared ASTV v1 container parser (`AstvCoreContainer.kt`), predictive tile scheduler (`AstvCoreTileScheduler.kt`), multi-slot HEVC MediaCodec engine (`AstvDecoderEngine.kt`), and 4-class × 5-stage latency tracker (`AstvLatencyTracker.kt`).
- **`:astv-xr-player` (`com.eriz.astraplayer.xr`)** — Dedicated native OpenXR / EGL / OpenGL ES 3.2 foveated dome renderer (`astv_xr_session.cpp`, `astv_gl_renderer.cpp`), eye-tracked hardware swapchain (`3840x3552` foveated L3), 4-state symmetric-debounce PICO hand interaction (`XR_EXT_hand_interaction` `ready_ext` + skeleton dual verification), and Jetpack Compose offscreen HUD (`ComposeXrHudHost`) matching `:app`'s PICO OS 6 `UnifiedPlayerControlCard`.

## 2. ASTV v1 Binary Container Layout

1. Fixed 96-byte little-endian preamble (`magic="ASTV"`, `version=1`, offsets/sizes for JSON metadata, JPEG cover, track CSD-0 configs, and GOP index table).
2. Embedded JSON manifest (`base.projection`: `"EAC_3X2"` or `"EQUIRECT"`, `colorRange`: `"full"` or `"limited"`, `tileCoding`: `"rgb"` or `"laplacian_yuv_v1..v3"`, `colorTransfer`: `"hlg_bt2020"` / `"pq_bt2020"` / `"sdr_bt709"`, and `tiles[]`).
3. Coalesced GOP data: Track 0 (AAC Audio), Track 1 (Base 3×2 EAC / Equirect), Tracks 2..N (3×3 × 6 EAC cube-face high-res tiles).

## 3. Predictive Head-Turn Scheduler V2

`AstvCoreTileScheduler` separates high-frequency eye saccade prediction (`60ms`, cap `15°`, deadzone `55°/s`) from smooth inertial head rotation (`280ms`, cap `45°`, deadzone `18°/s`):
- **Directional Hysteresis**: During head rotation, trailing tiles behind the turn vector immediately forfeit the `14°` hysteresis retention bonus.
- **4+2 Dynamic Budget Split**: Up to 2 slots look ahead along `headPredDir` while core slots guard current `gazeDir`.
- **Free-Slot Optimal Matching**: Urgent entering center tiles are paired 1-to-1 with unblocked (`!flushing && cooldownElapsed`), most-trailing evicted slots.

## 4. Multi-Class Latency Telemetry & Analysis

`AstvLatencyTracker` logs single-line `ASTV_LAT_EVENT`, periodic 5s `ASTV_LAT_TICK`, and end-of-session `ASTV_LAT_WARM_SUMMARY` / `ASTV_LAT_SUMMARY` records under tag `AstvLatency`, splitting events across 4 motion classes (`WARM_HIT`, `EYE_COLD`, `HEAD_TURN`, `FAST_SPIN`) and 5 stages (`sched`, `flush`, `dec`, `sync`, `fade`).

Offline analysis:
```bash
python tools/analyze_astv_latency.py --logcat --serial PB3210MGLC030672B
python tools/analyze_astv_latency.py --file new_run.log --baseline old_run.log
```

## 5. Build, Test & Packaging Verification

```bash
# Unit & tool regression tests
./gradlew :astv-core:testDebugUnitTest :astv-xr-player:testDebugUnitTest :app:testDebugUnitTest
python -m unittest tools/astv/test_astv_pack.py

# Build both APKs & install on connected PICO headset
./gradlew :astv-xr-player:assembleDebug :app:assembleDebug
python tools/build_and_install_dual.py
```
