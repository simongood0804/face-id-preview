# FACEP-020 识别录像与回放功能设计

> 状态：设计稿 v6（待评审）
> 目标：回放页既是**播放器**也是**录制入口**；录像产物必须能被回放页消费，用于 (a) 在预览 Surface 上播放，(b) 作为算法监测的数据源重新投喂。

---

## 目录

1. 需求定义
2. 方案选型
3. 存储格式
4. 录制实现
5. 回放实现
6. 数据流全景
7. 组件清单
8. 性能与容量
9. 隐私与合规
10. 分阶段实施
11. 待确认问题
12. 模块关系

---

## 1. 需求定义

### 1.1 需求清单

| # | 需求 | 说明 |
|---|---|---|
| R1 | 录像由**人工控制开始** | 点"开始录制"才开始，再点"停止"结束 |
| R2 | 录像产物可在**预览 Surface 上播放** | 回放页展示形态与融合监测一致 |
| R3 | 录像产物可**作为算法投喂数据源** | 回放时重新跑算法，与实时链路等价 |
| R4 | 回放支持**指定文件夹**作为数据源 | 可指向外部目录 |
| R5 | **不降采样，全分辨率 1600×1300** | 保存的每一帧与投喂算法的帧**逐字节一致** |
| R6 | **录制帧率 10fps** | 与算法处理节拍一致 |
| R7 | **边采边压（流式）** | 每帧到达即压缩写入，不是录完再压 |
| R8 | **录制功能归属回放页** | 回放页自带"录制"模式，独立于 `RecognitionActivity` |
| R9 | **回放预解压** | 提前解压到就绪帧池，播放路径零解压 |

### 1.2 需求推导

**R3 → 必须保存原始帧**

算法入口 `processFrame(frameData: ByteArray?, width, height, format)` 接受 **UYVY 原始字节流**。H.264 解码输出是 YUV420/NV12 且有损，重新投喂结果与录制时不一致。因此不能只存 MP4。

**R5 → 录像挂载点必须在 `processLoop`**

不降采样 = 录制的每一帧与 `FrameProcessor.processLoop()` 中 `p.data` 完全相同。挂载点在取到 `PendingFrame` 之后、算法推理之前，直接复用同一个 `ByteArray`（仅 `copyOf()` 防覆盖，不缩放不转格式）。

**R6 → 帧率天然对齐，无需节流**

算法实际处理节拍约 10fps（`FrameProcessor` 单槽替换丢弃了相机 20fps 的一半）。录像挂在 `processLoop`，帧率自动等于算法处理帧率。

**R7 → 索引必须流式写**

"录完再压"在内存上不可行（10fps × 60s × 4.16MB = 2.5GB）。流式写入要求索引**增量追加**，不能等录完再生成。

**R9 → 解压与播放解耦**

现场解压会导致播放抖动、拖拽卡顿。改为后台预解压填充帧池，播放时只取已就绪的帧。

---

## 2. 方案选型

### 2.1 存储语义

```
录制：原始 UYVY 帧 ──压缩──→ frames.bin（磁盘，约 1/3.5）
回放：frames.bin ──解压──→ 原始 UYVY 帧（逐字节相同）
                              ├→ 上屏渲染
                              └→ 投喂算法
```

磁盘存压缩态，用时解压还原。**无损**是硬要求：解压后与投喂算法的帧完全一致，算法结果才能复现。

不压缩的话全分辨率裸 YUV 是 4.16MB/帧，10fps 下 **2.5GB/分钟**，8GB 只能存 3 分钟。

### 2.2 压缩方案对比

| 方案 | 压缩比 | 编码耗时/帧 | 依赖 | 随机访问 | 8GB 可存 | 结论 |
|---|---|---|---|---|---|---|
| 裸 YUV | 1x | ~0 | 无 | 算术 | 3 分钟 | 体积过大 |
| zlib 单帧独立 | ~2x | ~15ms | JDK | 直接 seek | 6 分钟 | 压缩率低 |
| **Delta + zlib** | **~3.5x** | **~18ms** | **JDK** | 需 KEY 回溯 | **11.4 分钟** | **✓ 采用** |
| LZ4 | ~2.5x | ~3ms | 第三方 | 块独立 | 8 分钟 | 依赖不合规 |
| zstd | ~4x | ~10ms | 第三方/native | 块独立 | 13 分钟 | 依赖不合规 |

### 2.3 为什么是 Delta + zlib

**Delta**：`D[i] = F[i] - F[i-1]`（逐字节减法）。DMS 场景画面主体静止，相邻帧（100ms 间隔）绝大部分字节相同，Delta 后产生**大段连续 0x00**，zlib 对连续零值压缩效率极高。

**单帧独立 zlib 只能压到 2 倍**，因为单帧内像素相关性不强；加帧间 Delta 后提升到 3.5 倍。

