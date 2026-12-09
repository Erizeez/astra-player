# Astra Player

**Astra Player** (`com.eriz.astraplayer`) 是一款面向 **PICO OS 6（PICO Spatial SDK 6.3.4）** 的原生空间 VR 与超高清 2D/3D 视频播放器，基于 **Jetpack Compose SpatialUI** 与 **AndroidX Media3** 构建。

除了常规本地与局域网视频播放外，本项目自研了单文件空间分片格式 **`.astv`（Astra Spatial Tiled Video）** 与 **Trick-1 拉普拉斯双频段重建引擎**，在头显单芯片硬解上限内实现 **32K VR360 满血 45.5 PPD @ 60fps** 的全动态立体播放，兼顾极区无损均匀性与局域网流畅传输。

---

## 重大特性：`.astv` 32K 眼动动态分片与 Trick-1 重建引擎

移动端 XR 一体机单路硬解上限通常锁死在 `7680×7680`（传统 VR360 立体仅约 `10.67 PPD`）。Astra Player 通过原生 Route-A 播放引擎（`astv` / `tiled`）在不突破硬件解码器上限的前提下，用 **1 路低频 Base + 6 路同分辨率 Tile** 重建出三级连续视觉清晰度：

```text
  [全 360° 视场] ──► Base 轨 (5760×1440 SBS @ qp=22) ──►  8.00 PPD 全彩底层（满足人眼色度带宽）
        │
        ▼ (Trick-1 劫持 YUV 4:2:0 的 U / V 色度平面承载双倍宽绝对亮度，0 额外解码器！)
  [105° 物理视场] ──► Mid-Ring 壳 (锚定 HMD 头向)     ──► 22.76 PPD 等效 16K 全视场托底
        │
        ▼ (120Hz 眼动精确挖孔 + Y 高频通道叠加，18 层/12 层球壳半径防穿模)
  [0°~34° 中心视野] ─► Fovea 核心 (紧锁眼动注视点)   ──► 45.51 PPD 满血 32K 视网膜级锐度
```

### 核心工程突破（PICO Space Pro 真机实测）

- **EAC 等角立方体 6 槽拓扑（`1 Base + 6 Tile`，54 块全向均匀）**：
  - 将球面划分为 `6` 个等面积立方体面（每面 `3×3` = `54` 块 `3072×1536` 正方形分片），彻底消除 ERP 极地像素冗余与极点狂切块问题；
  - 同一 10 秒 32K Classroom 测试片体积由初版 `1994.47 MB` 降至 **`866.67 MB`（瘦身 56.5%）**，7 轨并发峰值带宽仅 **`190.17 Mbps`（`23.77 MB/s` SMB/LAN）**。
- **Trick-1 `laplacian_yuv_v3` + `GL_RGBA16F` + 着色器早退优化**：
  - 采用线性绝对亮度映射（`ABS_Y_SPAN = 0.54` / `ABS_MID_SPAN = 0.22`），在 `BT.709 Limited Range (tv)` 下经 Android OES 矩阵反算严格 **`0.000%` 截断**；
  - 共享 EGLContext 优先启用 `GL_RGBA16F` 半浮点 Base FBO（Adreno 840 `OpenGL ES 3.2` 实测通过），消除 8-bit 带状伪影；配合圆外/挖孔片元早退，真机稳态实测 **`base = 0.87 ms`（60.2 fps）、`slot = 0.95 ms`（6 槽齐发 60.2 fps/槽）、`droppedStale = 0`、物理 0 帧差 PTS 锁步**。
- **头动（HMD）+ 眼动（Eye）双路解耦与零 Z-Fighting 渲染**：
  - **4 个主视口槽** 120Hz 紧随眼动，**2 个方向预热槽**由平滑无微颤的 **HMD 头动角速度**（`>= 22°/s`）与明显 `Eye-in-Head` 偏角驱动，静止 0 误切、转头提前预热；
  - 16K Mid-Ring 外边界锚定 HMD 物理镜片中心、中心挖孔紧锁眼动焦点；**18 层 `4 mm` 中圈 + 12 层 `6 mm` 核心**分层半径彻底消灭重叠撞层，配合 `8 帧短 GOP（133 ms）` 与 `28 ms` 2 阶段透明清屏消除余光残影。
- **零感知异步生命周期**：
  - `< 1 ms` 主线程瞬间隐藏退出 + 单线程串行后台回收 7 路硬解器；开片后台先采集真实头/眼姿态，并行读取 GOP 0 与初始化 EGL，并在 Base + 核心 Tile 就绪后 **原子揭幕点亮**。
- **两条硬性通用铁律**：**100% 全动态 60fps 通用**（绝不做静态背景假设）＋ **全 360° 均一角分辨率**（绝不做极区降采样妥协）。

> 深入了解数学证明、VPU 6 组多实例并发压测极限与渲染管线细节，请阅读：
> - 技术架构白皮书：[docs/ASTV_ARCHITECTURE.md](docs/ASTV_ARCHITECTURE.md)
> - `.astv` 容器二进制规范：[tools/astv/SPEC.md](tools/astv/SPEC.md)

---

## 支持格式与最高分辨率 / PPD 能力矩阵

