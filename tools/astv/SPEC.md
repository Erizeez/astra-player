# ASTV v1 (Astra Spatial Tiled Video) 二进制格式规范

`.astv` 是面向 **12K / 16K VR180 与 16K / 32K VR360 眼动动态分片播放** 的单文件专有容器格式，专为 **SMB / NAS / WebDAV 局域网流式传输**、**同分辨率 `MediaCodec` 热切**、**PTS 物理 0 帧差锁步** 以及 **Trick-1 拉普拉斯双频段亮度残差重建** 设计。

## 设计目标
1. **单文件、全 64-bit 偏移**：支持 100GB+ 超大电影，彻底消除散落切片目录管理负担。
2. **全片常驻内存索引**：开片 1 次读取（60 分钟 16K 约 6 MB）即可实现全片 `O(1)` 寻址，切块 0 次 `open()` / 0 次 `moov` 往返。
3. **按 GOP 时间交错存储**：同一短 GOP 时间窗内的 `Audio`、`Base` 与全部 `Tile` 在磁盘上物理紧挨，NAS 机械硬盘几乎 0 随机寻道，客户端单线程即可合并相邻读取为 1~2 次大块顺序 SMB2/3 READ。
4. **全向均匀球面投影与 EAC 前向兼容**：每个 Tile 显式声明经纬度（含核心区、中圈扩展区与羽化宽），支持 **100% 全向均匀 `12×4 = 48` 块 ERP**（零极地降采样妥协），并兼容后续 **等角立方体（EAC）** 分片规格。
5. **零重排 & 短 GOP 强制对齐 IDR**：所有视频轨均使用 10-bit HEVC Main10、`bf = 0`（DTS == PTS）、固定短 GOP（**推荐 8 帧 = 133 ms**，兼容 15 帧）与强制对齐 IDR；色彩元信息统一显式标定 `BT.709 Limited Range (tv)`。

---

## 二进制布局（全小端 Little-Endian）

### 1. 固定前导头（96 字节，Offset `0`）
| Offset | 类型 | 字段名 | 说明 |
| :--- | :--- | :--- | :--- |
| `0..3` | `4s` | `magic` | 固定 `b"ASTV"` |
| `4..5` | `uint16` | `version` | `1` |
| `6..7` | `uint16` | `flags` | bit 0 = 含内嵌封面 JPEG；bit 1 = 含音频轨 |
| `8..15` | `uint64` | `metadataOffset` | UTF-8 JSON 元数据偏移 |
| `16..19` | `uint32` | `metadataSize` | JSON 字节数 |
| `20..27` | `uint64` | `coverOffset` | 内嵌封面 JPEG 偏移（无则为 0） |
| `28..31` | `uint32` | `coverSize` | 内嵌封面字节数 |
| `32..39` | `uint64` | `codecConfigOffset` | 各轨预提取 `csd-0`（Annex-B VPS/SPS/PPS 或 AAC ASC）偏移 |
| `40..43` | `uint32` | `codecConfigSize` | 编解码配置区总字节数 |
| `44..51` | `uint64` | `gopIndexOffset` | 全局 GOP 索引表偏移 |
| `52..55` | `uint32` | `gopIndexSize` | 索引表总字节数 |
| `56..59` | `uint32` | `gopCount` | 总 GOP 数 |
| `60..63` | `uint32` | `trackCount` | 总轨道数：`0 = Audio`，`1 = Base`，`2..N+1 = Tile 0..N-1` |
| `64..71` | `int64` | `durationUs` | 总时长（微秒） |
| `72..75` | `uint32` | `gopFrames` | 每 GOP 视频帧数（**推荐 8**，兼容 15） |
| `76..79` | `uint32` | `fpsNum` | 帧率分子（如 `60000` 或 `60`） |
| `80..83` | `uint32` | `fpsDen` | 帧率分母（如 `1001` 或 `1`） |
| `84..95` | `12B` | `reserved` | 保留填 0 |

### 2. Codec Config Block（`codecConfigOffset`）
依次存放 `trackCount` 条记录：
- `uint32 configSize`
- `byte[configSize]`（视频轨为 Annex-B `VPS + SPS + PPS`；音频轨为裸 AAC `AudioSpecificConfig`）

### 3. Global GOP Index Table（`gopIndexOffset`）
1. `int64 gopBasePtsUs[gopCount]`（每个 GOP 的基准起始微秒时间戳）
2. `gopCount × trackCount` 条 16 字节定长索引记录（按 `[gopIdx][trackId]` 行优先排列）：
   - `uint64 offset`（文件中绝对字节偏移）
   - `uint32 byteSize`（该 GOP 块的总字节数）
   - `uint32 frameCount`（块内帧数）