**自适应 KEY**：每帧同时算 `D[i]` 和 `F[i]` 的压缩结果，取较小者，帧头 1 bit 标记。场景突变时自动退化为全量，**最差情况不比单帧 zlib 差**。

**Deflate 参数**：`BEST_SPEED`(1) + `DEFAULT_STRATEGY`，帧内压缩、窗口 32KB、不使用字典（跨帧相关性已由 Delta 利用）。

### 2.4 压缩率预估（1600×1300，4.16MB/帧）

| 场景 | 压缩比 | 单帧压缩后 |
|---|---|---|
| 静止（坐姿稳定） | 4~5x | 830~1040 KB |
| 微动（说话、轻微转头） | 3~4x | 1040~1390 KB |
| 剧烈变化（自适应切 KEY） | 1.5~2x | 2080~2770 KB |
| **综合平均** | **约 3.5x** | **约 1190 KB** |

**10fps 下约 11.6 MB/s，即 700 MB/分钟。**

---

## 3. 存储格式

### 3.1 目录布局

```
/data/data/com.skyworth.faceid/files/recordings/
└── 20261208_143052/
    ├── frames.bin       # 压缩帧序列（流式追加）
    ├── index.bin        # 帧索引（流式追加，每帧 16 字节）
    ├── results.jsonl    # 录制时算法结果（每行一条）
    └── meta.json        # 会话元信息（停止时写）
```

**为什么索引单独成文件**：R7 要求边采边压，`meta.json` 若每帧重写会导致 O(n²) 写放大。改为索引独立追加写，`meta.json` 只在停止时写一次。

### 3.2 frames.bin 格式

```
每帧结构（帧头 9 字节 + 压缩数据）：
┌──────┬────────────┬───────────────┬────────────────────┐
│ type │ rawLen(4B) │ compLen(4B)   │ zlib(D or F)       │
│ 1B   │            │               │ compLen 字节        │
└──────┴────────────┴───────────────┴────────────────────┘
```

- `type`：0=DELTA，1=KEY
- `rawLen`：压缩前长度（校验用，恒为 4,160,000）
- `compLen`：压缩后长度

### 3.3 index.bin 格式（定长 16 字节/帧）

```
┌──────────┬──────────┬──────────┬──────────────┐
│ t(4B)    │ off(4B)  │ len(4B)  │ type(4B)     │
│ 时间戳ms │ 文件偏移 │ 压缩长度 │ 0=DELTA 1=KEY│
└──────────┴──────────┴──────────┴──────────────┘
```

- **定长记录**，第 i 帧索引位置 = `i × 16`，随机访问 O(1)
- 每帧写入后立即 append，无需重写
- 1 小时录像索引约 576KB，可忽略

### 3.4 results.jsonl 格式

每行一条，流式追加。**包含完整诊断信息**（开合度、置信度、行为结果），回放时无需重跑算法即可复盘判定依据。

```json
{"i":0,"t":0,
 "faceId":"郭舜","sim":0.72,"conf":0.96,
 "eyeOpen":1,"eyeRatio":0.82,"mouthOpen":0,"mouthRatio":0.15,
 "fatigue":1,
 "beh":0,"behRaw":0,"behProbs":[0.91,0.06,0.03],
 "distract":0,"zone":3}
```

#### 字段定义

| 字段 | 类型 | 含义 | 数据来源 |
|---|---|---|---|
| `i` | int | 帧序号，与 `frames.bin` / `index.bin` 对齐 | 录制序号 |
| `t` | int | 相对开始的时间戳（ms） | 录像时钟 |
| **识别** | | | |
| `faceId` | string | `姓名` / `detected` / `unregistered` / `spoof` | `FaceIDResult.faceId` |
| `sim` | float | 人脸比对相似度（-1=无效） | `matchSimilarity` |
| `conf` | float | 人脸检测置信度 | `FaceIDResult.confidence` |
| **眼嘴（开合度 + 判定）** | | | |
| `eyeOpen` | int | 睁眼判定 1=睁 / 0=闭 | `FaceIDResult.eyeOpen` |
| `eyeRatio` | float | 眼睛**连续开合度**（0~1，1=全睁） | `FaceIDResult.eyeOpenRatio` |
| `mouthOpen` | int | 张嘴判定 1=张 / 0=闭 | `FaceIDResult.mouthOpen` |
| `mouthRatio` | float | 嘴部**连续开合度**（0~1，1=全张） | `FaceIDResult.mouthOpenRatio` |
| **疲劳** | | | |
| `fatigue` | int | 疲劳等级 0=正常 1=轻度 2=中度 3=重度 | 时序状态机输出 |
| **行为** | | | |
| `beh` | int | **时序确认后**的行为类别 0=正常 1=抽烟 2=打电话 | `AlgoSession.lastBehaviorClass` |
| `behRaw` | int | **本帧原始**行为类别（未时序确认，用于对照） | `FaceIDResult.behaviorClass` |
| `behProbs` | float[3] | 行为概率分布 `[P(normal),P(smoking),P(phone)]` | `behaviorProbs` |
| **分心** | | | |
| `distract` | int | 分心状态 0=专注 1=分心 | 分心判定输出 |
| `zone` | int | 视线落点编号（-1=未命中） | `zoneId` |