| 播放模式 / 容器格式 | 最高支持分辨率与帧率 | 有效清晰度 (`PPD`) | 解码架构与硬件约束说明 |
| :--- | :--- | :--- | :--- |
| **2D 平面 / 巨幕** (`MP4` / `MKV`) | **最高 `7680×4320` (8K)** @ 60fps | 取决于巨幕虚拟视场角 | 受 `c2.qti.hevc.decoder` 单帧矩形上限 `7680×7680` 约束 |
| **Apple / PICO MV-HEVC 空间视频** | 设备硬解规格内双目立体流 | 原生视窗像素密度 | 原生 `VideoDimensionMode.MULTIPLE_VIEW` 立体渲染 |
| **传统单轨 VR180 / VR360 / Fisheye** | **`7680×3840` SBS** 或 **`7680×7680` TB** | `10.7 PPD` (VR360) / `21.3 PPD` (VR180) | 单实例硬解天花板，较视网膜中心差距约 `2.1×~4.3×` |
| **`.astv` RGB 分片 (`tileCoding="rgb"`)** | **16K VR180** / **32K VR360 (`32768×8192`)** @ 60fps | Base `8.0–10.7 PPD` → 核心 **`45.51 PPD`** | `1 Base + 4 Tile`（`3072×2304` SBS）0 帧差 PTS 锁步热切 |
| **`.astv` Trick-1 ERP (`laplacian_yuv_v3`)** | **32K VR360 (`32768×8192`)** @ 60fps | 三级同心 **`8.0 → 22.76 → 45.51 PPD`**（可扩 **50 PPD**） | `1 Base (5760×1440) + 4 Tile (3072×2304)`，5 实例实测至 `3328×2496`（50 PPD）稳定 |
| **`.astv` Trick-1 EAC 6 槽 (`EAC_360`，推荐)** | **32K VR360 (`32768×8192`)** @ 60fps | **全向均一同心 `8.0 → 22.76 → 45.51 PPD`** | `1 Base (5760×1440) + 6 Tile (3072×1536)`（54 块、4 主视口 + 2 HMD 预热），**体积再减 26.2% (`866.67 MB`)** |

---

## 全栈空间播放器能力

- **双空间容器架构**：`DefaultWindowContainer` 负责平面片库浏览与窗口播放，`Stage("ASTRA_IMMERSIVE_STAGE")` 负责全景穹顶、VST 混合透视调节与巨幕影院，支持隐藏双手与原生 MV-HEVC 渲染。
- **统一 64-bit 虚拟文件系统 (`vfs`)**：支持 **Local**、**SMB2/SMB3**（`smbj` + 连接池）、**WebDAV**（OkHttp PROPFIND + HTTP Range）与 **DLNA/UPnP**（SSDP + SOAP）；16 MB 环形预读流与 `.astv` 按 GOP 时间交错合并顺序读流畅支撑 20GB+ NAS 大片。
- **四层 VR 格式自动识别与程序化投影 (`vr`)**：依次通过本地记忆 → MP4/MKV 元数据 → 文件名规则 → 视觉立体启发式判定，支持 Flat、Curved、180°/360° ERP 及 180°/190°/200°/220° Fisheye。
- **跨协议智能字幕 (`subtitle`)**：自动匹配同目录与 `Subs/`（严格剧集号校验）、多编码归一化（UTF-8/UTF-16/GB18030/Big5/Shift_JIS）及容错 SRT/ASS/VTT 解析。
- **智能封面与隐私保险箱 (`preview` / `data`)**：黑屏帧自动跳过、单帧与多帧预览条、AES-256-GCM 硬件 Keystore 缩略图加密缓存、NAS 加密凭证与 4/6 位数字应用密码锁。
- **100% 原生 SpatialUI (`ui`)**：全面使用 `com.pico.spatial.ui.design.*` 与 `PicoTheme`。

---

## 目录结构

```text
app/src/main/java/com/astra/player/
├── Main.kt          # 空间容器注册 (Planar Window + Immersive Stage)
├── astv/            # .astv 64-bit 容器解析、3D 调度器、EGL/RGBA16F 羽化管线与 Route-A 播放引擎
├── tiled/           # HMD/Eye 双路追踪、EAC/ERP 球面网格工厂与动态注视逻辑
├── data/            # 本地数据库、加密凭证存储与全局应用保险箱
├── vfs/             # Local / SMB / WebDAV / DLNA 统一虚拟文件系统
├── vr/              # 4 层 VR 格式检测与程序化投影网格
├── subtitle/        # 字幕匹配、编码归一化与 SRT/ASS/VTT 解析
├── preview/         # 黑屏帧检测、并发缩略图调度与加密缓存
├── player/          # Media3 / MV-HEVC 播放引擎与控制器
└── ui/              # SpatialUI 片库、设置、引导、服务器管理与播放控制界面
tools/astv/          # .astv 打包校验、NVENC 转码、Blender 渲染与 Trick-1 ERP / EAC 构建工具
docs/                # 技术架构白皮书与真机实测文档 (ASTV_ARCHITECTURE.md)
design/              # 应用图标与设计资源
```

---

## 构建、运行与 `.astv` 工具链

前置要求：
- Android SDK（`compileSdk = 35`）、JDK 17+
- 在项目根目录配置 `local.properties`（指向本机 `sdk.dir`）
- 遵守 [PICO SDK License Terms](https://developer.picoxr.com/document/distribute/sdk-license-terms/) 获取 PICO Spatial SDK 依赖

```bash
# macOS / Linux 运行单元测试与构建 APK
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug

# Windows PowerShell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleDebug

# 安装并启动到 PICO 模拟器或头显（需安装 pico-cli）
pico-cli app install app/build/outputs/apk/debug/app-debug.apk
pico-cli app launch com.eriz.astraplayer

# 检查 .astv 媒体元数据、GOP 索引与峰值轨道带宽
python tools/astv/astv_pack.py inspect path/to/video.astv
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
