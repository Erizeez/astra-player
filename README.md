# Astra Player

**Astra Player** (`com.eriz.astraplayer`) 是一款面向 **PICO OS 6（PICO Spatial SDK 6.3.4）** 的原生空间 VR 与 2D/3D 视频播放器，基于 **Jetpack Compose SpatialUI** 与 **AndroidX Media3 (ExoPlayer)** 构建。

## 核心特性

- **双空间容器架构**：`DefaultWindowContainer` 负责平面片库浏览与窗口播放，`Stage("ASTRA_IMMERSIVE_STAGE")` 负责全空间 / 混合透视 VR 穹顶与巨幕影院播放，支持隐藏双手与原生 MV-HEVC 空间视频渲染。
- **统一 64-bit 虚拟文件系统 (`vfs`)**：支持 **Local**、**SMB2/SMB3**（`smbj` + 连接池）、**WebDAV**（OkHttp PROPFIND + HTTP Range）与 **DLNA/UPnP**（SSDP + SOAP），通过 16 MB 有界环形预读流 (`ReadAheadRingStream`) 流畅播放 20GB+ 局域网超大视频文件。
- **四层 VR 格式自动识别与程序化投影 (`vr`)**：依次通过本地覆盖记录 → 64-bit MP4/MKV 容器元数据 → 文件名规则 → 视觉立体启发式识别，并支持 Flat、Curved、180°/360° Equirectangular 及 180°/190°/200°/220° Fisheye 投影网格。
- **跨协议智能字幕系统 (`subtitle`)**：支持同目录与 `Subs/` 自动匹配（带严格剧集号校验）、多编码自动检测归一化（UTF-8/UTF-16/GB18030/Big5/Shift_JIS）以及容错 SRT/ASS/VTT 解析。
- **智能预览与隐私安全 (`preview` / `data`)**：支持自动跳过黑屏封面、按需单封面 / 多帧预览条、AES-256-GCM 硬件 Keystore 缩略图加密缓存、NAS 加密凭证管理及 4/6 位数字应用密码保险箱。
- **原生 SpatialUI 界面 (`ui`)**：100% 使用 `com.pico.spatial.ui.design.*` 与 `PicoTheme`。

## 目录结构

```text
app/src/main/java/com/astra/player/
├── Main.kt          # 空间容器注册 (Planar Window + Immersive Stage)
├── data/            # 本地数据库、加密凭证存储与全局应用保险箱
├── vfs/             # Local / SMB / WebDAV / DLNA 统一虚拟文件系统
├── vr/              # 4 层 VR 格式检测与程序化投影网格
├── subtitle/        # 字幕匹配、编码归一化与 SRT/ASS/VTT 解析
├── preview/         # 黑屏帧检测、并发缩略图调度与加密缓存
├── player/          # Media3 / MV-HEVC 播放引擎与控制器
└── ui/              # SpatialUI 片库、设置、引导、服务器管理与播放控制界面
design/              # 应用图标与设计资源
```

## 构建与运行

前置要求：
- Android SDK（`compileSdk = 35`）、JDK 17+
- 在项目根目录配置 `local.properties`（指向本机 `sdk.dir`）
- 遵守 [PICO SDK License Terms](https://developer.picoxr.com/document/distribute/sdk-license-terms/) 获取 PICO Spatial SDK 依赖

```bash
# macOS / Linux 运行单元测试
./gradlew :app:testDebugUnitTest

# macOS / Linux 构建 Debug APK
./gradlew :app:assembleDebug

# Windows PowerShell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleDebug

# 安装并启动到 PICO 模拟器或头显（需安装 pico-cli）
pico-cli app install app/build/outputs/apk/debug/app-debug.apk
pico-cli app launch com.eriz.astraplayer
```

### GitHub Actions 自动构建与发包

- **CI 质检（`.github/workflows/ci.yml`）**：每次推送到 `main` 或发起 PR 时自动运行单元测试与 Debug APK 构建，并保留 7 天构建产物。
- **自动发布 Release APK（`.github/workflows/release.yml`）**：推送 `v*` 标签（例如 `git tag v0.1.0 && git push origin v0.1.0`）或在 Actions 页面手动触发即可自动生成 GitHub Release 并附带 `SHA256SUMS.txt`。
  - 在仓库 `Settings → Secrets and variables → Actions` 配置 `KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD` 后，将自动产出正式签名 Release APK；未配置时会自动回退产出可安装的 Debug 预览包。

### 可选：扩展音频软解（FFmpeg）

默认构建仅依赖 **AndroidX Media3** 与设备原生 MediaCodec 硬件解码，不包含 GPLv3 依赖。`AstraPlayerEngine` 已开启 `EXTENSION_RENDERER_MODE_ON`，如需在个人自编译版本中启用更多音频格式软解，可通过以下任一方式按需接入：

1. **推荐（LGPLv2.1 自编译 AAR）**：依据 AndroidX Media3 官方指引在不开启 `--enable-gpl` 的前提下自行编译 `media3-decoder-ffmpeg` AAR，放入 `app/libs/` 目录，Gradle 会自动加载。
2. **仅限个人非商业本地编译（GPLv3 可选开关）**：构建时显式传入 `-PenableJellyfinFfmpeg=true` 即可启用 `org.jellyfin.media3:media3-ffmpeg-decoder`。注意该依赖为 **GPLv3**，请勿在未满足其许可与音频编解码专利合规要求的情况下对外分发成品二进制包。

## 许可协议与版权声明

- 本仓库源码采用 **[PolyForm Noncommercial License 1.0.0](LICENSE)** 发布：
  - **允许**：免费阅读、学习、修改，以及出于**个人非商业用途**自行编译安装使用。
  - **禁止**：未经版权人书面授权，任何个人或组织不得将本项目源码或编译产物用于任何商业用途（包括但不限于收费上架、广告变现、打包集成至商业产品等）。
- 版权人保留将 Astra Player 作为官方商业版本发布至应用商店的全部权利。
- 第三方开源库与 SDK 许可清单见 [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)，版权与品牌保留声明见 [NOTICE](NOTICE)。