#### 体积估算

| 内容 | 字节/行 |
|---|---|
| 精简版（无诊断字段） | ~120 |
| **完整版（本文档采用）** | **~280** |
| 10fps × 60s | 600 行 ≈ **168 KB/分钟** |

相比 `frames.bin`（700MB/分钟），`results.jsonl` 的体积可忽略。

#### 为什么保留 `behRaw` 与 `beh`

行为判定有 **2s 时序延时**（抽烟/打电话需持续 2s 才确认）。`behRaw` 是本帧原始分类，`beh` 是确认后的结果。两者都记录，回放时才能复盘：

- "为什么第 30 帧就检测到抽烟，但第 50 帧才显示抽烟？" → 看 `behRaw` 从 30 帧开始就是 1，说明是时序延时在起作用
- 只记录 `beh` 的话，这个诊断信息就丢失了

同理，`sim` 保留 **-1** 表示无有效比对（库为空 / 人脸过小 / 未走识别分支），而不是填 0，避免回放时误判为"相似度 0%"。`eyeRatio` / `mouthRatio` 在无人脸时保持默认值（1.0 / 0.0），回放时结合 `faceId` 是否为空判断有效性。

### 3.5 meta.json 格式

```json
{
  "version": 6,
  "width": 1600,
  "height": 1300,
  "format": "uyvy422",
  "fps": 10,
  "frameBytes": 4160000,
  "frameCount": 2400,
  "codec": "delta+deflate",
  "keyInterval": 20,
  "startTimeMs": 1733567890123,
  "durationMs": 240000,
  "droppedFrames": 3,
  "status": "closed"
}
```

`status`：`recording`（异常退出时保持此值，回放页据此判断可恢复）/ `closed`。

### 3.6 KEY 帧策略与"拖拽回溯"

#### 什么是拖拽回溯

因为用了**帧间 Delta**（`D[i] = F[i] - F[i-1]`），第 i 帧只保存了"相对第 i-1 帧的差异"，不是完整画面。

- **顺序播放**没问题：本来依次解压 0→1→2，每帧只解压 1 次
- **拖拽到任意位置**有问题：第 47 秒的帧只存了"相对第 46 秒的差异"，必须先知道第 46 秒完整画面；第 46 秒又依赖第 45 秒……一路依赖回第 0 帧

不处理的话，拖一次要解压几百帧（数秒），完全不可用。

**解决**：每隔 N 帧插入 **KEY 帧**（完整画面，不依赖前一帧）。拖拽时往回找最近的 KEY，再顺序解压到目标帧。

```
拖到第 470 帧
  → 找 470 之前最近的 KEY（每 20 帧一个 → 第 460 帧）
  → 从 460 解压到 470（11 帧，约 220ms）
```

#### KEY 间隔选择

| KEY 间隔 | 拖拽最大解压帧数 | 耗时（18ms/帧） | 体积影响 |
|---|---|---|---|
| 每 10 帧（1s） | 10 帧 | ~180ms | +12% |
| **每 20 帧（2s）** | **20 帧** | **~360ms** | **+6%** |
| 每 30 帧（3s） | 30 帧 | ~540ms | +4% |

**建议每 20 帧**。若实测拖拽体验不佳，降到每 10 帧（180ms），体积 +12%。

### 3.7 分段与容量

| 项 | 值 |
|---|---|
| 单段最长 | 120 秒 |
| 单段最短 | 2 秒（低于此值丢弃） |
| 存储上限 | **8GB（已确认）**，超出淘汰最旧会话 |
| 保留期 | 7 天（可配置） |

全分辨率 + 10fps + 3.5x = **700 MB/分钟**，8GB 约 **11.4 分钟**。

---

## 4. 录制实现（边采边压）

### 4.1 挂载点

```
FrameDistributor.onFrame()
    → readFrame(hwBuffer) → ByteArray
    → FrameProcessor.submitFrame(data, w, h)
            └─→ mPending = PendingFrame(data, w, h)      ← 单槽，20fps 到达、10fps 消费

FrameProcessor.processLoop()（算法线程，约 10fps）
    → p = mPending ?: return
    → mPending = null
    → 【新增】recordingController?.offer(p.data, p.w, p.h)   ← 录像挂载点
    → 算法推理 → 结果回调
```

**为什么挂在 `processLoop` 而不是 `submitFrame`**：

1. **帧率对齐**：相机给 20fps，算法实际处理约 10fps，`submitFrame` 的单槽替换丢弃一半帧。若在 `submitFrame` 录像，会录到 20fps 但 `results.jsonl` 只有 10fps，帧与结果对不上
2. **零额外读**：`p.data` 就是投喂算法的同一份 `ByteArray`，引用相同、逐字节一致（满足 R5）
3. **不影响算法**：`offer()` 只入队，在推理开始前调用，不增加算法关键路径延迟