### 4. Time-Interleaved GOP Payloads
对 `gopIdx = 0 .. gopCount - 1`，依次写入 `trackId = 0 .. trackCount - 1` 的帧包；每帧前带 16 字节帧头：
- `int64 ptsUs`（精确呈现微秒时间戳）
- `uint32 frameSize`（裸帧负载字节数）
- `uint32 frameFlags`（bit 0 = `KEY_FRAME`）
- `byte[frameSize]`（视频为 Annex-B AU；音频为裸 AAC 帧，无 ADTS 头）

---

## JSON 元数据扩展规范 (`metadataOffset`)

### 1. 顶层关键字段
| 字段名 | 类型 | 默认 / 推荐值 | 说明 |
| :--- | :--- | :--- | :--- |
| `schemaVersion` | `int` | `1` | 元数据架构版本 |
| `format` | `string` | `"astra-tiled-vr-sbs"` | 分片容器标识 |
| `tileCoding` | `string` | `"rgb"` / `"laplacian_yuv_v3"` | Tile 编码模式：`"rgb"`（直出 RGB）、`"laplacian_yuv_v1"`（线性亮度残差）、`"laplacian_yuv_v2"`（平方根压扩残差）、`"laplacian_yuv_v3"`（**推荐：绝对亮度双频段编码**） |
| `residualGainHi` | `double` | `0.54`（`v3`） | 高频 `Y` 通道物理跨度 / 增益系数（`v3` 为 `ABS_Y_SPAN = 0.54`，目标亮度直接映射至 `[0.23, 0.77]` 避免截断） |
| `residualGainMid` | `double` | `0.22`（`v3`） | 中频 `U/V` 通道物理跨度 / 增益系数（`v3` 为 `ABS_MID_SPAN = 0.22`，分别承载左右半幅 16K Mid-Ring 亮度） |
| `projection` | `string` | `"EQUIRECT_360"` / `"EAC_360"` | 支持 `"EQUIRECT_360"`、`"EQUIRECT_180"` 与 **已落地的 `"EAC_360"`（6 面 × 3×3 = 54 块等角立方体，配合 `maxActiveSlots = 6`）** |
| `stereoLayout` | `string` | `"SBS_LR"` | 左右眼并排布局 |
| `sourceWidth` / `sourceHeight` | `int` | `32768 × 8192` | 等效逻辑源总分辨率 |
| `gopFrames` | `int` | `8` | 推荐 `8` 帧短 GOP（`133 ms @ 60fps`）以缩短切块追帧耗时 |
| `base` | `object` | `5760×1440` (`8.0 PPD`) | `{"file": "base.mp4", "width": 5760, "height": 1440}`（推荐 `5760×1440 @ constqp 22`，兼容 `7680×1920`） |

### 2. Tile 数组对象扩展字段（Trick-1 中圈映射）
除基础的 `id`、`row`、`col`、`width`、`height`、`lonMinDeg..latMaxDeg`、`coreLonMinDeg..coreLatMaxDeg`、`featherLeftDeg..featherBottomDeg` 外，Trick-1 模式下每个 Tile 附加：
- `midLonMinDeg` / `midLonMaxDeg`：2 倍宽 Mid-Ring 经度跨度（利用 `4:2:0` 的 `U` 与 `V` 两个半宽平面拼出完整双倍宽 16K 中圈壳）。
- `midLatMinDeg` / `midLatMaxDeg`：Mid-Ring 纬度范围（默认与 Tile 相同）。
- `cubeFace`（`int`，可选，默认 `-1`）：`-1` 表示 ERP；`0..5` 表示 EAC 等角立方体面（`0=FRONT/-Z`, `1=RIGHT/+X`, `2=BACK/+Z`, `3=LEFT/-X`, `4=TOP/+Y`, `5=BOTTOM/-Y`），此时 `lonMinDeg..latMaxDeg` 与 `midLonMinDeg..midLatMaxDeg` 存储该面局部等角角度 `alphaDeg` / `betaDeg`（度）。

### 3. 编码铁律（NVENC / FFmpeg）
- 所有 Base 与 Tile 轨必须显式写入一致的 VUI 与像素格式，杜绝 Android `SurfaceTexture` OES 隐式猜错色彩矩阵：
  - `-vf setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv,format=p010le`
  - `-c:v hevc_nvenc -profile:v main10 -rc constqp -bf 0 -forced-idr 1 -colorspace bt709 -color_primaries bt709 -color_trc bt709 -color_range tv`