> ⚠️ **`data` 生命周期**：`p.data` 在下一帧到达后可能被复用。因此 **`offer()` 内部必须 `data.copyOf()`**（4.16MB 拷贝约 1ms，10fps 下可忽略）。

### 4.2 线程模型

```
算法线程（processLoop）
   │  offer(data) → copyOf() → 入队（有界 4 帧）
   ▼
录像线程（BACKGROUND 优先级）
   │  取帧 → Delta（持有前一帧引用）→ zlib → 追加写
   │                                        ├→ frames.bin
   │                                        ├→ index.bin（16B/帧）
   │                                        └→ results.jsonl
   └→ 每 2 秒 flush 一次
```

队列深度 4：10fps 下缓冲 400ms。压缩约 25ms/帧，每帧预算 100ms，余量充足。

### 4.3 内存占用

| 项 | 大小 |
|---|---|
| 当前帧（待压缩） | 4.16 MB |
| 前一帧（Delta 基准） | 4.16 MB |
| 压缩输出缓冲（复用） | 4.16 MB |
| 队列 4 帧 | 16.6 MB |
| **合计** | **约 29 MB** |

对比"录完再压"需缓存整段（10fps × 60s × 4.16MB = 2.5GB），**不可行**——这正是 R7 的必要性。

---

## 5. 回放实现

### 5.1 双链路零改动复用

现有两条链路都是**接口化**的，回放可零改动复用：

**渲染链路** — `EvsGL20CameraRenderer.setProvider(EvsBufferProvider)`：

```70:74:app/src/main/java/com/skyworth/faceid/core/FrameSession.kt
    fun createRenderer(): EvsGL20CameraRenderer {
        return EvsGL20CameraRenderer().apply {
            setProvider(mController)
        }
    }
```

**算法链路** — `FrameDistributor` 构造参数是 `FrameSource` 接口：

```23:30:algo/src/main/java/com/skyworth/faceid/frame/FrameDistributor.kt
class FrameDistributor(
    private val frameSource: FrameSource,
    private val frameProcessor: FrameProcessor,
    private val readFrame: (hwBuffer: HardwareBuffer, width: Int, height: Int) -> ByteArray?,
    private val algorithmEnabled: () -> Boolean
) {
```

回放实现 `PlaybackBufferProvider` 与 `PlaybackFrameSource`，**`EvsGL20CameraRenderer` / `FrameDistributor` / `FrameProcessor` / `IFaceIDAlgorithm` 全部无需修改**。

### 5.2 预解压（R9 核心）

**解压与播放解耦**：后台线程持续解压填充帧池，播放时只取已就绪的帧。

#### 为什么不能现场解压

1. **抖动**：每帧 20ms 解压，某帧波动到 40ms 就可能掉帧
2. **拖拽卡顿**：回溯 20 帧要 360ms，用户明显感知"点了没反应"
3. **无法预判**：播放进度可预知，没必要等用到才算

#### 架构

```
┌─────────────────────────────────────────────────────┐
│  预解压线程 FramePreDecoder（BACKGROUND）            │
│   持续向后解压，填充就绪帧池                          │
└──────────────────┬──────────────────────────────────┘
                   ▼
        ┌──────────────────────┐
        │  FramePool 环形缓冲   │  10 帧 × 4.16MB = 41.6MB
        │  已解压原始 UYVY      │
        └──────────┬───────────┘
                   │ 播放时直接取，零解压
                   ▼
        ┌──────────────────────┐
        │  渲染 / 算法投喂      │
        └──────────────────────┘
```

| 参数 | 值 | 说明 |
|---|---|---|
| 预解压深度 | **10 帧（1 秒）** | 池容量 41.6MB |
| 最低水位 | 3 帧 | 低于此值全力追赶 |
| 预解压速度 | 约 50 帧/秒（20ms/帧） | 是播放消耗（10fps）的 **5 倍** |
| 回放总内存 | **约 50MB** | 含池 |

**稳态行为**：预解压 50fps 远高于播放 10fps，池 0.2 秒内填满，之后预解压线程大部分时间在等待，**平均 CPU 占用低于 20%**。

#### 拖拽/seek 处理

```
用户拖到第 470 帧
   ↓
1. 清空 FramePool
2. 计算最近 KEY 帧（第 460 帧）
3. 同步解压 460→470（11 帧，约 220ms），先出画面
4. 后台继续预解压 471 起
```

首次出画面约 220ms，期间显示"定位中…"。若 KEY 间隔改为 10 帧，约 110ms。

#### 逐帧步进

目标帧大概率已在池中，**零延迟响应**。落在池边界外时预解压线程优先补齐。

> 不做整段预解压：2 分钟录像 = 1200 帧 × 4.16MB = 5GB，内存不可行。若用户反复拖拽同一段，可对当前窗口（前后各 5 秒）做扩展缓存（上限 200 帧，832MB），按需启用。

### 5.3 渲染链路

`EvsBufferProvider.getNewFrame()` 需返回 `EvsBufferDesc`（含 `HardwareBuffer`）：

1. 从 **FramePool** 直接取已解压的 UYVY 帧（零解压）
2. 写入 `HardwareBuffer`
3. 包装 `EvsBufferDesc` 返回

> **待实测**：`HardwareBuffer` YUV 写入兼容性。若受限，退化为「UYVY → RGB → RGBA_8888」，复用 `FaceIDAlgorithmImpl.uyvyToRgb`（`:1406`），代价约 30ms/帧@1600×1300（10fps 下占 30% 单核）。

### 5.4 算法链路

`FrameSource.onFrameData` 签名是 `(HardwareBuffer, Int, Int)`，算法需要 `ByteArray`：

| 方式 | 说明 | 建议 |
|---|---|---|
| A. 构造 `HardwareBuffer` 后走标准链路 | 与渲染共用 buffer，保证同帧 | **首选** |
| B. 扩展 `FrameSource` 增加 `onFrameBytes` | 直接给 ByteArray，跳过 buffer 中转 | 若 A 受阻再退 |

**R3 的价值**：解压出的帧与录制时投喂的帧逐字节相同，因此算法结果**可以完全复现**。这是"不降采样"带来的直接收益。

### 5.5 播放时钟与同步

```
预解压线程 ──→ FramePool（已解压，深度 10 帧）
                    │
PlaybackClock ──────┼─→ [渲染] PlaybackBufferProvider.getNewFrame()（拉，零解压）
（基于 index.bin）  └─→ [算法] PlaybackFrameSource.onFrameData()（推，零解压）
```

- 播放路径上没有解压操作，只从池取帧（O(1)）
- 两者共用 `session.currentIndex`，暂停/拖拽/倍速统一调 `clock.seekTo(i)`
- `seekTo` 时池清空并优先解压目标 KEY→目标帧（约 220ms），随后后台补齐

### 5.6 指定文件夹（R4）

- 内置：`files/recordings/*`
- 自定义：用户指定目录（如 `/sdcard/recordings/xxx`）
- 校验：
  1. `meta.json` 存在且 `version == 6`
  2. `frames.bin` 与 `index.bin` 长度一致
  3. `frameBytes == width * height * 2`
- 无 `meta.json` 时提供"手动指定参数"表单，直接回放外部裸 YUV

**外部兼容**：提供 `tools/decode_frames.py`（约 60 行），把 `frames.bin` + `index.bin` 还原成裸 `video.yuv` 供 `ffplay` 播放，或导出 PNG 序列。

### 5.7 回放页两种模式（R8）

```
┌──────────────────────────────────────────┐
│  [ 播放模式 | 录制模式 ]   ← 顶部 Tab      │
├──────────────────────────────────────────┤
│  播放模式：                               │
│    GLSurfaceView（PlaybackBufferProvider） │
│    + 面板（results.jsonl 或重算结果）      │
│    + 控制条（播放/暂停/拖拽/倍速）          │
│    + [选择录像 ▾] [选择文件夹…] [删除]      │
│                                          │
│  录制模式：                               │
│    GLSurfaceView（相机帧，复用 FrameSession）│
│    + 面板（实时算法结果）                  │
│    + [● 开始录制] [■ 停止]  录制中 00:23   │
│    + 剩余可录时长提示                      │
└──────────────────────────────────────────┘
```

**录制模式数据链路**：

```
FrameSession.getCameraController()（相机 HardwareBuffer）
    → FrameDistributor → FrameProcessor.submitFrame()
                            → processLoop()
                                ├─→ RecordingController.offer(p.data)   ← 录像
                                └─→ 算法推理 → 面板实时刷新
```

- 录制模式复用 `FrameSession`，保证"录到的帧 = 算法处理的帧"（R5）
- 切回播放模式时先 `stopRecording()`，再释放相机帧源
- 两模式互斥，录制中不允许切到播放模式

### 5.8 播放模式的两条输出路径

| 路径 | 数据来源 | 算法开销 | 用途 |
|---|---|---|---|
| **A（默认）** | `results.jsonl`（录制时算好的） | **0** | 快速回看"当时判定成什么" |
| B | `PlaybackFrameSource` → 算法 | ~19ms/帧 | 验证算法一致性、用旧录像测新算法 |

A 路径不需要算法链路，秒开；切 B 时启用完整算法链路，可做"录制时结果 vs 重算结果"逐帧对照。

---

## 6. 数据流全景

### 6.1 数据格式演变

```
相机输出          HardwareBuffer（UYVY，1600×1300，4.16MB/帧）
   │ readFrame()
   ▼
算法输入          ByteArray（UYVY 原始字节，与相机帧逐字节相同）
   │ copyOf() + Delta + zlib
   ▼
磁盘存储          frames.bin（压缩态，约 1.19MB/帧）
   │ Inflate + Delta 还原
   ▼
回放内存          原始 UYVY ByteArray（与算法输入逐字节相同）
   │
   ├─→ HardwareBuffer → GL 渲染上屏
   └─→ processFrame() → 算法推理
```

**核心不变式**：磁盘上的压缩态解压后，必须与当初投喂算法的 ByteArray 逐字节相同。

### 6.2 录制链路

```
┌──────────────────────────────────────────────────────────────────┐
│ 1. 采集                                                           │
│                                                                   │
│   CameraManager → FaceIDCameraController                          │
│        ↓ onFrameData(hwBuffer, w, h)                              │
│   FrameDistributor.onFrame()                                      │
│        ↓ readFrame(hwBuffer) → ByteArray                          │
│   FrameProcessor.submitFrame(data, w, h)                          │
│        ↓ 单槽替换（20fps 到达 → 实际消费 ~10fps）                   │
│   mPending = PendingFrame(data, w, h)                             │
└───────────────────────────────┬──────────────────────────────────┘
                                │
┌───────────────────────────────▼──────────────────────────────────┐
│ 2. 算法线程 processLoop()（~10fps）                                │
│                                                                   │
│   p = mPending ?: return                                          │
│   mPending = null                                                 │
│        ├──────────────────────────────────────┐                   │
│        │                                      ▼                   │
│        │   【录像】RecordingController.offer(p.data)               │
│        │        ↓ data.copyOf()（防下一帧覆盖，~1ms）              │
│        │        有界队列（深度 4）                                 │
│        │                                                          │
│        └─→ 【算法】IFaceIDAlgorithm.processFrame(p.data, w, h)     │
│                  ↓ ~19ms                                          │
│              FaceIDResult → 回调 → 面板实时刷新                     │
└───────────────────────────────┬──────────────────────────────────┘
                                │
┌───────────────────────────────▼──────────────────────────────────┐
│ 3. 录像线程（BACKGROUND 优先级）                                    │
│                                                                   │
│   取帧 → 前一帧做 Delta → zlib(BEST_SPEED) → 追加写                │
│                │                                                  │
│                ├─→ frames.bin        （帧头9B + 压缩数据）          │
│                ├─→ index.bin         （每帧16B：t/off/len/type）    │
│                └─→ results.jsonl     （每帧1行：完整诊断结果）       │
│                                                                   │
│   每 2 秒 flush；容量超 8GB 淘汰最旧会话                            │
└──────────────────────────────────────────────────────────────────┘
```

**三个文件严格一一对应**：`frames.bin` 第 i 帧 ⟷ `index.bin` 第 i 条 ⟷ `results.jsonl` 第 i 行。

### 6.3 回放链路

```
┌──────────────────────────────────────────────────────────────────┐
│ 1. 预解压线程 FramePreDecoder（BACKGROUND，~50 帧/秒）              │
│                                                                   │
│   读 index.bin 第 i 条 → 定位 frames.bin 偏移 → Inflate → Delta 还原 │
│        ↓                                                          │
│   原始 UYVY ByteArray（4.16MB）                                    │
│        ↓                                                          │
│   推入 FramePool（环形缓冲，深度 10 帧 ≈ 41.6MB）                   │
│                                                                   │
│   预解压 50fps ≫ 播放消耗 10fps，池始终满                           │
└────────┼──────────────────────────────────────────────────────────┘
         │
┌────────▼──────────────────────────────────────────────────────────┐
│ 2. 播放时钟 PlaybackClock（按 index.bin 的 t 时间戳推进）            │
│                                                                   │
│   通知当前应播帧号 i；暂停/拖拽/倍速统一控制                          │
│        │                                                          │
│        ├───────────────────────────┐                              │
│        ▼                           ▼                              │
│  【渲染路径】                  【算法路径】（可选，路径 B）           │
│  PlaybackBufferProvider        PlaybackFrameSource                │
│  .getNewFrame()（拉）          .onFrameData()（推）                │
│        │                           │                              │
│   FramePool.poll(i)            FramePool.poll(i)                  │
│        │  零解压                   │  零解压                       │
│        ▼                           ▼                              │
│   UYVY → HardwareBuffer        FrameDistributor                   │
│        │                           ↓                              │
│        ▼                      FrameProcessor                     │
│   EvsGL20CameraRenderer            ↓                              │
│        │                      IFaceIDAlgorithm.processFrame()     │
│        ▼                           ↓                              │
│   GLSurfaceView 上屏           FaceIDResult → 面板刷新             │
│        │                                                          │
│        └──────────┬────────────────┘                              │
│                   ▼                                               │
│         FaceOverlayView 叠加（results.jsonl 或新算法结果）          │
└───────────────────────────────────────────────────────────────────┘
```

### 6.4 关键时序约束

| 约束 | 原因 |
|---|---|
| 录像必须在 `processLoop` 取到 `p` 之后 | 保证录制帧 = 算法处理帧，`results.jsonl` 与 `frames.bin` 对齐 |
| `offer()` 内必须 `copyOf()` | `p.data` 下一帧可能被复用 |
| `offer()` 必须非阻塞（有界队列 + 丢帧） | 不能拖慢算法线程 |
| 预解压速度 > 播放速度 | 池才能保持充盈，播放路径零等待 |
| `seekTo` 先同步解压目标 KEY 段 | 否则拖拽要等池慢慢填 |
| 录制/播放两模式互斥 | 相机帧源与文件帧源不能同时占用 |

### 6.5 线程与内存总览

| 线程 | 职责 | 优先级 | 峰值内存 |
|---|---|---|---|
| 帧线程（EVS 回调） | 读帧 → 提交算法 | 默认 | — |
| 算法线程 `processLoop` | 录像入队 + 算法推理 | 默认 | ~4MB |
| 录像线程 | Delta + zlib + 写盘 | BACKGROUND | ~29MB |
| 预解压线程 | Inflate + Delta 还原 → FramePool | BACKGROUND | ~50MB（含池） |
| GL 渲染线程 | 取帧 + 上屏 | 默认 | ~8MB |
| 主线程 | UI、时钟推进 | UI | — |

---

## 7. 组件清单

### 7.1 `:algo` 模块

| 类 | 职责 |
|---|---|
| `RecordingController` | 录制生命周期、入队、容量淘汰 |
| `YuvFrameCodec` | Delta + zlib 编解码、自适应 KEY |
| `RecordingSession` | 读写 `frames.bin` / `index.bin` / `results.jsonl`，KEY 回溯解压 |
| `FramePool` | 就绪帧池（环形缓冲）：预解压生产，渲染/算法消费 |
| `FramePreDecoder` | 预解压线程：持续解压填充帧池，seek 时优先解压目标段 |
| `RecordingRepository` | 目录扫描、列表、删除、容量统计、目录校验 |
| `PlaybackFrameSource` | `FrameSource` 实现，从 FramePool 取帧 |
| `PlaybackClock` | 播放进度、暂停、拖拽、倍速 |

### 7.2 `:app` 模块

| 类 | 职责 |
|---|---|
| `PlaybackActivity` | 回放页（播放模式 + 录制模式） |
| `PlaybackBufferProvider` | `EvsBufferProvider` 实现（播放模式） |
| `RecordingModeController` | 录制模式的相机链路管理与状态 |
| `activity_playback.xml` | 布局（含顶部 Tab 切换） |
| 主页 `btn_playback` | 入口 |

### 7.3 依赖

**零第三方依赖**：`Deflater` / `Inflater` / `RandomAccessFile`。

---

## 8. 性能与容量

### 8.1 容量

全分辨率 1600×1300 + 10fps + 3.5x 压缩 = **700 MB/分钟**。

| 存储上限 | 可存时长 |
|---|---|
| 2 GB | 约 2.9 分钟 |
| **8 GB（已确认）** | **约 11.4 分钟** |
| 16 GB | 约 23 分钟 |

### 8.2 编码耗时

| 步骤 | 耗时（1600×1300） |
|---|---|
| `copyOf()` 4.16MB | ~1 ms |
| Delta 逐字节 | ~8 ms |
| zlib (BEST_SPEED) | ~10~18 ms |
| 写盘（1.2MB） | ~12 ms（异步 IO） |
| **合计** | **约 19~27 ms/帧** |

10fps 每帧预算 100ms，余量充足。但与算法线程（19ms/帧）合计约 40ms，两线程并行时 CPU 压力需实测。

### 8.3 解压耗时（预解压线程，不占播放路径）

| 步骤 | 耗时 |
|---|---|
| Inflate | ~12 ms |
| Delta 还原 | ~8 ms |
| **合计** | **约 20 ms/帧（约 50 帧/秒）** |

预解压 50fps 是播放消耗 10fps 的 **5 倍**，池 0.2 秒填满，之后大部分时间等待，平均 CPU 占用低于 20%。

- 顺序播放：池始终满，播放路径零解压
- 拖拽：首帧需 220ms（KEY 回溯 11 帧），期间显示"定位中…"

### 8.4 内存

| 场景 | 占用 |
|---|---|
| 录制 | 约 **29 MB** |
| 回放（帧池 10 帧 + 当前帧 + 压缩读缓冲） | 约 **50 MB** |
| 回放（启用扩展缓存 200 帧） | 约 **850 MB**（按需） |

帧池 41.6MB 是回放的主要内存开销，换来播放路径零解压。内存紧张可降到 6 帧（25MB）。

### 8.5 主要风险与缓解

| 风险 | 缓解 |
|---|---|
| 算法 + 编码两线程抢 CPU | 录像线程 `BACKGROUND`；有界队列丢帧；实测帧率下降则降 fps |
| 原始 YUV 体积大，录制时长受限 | 8GB 上限 + 淘汰最旧 + 剩余时长提示 |
| `HardwareBuffer` YUV 写入兼容性 | 实测验证；不行退化为 RGBA（+30ms/帧） |
| Delta 链导致拖拽慢 | KEY 每 20 帧；必要时降到每 10 帧 |

---

## 9. 隐私与合规

1. **存储位置**：应用私有目录 `files/recordings/`，不写公共存储
2. **权限**：内置录制无需新权限；自定义 `/sdcard` 目录需存储权限
3. **保留期**：7 天自动清理 + 一键清空
4. **录制提示**：常驻"录制中"指示，避免无感知采集
5. **不入版本控制**：`.gitignore` 排除

---

## 10. 分阶段实施

### 阶段一：编解码内核
1. `YuvFrameCodec`：Delta + zlib + 自适应 KEY
2. **无损校验**：解压结果与原始帧逐字节比对
3. 实测压缩比与编码耗时（用真实 DMS 帧）

### 阶段二：录制（回放页录制模式）
4. `RecordingSession` 流式写入（`frames.bin` / `index.bin` / `results.jsonl`）
5. `RecordingController` 挂到 `processLoop`，与算法帧严格对齐
6. 回放页「录制模式」：拉起相机链路 + 开始/停止按钮 + 状态指示
7. **实测录制时算法帧率是否下降**

### 阶段三：回放 - 画面（R2）
8. `FramePool` + `FramePreDecoder`：预解压线程与就绪帧池
9. `PlaybackBufferProvider`，验证 YUV → HardwareBuffer
10. `PlaybackActivity` 基础播放（播放路径零解压）
11. 叠加层按 `results.jsonl` 展示录制时结果

### 阶段四：回放 - 算法投喂（R3）
12. `PlaybackFrameSource` 接入 `FrameDistributor`
13. 双链路时钟同步
14. **一致性验证**：回放跑出的结果与 `results.jsonl` 逐帧比对

### 阶段五：指定文件夹（R4）+ 增强
15. 文件夹选择 + 校验 + 无 meta 时手动指定参数
16. `tools/decode_frames.py` 导出脚本
17. 关键事件跳转、导出 U 盘

---

## 11. 待确认问题

### 已确认

| 项 | 结论 |
|---|---|
| 存储上限 | **8GB**（约 11.4 分钟） |
| 录制入口 | **归属回放页**，与识别页解耦（R8） |
| 分辨率 | 全分辨率 1600×1300，不降采样（R5） |
| 帧率 | 10fps，与算法节拍天然对齐（R6） |
| 压缩时机 | 边采边压，流式写入（R7） |
| 回放解压 | 预解压到帧池，播放路径零解压（R9） |
| 压缩方案 | Delta + zlib，零第三方依赖 |

### 待确认

1. **KEY 间隔**：每 20 帧（拖拽回溯约 360ms）是否可接受？要更跟手可降到每 10 帧（180ms，体积 +12%）。
2. **`HardwareBuffer` YUV 写入**：需设备实测，若不可行退化为 RGBA（+30ms/帧，10fps 下占 30% 单核）。
3. **自定义文件夹权限**：是否支持 `/sdcard` 下的外部目录？涉及存储权限申请。
4. **是否要 MP4 预览**：额外编码 +30MB/分钟，可让回放"不解压直接播"并方便导出。
5. **回放默认路径**：默认走 A（`results.jsonl`，零开销）还是 B（重跑算法，更接近实时感）？
6. **录制模式的算法范围**：跑完整算法（识别+疲劳+分心+行为，19ms/帧）还是仅识别？前者回放面板才有完整内容。

---

## 12. 模块关系

| 模块 | 关系 |
|---|---|
| `FrameProcessor.processLoop` | **录像挂载点** |
| `FrameProcessor.submitFrame` | 现有 dump 挂载点，录像不在此处（避免录到被丢弃的帧） |
| `FrameDistributor` | 帧数据源；回放时复用 |
| `FrameSource` 接口 | 回放实现 `PlaybackFrameSource` |
| `EvsBufferProvider` | 回放实现 `PlaybackBufferProvider` |
| `EvsGL20CameraRenderer` | 无需修改 |
| `IFaceIDAlgorithm` | 无需修改 |
| `FrameSession` | 播放模式不复用（单例硬绑相机）；录制模式复用（取相机帧） |
| `AlgoSession` | 持有 `RecordingController`；播放模式另建 `FrameProcessor` |
| `FaceOverlayView` | 回放页复用 |
| `FusionMonitorActivity` | 回放页 UI 参照 |
| `FaceIDAlgorithmImpl.uyvyToRgb` | HardwareBuffer YUV 写入受阻时复用 |
| `RecognitionActivity` | **无需修改**（录制能力已迁至回放页） |
