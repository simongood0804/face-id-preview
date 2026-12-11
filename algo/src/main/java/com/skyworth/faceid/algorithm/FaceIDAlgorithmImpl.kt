/*
 * Copyright (C) 2024 Skyworth. All rights reserved.
 */

package com.skyworth.faceid.algorithm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.util.Log
import atlas.face.sdk.FaceFlag
import atlas.face.sdk.FaceImage
import atlas.face.sdk.FaceResult
import atlas.face.sdk.FaceSDK
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Face ID 算法实现 —— 基于 [face-sdk-v1.1.4.aar]（AAR 集成）。
 *
 * 对接文档：proposals/FACEP-006-迁移算法库为AAR集成.md
 * 部署步骤：
 *   1. DLC 模型文件从 assets/models/ 解压到设备存储
 *   2. 调用 [initialize] 时初始化 AAR SDK pipeline
 *   3. 每帧调用 [processFrame] 进行人脸检测/活体/识别
 *
 * 线程安全：一个实例绑定一个线程，不支持多线程共享。
 */
class FaceIDAlgorithmImpl : IFaceIDAlgorithm {

    private val TAG = "FaceIDAlgorithm"

    /** 连续 dump 输出模式。 */
    enum class ContinuousDumpMode { PNG, JPEG, VIDEO }

    @Volatile
    private var mInitialized = false

    /** AAR FaceSDK 实例，替代旧 mNativeHandle。 */
    private var mFaceSDK: FaceSDK? = null

    // ---- [APP-PERF] FaceSDK 调用耗时统计（算法线程串行访问）----
    private var mPerfSdkFrames = 0
    private var mPerfSdkSumMs = 0L
    private var mPerfSdkMaxMs = 0L

    /** 裁剪偏移（FrameProcessor 在 processFrame 前通过 [setCropOffset] 设置）。 */
    @Volatile var mCropOffsetX: Int = 0
    @Volatile var mCropOffsetY: Int = 0

    /** 设置裁剪偏移（ROI 左上角在原图坐标中的偏移）。 */
    override fun setCropOffset(x: Int, y: Int) {
        mCropOffsetX = x
        mCropOffsetY = y
    }

    /** 最近一次下发的法规分心时长阈值（ms），避免重复 set。 */
    @Volatile
    private var mDistractThresholdMs = -1

    /**
     * 设置当前车速，并按法规分档下发分心时长阈值给 SDK（`setDistractThresholdMs`）。
     *
     * 分档口径（`DISTRACT_MS_*`，对齐 ADDW / GB/T 41797）：
     * - 车速 ≥ 50 km/h → 3500ms（ADDW 高速档）
     * - 20 ≤ 车速 < 50 → 6000ms（ADDW 低速档）
     * - 车速 < 20 或未知 → 3000ms（GB/T 41797 头姿异常持续时长）
     *
     * 阈值未变化时不重复调用（SDK 侧为时间累计，帧率无关）。
     */
    override fun setVehicleSpeed(speedKmh: Float) {
        val target = regulateDistractMs(speedKmh)
        if (target == mDistractThresholdMs) return
        val sdk = mFaceSDK ?: return
        try {
            val ok = sdk.setDistractThresholdMs(target)
            mDistractThresholdMs = target
            Log.i(TAG, "setDistractThresholdMs($target)=$ok (speed=$speedKmh km/h)")
        } catch (e: Throwable) {
            Log.w(TAG, "setDistractThresholdMs($target) failed", e)
        }
    }

    /** 按车速返回法规要求的分心时长阈值（ms）。 */
    private fun regulateDistractMs(speedKmh: Float): Int = when {
        speedKmh >= 50f -> DISTRACT_MS_HIGH_SPEED
        speedKmh >= 20f -> DISTRACT_MS_MID_SPEED
        else -> DISTRACT_MS_LOW_SPEED
    }

    /** 头姿 solvePnP 固定对应点数（转发 SDK 静态接口；异常/不可用时返回 0）。 */
    override fun headposeCorrPairNum(): Int = try {
        FaceSDK.headposeCorrPairNum()
    } catch (e: Throwable) {
        Log.w(TAG, "headposeCorrPairNum failed", e)
        0
    }

    /** 第 k 对头姿对应点的 2D landmark 索引（转发 SDK 静态接口；不可用时返回 -1）。 */
    override fun headposeCorr2dIndex(k: Int): Int = try {
        FaceSDK.headposeCorr2dIndex(k)
    } catch (e: Throwable) {
        Log.w(TAG, "headposeCorr2dIndex($k) failed", e)
        -1
    }

    /**
     * 动态配置算法流程（FACEP-011 功能划分）。
     *
     * 按模块裁剪运行的模型：如人脸识别模块只跑 DETECTION|RECOGNITION|LIVENESS|LANDMARK，
     * 不跑 HEADPOSE/GAZE（疲劳/分心用）。在 acquire 时调用，控制每帧推理的模型。
     *
     * @param flag [atlas.face.sdk.FaceFlag] 按位或组合；null 保留当前。
     */
    fun configure(flag: Int) {
        if (mCurrentFlag == flag) return
        val sdk = mFaceSDK ?: return
        try {
            sdk.configure(flag)
            mCurrentFlag = flag
            Log.i(TAG, "configure: flag=$flag")
        } catch (e: Exception) {
            Log.e(TAG, "configure: failed flag=$flag", e)
        }
    }

    /** 当前启用的 FaceFlag。 */
    fun currentFlag(): Int = mCurrentFlag

    /**
     * 切换算法流程并复位眼嘴管线（FACEP-011 功能切换）。
     *
     * 模块切换（如人脸识别 → 疲劳监测）时调用：
     * - [configure] 更新 FaceFlag（控制每帧推理的模型）；
     * - reset 眼嘴状态机与校准器，清除上一模块残留的闭眼计时/校准基准，
     *   确保新模块眼嘴判定从干净状态开始。
     *
     * @param flag [atlas.face.sdk.FaceFlag] 按位或组合。
     */
    fun setFlagAndReset(flag: Int) {
        configure(flag)
        // 复位眼嘴判定（动态校准基准 + 眼睛滞回状态；防抖状态机已去除）
        try {
            mEyeMouthCalibrator.reset()
            mEyeWasOpen = true
            mEyeWasOpenLocal = true
            Log.i(TAG, "setFlagAndReset: eye/mouth calibrator reset, flag=$flag")
        } catch (e: Exception) {
            Log.w(TAG, "setFlagAndReset: reset error", e)
        }
    }

    // ============================================================
    // FACEP-020：眼嘴校准状态快照（录制写入 meta，回放恢复基准）
    // ============================================================

    /**
     * 录制开关：开启后每帧保存"本帧处理前"的眼嘴校准状态，
     * 由录制回调在**同一算法线程**读取并随帧记录落盘。
     */
    fun setRecordCalibrationSnapshotEnabled(enabled: Boolean) {
        mCaptureCalibForRecording = enabled
        if (!enabled) mPreFrameCalibState = null
    }

    /** 最近一帧处理前的校准状态（录制回调读取；无则 null）。 */
    fun preFrameCalibrationState(): FloatArray? = mPreFrameCalibState

    /** 最近一帧处理完成后的基准（录制逐帧落盘用；无则 null）。 */
    fun postFrameBaseline(): FloatArray? = mPostFrameBaseline

    /**
     * 设置外部基准（`[eyeHigh, eyeLow, mouthHigh, mouthLow]`）。
     *
     * 回放 seek 到中间帧时传入该帧录制基准；顺序播放时传 null，恢复校准器自身演化。
     */
    fun setExternalBaseline(baseline: FloatArray?) {
        mExternalBaseline = baseline
    }

    /** 用指定高/低基准把原始量纲归一化到 0~1（区间塌缩时保护返回 1f）。 */
    private fun normalizeWith(value: Float, high: Float, low: Float): Float {
        val range = high - low
        if (range <= 0f) return 1f
        return ((value - low) / range).coerceIn(0f, 1f)
    }

    /** 导出当前眼嘴校准状态（诊断/兜底用）。 */
    override fun exportEyeMouthCalibration(): FloatArray? = mEyeMouthCalibrator.exportState()

    /**
     * 恢复眼嘴校准状态（回放重跑前调用）。
     *
     * 必须在 [setFlagAndReset]（acquire 时执行，会 reset 校准器）之后调用。
     */
    override fun restoreEyeMouthCalibration(state: FloatArray?) {
        mEyeMouthCalibrator.importState(state)
        Log.i(TAG, "restoreEyeMouthCalibration: ${state?.size ?: 0} floats")
    }

    /** 模型文件存储目录。 */
    private var mModelDir: String = ""

    /** 当前启用的 FaceFlag（默认 ALL，模块可裁剪，FACEP-011 功能划分）。 */
    private var mCurrentFlag: Int = atlas.face.sdk.FaceFlag.ALL

    // ============ 帧 dump（调试用，手动触发） ============
    /** 应用 Context（属性变化时重新应用 dump 状态用）。 */
    private var mAppContext: Context? = null
    /** dump 目录（与传给算法的路径一致）。 */
    private var mDumpDir: String? = null
    /** 已 dump 的帧计数（用于生成文件名 index）。 */
    private var mDumpFrameCount = 0
    /** 连续 dump 是否进行中。 */
    @Volatile private var mContinuousActive = false
    /** 连续 dump 定时任务句柄（用于手动停止）。 */
    private var mContinuousFuture: ScheduledFuture<*>? = null
    /** 连续 dump 子目录（debugDump/continuous）。 */
    private var mContinuousDir: File? = null

    /**
     * 相机内参 [fx, fy, cx, cy]（来自标定文件，单位像素）。
     * 用于视线射线透视投影绘制（SDK 只有 setCameraIntrinsic，无 get 接口）。
     * 未设置时视线绘制回退为正交画法（与 C 侧 draw_gaze_ray 行为一致）。
     */
    private var mCamIntrinsic: FloatArray? = null

    /**
     * 相机外参正视基准 [pitch, yaw, roll]（度，来自标定文件 `camera_extrinsic.fwd_*`）。
     * 用于把车辆系（F→W）数据变换回相机系做投影，以及人脸朝向正向示意。
     */
    private var mFwdRot: FloatArray? = null

    /** 相机外参平移 `t_cw`（车辆系，**厘米**，来自标定文件 `camera_extrinsic.t_cw`）。 */
    private var mTCw: FloatArray? = null
    /** 连续 dump 保存子目录（采集线程写）。 */
    private var mContinuousSaveDir: File? = null

    /** 最近一帧原始 RGB888 数据缓存（手动触发时保存此帧）。 */
    private var mLatestFrame: ByteArray? = null
    private var mLatestW = 0
    private var mLatestH = 0
    /** dump 后台执行线程。 */
    private val mDumpExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    /** 连续 dump 定时线程（独立于 mDumpExecutor，避免长时间占用阻塞其他 dump）。 */
    private val mContinuousExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor()
    /** 主线程 Handler，用于完成回调。 */
    private val mMainHandler = Handler(Looper.getMainLooper())
    /** 上一次读取到的属性值，用于检测变化。 */
    @Volatile private var mLastDumpPropValue: String? = null
    /** 上一次检查 dump 属性的时刻（elapsedRealtime，用于节流）。 */
    private var mLastDumpPropCheckMs = 0L
    /** 属性名。 */
    private val PROP_DUMP_ENABLE = "algorithm_face_dump_enable"

    /**
     * 眼睛/嘴巴判定来源开关的系统属性名。
     *
     * - `sdk`（默认）：用 face-sdk 1.0.6 算法输出（YOLO11 四类检测 + SDK mouthOpen）
     * - `local`：用本地 68 点几何（EAR/MAR + 动态校准）
     *
     * 运行期热切换，无需重编/重启：
     * ```
     * adb shell setprop algorithm_eye_mouth_source local
     * adb shell setprop algorithm_eye_mouth_source sdk
     * ```
     * 取值无法识别时按 `sdk` 处理。
     */
    private val PROP_EYE_MOUTH_SOURCE = "algorithm_eye_mouth_source"

    /** 判定来源默认值（与 [PROP_EYE_MOUTH_SOURCE] 未设置时的行为一致）。 */
    private val EYE_MOUTH_SOURCE_DEFAULT = "sdk"

    /** 上一次读到的判定来源，用于检测变化并打日志。 */
    @Volatile private var mLastEyeMouthSource: String? = null

    /**
     * 写系统属性失败时的进程内兜底值（null = 未设置，按属性读结果处理）。
     * 车机等系统应用通常有写权限，正常路径不会用到。
     */
    @Volatile private var mForceLocalEyeMouth: Boolean? = null
    /** 导出 dump 图像的目标目录（sdcard）。 */
    private val SDCARD_DUMP_DIR = "/sdcard/debugDmsDump"

    /** 模型文件清单（必须与 manifest.json 中引用的模型一致）。 */
    // 注：face-sdk 1.0.2 已改用 facialPoints(68点) 内部处理眼部，不再需要外部 pfld_eye 模型，
    // 故从清单移除 pfld_eye_int8.dlc（manifest.json 与该 dlc 已同步删除）。
    //
    // 2026-10-09（face-sdk 1.0.4）：manifest 同步更新，行为模型换代为
    // behavior_mbv2_v26r4qat2ep8（旧 behavior_mbv2_v17 已从 assets 删除），并纳入
    // ptgaze_mpiigaze（眼动）。本清单须与 manifest 严格一致，否则 vendor 目录会因
    // "看似缺文件"而回退到应用内解压目录（走不到设备上的最新模型）。
    //
    // 2026-10-20：68 点 + 头姿换代为 tddfa68_int8（单模型同时输出 68 点与头部姿态，
    // 输出 [1,62] 由 SDK 内部拆分），替换原 pipnet68_int8 + hopenet_mbv2_int8 两个模型
    // （这两个 dlc 已从 assets 删除，manifest 不再引用）。点位仍为 300W 68 点标准顺序，
    // 不影响 LandmarkIndexMapping 的区域映射。
    //
    // 2026-11-02（face-sdk 1.0.6）：行为模型换代为 behavior_yolo11_mix4_320_int8
    // （YOLO11，det-box-cropped ROI 320，同时输出 open_eye/closed_eye/smoking/phone 四类），
    // 原 behavior_mbv2_v26r4qat2ep8_int8 已从 assets 与 manifest 移除。
    //
    // 2026-11-20（face-sdk 1.0.7，dev_gaze_new 新视线方案）：
    // - 眼动不再是 ptgaze_mpiigaze，改为 **eye.dlc 17 点眼部** + 眼球转动中心几何模型；
    // - ptgaze_mpiigaze_int8.dlc 已从 assets 与 manifest 移除，新增 eye.dlc；
    // - 视线需在分心页「拍摄基准」标定一次（SDK calibrateGazeCenter），基准帧持久化后
    //   每次初始化重新标定，基准在进程内共享给融合页。
    private val REQUIRED_MODEL_FILES = listOf(
        "det_500m_int8.dlc",
        "face_antispoof_int8.dlc",
        "tddfa68_int8.dlc",
        "w600k_mbf_int8.dlc",
        "behavior_yolo11_mix4_320_int8.dlc",
        "eye.dlc",
        "manifest.json",
        "dms_calibration.json"
    )

    /** 系统级模型目录（可被外部更新）。 */
    private val VENDOR_MODEL_DIR = "/vendor/etc/faceid"

    /** 录入管理器（延迟初始化）。 */
    private var mEnrollmentManager: FaceEnrollmentManager? = null

    /** 眼睛/嘴巴单帧几何判定器（EAR/MAR → 连续开合度）。 */
    private val mEyeMouthEstimator = EyeMouthStateEstimator()

    /** 眼睛/嘴巴阈值动态校准器（维护睁/闭眼、张/闭嘴基准，动态换算阈值）。 */
    private val mEyeMouthCalibrator = EyeMouthCalibrator()

    // ---- FACEP-020：录制/回放眼嘴校准状态复现 ----

    /** 录制中：每帧保存"本帧处理前"的校准状态（供回放恢复基准）。 */
    @Volatile
    private var mCaptureCalibForRecording = false

    /** 最近一帧处理前的校准状态快照（算法线程写入，录制回调同线程读取）。 */
    @Volatile
    private var mPreFrameCalibState: FloatArray? = null

    /** 最近一帧**处理完成后**的基准 `[eyeHigh, eyeLow, mouthHigh, mouthLow]`（录制逐帧落盘）。 */
    @Volatile
    private var mPostFrameBaseline: FloatArray? = null

    /**
     * 外部指定基准：非空时归一化优先用它，而不是校准器自己演化的 high/low。
     *
     * 回放 **seek 到中间帧** 时使用（校准器演化状态回不去，改用该帧录制基准）；
     * 顺序播放时保持 null，仍由校准器逐帧演化。
     */
    @Volatile
    private var mExternalBaseline: FloatArray? = null

    // ============================================================
    // 视线基准（base）标定 —— 眼球转动中心几何视线（face-sdk 1.0.7）
    // ============================================================
    // SDK 的转动中心只能由「一帧正视图像」现场标定，或由 zone-config 的
    // gaze_rc 段（数值默认基准）提供，没有导出/回灌接口。所以这里：挑一帧
    // 质量最好的正视帧 → calibrateGazeCenter → 把该帧原始像素落盘
    // （GazeBaseStore），下次初始化原样回灌重新标定。

    /** 当前生效的基准；null = 未标定（此时 SDK 走标定前的眼/头加权视线）。 */
    @Volatile
    private var mGazeBase: GazeBaseCalibration? = null

    /** 标定文件是否带 gaze_rc 段（SDK 已据此注入数值默认基准）。 */
    @Volatile
    private var mConfigHasGazeRc = false

    /** 基准变化回调（在算法线程触发，UI 层需自行切线程）。 */
    @Volatile
    override var onGazeBaseChanged: ((GazeBaseCalibration) -> Unit)? = null

    /** 是否正在采集基准帧。 */
    @Volatile
    private var mGazeBaseCapturing = false

    /** 采集开始时刻（`elapsedRealtime`，含 1s 前置延迟）。 */
    private var mGazeBaseBeginMs = 0L

    /** 采集窗口内两眼几何可信的候选帧数。 */
    private var mGazeBaseCandidateFrames = 0

    /** 最近一次标定导出的 JSON（SDK 2.1 `exportGazeCalibJson`，持久化用）。 */
    private var mLastGazeCalibJson: String? = null

    /** 最近一次采集失败原因（UI 提示用，成功后清空）。 */
    @Volatile
    private var mGazeBaseRejectReason: String? = null

    /** 当前最优候选帧的评分（两眼可信优先，其次头姿偏差最小）。 */
    private var mGazeBestScore = -1f

    /** 当前最优候选帧的原始 RGB 像素（仅在评分更优时拷贝，避免每帧 6MB 复制）。 */
    private var mGazeBestFrame: ByteArray? = null
    private var mGazeBestWidth = 0
    private var mGazeBestHeight = 0
    private var mGazeBestIris = FloatArray(4)

    /** 一帧待标定的正视帧。 */
    private class GazeCalibFrame(
        val score: Float,
        val data: ByteArray,
        val width: Int,
        val height: Int
    )

    /**
     * 质量最好的前 [GAZE_BASE_CALIB_FRAMES] 帧，供 SDK 多帧联合标定。
     * SDK 的 rho/转动中心是跨帧平均量，多张正视帧比单帧重复推理更稳。
     */
    private val mGazeCalibFrames = ArrayList<GazeCalibFrame>()

    /** 相机内参缓存 `[fx, fy, cx, cy, width, height]`（标定文件加载后读取，供渲染层投影）。 */
    @Volatile
    private var mCameraIntrinsic: FloatArray? = null

    /** 相机畸变缓存 `[k1, k2, p1, p2]`（投影回原图时必须施加同一畸变模型）。 */
    @Volatile
    private var mCameraDistortion: FloatArray? = null

    /** 眼睛滞回状态：上一帧是否睁眼（滞回区间内维持上一状态，防半开合抖动）。 */
    private var mEyeWasOpen = true

    /**
     * 本地方案（方案 A）的眼睛滞回状态，与 [mEyeWasOpen]（方案 B/算法）独立维护。
     * 仅用于双方案对比实测，确认准确率后可连同对比逻辑一并移除。
     */
    private var mEyeWasOpenLocal = true

    /** 最近一次打印的 faceId 状态键（减少刷屏：仅状态变化时打印）。 */
    private var mLastLoggedFaceKey: String? = null

    /** [GAZE-DIAG] 诊断日志节流计数器（约每 30 帧一条）。 */
    private var mGazeDiagCounter = 0

    /**
     * 设置录入管理器（在 [initialize] 之后调用）。
     */
    fun setEnrollmentManager(manager: FaceEnrollmentManager) {
        mEnrollmentManager = manager
    }

    /**
     * 已导入人脸数量（识别模块 UI 展示）。
     * 透传 [FaceEnrollmentManager.getCount]；未注入录入管理器时返回 0。
     */
    override fun getEnrolledCount(): Int = mEnrollmentManager?.getCount() ?: 0

    // ============================================================
    // FACEP-012：手动录入 / 人脸管理（透传至 FaceEnrollmentManager）
    // ============================================================

    override fun isEnrolling(): Boolean = mEnrollmentManager?.isEnrolling ?: false

    override fun startManualEnrollment() {
        mEnrollmentManager?.startManualEnrollment()
    }

    override fun stopManualEnrollment() {
        mEnrollmentManager?.stopManualEnrollment()
    }

    override fun onEnrollmentFrame(emb: FloatArray, score: Float): Boolean =
        mEnrollmentManager?.onEnrollmentFrame(emb, score) ?: false

    override fun pendingEmbedding(): FloatArray? = mEnrollmentManager?.pendingEmbedding()

    override fun addEnrolledFace(name: String, emb: FloatArray): Boolean =
        mEnrollmentManager?.addEnrolledFace(name, emb) ?: false

    override fun addEnrolledFace(name: String): Boolean =
        mEnrollmentManager?.addEnrolledFace(name) ?: false

    override fun startSlotCapture(slot: Int): Boolean =
        mEnrollmentManager?.startSlotCapture(slot) ?: false

    override fun cancelSlotCapture() {
        mEnrollmentManager?.cancelSlotCapture()
    }

    override fun isSlotCaptured(slot: Int): Boolean =
        mEnrollmentManager?.isSlotCaptured(slot) ?: false

    override fun capturedSlotCount(): Int = mEnrollmentManager?.capturedSlotCount() ?: 0

    override fun isAllSlotsCaptured(): Boolean =
        mEnrollmentManager?.isAllSlotsCaptured() ?: false

    override fun lastFinishedSlot(): Int = mEnrollmentManager?.lastFinishedSlot() ?: -1

    override fun finishedCounter(): Int = mEnrollmentManager?.finishedCounter() ?: 0

    override fun slotCaptureFrames(): Int = mEnrollmentManager?.slotCaptureFrames() ?: 0

    override fun deleteFace(name: String): Boolean =
        mEnrollmentManager?.deleteFace(name) ?: false

    override fun getEnrolledNames(): Set<String> =
        mEnrollmentManager?.getEnrolledNames() ?: emptySet()

    override fun defaultNameCandidates(): List<String> =
        mEnrollmentManager?.defaultNameCandidates() ?: emptyList()

    // ============================================================
    // IFaceIDAlgorithm
    // ============================================================

    override fun initialize(context: Context?, config: MutableMap<String, Any>): Boolean {
        Log.i(TAG, "initialize: start")
        if (mInitialized) {
            Log.w(TAG, "initialize: already initialized")
            return true
        }

        return try {
            // 1. 确定模型路径：优先 vendor 目录，fallback 到应用自身
            mModelDir = resolveModelDir(context)
            mAppContext = context
            Log.i(TAG, "initialize: model_dir=$mModelDir")

            // 2. 根据系统属性 algorithm_face_dump_enable 决定是否启用 dump（必须 init 之前调用）
            applyDumpState(mAppContext)

            // 3. 初始化 AAR FaceSDK
            val t0 = System.currentTimeMillis()
            val sdk = FaceSDK.init("$mModelDir/manifest.json")
            val t1 = System.currentTimeMillis()
            Log.i(TAG, "initialize: FaceSDK.init took=${t1 - t0}ms")

            if (sdk == null) {
                Log.e(TAG, "initialize: FaceSDK.init returned null")
                return false
            }
            // SDK 版本日志：确认设备实际加载的 libface.so 版本（排查"本地更新但设备未更新"）
            // 同时打印头姿解算对应点数（headposeCorrPairNum），便于核对算法版本。
            try {
                Log.i(TAG, "initialize: FaceSDK.version=${FaceSDK.version()}, " +
                    "headposeCorrPairNum=${FaceSDK.headposeCorrPairNum()}")
            } catch (e: Throwable) {
                Log.w(TAG, "initialize: FaceSDK.version() unavailable", e)
            }

            // 4. 配置启用模型（默认 ALL；可通过 config[KEY_FACE_FLAG] 裁剪，见 FACEP-011 功能划分）
            val t2 = System.currentTimeMillis()
            val flag = config[KEY_FACE_FLAG] as? Int ?: FaceFlag.ALL
            sdk.configure(flag)
            mCurrentFlag = flag

            // 4.1 输出层级：默认 CORE|STANDARD；本 App 需要 DEBUG 层
            //     （17 点眼部地标、每眼车辆系视线 gaze.world、eye_center_world 等）
            //     注：SDK 2.1 的 FaceProps 尚未生成 TIER 常量，这里按 FaceOutputTier 位定义。
            val tierOk = sdk.setOutputTier(OUTPUT_TIER_APP)
            Log.i(TAG, "initialize: setOutputTier(0x${OUTPUT_TIER_APP.toString(16)})=$tierOk")
            val t3 = System.currentTimeMillis()
            Log.i(TAG, "initialize: configure($flag) took=${t3 - t2}ms")

            // 5. 加载 DMS 标定配置（loadZoneConfig 从文件路径加载，含内参/外参/正视基准/分区）
            val calibOk = loadCalibration(sdk, context)
            Log.i(TAG, "initialize: loadCalibration=$calibOk")

            mFaceSDK = sdk

            // 5.0 缓存相机内参/畸变（渲染层做 3D→2D 投影绘制视线箭头用）
            cacheCameraParams(sdk)

            // 5.1 恢复上次保存的视线基准（必须在 loadZoneConfig 之后：标定依赖内参）
            restoreGazeBase(context)

            // 6. 初始分心时长阈值（车速未知 → GB/T 41797 的 3000ms；
            //    后续 setVehicleSpeed 会按 ADDW 档位更新）
            setVehicleSpeed(-1f)
            Log.i(TAG, "initialize: success")
            mInitialized = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "initialize: failed", e)
            false
        }
    }

    /** [APP-PERF] 汇总 FaceSDK 调用耗时（每 30 帧一条；与 [PERF] 的"推理"差值 = 本地后处理）。 */
    private fun collectSdkPerf(ms: Long) {
        mPerfSdkFrames++
        mPerfSdkSumMs += ms
        if (ms > mPerfSdkMaxMs) mPerfSdkMaxMs = ms
        if (mPerfSdkFrames >= 30) {
            Log.i(TAG, "[APP-PERF] 30帧: sdk.infer avg=%.1fms max=%dms".format(
                mPerfSdkSumMs.toFloat() / mPerfSdkFrames, mPerfSdkMaxMs))
            mPerfSdkFrames = 0
            mPerfSdkSumMs = 0
            mPerfSdkMaxMs = 0
        }
    }

    override fun processFrame(
        frameData: ByteArray?,
        width: Int,
        height: Int,
        format: Int
    ): IFaceIDAlgorithm.FaceIDResult {
        val sdk = mFaceSDK
        if (!mInitialized || sdk == null) {
            Log.w(TAG, "processFrame: not initialized")
            return IFaceIDAlgorithm.FaceIDResult()
        }

        if (frameData == null) {
            Log.w(TAG, "processFrame: frameData is null")
            return IFaceIDAlgorithm.FaceIDResult()
        }

        // FACEP-020：录制时保存"本帧处理前"的眼嘴校准状态。
        // 回放恢复该基准后，同一帧的 eyeOpenRatio/mouthOpenRatio 可与录制时一致。
        if (mCaptureCalibForRecording) {
            mPreFrameCalibState = mEyeMouthCalibrator.exportState()
        }

        return try {
            // FrameProcessor 已裁剪并转为 RGB888
            val image = FaceImage(frameData, width, height, 0, FaceImage.FACE_FMT_RGB)

            // SDK 2.x：整帧一次返回字段流结果（FaceResult），按 faceIndex 取每张脸
            val tSdk0 = System.currentTimeMillis()
            val faceResult = sdk.infer(image)
            collectSdkPerf(System.currentTimeMillis() - tSdk0)
            val n = faceResult.faceCount

            // 第 0 张脸的检测框（SDK 返回拷贝，裁剪偏移直接在这里折算）
            val rawBox = faceResult.box(0)
            val box = if (rawBox != null && rawBox.size >= 4) {
                floatArrayOf(
                    rawBox[0] + mCropOffsetX, rawBox[1] + mCropOffsetY,
                    rawBox[2] + mCropOffsetX, rawBox[3] + mCropOffsetY
                )
            } else null

            // 视线基准采集：在算法线程内串行评估候选帧（两眼几何可信 + 头姿最正者胜出）
            feedGazeBaseFrame(frameData, width, height,
                if (n > 0) faceResult else null)

            if (n > 0 && box != null && box.size >= 4) {
                val faceRect = RectF(box[0], box[1], box[2], box[3])
                val confidence = faceResult.score(0).coerceIn(0f, 1f)
                val liveness = faceResult.liveness()?.getOrNull(0) ?: -1f
                val faceFlags = faceResult.faceFlags()?.getOrNull(0) ?: 0
                val emb = faceResult.embedding(0)

                var faceId = "detected"
                var isNewEnroll = false
                var enrollmentReady = false
                val enrollMgr = mEnrollmentManager
                val faceSize = maxOf(box[2] - box[0], box[3] - box[1])
                if (enrollMgr != null && emb != null && emb.size == 512 &&
                        faceSize >= MIN_FACE_SIZE) {
                    if (enrollMgr.isEnrolling) {
                        // FACEP-012：手动录入模式——采集稳定帧，成功后置可命名标记
                        if (enrollMgr.onEnrollmentFrame(emb, confidence)) {
                            enrollmentReady = true
                        }
                        faceId = "enrolling"
                    } else {
                        // FACEP-012：recognize 仅匹配，未命中（库外人脸）→ 显示"未录入人脸"
                        val recognized = enrollMgr.recognize(emb, confidence, liveness)
                        faceId = recognized.name ?: "unregistered"
                        isNewEnroll = recognized.isNewEnroll
                    }
                } else {
                    faceId = when {
                        liveness < 0f -> "detected"
                        liveness > 0.5f -> "detected"
                        else -> "spoof"
                    }
                }

                // 减少刷屏：仅在 faceId 状态变化时打印（连续多帧同一状态不再刷）
                val logKey = "$faceId|${if (isNewEnroll) "NEW" else ""}"
                if (logKey != mLastLoggedFaceKey) {
                    mLastLoggedFaceKey = logKey
                    Log.i(TAG, "faceId=$faceId, conf=${String.format("%.1f", confidence * 100)}%" +
                            if (isNewEnroll) " [NEW]" else "")
                }

                // 5 关键点 / 68 地标：SDK 2.x 返回扁平数组（10 / 136 个 float）
                val kpsFlat = faceResult.keypoints(0)
                val lmFlat = faceResult.landmarks(0)
                if (mCropOffsetX != 0 || mCropOffsetY != 0) {
                    applyCropOffset(kpsFlat, mCropOffsetX, mCropOffsetY)
                    applyCropOffset(lmFlat, mCropOffsetX, mCropOffsetY)
                }
                val kpsList = kpsFlat?.takeIf { it.size >= 10 }?.let { arr ->
                    (0 until 5).map { PointF(arr[it * 2], arr[it * 2 + 1]) }
                }
                val lmList = lmFlat?.takeIf { it.size >= 136 }?.let { arr ->
                    (0 until 68).map { PointF(arr[it * 2], arr[it * 2 + 1]) }
                }

                // 眼睛睁闭 / 嘴巴开合判定（阶段四接入）：
                // 68 点扁平数组（136 = 68×2）直接供 Estimator 使用。
                val flatLandmarks: FloatArray? = lmFlat?.takeIf { it.size >= 136 }
                val eyeEst = flatLandmarks?.let { mEyeMouthEstimator.estimate(it) }
                // [EYE-CAL] 逐帧调试日志（默认关闭，见 FrameLog）
                if (FrameLog.VERBOSE && eyeEst != null) {
                    Log.d(TAG, "[EYE-CAL] aperture=%.4f ear=%.4f faceW=%.1f ratio=%.2f mar=%.4f mouthRatio=%.2f"
                        .format(eyeEst.aperture, eyeEst.ear, eyeEst.faceWidth, eyeEst.eyeOpenRatio, eyeEst.mar, eyeEst.mouthOpenRatio))
                }
                // 有效估计：估计器 valid=true（眼睑区域齐全且几何可算）。缺失/无效帧不更新校准基准，
                // 避免 0 值（缺失哨兵）污染分位数窗口导致闭眼/张嘴判定失效。
                val validEst = eyeEst?.takeIf { it.valid }
                if (validEst != null) {
                    // 动态校准：只跟踪量纲正确、数据真实的帧——
                    // - faceWidth>0：aperture 主路径（睑距/脸宽）；外眼角缺失时估计器回退 EAR，
                    //   量纲不同（≈0.2~0.5 vs aperture 0.02~0.12），混入窗口会拉高高位基准、
                    //   把完全睁眼归一化压低导致误判闭眼，此类帧跳过眼睛轴；
                    // - mar>0：嘴巴区域缺失时估计器置 0（缺失哨兵），跳过避免把低位基准拉向 0。
                    if (validEst.faceWidth > 0f) mEyeMouthCalibrator.updateEye(validEst.aperture)
                    if (validEst.mar > 0f) mEyeMouthCalibrator.updateMouth(validEst.mar)
                }
                val calibrated = mEyeMouthCalibrator.thresholds()
                // 回放 seek 后：用该帧录制时的基准归一化（校准器演化状态无法回退）；
                // 顺序播放时 mExternalBaseline 为 null，仍由校准器逐帧演化。
                val extBase = mExternalBaseline
                val eyeOpenRatio = when {
                    validEst == null -> 1f
                    extBase != null -> normalizeWith(validEst.aperture, extBase[0], extBase[1])
                    else -> mEyeMouthCalibrator.normalizeEye(validEst.aperture)
                }
                val mouthOpenRatio = when {
                    validEst == null -> 0f
                    extBase != null -> normalizeWith(validEst.mar, extBase[2], extBase[3])
                    else -> mEyeMouthCalibrator.normalizeMouth(validEst.mar)
                }
                // 录制：保存本帧**处理完成后**的基准（回放 seek 时直接取用）
                if (mCaptureCalibForRecording) {
                    mPostFrameBaseline = mEyeMouthCalibrator.baseline()
                }

                // 诊断：录制/回放同一帧的输入几何与归一化基准对比（每 20 帧一次）
                if (diagTag.isNotEmpty()) {
                    val seq = ++diagFrame
                    // 前 5 帧逐帧打（看 SDK 追踪收敛差异），之后每 20 帧
                    if (seq <= 5 || seq % 20 == 0) {
                        val b = mEyeMouthCalibrator.eyeDiag()
                        Log.i(
                            "EyeMouthDiag",
                            "$diagTag #$seq valid=${validEst != null} " +
                                    "aperture=${eyeEst?.aperture} faceW=${eyeEst?.faceWidth} " +
                                    "mar=${eyeEst?.mar} " +
                                    "eyeHigh=${b[0]} eyeLow=${b[1]} samples=${b[2].toInt()} " +
                                    "first=${b[3]} last=${b[4]} " +
                                    "eyeRatio=$eyeOpenRatio mouthRatio=$mouthOpenRatio"
                        )
                    }
                }

                // ===== 方案 A（本地方案）：68 点 EAR/MAR + 动态校准 + 滞回 =====
                val eyeOpenLocal = when {
                    eyeOpenRatio <= EYE_CLOSE_RATIO -> false
                    eyeOpenRatio > EYE_OPEN_RATIO -> true
                    else -> mEyeWasOpenLocal  // 滞回区间维持上一状态
                }
                mEyeWasOpenLocal = eyeOpenLocal
                val mouthOpenLocal = mouthOpenRatio >= calibrated.mouthOpenRatio

                // ===== 方案 B（算法方案，face-sdk 1.0.6）：YOLO11 四类检测 + SDK mouthOpen =====
                // - 眼睛：behaviorDetClasses 中 OPEN_EYE/CLOSED_EYE 取置信度高者；
                //   两类都没检到时维持上一状态，避免闪烁。
                // - 嘴巴：SDK 直接给出 mouthOpen 布尔（阈值由 SDK 内部标定）。
                val eyeVerdict = sdkEyeVerdict(faceResult)
                val eyeOpenSdk = eyeVerdict?.first ?: mEyeWasOpen
                mEyeWasOpen = eyeOpenSdk
                val mouthOpenSdk = (faceResult.mouthOpen()?.getOrNull(0) ?: 0) != 0

                // ===== 按开关选择最终输出（algorithm_eye_mouth_source）=====
                // sdk（默认）= 方案 B；local = 方案 A。两套状态各自独立维护，切换时不互相污染。
                val useLocal = useLocalEyeMouth()
                val eyeOpen = if (useLocal) eyeOpenLocal else eyeOpenSdk
                val mouthOpen = if (useLocal) mouthOpenLocal else mouthOpenSdk

                // [EYE-CMP] 双方案对比日志（默认关闭，见 FrameLog）
                if (FrameLog.VERBOSE) Log.d(TAG, "[EYE-CMP] used=%s | A(local): eye=%s mouth=%s | B(sdk): eye=%s mouth=%s | ".format(
                    if (useLocal) "local" else "sdk",
                    if (eyeOpenLocal) "OPEN" else "CLOSED",
                    if (mouthOpenLocal) "OPEN" else "CLOSED",
                    if (eyeOpenSdk) "OPEN" else "CLOSED",
                    if (mouthOpenSdk) "OPEN" else "CLOSED") +
                        "ratio(eye=%.2f mouth=%.2f thMouth=%.2f) ear=%.3f mar=%.4f ".format(
                            eyeOpenRatio, mouthOpenRatio, calibrated.mouthOpenRatio,
                            eyeEst?.ear ?: -1f, eyeEst?.mar ?: -1f) +
                        "sdkEyeScore(open=%.2f closed=%.2f) sdkMouthRatio=%.2f mode=%d detCnt=%d".format(
                            eyeVerdict?.second?.first ?: -1f, eyeVerdict?.second?.second ?: -1f,
                            faceResult.mouthOpenRatio()?.getOrNull(0) ?: 0f,
                            faceResult.behaviorMode(), faceResult.behaviorDetCount()))

                // 每眼视线角（左下角 6 罗盘 / 左侧明细用；无效眼填 NaN）。
                // 外参标定后 gaze.world 有效 → 车辆系角度（显示口径 Y+左/P+抬头）。
                val eyeGazeAngles = computeEyeGazeAngles(faceResult)

                // 行为检测（帧级，仅 DET 模式有值）
                val detCount = faceResult.behaviorDetCount()
                val detBoxesFlat = faceResult.behaviorDetBoxes()
                val detBoxes = if (detCount > 0 && detBoxesFlat != null) {
                    val count = minOf(detCount, detBoxesFlat.size / 4)
                    Array(count) { index ->
                        floatArrayOf(
                            detBoxesFlat[index * 4], detBoxesFlat[index * 4 + 1],
                            detBoxesFlat[index * 4 + 2], detBoxesFlat[index * 4 + 3]
                        )
                    }
                } else null

                IFaceIDAlgorithm.FaceIDResult(
                    faceId = faceId,
                    confidence = confidence,
                    faceRect = faceRect,
                    // processedData 不再携带帧数据（渲染层不消费，避免每帧大数组拷贝）
                    isNewEnrollment = isNewEnroll,
                    enrollmentReady = enrollmentReady,
                    keypoints = kpsList,
                    landmarks = lmList,
                    headposePitch = faceResult.headPosePitch()?.getOrNull(0) ?: 0f,
                    headposeYaw = faceResult.headPoseYaw()?.getOrNull(0) ?: 0f,
                    headposeRoll = faceResult.headPoseRoll()?.getOrNull(0) ?: 0f,
                    gazeValid = (faceResult.gazeValid()?.getOrNull(0) ?: 0).toFloat(),
                    gazeYaw = faceResult.gazeCamYaw()?.getOrNull(0) ?: 0f,
                    gazePitch = faceResult.gazeCamPitch()?.getOrNull(0) ?: 0f,
                    gazeDistracted = (faceResult.gazeDistracted()?.getOrNull(0) ?: 0).toFloat(),
                    // calib_state：0=未标定，非 0=已标定（沿用 gazeCalibrated 语义）
                    gazeCalibrated = if ((faceResult.gazeCalibState()?.getOrNull(0) ?: 0) != 0) 1f else 0f,
                    distractionScore = faceResult.dmsDistractionScore()?.getOrNull(0) ?: 0f,
                    distractionHpScore = faceResult.dmsDistractionHpScore()?.getOrNull(0) ?: 0f,
                    distractionGazeScore = faceResult.dmsDistractionGazeScore()?.getOrNull(0) ?: 0f,
                    zoneId = (faceResult.dmsZoneId()?.getOrNull(0) ?: -1).toFloat(),
                    zoneConfidence = faceResult.dmsZoneConfidence()?.getOrNull(0) ?: 0f,
                    eyeOpen = eyeOpen,
                    mouthOpen = mouthOpen,
                    // 眼睛开合度不再对外输出（内部仅用于本地滞回判定与诊断日志）
                    mouthOpenRatio = mouthOpenRatio,
                    liveness = liveness,
                    flags = faceFlags,
                    headPose6d = faceResult.headPose6d(),
                    headValid = faceResult.headValid()?.getOrNull(0) ?: 0,
                    // 视线方向/眼中心（SDK 2.x 扁平数组 → 每眼向量）
                    gazeCamDir = toVec3Array(faceResult.gazeCam()),
                    // 头朝向相对正视基准的偏差角（供俯视小罗盘绘制）
                    headDeviation = buildHeadDeviation(faceResult),
                    gazeWorldDir = toVec3Array(faceResult.gazeWorld()),
                    gazeWorldValid = faceResult.gazeWorldValid()?.getOrNull(0) ?: 0,
                    eyeCenterCam = toVec3Array(faceResult.eyeCenterCam()),
                    eyeCenterWorld = toVec3Array(faceResult.eyeCenterWorld()),
                    // SDK 2.1：eye patch 为 BYTES 字段（DEBUG 层），由 FaceResult.eyePatch(eye)
                    // 按眼拆分；eye.dlc 链路通常不产出（valid 位为 0），渲染层自动跳过。
                    eyePatch = toEyePatchArray(faceResult),
                    eyePatchValid = faceResult.eyePatchValid()?.getOrNull(0) ?: 0,
                    facialPointsProj = toPointArray(faceResult.landmarksProj()),
                    facialPointsProjRoll = toPointArray(faceResult.landmarksProjRoll()),
                    headHcRot = faceResult.headHcRot(),
                    headHcT = faceResult.headHcT(),
                    headHwRot = faceResult.headHwRot(),
                    headHwT = faceResult.headHwT(),
                    // 车辆系头朝向（SDK 2.x 拆成 head_dir_x/y/z + yaw/pitch）
                    headDir = floatArrayOf(
                        faceResult.headDirX()?.getOrNull(0) ?: 0f,
                        faceResult.headDirY()?.getOrNull(0) ?: 0f,
                        faceResult.headDirZ()?.getOrNull(0) ?: 0f
                    ),
                    headDirYaw = faceResult.headDirYaw()?.getOrNull(0) ?: 0f,
                    headDirPitch = faceResult.headDirPitch()?.getOrNull(0) ?: 0f,
                    headDirValid = (faceResult.headDirValid()?.getOrNull(0) ?: 0).toFloat(),
                    // 行为监测：ROI 分类（class/probs）或全图检测（det*）
                    behaviorClass = faceResult.behaviorClass(0).toFloat(),
                    behaviorProbs = faceResult.behaviorProbs(0),
                    behaviorDetBoxes = detBoxes,
                    behaviorDetScores = if (detCount > 0) faceResult.behaviorDetScores() else null,
                    behaviorDetClasses = if (detCount > 0) faceResult.behaviorDetClasses() else null,
                    behaviorDetCount = detCount,
                    behaviorMode = faceResult.behaviorMode(),
                    // 双方案对比（临时字段，用于实测比较准确率，确认后可移除）
                    eyeOpenLocal = eyeOpenLocal,
                    mouthOpenLocal = mouthOpenLocal,
                    eyeMouthLocalValid = validEst != null,
                    eyeOpenScore = eyeVerdict?.second?.first ?: -1f,
                    eyeClosedScore = eyeVerdict?.second?.second ?: -1f,
                    mouthOpenRatioSdk = faceResult.mouthOpenRatio()?.getOrNull(0) ?: 0f,
                    // 已确认身份的相似度（与显示姓名同源；无确认身份时为 -1）
                    matchSimilarity = enrollMgr?.confirmedSimilarity() ?: -1f,
                    // eye.dlc 17 点眼部 + 转动中心几何视线（SDK 2.x 扁平数组）
                    // 坐标同样是裁剪图坐标系，需要补回 ROI 偏移才能对齐预览画面
                    gazeFallback = (faceResult.gazeFallback()?.getOrNull(0) ?: 0) != 0,
                    eyeLandmarks = faceResult.eyeLandmarks()?.also {
                        if (mCropOffsetX != 0 || mCropOffsetY != 0) {
                            applyCropOffset(it, mCropOffsetX, mCropOffsetY)
                        }
                    }.let { toEyeLandmarkArray(it) },
                    eyeLandmarksValid = faceResult.eyeLandmarksValid()?.getOrNull(0) ?: 0,
                    eyeIrisXY = toPointArray(faceResult.eyeIrisXY()),
                    eyeIrisValid = faceResult.eyeIrisValid()?.getOrNull(0) ?: 0,
                    // SDK 2.1 已移除归一化偏移通道（eye_iris_u/v），保留字段占位
                    eyeIrisU = null,
                    eyeIrisV = null,
                    eyeTotalPitch = faceResult.eyeTotalPitch(),
                    eyeAngleYaw = faceResult.eyeAngleYaw(),
                    eyeAnglePitch = faceResult.eyeAnglePitch(),
                    eyeAngleRoll = faceResult.eyeAngleRoll(),
                    eyeGazeYaw = eyeGazeAngles.first,
                    eyeGazePitch = eyeGazeAngles.second
                )
            } else {
                // 减少刷屏：无人脸仅在状态转换时打印一次（连续无人脸不刷）
                if (n == 0 && mLastLoggedFaceKey != "NO_FACE") {
                    mLastLoggedFaceKey = "NO_FACE"
                    Log.i(TAG, "  no face detected")
                }
                // 无人脸：输出默认（睁眼/闭嘴），眼睛滞回状态复位为睁眼
                mEyeWasOpen = true
                mEyeWasOpenLocal = true
                IFaceIDAlgorithm.FaceIDResult()
            }
        } catch (e: Exception) {
            Log.e(TAG, "processFrame: failed", e)
            IFaceIDAlgorithm.FaceIDResult()
        }
    }

    /**
     * 由每眼视线单位向量换算**视线角**（显示口径 Y+左 / P+抬头）。
     *
     * 数据源优先级：
     * - `gazeWorldValid == 1`（外参标定后 cam_transform 生效）→ **车辆系**
     *   `gazeWorldDir`（X右/Y前/Z上）：`yaw = atan2(vx, vy)`（右+，取负得左+）、
     *   `pitch = asin(vz)`（抬头+）；
     * - 否则回退相机系 `gazeCamDir`（x右/y下/z前）：`yaw = atan2(-gx, -gz)`（左+）、
     *   `pitch = -asin(gy)`（低头+ → 取负为抬头+）。
     *
     * 无效眼（`eyeIrisValid` 位为 0，或向量退化为 0，如 -50° 哨兵兜底帧）
     * 填 `NaN`，让渲染层画 N/A 而不是把 0° 当成"正前方"。
     *
     * @return first = yaw、second = pitch（均为长度 2，`[0]`=左眼、`[1]`=右眼）
     */
    private fun computeEyeGazeAngles(r: FaceResult): Pair<FloatArray, FloatArray> {
        val yawAngles = floatArrayOf(Float.NaN, Float.NaN)
        val pitchAngles = floatArrayOf(Float.NaN, Float.NaN)
        val useVehicle = (r.gazeWorldValid()?.getOrNull(0) ?: 0) == 1
        val directions = toVec3Array(if (useVehicle) r.gazeWorld() else r.gazeCam())
            ?: return Pair(yawAngles, pitchAngles)
        val irisValid = r.eyeIrisValid()?.getOrNull(0) ?: 0
        for (eye in 0 until 2) {
            if ((irisValid and (1 shl eye)) == 0) continue
            val direction = directions.getOrNull(eye) ?: continue
            if (direction.size < 3) continue
            val norm = Math.sqrt(
                (direction[0] * direction[0] + direction[1] * direction[1] +
                    direction[2] * direction[2]).toDouble()
            )
            if (norm < 0.5) continue
            val vx = direction[0] / norm
            val vy = direction[1] / norm
            val vz = direction[2] / norm
            if (useVehicle) {
                // 车辆系（X右/Y前/Z上）：yaw 右+ → 取负为左+；pitch 抬头+
                yawAngles[eye] =
                    -Math.toDegrees(Math.atan2(vx.toDouble(), vy.toDouble())).toFloat()
                pitchAngles[eye] =
                    Math.toDegrees(Math.asin(vz.toDouble().coerceIn(-1.0, 1.0))).toFloat()
            } else {
                // 相机系兜底（x右/y下/z前）
                yawAngles[eye] =
                    Math.toDegrees(Math.atan2(-vx.toDouble(), -vz.toDouble())).toFloat()
                pitchAngles[eye] =
                    -Math.toDegrees(Math.asin(vy.toDouble().coerceIn(-1.0, 1.0))).toFloat()
            }
        }
        return Pair(yawAngles, pitchAngles)
    }

    /** 扁平坐标数组按裁剪偏移原地修正（[x,y] 成对）。 */
    private fun applyCropOffset(flat: FloatArray?, dx: Int, dy: Int) {
        if (flat == null || (dx == 0 && dy == 0)) return
        var index = 0
        while (index + 1 < flat.size) {
            flat[index] = flat[index] + dx
            flat[index + 1] = flat[index + 1] + dy
            index += 2
        }
    }

    /** 扁平 `[x,y] * n` → 点位数组（SDK 2.x 地标/投影点均为扁平数组）。 */
    private fun toPointArray(flat: FloatArray?): Array<FloatArray>? {
        if (flat == null || flat.size < 2) return null
        val count = flat.size / 2
        return Array(count) { index ->
            floatArrayOf(flat[index * 2], flat[index * 2 + 1])
        }
    }

    /**
     * 两眼 MPIIGaze 归一化眼图（每眼 36×60 灰度）。
     *
     * SDK 2.1 的 `debug.eye_patch` 是 BYTES 字段，Java 侧由
     * [FaceResult.eyePatch] 按眼拆分；该字段只在 DEBUG 层且模型产出时才存在，
     * 缺失时返回 null（渲染层据此不画）。
     */
    private fun toEyePatchArray(r: FaceResult): Array<ByteArray>? {
        val left = try {
            r.eyePatch(0)
        } catch (e: Throwable) {
            null
        } ?: return null
        val right = try {
            r.eyePatch(1)
        } catch (e: Throwable) {
            null
        }
        return arrayOf(left, right ?: ByteArray(left.size))
    }

    /** 扁平 `[x,y,z] * 2`（每眼一个向量）→ 每眼向量数组。 */
    private fun toVec3Array(flat: FloatArray?): Array<FloatArray>? {
        if (flat == null || flat.size < 6) return null
        return Array(2) { eye ->
            floatArrayOf(flat[eye * 3], flat[eye * 3 + 1], flat[eye * 3 + 2])
        }
    }

    /** 扁平 17 点眼部地标（每眼 34 个 float）→ `[2][17][2]`。 */
    private fun toEyeLandmarkArray(flat: FloatArray?): Array<Array<FloatArray>>? {
        if (flat == null || flat.size < 2 * 34) return null
        return Array(2) { eye ->
            Array(17) { point ->
                val base = eye * 34 + point * 2
                floatArrayOf(flat[base], flat[base + 1])
            }
        }
    }

    /**
     * 从 face-sdk 1.0.6 的行为检测结果中解析"眼睛是否睁开"。
     *
     * 行为模型（behavior_yolo11_mix4_320）输出四类目标：open_eye / closed_eye / smoking / phone。
     * 这里只取眼部两类，**置信度高者胜**；两类都没检到（该帧未检出眼部目标）返回 null，
     * 由调用方维持上一状态，避免每帧抖动。
     *
     * 注：仅在 DET 模式下 behaviorDetCount > 0；ROI_CLS 模式返回 null，调用方回退到上一状态。
     */
    private fun sdkEyeOpen(r: FaceResult): Boolean? = sdkEyeVerdict(r)?.first

    /**
     * 同 [sdkEyeOpen]，但额外返回睁眼/闭眼各自的最高置信度（未检出为 -1f），
     * 供双方案对比日志使用。返回 null 表示该帧未检出眼部目标。
     */
    private fun sdkEyeVerdict(r: FaceResult): Pair<Boolean, Pair<Float, Float>>? {
        val classes = r.behaviorDetClasses() ?: return null
        val scores = r.behaviorDetScores() ?: return null
        val count = minOf(r.behaviorDetCount(), classes.size, scores.size)
        if (count <= 0) return null
        var bestOpenScore = -1f
        var bestClosedScore = -1f
        for (i in 0 until count) {
            when (classes[i]) {
                IFaceIDAlgorithm.BEHAVIOR_DET_OPEN_EYE ->
                    if (scores[i] > bestOpenScore) bestOpenScore = scores[i]
                IFaceIDAlgorithm.BEHAVIOR_DET_CLOSED_EYE ->
                    if (scores[i] > bestClosedScore) bestClosedScore = scores[i]
            }
        }
        if (bestOpenScore < 0f && bestClosedScore < 0f) return null  // 未检出眼部目标
        val open = bestClosedScore <= bestOpenScore                  // 闭眼分更高才算闭眼
        return Pair(open, Pair(bestOpenScore, bestClosedScore))
    }

    override fun release() {
        Log.i(TAG, "release: start, sdk=$mFaceSDK, initialized=$mInitialized")
        mFaceSDK?.destroy()
        mFaceSDK = null
        mInitialized = false

        // 关闭 dump 后台线程
        mDumpExecutor.shutdownNow()

        Log.i(TAG, "release: done")
    }

    /**
     * 驾驶门开关信号回调（FACEP-010 §3.7.6）：门开时触发眼/嘴阈值校准复位，
     * 提示可能换驾驶员，清空当前基准进入重校窗口，重新采集新驾驶员基准。
     *
     * 由外部（门信号源 → 总线 → 处理器）在检测到驾驶门打开时调用。
     */
    fun onDoorOpened() {
        Log.i(TAG, "onDoorOpened: door open, reset eye/mouth calibrator")
        mEyeMouthCalibrator.reset()
        mEyeWasOpen = true
        mEyeWasOpenLocal = true
    }

    // ============================================================
    // 视线基准（base）标定：眼球转动中心几何视线
    // ============================================================

    override fun currentGazeBase(): GazeBaseCalibration? = mGazeBase

    override fun cameraIntrinsic(): FloatArray? = mCameraIntrinsic?.copyOf()

    override fun cameraDistortion(): FloatArray? = mCameraDistortion?.copyOf()

    /**
     * 读取并缓存相机内参/畸变（`loadZoneConfig` 之后调用，否则读到全 0）。
     *
     * 渲染层用它把 `eyeCenterCam`（mm）投影回原图，绘制单眼视线箭头。
     */
    private fun cacheCameraParams(sdk: FaceSDK) {
        try {
            val intrinsic = FloatArray(6)
            if (sdk.getCameraIntrinsic(intrinsic)) {
                mCameraIntrinsic = intrinsic
            } else {
                Log.w(TAG, "cacheCameraParams: getCameraIntrinsic failed")
            }
            val distortion = FloatArray(4)
            if (sdk.getCameraDistortion(distortion)) {
                mCameraDistortion = distortion
            } else {
                Log.w(TAG, "cacheCameraParams: getCameraDistortion failed (assume zero)")
            }
            Log.i(TAG, "cacheCameraParams: intrinsic=${mCameraIntrinsic?.contentToString()} " +
                "distortion=${mCameraDistortion?.contentToString()}")
        } catch (e: Throwable) {
            Log.w(TAG, "cacheCameraParams: failed", e)
        }
    }

    override fun isGazeBaseCapturing(): Boolean = mGazeBaseCapturing

    override fun gazeBaseCandidateFrames(): Int = mGazeBaseCandidateFrames

    override fun gazeBaseRejectReason(): String? = mGazeBaseRejectReason

    /**
     * 采集进度：延迟阶段为 0，窗口内按「候选帧数 / 目标帧数」与「耗时 / 窗口」取大者，
     * 未在采集但已有基准时返回 1（UI 显示已完成）。
     */
    override fun gazeBaseProgress(): Float {
        if (!mGazeBaseCapturing) return if (mGazeBase != null) 1f else 0f
        val elapsed = SystemClock.elapsedRealtime() - mGazeBaseBeginMs - GAZE_BASE_START_DELAY_MS
        if (elapsed <= 0L) return 0f
        val byFrames = mGazeBaseCandidateFrames.toFloat() / GAZE_BASE_TARGET_FRAMES
        val byTime = elapsed.toFloat() / GAZE_BASE_WINDOW_MS
        return minOf(1f, maxOf(byFrames, byTime))
    }

    /**
     * 开始采集视线基准（清空上一轮候选）。
     *
     * 调用后由算法线程在后续帧里收集候选：**两眼虹膜几何均可信**的帧才计入，
     * 评分 = 有效眼数优先、头姿偏差（|yaw| + |pitch|）越小越好；采满
     * [GAZE_BASE_TARGET_FRAMES] 帧或窗口 [GAZE_BASE_WINDOW_MS] 到期后自动完成。
     */
    override fun beginGazeBaseCapture() {
        mGazeBaseBeginMs = SystemClock.elapsedRealtime()
        mGazeBaseCandidateFrames = 0
        mGazeBaseRejectReason = null
        mGazeBestScore = -1f
        mGazeBestFrame = null
        mGazeBestWidth = 0
        mGazeBestHeight = 0
        mGazeBestIris = FloatArray(4)
        mGazeCalibFrames.clear()
        mGazeBaseCapturing = true
        Log.i(TAG, "beginGazeBaseCapture: delay=${GAZE_BASE_START_DELAY_MS}ms " +
            "window=${GAZE_BASE_WINDOW_MS}ms target=${GAZE_BASE_TARGET_FRAMES}")
    }

    override fun cancelGazeBaseCapture() {
        if (!mGazeBaseCapturing) return
        mGazeBaseCapturing = false
        mGazeBestFrame = null
        mGazeCalibFrames.clear()
        mGazeBaseRejectReason = "已取消"
        Log.i(TAG, "cancelGazeBaseCapture: cancelled")
    }

    /**
     * 喂入一帧用于基准采集（仅在 [mGazeBaseCapturing] 时有效）。
     *
     * @param frameData 与推理同源的整帧 RGB888 像素（裁剪前，内参与标定文件一致）
     * @param face      本帧第一张人脸结果；null = 该帧无人脸
     */
    private fun feedGazeBaseFrame(
        frameData: ByteArray,
        width: Int,
        height: Int,
        face: FaceResult?
    ) {
        if (!mGazeBaseCapturing) return

        val elapsed = SystemClock.elapsedRealtime() - mGazeBaseBeginMs
        if (elapsed < GAZE_BASE_START_DELAY_MS) return

        if (face != null) {
            val eyeMask = (face.eyeIrisValid()?.getOrNull(0) ?: 0) and 0x3
            if (eyeMask != 0) {
                mGazeBaseCandidateFrames++
                // 有效眼数优先（双眼 > 单眼），同档位下头姿越正越好
                val headYaw = face.headPoseYaw()?.getOrNull(0) ?: 0f
                val headPitch = face.headPosePitch()?.getOrNull(0) ?: 0f
                val posePenalty = Math.abs(headYaw) + Math.abs(headPitch)
                val score = eyeMask * 1000f - posePenalty
                // 维护质量最好的前 N 帧：SDK 标定结果（rho/转动中心）按帧
                // 平均，多帧联合比单帧重复推理稳定。
                val worst = mGazeCalibFrames.minByOrNull { it.score }?.score
                if (mGazeCalibFrames.size < GAZE_BASE_CALIB_FRAMES ||
                    score > (worst ?: Float.NEGATIVE_INFINITY)
                ) {
                    mGazeCalibFrames.add(
                        GazeCalibFrame(score, frameData.copyOf(), width, height))
                    mGazeCalibFrames.sortByDescending { it.score }
                    while (mGazeCalibFrames.size > GAZE_BASE_CALIB_FRAMES) {
                        mGazeCalibFrames.removeAt(mGazeCalibFrames.size - 1)
                    }
                }
                if (score > mGazeBestScore) {
                    mGazeBestScore = score
                    mGazeBestFrame = frameData.copyOf()
                    mGazeBestWidth = width
                    mGazeBestHeight = height
                    val irises = toPointArray(face.eyeIrisXY())
                    mGazeBestIris = FloatArray(4)
                    for (eye in 0 until 2) {
                        val xy = irises?.getOrNull(eye)
                        if (xy != null && xy.size >= 2) {
                            mGazeBestIris[eye * 2] = xy[0]
                            mGazeBestIris[eye * 2 + 1] = xy[1]
                        }
                    }
                }
            }
        }

        val windowExpired = elapsed >= GAZE_BASE_START_DELAY_MS + GAZE_BASE_WINDOW_MS
        if (mGazeBaseCandidateFrames >= GAZE_BASE_TARGET_FRAMES || windowExpired) {
            finishGazeBaseCapture()
        }
    }

    /**
     * 结束采集：用最优候选帧调 SDK 标定转动中心，成功后落盘（帧 + 元信息）并回调。
     *
     * 失败时不覆盖已有基准，只记录原因供 UI 提示（可重试）。
     */
    private fun finishGazeBaseCapture() {
        mGazeBaseCapturing = false

        val sdk = mFaceSDK
        val frameBytes = mGazeBestFrame
        val width = mGazeBestWidth
        val height = mGazeBestHeight
        val usedFrames = mGazeBaseCandidateFrames
        val calibFrames = ArrayList(mGazeCalibFrames)
        mGazeBestFrame = null
        mGazeCalibFrames.clear()

        if (sdk == null || frameBytes == null || width <= 0 || height <= 0) {
            mGazeBaseRejectReason = "未采到两眼虹膜可信的正视帧"
            Log.w(TAG, "finishGazeBaseCapture: no valid frame (candidates=$usedFrames)")
            return
        }

        val calibration = runGazeBaseCalibration(
            calibFrames = calibFrames,
            bestFrameBytes = frameBytes,
            bestWidth = width,
            bestHeight = height,
            capturedFrames = usedFrames,
            bestIris = mGazeBestIris
        )
        if (calibration == null) {
            mGazeBaseRejectReason = "SDK 标定失败（外参基线/虹膜几何不可用）"
            Log.w(TAG, "finishGazeBaseCapture: sdk calibrate failed (candidates=$usedFrames)")
            return
        }
        mGazeBase = calibration
        mGazeBaseRejectReason = null

        // SDK 2.1：整套标定状态可导出为 JSON（外参基线 + 转动中心 + 眼角距尺度），
        // 直接落盘即可，不再需要保存基准帧并回放重标。
        val context = mAppContext
        val calibJson = mLastGazeCalibJson
        if (context != null && !calibJson.isNullOrBlank()) {
            val saved = GazeBaseStore.saveCalibJson(context, calibJson)
            GazeBaseStore.saveMeta(context, calibration)
            Log.i(TAG, "finishGazeBaseCapture: saved json=$saved $calibration")
        } else {
            Log.w(TAG, "finishGazeBaseCapture: no calib json/context, not persisted")
        }

        onGazeBaseChanged?.invoke(calibration)
        Log.i(TAG, "finishGazeBaseCapture: done candidates=$usedFrames $calibration")
    }

    /**
     * 执行一次完整的基准标定（方案 A）：
     *
     * 1. **相机外参标定**（`calibrateCameraPose`）：该帧头系 ≡ 车辆系，
     *    反解外参旋转基线；头中心射线与 X=[GAZE_BASE_TARGET_X_MM] 平面求交
     *    得头真实位置；深度比值反解有效外眼角距 E。标定后 SDK 的车辆系输出
     *    （headDir/gaze.world）以该帧为 0 点——**无需再做基准减法**。
     * 2. **转动中心标定**（`calibrateGazeCenter`）：几何视线模型的球心。
     * 3. **导出标定 JSON**（`exportGazeCalibJson`）：供 App 持久化、下次启动
     *    `importGazeCalibJson` 直接恢复（SDK 2.1 设计）。
     *
     * @return 标定结果；SDK 标定失败时为 null
     */
    private fun runGazeBaseCalibration(
        calibFrames: List<GazeCalibFrame>,
        bestFrameBytes: ByteArray,
        bestWidth: Int,
        bestHeight: Int,
        capturedFrames: Int,
        bestIris: FloatArray
    ): GazeBaseCalibration? {
        val sdk = mFaceSDK ?: return null
        val image = FaceImage(bestFrameBytes, bestWidth, bestHeight, 0,
            FaceImage.FACE_FMT_RGB)

        // 1. 相机外参姿态基线 + 有效外眼角距（头正视假设，X=365mm 约束）
        val poseOk = try {
            sdk.calibrateCameraPose(image, GAZE_BASE_TARGET_X_MM)
        } catch (e: Throwable) {
            Log.e(TAG, "runGazeBaseCalibration: calibrateCameraPose threw", e)
            false
        }
        if (!poseOk) {
            Log.w(TAG, "runGazeBaseCalibration: camera pose calibrate failed, " +
                "vehicle-frame angles keep old extrinsic")
        }

        // 2. 眼球转动中心（几何视线模型）：多张正视帧联合求解 rho/球心偏移
        val calibImages = if (calibFrames.isEmpty()) {
            arrayOf(image)
        } else {
            calibFrames.map {
                FaceImage(it.data, it.width, it.height, 0, FaceImage.FACE_FMT_RGB)
            }.toTypedArray()
        }
        val calibrated = try {
            sdk.calibrateGazeCenter(calibImages, GAZE_BASE_CALIB_REPEAT)
        } catch (e: Throwable) {
            Log.e(TAG, "runGazeBaseCalibration: calibrateGazeCenter threw", e)
            false
        }
        if (!calibrated) return null
        Log.i(TAG, "runGazeBaseCalibration: gaze center from " +
            "${calibImages.size} frame(s)")

        // 3. 导出标定状态（持久化由调用方完成）
        mLastGazeCalibJson = try {
            sdk.exportGazeCalibJson()
        } catch (e: Throwable) {
            Log.e(TAG, "runGazeBaseCalibration: exportGazeCalibJson threw", e)
            null
        }

        return GazeBaseCalibration(
            capturedAtMs = System.currentTimeMillis(),
            frameWidth = bestWidth,
            frameHeight = bestHeight,
            frameStride = 0,
            frameFormat = FaceImage.FACE_FMT_RGB,
            leftIrisX = bestIris.getOrElse(0) { 0f },
            leftIrisY = bestIris.getOrElse(1) { 0f },
            rightIrisX = bestIris.getOrElse(2) { 0f },
            rightIrisY = bestIris.getOrElse(3) { 0f },
            frames = capturedFrames
        )
    }

    /**
     * 启动时恢复视线基准：
     * - 拍过本人基准（`filesDir/gaze_base/gaze_calib.json`）：`importGazeCalibJson`
     *   回灌上次导出的标定 JSON，属性与外参一并恢复；
     * - 从未拍过：若标定文件带 `gaze_rc` 段，SDK 已在 `loadZoneConfig` 时注入
     *   数值默认基准，这里只标记 `isDefault` 供 UI 提示重拍；
     * - 两者都没有：保持未标定状态（SDK 输出 -50° 哨兵视线），不影响其它功能。
     *
     * 必须在 `loadZoneConfig` 之后调用（标定依赖内参/外参）。
     */
    private fun restoreGazeBase(context: Context?) {
        val sdk = mFaceSDK
        if (sdk == null || context == null) {
            Log.i(TAG, "restoreGazeBase: skip (sdk=$sdk context=${context != null})")
            return
        }
        // 迁移：删除旧方案（持久化基准帧回放重标）留下的数 MB 帧文件
        GazeBaseStore.clearLegacyFrame(context)

        var calibJson = GazeBaseStore.loadCalibJson(context)
        // 视线几何口径变更后旧标定不可用：
        // - version < 5：眼角中点锚点前的旧格式；
        // - v5 缺少 pupil_plane_ratio：没有 rho，瞳孔沿光轴位移无法反解；
        // - v5 缺少 lid_open_ratio：没有开合基准，开合自适应不会生效。
        // 命中任一条都直接清掉，避免 UI 显示「已标定」而视线实际降级。
        if (!calibJson.isNullOrBlank()) {
            var stale = false
            var reason = ""
            try {
                val root = org.json.JSONObject(calibJson)
                val version = root.optInt("version", 1)
                val center = root.optJSONObject("rotation_center")
                if (version in 0..4) {
                    stale = true
                    reason = "v$version needs v5"
                } else if (center?.has("pupil_plane_ratio") != true) {
                    stale = true
                    reason = "missing pupil_plane_ratio"
                } else if (center.has("lid_open_ratio") != true) {
                    stale = true
                    reason = "missing lid_open_ratio"
                }
            } catch (e: Exception) {
                Log.w(TAG, "restoreGazeBase: malformed calib json", e)
                stale = true
                reason = "malformed"
            }
            if (stale) {
                Log.w(TAG, "restoreGazeBase: saved calib $reason, cleared")
                GazeBaseStore.clear(context)
                calibJson = null
            }
        }
        if (calibJson.isNullOrBlank()) {
            if (mConfigHasGazeRc) {
                mGazeBase = GazeBaseCalibration(
                    capturedAtMs = 0L,
                    frameWidth = 0,
                    frameHeight = 0,
                    frameStride = 0,
                    frameFormat = 0,
                    frames = 0,
                    isDefault = true
                )
                Log.i(TAG, "restoreGazeBase: using config gaze_rc default")
            } else {
                Log.i(TAG, "restoreGazeBase: no saved calibration json")
            }
            return
        }
        val imported = try {
            sdk.importGazeCalibJson(calibJson)
        } catch (e: Throwable) {
            Log.e(TAG, "restoreGazeBase: importGazeCalibJson threw", e)
            false
        }
        if (!imported) {
            if (mConfigHasGazeRc) {
                mGazeBase = GazeBaseCalibration(
                    capturedAtMs = 0L,
                    frameWidth = 0,
                    frameHeight = 0,
                    frameStride = 0,
                    frameFormat = 0,
                    frames = 0,
                    isDefault = true
                )
                Log.w(TAG, "restoreGazeBase: import failed, fallback to config gaze_rc default")
            } else {
                Log.w(TAG, "restoreGazeBase: import failed, keep uncalibrated")
            }
            return
        }
        mGazeBase = GazeBaseStore.loadMeta(context) ?: GazeBaseCalibration(
            capturedAtMs = System.currentTimeMillis(),
            frameWidth = 0,
            frameHeight = 0,
            frameStride = 0,
            frameFormat = 0
        )
        Log.i(TAG, "restoreGazeBase: imported calibration $mGazeBase")
    }

    // ============================================================
    // 模型管理
    // ============================================================

    /**
     * 解析模型目录：优先使用 vendor 目录，fallback 到应用自身。
     */
    private fun resolveModelDir(context: Context?): String {
        val vendorDir = File(VENDOR_MODEL_DIR)
        if (vendorDir.exists()) {
            val hasAllFiles = REQUIRED_MODEL_FILES.all { file ->
                File(vendorDir, file).exists()
            }
            if (hasAllFiles) {
                Log.i(TAG, "using vendor model dir: $VENDOR_MODEL_DIR")
                return VENDOR_MODEL_DIR
            }
        }
        val appDir = extractModels(context)
        patchManifestForAppDir(appDir)
        Log.i(TAG, "using app model dir: $appDir")
        return appDir
    }

    private fun patchManifestForAppDir(appDir: String) {
        val manifestFile = File(appDir, "manifest.json")
        if (!manifestFile.exists()) return
        try {
            val content = manifestFile.readText()
            val patched = content.replace("/vendor/etc/faceid/", "$appDir/")
            if (patched != content) {
                manifestFile.writeText(patched)
            }
        } catch (_: Exception) { }
    }

    private fun extractModels(context: Context?): String {
        if (context == null) {
            Log.w(TAG, "extractModels: context is null, using default: $DEFAULT_MODEL_DIR")
            return DEFAULT_MODEL_DIR
        }
        val dir = File(context.filesDir, MODEL_ASSET_PATH)
        // 资源就绪判定：dlc 数量 + 两个 json 都在（数量以清单中的 dlc 为准，
        // 这样升级 manifest 后（模型增减）会自动重新解压，无需清应用数据）
        val requiredDlcCount = REQUIRED_MODEL_FILES.count { it.endsWith(".dlc") }
        if (dir.exists()) {
            val existing = dir.listFiles() ?: emptyArray()
            val dlcCount = existing.count { it.name.endsWith(".dlc") }
            val hasManifest = existing.any { it.name == "manifest.json" }
            val hasCalibration = existing.any { it.name == "dms_calibration.json" }
            if (dlcCount >= requiredDlcCount && hasManifest && hasCalibration) {
                return dir.absolutePath
            }
            Log.w(
                TAG,
                "extractModels: incomplete (dlc=$dlcCount/$requiredDlcCount " +
                    "manifest=$hasManifest calib=$hasCalibration), re-extracting..."
            )
            dir.deleteRecursively()
            dir.mkdirs()
        }
        dir.mkdirs()
        val assetManager = context.assets
        // 2026-10-09 资源布局调整：manifest.json 与 dms_calibration.json 由
        // assets/models/ 上移到 assets/ 根目录；.dlc 仍在 assets/models/。
        // 但**运行时目录约定不变**：解压后 json 与 dlc 必须落在同一目录，
        // 因为 FaceSDK.init 以 modelDir 为基准解析 manifest，manifest 内的模型
        // 路径前缀也会被 patch 成该目录。故这里从两个 assets 位置分别读、写到同一目标目录。
        try {
            // (1) assets/models/*.dlc
            val allAssets = assetManager.list(MODEL_ASSET_PATH) ?: emptyArray()
            for (file in allAssets.filter { it.endsWith(".dlc") }) {
                assetManager.open("$MODEL_ASSET_PATH/$file").use { input ->
                    File(dir, file).outputStream().use { output -> input.copyTo(output) }
                }
            }
            // (2) assets/*.json（已上移到 assets 根；同时兼容旧布局 models/ 下）
            for (name in ASSET_ROOT_JSON_FILES) {
                val srcAsset = if (assetManager.list("")?.contains(name) == true) {
                    name                                        // 新布局：assets/<name>
                } else if (assetManager.list(MODEL_ASSET_PATH)?.contains(name) == true) {
                    "$MODEL_ASSET_PATH/$name"                   // 旧布局：assets/models/<name>
                } else {
                    Log.w(TAG, "extractModels: asset not found: $name（已试 assets/ 与 assets/models/）")
                    null
                }
                if (srcAsset != null) {
                    assetManager.open(srcAsset).use { input ->
                        File(dir, name).outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "extractModels: failed", e)
        }
        return dir.absolutePath
    }

    // ============================================================
    // 格式转换：UYVY → RGB888 / NV21
    // ============================================================

    /**
     * UYVY（YUV422 交错）→ NV21（YUV420 半平面）转换（保留，旧 AAR 兼容用）。
     *
     * UYVY 排列：U0 Y0 V0 Y1 | U2 Y2 V2 Y3 | ...
     * NV21 排列：Y0 Y1 Y2 ... (w*h) | V0 U0 V1 U1 ... (w*h/2)
     */
    private fun uyvyToNv21(uyvy: ByteArray, w: Int, h: Int): ByteArray {
        val ySize = w * h
        val uvSize = w * h / 2
        val nv21 = ByteArray(ySize + uvSize)

        var yIdx = 0
        // Y 分量：UYVY 中每 4 bytes 包含 2 个 Y（位置 1, 3）
        for (i in uyvy.indices step 2) {
            nv21[yIdx++] = uyvy[i + 1]  // Y0
            if (yIdx < ySize) {
                nv21[yIdx++] = uyvy[i + 3]  // Y1（如果有）
            }
        }

        // UV 分量：每 2×2 块取一组 UV（交错 UYVY 中 U 在 0, V 在 2）
        var uvIdx = ySize
        for (row in 0 until h / 2) {
            for (col in 0 until w / 2) {
                val srcPos = (row * 2 * w + col * 2) * 2
                nv21[uvIdx++] = uyvy[srcPos + 2]  // V
                nv21[uvIdx++] = uyvy[srcPos]      // U
            }
        }
        return nv21
    }

    // ============================================================
    // Companion
    // ============================================================

    companion object {
        private const val DEFAULT_MODEL_DIR = "/data/faceid/models"
        private const val MODEL_ASSET_PATH = "models"

        /**
         * 诊断：模式标记（"REC" 录制 / "PLAY" 回放 / "" 关闭）。
         *
         * 用于对比"录制时"与"回放时"同一帧的 aperture 与校准基准，
         * 定位开合度无法复现到底是输入几何不同还是归一化基准不同。
         */
        @Volatile
        var diagTag: String = ""

        /** 诊断：当前模式内的帧序号（切换模式时重置）。 */
        @Volatile
        var diagFrame: Int = 0

        // ── SDK 2.1 输出层级 ──────────────────────────────────────────────
        // 本 App 需要 DEBUG 层：17 点眼部地标、每眼车辆系视线 gaze.world、
        // eye_center_world、eye_total_pitch 等诊断字段。
        // 取值直接用 SDK 生成的 FaceProps.TIER_*（2.1 起已导出）。
        private const val OUTPUT_TIER_APP =
            atlas.face.sdk.FaceProps.TIER_CORE or
                atlas.face.sdk.FaceProps.TIER_STANDARD or
                atlas.face.sdk.FaceProps.TIER_DEBUG

        /** VIDEO 模式默认累计录制时长：3 分钟。 */
        const val DEFAULT_VIDEO_DUMP_DURATION_MS = 3 * 60 * 1000L

        /** dump 系统属性检查间隔（帧驱动，节流到 1s）。 */
        private const val DUMP_PROP_CHECK_INTERVAL_MS = 1000L

        /** 标定文件名（2026-10-09 起位于 assets 根目录）。 */
        private const val CALIBRATION_ASSET_NAME = "dms_calibration.json"

        /**
         * 需要从 assets 根目录解压的 json 文件清单。
         *
         * 2026-10-09 资源布局调整：`manifest.json` 与 `dms_calibration.json` 由
         * `assets/models/` 上移到 `assets/` 根目录（.dlc 仍留在 `assets/models/`）。
         * 解压时两者都会落到同一个运行时模型目录，保持 FaceSDK 的目录约定不变。
         */
        private val ASSET_ROOT_JSON_FILES = listOf("manifest.json", CALIBRATION_ASSET_NAME)

        // ===== 分心时长阈值（法规口径，单位 ms）=====
        /** 车速 ≥50 km/h：ADDW 高速档 3500ms。 */
        private const val DISTRACT_MS_HIGH_SPEED = 3500
        /** 20 ≤ 车速 <50 km/h：ADDW 低速档 6000ms。 */
        private const val DISTRACT_MS_MID_SPEED = 6000
        /** 车速 <20 km/h 或未知：GB/T 41797 头姿异常持续 3000ms。 */
        private const val DISTRACT_MS_LOW_SPEED = 3000

        // ===== 视线基准（base）标定参数 =====
        /** 点击「拍摄基准」后的前置延迟：给驾驶员摆正头部的时间（ms）。 */
        private const val GAZE_BASE_START_DELAY_MS = 1000L
        /** 采集窗口（延迟结束后持续收集候选帧的时长，ms）。 */
        private const val GAZE_BASE_WINDOW_MS = 3000L
        /** 采满多少候选帧就提前结束采集。 */
        private const val GAZE_BASE_TARGET_FRAMES = 10
        /** 同一标定帧的重复推理次数（SDK 侧累加平均，抑制单帧检测噪声）。 */
        private const val GAZE_BASE_CALIB_REPEAT = 1
        /** 多帧联合标定使用的正视帧数（取质量最好的前 N 帧）。 */
        private const val GAZE_BASE_CALIB_FRAMES = 3
        /** 标定时头中心的车辆系横坐标约束（mm，与分心点位 4/5 的 x=365 同源）。 */
        private const val GAZE_BASE_TARGET_X_MM = 365f

        /** 眼睛滞回阈值：开合度 ≤ 此值判闭眼（与 FatigueRule.EYE_CLOSE_RATIO 一致）。 */
        private const val EYE_CLOSE_RATIO = 0.08f
        /** 眼睛滞回阈值：开合度 > 此值判睁眼；[EYE_CLOSE_RATIO]~此值之间维持上一状态（0.08~0.15 滞回）。 */
        private const val EYE_OPEN_RATIO = 0.15f

        /** 录入所需的最小人脸像素尺寸（RECOG 需要足够大的对齐人脸）。 */
        private const val MIN_FACE_SIZE = 200

        /** initialize config 中 FaceFlag 的 key（FACEP-011 功能划分）。 */
        const val KEY_FACE_FLAG = "face_flag"
    }

    /**
     * 比对两个512-D特征向量的余弦相似度。
     * 线程安全。
     */
    fun compare(emb1: FloatArray, emb2: FloatArray): Float {
        return FaceSDK.compare(emb1, emb2)
    }

    /**
     * 缓存最近一帧原始 RGB888 数据，并以帧驱动方式检测系统属性变化。
     * 由 FrameProcessor 在收到原始帧时调用：
     * - 每次缓存当前帧（手动触发 [triggerManualDump] 时保存此帧）
     * - 顺带检查 algorithm_face_dump_enable 是否变化，变化则重新应用 dump 状态
     */
    override fun dumpOriginalFrame(rgbData: ByteArray, width: Int, height: Int) {
        // rgbData 由帧池复用，下一帧会被覆盖：只有 dump 开启时才复制一份由本类独占，
        // 关闭时不持有引用，避免常驻 6MB 与误用已被覆盖的数据。
        val dumpOn = mDumpDir != null
        synchronized(this) {
            mLatestFrame = if (dumpOn) rgbData.copyOf() else null
            mLatestW = if (dumpOn) width else 0
            mLatestH = if (dumpOn) height else 0
        }
        checkDumpPropChange()
    }

    /**
     * dump 是否可用（系统属性 algorithm_face_dump_enable 已启用）。
     */
    fun isDumpAvailable(): Boolean = mDumpDir != null

    /**
     * 手动触发 dump：后台线程保存最近一帧原始图像为 PNG。
     * 文件名 dumpOrigin{index}.png，index 每次触发递增。
     * 完成后通过 [onResult] 回调（在主线程执行）。
     *
     * @param onResult 完成回调，参数为是否保存成功。
     */
    fun triggerManualDump(onResult: ((Boolean) -> Unit)? = null) {
        val dir = mDumpDir
        val frame: ByteArray
        val w: Int; val h: Int
        if (dir == null) {
            onResult?.invoke(false)
            return
        }
        synchronized(this) {
            frame = mLatestFrame ?: run {
                onResult?.invoke(false)
                return
            }
            w = mLatestW; h = mLatestH
        }

        // 在后台线程执行转换 + 压缩，避免阻塞 UI 线程
        mDumpExecutor.execute {
            val ok = try {
                val index = mDumpFrameCount++
                savePng(File(dir, "dumpOrigin$index.png"), frame, w, h)
                Log.i(TAG, "triggerManualDump: saved dumpOrigin$index.png (${w}x${h})")
                true
            } catch (e: Exception) {
                Log.e(TAG, "triggerManualDump: failed", e)
                false
            }
            mMainHandler.post { onResult?.invoke(ok) }
        }
    }

    /**
     * 连续 dump 是否进行中（用于 UI 置灰按钮）。
     */
    fun isContinuousDumpActive(): Boolean = mContinuousActive

    /** 连续 dump 当前已采样帧数。 */
    fun getContinuousSampledCount(): Int = sampledCount.get()

    /** 连续 dump 实际保存成功帧数（用于 UI 显示剩余张数倒计时，与磁盘文件数一致）。 */
    fun getContinuousSavedCount(): Int = mContinuousSavedIndex.get()

    /**
     * 启动连续 dump。
     *
     * **PNG / JPEG 模式**：定时（[intervalMs] 间隔）从最近一帧原始 RGB888 采样保存，
     * 共 [totalFrames] 帧（保存驱动采样，采满即结束）。目录 `debugDump/continuous/dumpOrigin{idx}.{png,jpg}`。
     *
     * **VIDEO 模式**（2026-09 调整）：不再以帧数为准，改为**累计录制时长** [videoDurationMs]（默认 3 分钟），
     * 按真实经过时间（`elapsedRealtimeNanos`）判断结束；期间以 [intervalMs] 为采样节拍持续编码，
     * 每帧均为关键帧（All-Intra）。目录 `debugDump/continuous/continuous.mp4`。
     *
     * 保存 index 从 0 开始（idx 3 位），同名覆盖 —— 多次连续 dump 只保留最新一轮，不累积。
     *
     * @param totalFrames    采样帧数上限（PNG/JPEG 用；默认 300）
     * @param intervalMs     采样间隔（默认 200ms，最快 5fps）；VIDEO 模式为编码节拍
     * @param mode           输出格式（PNG / JPEG / VIDEO）
     * @param videoDurationMs VIDEO 模式累计录制时长（默认 3 分钟）
     * @param onResult       完成回调（主线程），参数为采样完成帧数
     * @return 是否成功启动（进行中或 dump 不可用返回 false）
     */
    fun startContinuousDump(
        totalFrames: Int = 300,
        intervalMs: Long = 200,
        mode: ContinuousDumpMode = ContinuousDumpMode.PNG,
        videoDurationMs: Long = DEFAULT_VIDEO_DUMP_DURATION_MS,
        onResult: ((Int) -> Unit)? = null
    ): Boolean {
        if (mContinuousActive) {
            Log.w(TAG, "startContinuousDump: already active")
            return false
        }
        val sourceDir = resolveDumpSourceDir()
        if (sourceDir == null) {
            Log.w(TAG, "startContinuousDump: dump source dir unavailable")
            onResult?.invoke(0)
            return false
        }
        // 连续 dump 固定目录 debugDump/continuous/（不按时间区分子目录）。
        // 每次启动保存 index 从 0 开始，写 dumpOrigin{idx}.png 同名覆盖，
        // 因此多次连续 dump 只保留最新一轮的帧（后覆盖前），不累积。
        val dir = File(sourceDir, "continuous")
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "startContinuousDump: failed to create dir $dir")
            onResult?.invoke(0)
            return false
        }

        mContinuousDir = dir
        mContinuousSaveDir = dir
        mContinuousMode = mode
        // 关键：重置采样计数器。sampledCount 是实例字段，若上一次未归零，
        // 第二次启动 getAndIncrement() 从上次的 totalFrames 继续，第一次采样即 seq>=totalFrames
        // 立刻触发 finish，导致"第二次点击连续 dump 立刻完成"而非重新开始。
        sampledCount.set(0)
        mContinuousSavedIndex.set(0)
        mContinuousActive = true
        onResultContinuous = onResult   // finish 时消费一次

        // VIDEO 模式：按累计时长结束（不再按帧数）；起点用单调时钟，结束判定亦用同一时钟。
        mVideoDurationLimitMs = if (mode == ContinuousDumpMode.VIDEO) videoDurationMs else 0L
        mVideoDumpStartNanos = if (mode == ContinuousDumpMode.VIDEO) {
            SystemClock.elapsedRealtimeNanos()
        } else 0L

        // VIDEO 模式：不在此处初始化编码器（帧尺寸未知，见 encodeVideoFrame 首帧延迟初始化）
        Log.i(TAG, "startContinuousDump: dir=$dir total=$totalFrames interval=${intervalMs}ms mode=$mode " +
                "videoDurationMs=$videoDurationMs")

        // 保存驱动采样（保帧率）：采一帧 → 保存一帧 → 完成后再调度下一次采样。
        // 实际节奏 = max(保存耗时, intervalMs)，保证每帧都能成功写盘、不丢帧。
        // 保存失败也不中断，单帧异常不终止整轮（否则按钮卡在"连续DUMP中…"无法恢复）。
        mContinuousFuture = mContinuousExecutor.schedule({
            continuousSampleAndSave(totalFrames, intervalMs)
        }, 0, TimeUnit.MILLISECONDS)
        return true
    }

    /**
     * 连续 dump 单次"采样+保存"步骤（在 mContinuousExecutor 线程执行）。
     *
     * 结束条件按模式区分：
     * - PNG/JPEG：采满 [totalFrames] 即结束；
     * - VIDEO：由 [isVideoDumpTimedOut] 按累计时长判定结束（帧数仅作统计，不限制）；
     * 否则延迟 [intervalMs] 后再采下一帧，保证相邻两帧至少间隔 intervalMs，且保存完成才继续。
     */
    private fun continuousSampleAndSave(totalFrames: Int, intervalMs: Long) {
        if (!mContinuousActive) return
        try {
            // VIDEO 模式：以累计时长为准；其余模式以帧数为准
            if (mContinuousMode == ContinuousDumpMode.VIDEO) {
                if (isVideoDumpTimedOut()) {
                    finishContinuousDump(sampledCount.get())
                    return
                }
            } else {
                val seq = sampledCount.getAndIncrement()
                if (seq >= totalFrames) {
                    // 已采满，停止并回调（按钮恢复）
                    finishContinuousDump(seq)
                    return
                }
            }
            // 采样最近一帧（mLatestFrame 已由 dumpOriginalFrame 复制为独占数组，无需再拷贝）
            val frame: ByteArray?; val w: Int; val h: Int
            synchronized(this@FaceIDAlgorithmImpl) {
                frame = mLatestFrame
                w = mLatestW; h = mLatestH
            }
            if (frame != null && w > 0 && h > 0) {
                val copy = frame
                val dir = mContinuousSaveDir
                if (dir != null) {
                    // 同步保存本帧（保存多快就多快，不丢帧），成功后才 +index 并调度下一帧
                    val idx = mContinuousSavedIndex.get()
                    when (mContinuousMode) {
                        ContinuousDumpMode.PNG ->
                            savePngScaled(File(dir, "dumpOrigin%03d.png".format(Locale.US, idx)), copy, w, h)
                        ContinuousDumpMode.JPEG ->
                            saveJpegScaled(File(dir, "dumpOrigin%03d.jpg".format(Locale.US, idx)), copy, w, h)
                        ContinuousDumpMode.VIDEO ->
                            encodeVideoFrame(copy, w, h)
                    }
                    mContinuousSavedIndex.incrementAndGet()
                }
            }
            // VIDEO 模式采样计数（仅统计，不参与结束判定）
            if (mContinuousMode == ContinuousDumpMode.VIDEO) {
                sampledCount.incrementAndGet()
            }
            // 保存完成后，延迟 intervalMs 再采下一帧（保证最快不超过 5fps）
            if (mContinuousActive) {
                mContinuousFuture = mContinuousExecutor.schedule({
                    continuousSampleAndSave(totalFrames, intervalMs)
                }, intervalMs, TimeUnit.MILLISECONDS)
            }
        } catch (e: Throwable) {
            // 关键：单帧异常不终止整轮，继续调度下一帧
            Log.e(TAG, "continuousSampleAndSave: frame failed, continue", e)
            if (mContinuousActive) {
                mContinuousFuture = mContinuousExecutor.schedule({
                    continuousSampleAndSave(totalFrames, intervalMs)
                }, intervalMs, TimeUnit.MILLISECONDS)
            }
        }
    }

    /**
     * VIDEO 模式是否已达累计录制时长（默认 3 分钟）。
     *
     * 用**单调时钟**（`elapsedRealtimeNanos`）计算真实经过时间，避免 wall clock 校时回拨影响；
     * 起点在 [startContinuousDump] 设置，故包含首帧编码器初始化的耗时（口径即"点击到结束的总时长"）。
     */
    private fun isVideoDumpTimedOut(): Boolean {
        val limit = mVideoDurationLimitMs
        if (limit <= 0L || mVideoDumpStartNanos <= 0L) return false
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - mVideoDumpStartNanos) / 1_000_000
        return elapsedMs >= limit
    }

    /** VIDEO 模式剩余录制毫秒数（供 UI 倒计时；非视频模式或未启动返回 0）。 */
    fun getVideoDumpRemainingMs(): Long {
        if (mContinuousMode != ContinuousDumpMode.VIDEO || mVideoDumpStartNanos <= 0L) return 0L
        val limit = mVideoDurationLimitMs
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - mVideoDumpStartNanos) / 1_000_000
        return (limit - elapsedMs).coerceAtLeast(0L)
    }

    /** 连续 dump 已采样帧数（每次 start 重置）。 */
    private val sampledCount = AtomicInteger(0)

    /**
     * 连续 dump 实际保存成功帧数（每次 start 重置）。
     * 保存线程每成功写盘一帧 +1，文件名 index 以此为据，保证磁盘文件编号连续（0,1,2,...）。
     */
    private val mContinuousSavedIndex = AtomicInteger(0)

    /**
     * 手动停止连续 dump（取消采样）。回调已采到的帧数（主线程）。
     */
    fun stopContinuousDump(onResult: ((Int) -> Unit)? = null) {
        if (!mContinuousActive) return
        mContinuousFuture?.cancel(false)
        mContinuousFuture = null
        val count = sampledCount.get()
        mContinuousActive = false
        // VIDEO 模式：结束编码并封装 MP4
        if (mContinuousMode == ContinuousDumpMode.VIDEO) {
            finishVideoRecorder()
            resetVideoDumpTimer()
        }
        // 置空自动完成回调，避免持有已销毁 Activity 的引用造成泄漏
        // （手动停止后不会再走 finishContinuousDump 消费该回调）
        onResultContinuous = null
        Log.i(TAG, "stopContinuousDump: stopped, sampled $count frames")
        mMainHandler.post { onResult?.invoke(count) }
    }

    /** 复位 VIDEO 模式时长计时（停止/结束后调用，避免下次启动读到上一轮起点）。 */
    private fun resetVideoDumpTimer() {
        mVideoDumpStartNanos = 0L
        mVideoDurationLimitMs = 0L
    }

    /** 完成连续 dump（达到时长/帧数上限自动调用）：停止采样并回调（后台保存继续）。 */
    private fun finishContinuousDump(sampled: Int) {
        mContinuousFuture?.cancel(false)
        mContinuousFuture = null
        mContinuousActive = false
        // VIDEO 模式：结束编码并封装 MP4（同步完成后再回调）
        if (mContinuousMode == ContinuousDumpMode.VIDEO) {
            finishVideoRecorder()
            resetVideoDumpTimer()
        }
        // 回调的是"采样完成帧数"（按钮准时恢复）；后台保存队列可能仍在写，属正常。
        Log.i(TAG, "finishContinuousDump: sampling done, sampled $sampled frames")
        // 关键：先取出回调到局部变量，再置 null。若 post 的 lambda 直接捕获字段，
        // 而 post 是异步的，执行时字段已被置 null，导致回调不触发（按钮无法恢复）。
        val cb = onResultContinuous
        onResultContinuous = null
        mMainHandler.post { cb?.invoke(sampled) }
    }

    /** 连续 dump 完成回调（finish 时消费一次）。 */
    private var onResultContinuous: ((Int) -> Unit)? = null

    // ---------- 连续 dump 视频录制（ContinuousDumpMode.VIDEO） ----------
    private var mVideoEncoder: MediaCodec? = null
    private var mVideoMuxer: MediaMuxer? = null
    private var mVideoMuxerStarted = false
    private var mVideoTrackIndex = -1
    /** 视频起始真实时间（elapsedRealtimeNanos），PTS 用真实经过时间，避免快进。 */
    private var mVideoStartNanos = 0L
    /** VIDEO 模式**整轮录制**起点（elapsedRealtimeNanos），用于累计时长结束判定。 */
    private var mVideoDumpStartNanos = 0L
    /** VIDEO 模式累计录制时长上限（ms）；非视频模式为 0。 */
    private var mVideoDurationLimitMs = 0L
    private var mVideoPtsUs = 0L
    /** 视频帧 NV12 复用缓冲（仅尺寸变化时分配）。 */
    private var mVideoNv12Buf: ByteArray? = null
    private var mVideoNv12Size = 0
    /** 视频输出 MP4 文件。 */
    private var mVideoOutputFile: File? = null
    /** 当前连续 dump 模式（默认 PNG，保持向后兼容）。 */
    @Volatile private var mContinuousMode = ContinuousDumpMode.PNG

    /**
     * 解析 dump 源目录（filesDir/debugDump）。
     * 独立于 mDumpDir（mDumpDir 受属性开关控制），保证 clear/move 在属性关闭时也能操作已存在的 dump 文件。
     */
    private fun resolveDumpSourceDir(): File? {
        val ctx = mAppContext ?: return null
        return File(ctx.filesDir, "debugDump")
    }

    /**
     * 加载 DMS 标定配置，对齐 C 侧 CLI 流程：
     * 1. loadZoneConfig(path)：加载统一配置（内参+外参+正视基准+ADDW 分区）
     * 2. setCameraIntrinsic(...)：设置相机内参，启用 sphere gaze（视线球面）
     * 3. enableCamTransform(pitch,yaw,roll)：启用相机变换
     * 4. setForwardReference(...)：设置正视基准（可选）
     */
    private fun loadCalibration(sdk: FaceSDK, context: Context?): Boolean {
        return try {
            val calibPath = resolveCalibrationPath(context)
            if (calibPath == null || !File(calibPath).exists()) {
                Log.w(TAG, "loadCalibration: dms_calibration.json not found")
                false
            } else {
                val ok = sdk.loadZoneConfig(calibPath)
                Log.i(TAG, "loadCalibration: loadZoneConfig($calibPath)=$ok")
                if (ok) {
                    applyCameraCalibration(sdk, calibPath)
                }
                ok
            }
        } catch (e: Exception) {
            Log.e(TAG, "loadCalibration: failed", e)
            false
        }
    }

    /**
     * 应用相机标定（内参 + 外参 + 正视基准），对齐 C 侧 CLI。
     * 相机内参是启用 sphere gaze 的前提，必须设置否则视线数据不生效。
     */
    private fun applyCameraCalibration(sdk: FaceSDK, calibPath: String) {
        mConfigHasGazeRc = false
        try {
            val json = org.json.JSONObject(File(calibPath).readText())

            // 0. 是否带数值默认基准（SDK 在 loadZoneConfig 时已注入转动中心）
            mConfigHasGazeRc = json.has("gaze_rc")
            if (mConfigHasGazeRc) {
                Log.i(TAG, "applyCameraCalibration: gaze_rc default baseline present")
            }

            // 1. 相机内参（enable sphere gaze 的关键）
            val intrinsic = json.optJSONObject("camera_intrinsic")
            if (intrinsic != null) {
                val fx = intrinsic.optDouble("fx", 0.0).toFloat()
                val fy = intrinsic.optDouble("fy", 0.0).toFloat()
                val cx = intrinsic.optDouble("cx", 0.0).toFloat()
                val cy = intrinsic.optDouble("cy", 0.0).toFloat()
                val k1 = intrinsic.optDouble("k1", 0.0).toFloat()
                val k2 = intrinsic.optDouble("k2", 0.0).toFloat()
                val p1 = intrinsic.optDouble("p1", 0.0).toFloat()
                val p2 = intrinsic.optDouble("p2", 0.0).toFloat()
                val w = intrinsic.optInt("width", 0)
                val h = intrinsic.optInt("height", 0)
                val ok = sdk.setCameraIntrinsic(fx, fy, cx, cy, k1, k2, p1, p2, w, h)
                Log.i(TAG, "setCameraIntrinsic(fx=$fx fy=$fy cx=$cx cy=$cy k1=$k1 k2=$k2 p1=$p1 p2=$p2 ${w}x${h})=$ok")

                // 回读 SDK 实际生效的内参（face-sdk 1.0.3 新增 getCameraIntrinsic），
                // 数组布局 [fx, fy, cx, cy, width, height]，与标定文件对比可发现未生效问题。
                val out = FloatArray(6)
                val got = try { sdk.getCameraIntrinsic(out) } catch (e: Throwable) { false }
                if (got) {
                    mCamIntrinsic = floatArrayOf(out[0], out[1], out[2], out[3])
                    val match = out[0] == fx && out[1] == fy && out[2] == cx && out[3] == cy
                    Log.i(TAG, "getCameraIntrinsic: fx=${out[0]} fy=${out[1]} cx=${out[2]} cy=${out[3]} " +
                        "size=${out[4].toInt()}x${out[5].toInt()} matchCalib=$match")
                } else {
                    // 回读失败（未设置或接口不可用）时退回标定文件值
                    mCamIntrinsic = floatArrayOf(fx, fy, cx, cy)
                    Log.w(TAG, "getCameraIntrinsic failed; fallback to calibration values")
                }
            }

            // 2. 相机外参（fwd_pitch/yaw/roll + 平移）
            // 平移键名：当前标定文件用 t_wc（world→camera 平移，单位 cm）；
            // 旧文件曾用 t_cw，故两者都尝试读取以保持兼容。
            // 注意：早期仅读 "t_cw" 导致新标定文件读不到平移量，
            // setCameraExtrinsic 从未生效、且 mFwdRot/mTCw 未缓存（头姿 F→W 投影失效）。
            val extrinsic = json.optJSONObject("camera_extrinsic")
            if (extrinsic != null) {
                val fwdPitch = extrinsic.optDouble("fwd_pitch", 0.0).toFloat()
                val fwdYaw = extrinsic.optDouble("fwd_yaw", 0.0).toFloat()
                val fwdRoll = extrinsic.optDouble("fwd_roll", 0.0).toFloat()
                val tArr = extrinsic.optJSONArray("t_wc")
                    ?: extrinsic.optJSONArray("t_cw")
                if (tArr != null && tArr.length() >= 3) {
                    val tCw = floatArrayOf(
                        tArr.getDouble(0).toFloat(),
                        tArr.getDouble(1).toFloat(),
                        tArr.getDouble(2).toFloat()
                    )
                    val ok = sdk.setCameraExtrinsic(fwdPitch, fwdYaw, fwdRoll, tCw)
                    // 缓存外参供车辆系(F→W)数据投影回相机系使用（t 单位为 cm）
                    mFwdRot = floatArrayOf(fwdPitch, fwdYaw, fwdRoll)
                    mTCw = tCw
                    Log.i(TAG, "setCameraExtrinsic(pitch=$fwdPitch yaw=$fwdYaw roll=$fwdRoll t=$tCw.contentToString())=$ok")
                } else {
                    val ok = sdk.enableCamTransform(fwdPitch, fwdYaw, fwdRoll)
                    Log.w(TAG, "enableCamTransform(pitch=$fwdPitch yaw=$fwdYaw roll=$fwdRoll)=$ok " +
                        "(未找到 t_wc/t_cw 平移量，F→W 投影与罗盘将不可用)")
                }
            }

            // 3. 正视基准（可选）
            val fwdRef = json.optJSONObject("forward_reference")
            if (fwdRef != null) {
                val sy = fwdRef.optDouble("sphere_yaw", 0.0).toFloat()
                val sp = fwdRef.optDouble("sphere_pitch", 0.0).toFloat()
                val ok = sdk.setForwardReference(sy, sp)
                Log.i(TAG, "setForwardReference(yaw=$sy pitch=$sp)=$ok")
            }
        } catch (e: Exception) {
            Log.e(TAG, "applyCameraCalibration: failed", e)
        }
    }

    /**
     * 解析标定文件路径（vendor 优先，其次 assets 解压副本），
     * 并把数值默认视线基准（`gaze_rc`）合入生效配置。
     */
    private fun resolveCalibrationPath(context: Context?): String? {
        val base = resolveBaseCalibrationPath(context) ?: return null
        return mergeGazeRcDefault(context, base) ?: base
    }

    /**
     * 数值默认视线基准合入。
     *
     * App 不再在包里携带标定图片，默认基准只能来自配置文件的 `gaze_rc` 段；
     * 但设备上 vendor 目录的 `dms_calibration.json` 优先级更高且通常没有该段。
     * 这里把 assets 里的 `gaze_rc` 合并进一份副本再交给 SDK，不改动 vendor 原文件；
     * 生效配置本来就带 `gaze_rc` 时直接返回 null（用原文件）。
     */
    private fun mergeGazeRcDefault(context: Context?, basePath: String): String? {
        val ctx = context ?: return null
        return try {
            val base = org.json.JSONObject(File(basePath).readText())
            if (base.has("gaze_rc")) return null
            val asset = listOf(CALIBRATION_ASSET_NAME, "$MODEL_ASSET_PATH/$CALIBRATION_ASSET_NAME")
                .firstOrNull { isAssetPresent(ctx, it) } ?: return null
            val assetJson = ctx.assets.open(asset).use {
                org.json.JSONObject(it.readBytes().toString(Charsets.UTF_8))
            }
            val defaultRc = assetJson.optJSONObject("gaze_rc") ?: return null
            base.put("gaze_rc", defaultRc)
            val dest = File(File(ctx.filesDir, "dms_calibration"), "dms_calibration.merged.json")
            dest.parentFile?.mkdirs()
            dest.writeText(base.toString(2))
            Log.i(TAG, "mergeGazeRcDefault: $basePath + assets/$asset -> ${dest.absolutePath}")
            dest.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "mergeGazeRcDefault: failed (${e.message}), use $basePath")
            null
        }
    }

    private fun resolveBaseCalibrationPath(context: Context?): String? {
        // 1. 模型目录（vendor 或 fallback 解压目录）
        val inModelDir = File(mModelDir, "dms_calibration.json")
        if (inModelDir.exists()) return inModelDir.absolutePath

        // 2. 从 assets 解压到 filesDir（兜底）
        //    2026-10-09：assets 布局调整，dms_calibration.json 由 assets/models/ 上移到
        //    assets/ 根目录。这里先试新位置，再回退旧位置，兼容两种布局。
        val ctx = context ?: return null
        val destDir = File(ctx.filesDir, "dms_calibration")
        val dest = File(destDir, "dms_calibration.json")
        val candidates = listOf(CALIBRATION_ASSET_NAME, "$MODEL_ASSET_PATH/$CALIBRATION_ASSET_NAME")
        return try {
            if (!dest.exists()) {
                destDir.mkdirs()
                val src = candidates.firstOrNull { isAssetPresent(ctx, it) }
                if (src == null) {
                    Log.w(TAG, "resolveCalibrationPath: asset not found, tried=$candidates")
                    return null
                }
                ctx.assets.open(src).use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                Log.i(TAG, "resolveCalibrationPath: extracted from assets/$src")
            }
            dest.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "resolveCalibrationPath: assets extract failed", e)
            null
        }
    }

    /**
     * 判断 assets 中是否存在指定路径（支持带 `/` 的嵌套路径）。
     *
     * AssetManager 没有"exists"API，只能逐级 list 判断；用于兼容 json 上移后的
     * 新旧两种布局（assets/xxx.json 与 assets/models/xxx.json）。
     */
    private fun isAssetPresent(ctx: Context, assetPath: String): Boolean {
        return try {
            val idx = assetPath.lastIndexOf('/')
            if (idx < 0) {
                ctx.assets.list("")?.contains(assetPath) == true
            } else {
                val dir = assetPath.substring(0, idx)
                val name = assetPath.substring(idx + 1)
                ctx.assets.list(dir)?.contains(name) == true
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 清除 debugDump 文件夹内容，并删除 /sdcard/debugDmsDump 文件夹。
     * 不受系统属性管控，始终操作固定目录。在后台线程执行，完成后回调（主线程）。
     */
    fun clearDumpDirs(onResult: ((Boolean) -> Unit)? = null) {
        mDumpExecutor.execute {
            val ok = try {
                // 0. 若连续 dump 进行中，先停止（避免边删边写）
                if (mContinuousActive) {
                    mContinuousFuture?.cancel(false)
                    mContinuousFuture = null
                    mContinuousActive = false
                }
                // 1. 彻底删除应用内 debugDump 目录（含 continuous/{时间戳} 子目录）
                //    用 deleteRecursively 而非逐项 delete（后者删不掉非空子目录）
                resolveDumpSourceDir()?.let { if (it.exists()) it.deleteRecursively() }
                // 2. 删除 /sdcard/debugDmsDump 文件夹（递归）
                val sdcardDump = File(SDCARD_DUMP_DIR)
                if (sdcardDump.exists()) {
                    sdcardDump.deleteRecursively()
                }
                mDumpFrameCount = 0
                Log.i(TAG, "clearDumpDirs: removed debugDump & $SDCARD_DUMP_DIR")
                true
            } catch (e: Exception) {
                Log.e(TAG, "clearDumpDirs: failed", e)
                false
            }
            mMainHandler.post { onResult?.invoke(ok) }
        }
    }

    /**
     * 将 debugDump 中的 png 图像移动到 /sdcard/debugDmsDump 文件夹。
     * 无该文件夹则创建。不受系统属性管控，始终操作固定目录。
     * 在后台线程执行，完成后回调（主线程）。
     */
    fun moveDumpPngToSdcard(onResult: ((Boolean) -> Unit)? = null) {
        mDumpExecutor.execute {
            val ok = try {
                val srcDir = resolveDumpSourceDir()
                if (srcDir == null || !srcDir.exists()) {
                    Log.w(TAG, "moveDumpPngToSdcard: dump dir not found")
                    false
                } else {
                    val dstDir = File(SDCARD_DUMP_DIR)
                    if (!dstDir.exists()) {
                        dstDir.mkdirs()
                    }
                    // 递归复制整个源目录结构到目标目录（保留子目录，如 continuous/{时间戳}/）。
                    // 用复制而非 renameTo：跨文件系统 rename 可能失败，且需保留源文件。
                    val copied = copyTree(srcDir, dstDir)
                    Log.i(TAG, "moveDumpPngToSdcard: copied $copied files to $SDCARD_DUMP_DIR")
                    true
                }
            } catch (e: Exception) {
                Log.e(TAG, "moveDumpPngToSdcard: failed", e)
                false
            }
            mMainHandler.post { onResult?.invoke(ok) }
        }
    }

    /**
     * 递归复制目录树：把 [src] 的内容原样复制到 [dst]（保留相对目录结构）。
     * @return 复制的文件数（含子目录下的）。
     */
    private fun copyTree(src: File, dst: File): Int {
        var copied = 0
        src.listFiles()?.forEach { f ->
            if (f.isDirectory) {
                val subDst = File(dst, f.name)
                if (!subDst.exists()) subDst.mkdirs()
                copied += copyTree(f, subDst)
            } else {
                val dest = File(dst, f.name)
                try {
                    dest.parentFile?.mkdirs()
                    // 目标已存在则覆盖
                    if (dest.exists()) dest.delete()
                    f.copyTo(dest, overwrite = true)
                    copied++
                } catch (e: Exception) {
                    Log.e(TAG, "copyTree: failed to copy ${f.name}", e)
                }
            }
        }
        return copied
    }

    /**
     * 将 RGB888 帧数据保存为 PNG。
     */
    private fun savePng(file: File, data: ByteArray, width: Int, height: Int) {
        try {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                // RGB888 → ARGB_8888，逐行拷贝
                val pixels = IntArray(width * height)
                var i = 0
                for (p in 0 until width * height) {
                    val r = data[i].toInt() and 0xFF
                    val g = data[i + 1].toInt() and 0xFF
                    val b = data[i + 2].toInt() and 0xFF
                    pixels[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    i += 3
                }
                setPixels(pixels, 0, width, 0, 0, width, height)
            }
            file.parentFile?.mkdirs()
            // 同名文件存在时覆盖（进程重启后 index 会重新从 0 开始）
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "savePng: failed to delete existing ${file.name}")
            }
            val os = file.outputStream()
            try {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, os)
            } finally {
                os.close()
            }
            bmp.recycle()
        } catch (e: Exception) {
            Log.e(TAG, "savePng: failed", e)
        }
    }

    /**
     * 头朝向相对**正前方**的偏差角 `[pitch, yaw, roll]`（度），供三个独立罗盘绘制。
     *
     * **数据源（`head_hw_rot` 实为世界系下的头朝向单位向量，不是欧拉角）**：
     * - 世界系约定：`X 右 / Y 前 / Z 上`，**正前方 = (0, 1, 0)**
     * - `headDirYaw` = `atan2(x, y)`：0=正前，**右转为正**
     * - `headDirPitch` = `asin(z)`：0=水平，**低头为负**（抬头为正）
     *
     * 二者即相对正前方的偏差，直接取 SDK 计算值，无需再变换。
     *
     * **roll（横滚）无法从方向向量得到**：方向向量只有 2 个自由度（yaw/pitch），
     * 绕自身前向轴的旋转信息在单位向量中已丢失。故 `[2]` 恒为 0，
     * 若需 roll 必须由算法方提供额外字段（如 6D 旋转或欧拉角形式）。
     *
     * @return `[pitch, yaw, roll]`（度）：抬头+/低头-、右转+/左转-；roll 暂为 0。
     *         头姿方向无效（`flags&HEADFRAME==0` 或 `headDirValid!=1`）时为 null。
     */
    private fun buildHeadDeviation(r: FaceResult): FloatArray? {
        val dirValid = r.headDirValid()?.getOrNull(0) ?: 0
        if (dirValid < 1) {
            // 诊断日志（节流）：头姿方向无效时罗盘不可用
            val nowMs = System.currentTimeMillis()
            if (nowMs - mDeviationLogMs > 5000L) {
                mDeviationLogMs = nowMs
                Log.w(TAG, "buildHeadDeviation: headDir invalid (headDirValid=$dirValid); 罗盘不可用")
            }
            return null
        }
        // Y/P 为 SDK 依据车辆系单位向量算好的角度（正前方 (0,1,0) 对应 0/0）。
        return floatArrayOf(
            r.headDirPitch()?.getOrNull(0) ?: 0f,
            r.headDirYaw()?.getOrNull(0) ?: 0f,
            0f
        )
    }

    /** buildHeadDeviation 诊断日志节流时间戳。 */
    private var mDeviationLogMs = 0L

    /**
     * 连续 dump 保存 PNG，**原尺寸**（1600×1300 等，不缩图）。
     *
     * 由保存驱动采样调用（采一帧存一帧），保存多快采多快，不丢帧，最终存满 totalFrames。
     */
    private fun savePngScaled(file: File, data: ByteArray, w: Int, h: Int) {
        try {
            if (w <= 0 || h <= 0) return
            savePng(file, data, w, h)
        } catch (e: Exception) {
            Log.e(TAG, "savePngScaled: failed", e)
        }
    }

    /**
     * 连续 dump JPEG 模式：RGB888 → JPEG（原尺寸）。
     * 用 Bitmap.compress(JPEG, 90) 压缩，文件比 PNG 小、编码更快。
     */
    private fun saveJpegScaled(file: File, data: ByteArray, w: Int, h: Int) {
        try {
            if (w <= 0 || h <= 0) return
            val rgb = data
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(w * h)
            var i = 0
            for (p in 0 until w * h) {
                val r = rgb[i].toInt() and 0xFF
                val g = rgb[i + 1].toInt() and 0xFF
                val b = rgb[i + 2].toInt() and 0xFF
                pixels[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                i += 3
            }
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            file.parentFile?.mkdirs()
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "saveJpegScaled: failed to delete existing ${file.name}")
            }
            val os = file.outputStream()
            try {
                bmp.compress(Bitmap.CompressFormat.JPEG, 90, os)
            } finally {
                os.close()
            }
            bmp.recycle()
        } catch (e: Exception) {
            Log.e(TAG, "saveJpegScaled: failed", e)
        }
    }

    // ============================================================
    // 连续 dump 视频录制（ContinuousDumpMode.VIDEO）：MediaCodec H.264 + MediaMuxer MP4
    // ============================================================

    /**
     * 初始化 H.264 编码器与 MediaMuxer，输出 [dir]/continuous.mp4。
     * 在 continuousExecutor 线程调用。
     *
     * 宽高用**实际帧尺寸**（[encodeVideoFrame] 首帧时初始化），
     * 避免与 DMS 分辨率不同（1600×1300）的其他摄像头输入尺寸不匹配导致全绿/花屏。
     */
    private fun initVideoRecorder(dir: File, width: Int, height: Int): Boolean {
        try {
            val file = File(dir, "continuous.mp4")
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 10)
            // All-Intra：每帧都是关键帧（每帧强制 I 帧），便于逐帧定位/抽帧。
            // 0 = 每帧 I 帧（KEY_I_FRAME_INTERVAL 单位：秒，0 表示全 I 帧）。
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)
            // 显式声明无 B 帧（保证帧序与输入序一致，配合 All-Intra 逐帧可解）
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mVideoEncoder = codec
            mVideoMuxer = muxer
            mVideoMuxerStarted = false
            mVideoTrackIndex = -1
            mVideoStartNanos = SystemClock.elapsedRealtimeNanos()
            mVideoPtsUs = 0L
            mVideoOutputFile = file
            Log.i(TAG, "initVideoRecorder: $file ${width}x$height")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "initVideoRecorder: failed", e)
            releaseVideoRecorder()
            return false
        }
    }

    /**
     * 视频模式：把一帧 RGB888 编码进 MP4。
     * 流程：RGB→NV12 → encoder 输入 → 编码 → muxer 写采样。
     * 编码器在**首帧**用实际帧尺寸初始化（不同摄像头分辨率不同）。
     */
    private fun encodeVideoFrame(rgb888: ByteArray, w: Int, h: Int) {
        // 首帧延迟初始化编码器：用实际帧尺寸，避免尺寸不匹配导致全绿
        if (mVideoEncoder == null) {
            val dir = mContinuousSaveDir
            if (dir == null || !initVideoRecorder(dir, w, h)) {
                Log.e(TAG, "encodeVideoFrame: recorder init failed (${w}x$h)")
                return
            }
        }
        val encoder = mVideoEncoder ?: return
        val muxer = mVideoMuxer ?: return
        try {
            val nv12 = rgbToNv12(rgb888, w, h, obtainVideoNv12(w, h))
            // PTS 用真实经过时间（单调时钟），播放时长与实际采集一致，避免快进
            val pts = ((SystemClock.elapsedRealtimeNanos() - mVideoStartNanos) / 1_000).coerceAtLeast(mVideoPtsUs)
            mVideoPtsUs = pts

            val inputIndex = encoder.dequeueInputBuffer(10_000)
            if (inputIndex >= 0) {
                val inputBuf = encoder.getInputBuffer(inputIndex) ?: return
                inputBuf.clear()
                inputBuf.put(nv12)
                encoder.queueInputBuffer(inputIndex, 0, nv12.size, pts, 0)
            }
            drainVideoEncoder(encoder, muxer, false)
        } catch (e: Exception) {
            Log.e(TAG, "encodeVideoFrame: failed", e)
        }
    }

    /** 获取复用的 NV12 缓冲（仅尺寸变化时重新分配）。 */
    private fun obtainVideoNv12(w: Int, h: Int): ByteArray {
        val need = w * h * 3 / 2
        return if (mVideoNv12Buf == null || mVideoNv12Size != need) {
            ByteArray(need).also { mVideoNv12Buf = it; mVideoNv12Size = need }
        } else mVideoNv12Buf!!
    }

    /** 结束视频录制：发送 EOS，编码剩余帧，停止 muxer，释放资源。 */
    private fun finishVideoRecorder() {
        val encoder = mVideoEncoder ?: return
        val muxer = mVideoMuxer ?: return
        try {
            val inputIndex = encoder.dequeueInputBuffer(10_000)
            if (inputIndex >= 0) {
                encoder.queueInputBuffer(inputIndex, 0, 0,
                    mVideoPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainVideoEncoder(encoder, muxer, true)
            if (mVideoMuxerStarted) {
                try { muxer.stop() } catch (e: Exception) { Log.w(TAG, "muxer.stop", e) }
            }
            Log.i(TAG, "finishVideoRecorder: ${mVideoOutputFile?.absolutePath} pts=${mVideoPtsUs}us")
        } catch (e: Exception) {
            Log.e(TAG, "finishVideoRecorder: failed", e)
        } finally {
            releaseVideoRecorder()
        }
    }

    /** 从编码器取输出并写入 muxer。 */
    private fun drainVideoEncoder(encoder: MediaCodec, muxer: MediaMuxer, endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIndex = encoder.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) return
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!mVideoMuxerStarted) {
                        mVideoTrackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        mVideoMuxerStarted = true
                    }
                }
                outIndex >= 0 -> {
                    val outBuf = encoder.getOutputBuffer(outIndex) ?: continue
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        info.size = 0  // CSD 数据已随 format 传递
                    }
                    if (info.size > 0 && mVideoMuxerStarted) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        muxer.writeSampleData(mVideoTrackIndex, outBuf, info)
                    }
                    encoder.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** 释放编码器与 muxer。 */
    private fun releaseVideoRecorder() {
        try {
            mVideoEncoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
        } catch (e: Exception) { Log.w(TAG, "releaseVideoRecorder: encoder", e) }
        try {
            mVideoMuxer?.let { runCatching { it.release() } }
        } catch (e: Exception) { Log.w(TAG, "releaseVideoRecorder: muxer", e) }
        mVideoEncoder = null
        mVideoMuxer = null
        mVideoMuxerStarted = false
        mVideoTrackIndex = -1
        mVideoPtsUs = 0L
    }

    /** RGB888 → NV12（YUV420 半平面），供 H.264 编码器输入。可传入 [dst] 复用缓冲。 */
    private fun rgbToNv12(rgb: ByteArray, w: Int, h: Int, dst: ByteArray? = null): ByteArray {
        val yuv = dst ?: ByteArray(w * h * 3 / 2)
        var yIdx = 0
        var uvIdx = w * h
        for (j in 0 until h) {
            var rowBase = j * w * 3
            for (i in 0 until w) {
                val r = rgb[rowBase].toInt() and 0xFF
                val g = rgb[rowBase + 1].toInt() and 0xFF
                val b = rgb[rowBase + 2].toInt() and 0xFF
                rowBase += 3
                yuv[yIdx++] = clamp8(((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
                if (j % 2 == 0 && i % 2 == 0) {
                    val u = clamp8(((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)
                    val v = clamp8(((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)
                    yuv[uvIdx++] = u.toByte()
                    yuv[uvIdx++] = v.toByte()
                }
            }
        }
        return yuv
    }

    /** 0~255 截断。 */
    private fun clamp8(v: Int): Int = when { v < 0 -> 0; v > 255 -> 255; else -> v }

    /**
     * 读取系统属性 algorithm_face_dump_enable 的原始值（线程安全）。
     */
    private fun readDumpProp(): String? {
        return try {
            mDumpPropGetter.invoke(null, PROP_DUMP_ENABLE, "disable") as String
        } catch (_: Exception) {
            null
        }
    }

    /** SystemProperties.get(String, String) 的反射句柄（只解析一次，避免每帧 Class.forName + getMethod）。 */
    private val mDumpPropGetter: java.lang.reflect.Method by lazy {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java, String::class.java)
    }

    /**
     * 属性值是否为 enable（"1" 或 "true"，忽略大小写）。
     */
    private fun isDumpPropEnabled(value: String?): Boolean {
        return value.equals("1", ignoreCase = true) ||
            value.equals("true", ignoreCase = true)
    }

    /**
     * 切换眼睛/嘴巴判定来源（供 UI Switch 调用）。
     *
     * 写入系统属性 [PROP_EYE_MOUTH_SOURCE]（`local` / `sdk`），由 [useLocalEyeMouth] 每帧读取生效。
     * 也支持外部用 `adb shell setprop` 直接改，两条路径等价。
     */
    override fun setLocalEyeMouthEnabled(useLocal: Boolean) {
        val value = if (useLocal) "local" else "sdk"
        try {
            val clazz = Class.forName("android.os.SystemProperties")
            val set = clazz.getMethod("set", String::class.java, String::class.java)
            set.invoke(null, PROP_EYE_MOUTH_SOURCE, value)
            Log.i(TAG, "setLocalEyeMouthEnabled: $PROP_EYE_MOUTH_SOURCE=$value")
        } catch (e: Exception) {
            // 无写属性权限时，退化为仅本进程生效（直接改内存标志）
            mForceLocalEyeMouth = useLocal
            Log.w(TAG, "setLocalEyeMouthEnabled: SystemProperties.set failed, " +
                    "fallback to in-process flag ($useLocal)", e)
        }
    }

    /**
     * 读取眼睛/嘴巴判定来源：[PROP_EYE_MOUTH_SOURCE]。
     *
     * 返回 `true` 表示用**本地方案**（68 点 EAR/MAR），`false` 表示用**算法方案**（SDK 输出）。
     * 属性缺失/读取失败/取值无法识别时返回 `EYE_MOUTH_SOURCE_DEFAULT` 对应的结果（算法方案）。
     *
     * 每帧调用一次，只做一次轻量属性读（与 dump 属性同款，开销可忽略）；
     * 因此 `adb shell setprop` 后**下一帧即生效**，无需重启应用。
     */
    private fun useLocalEyeMouth(): Boolean {
        // 写属性失败时的进程内兜底优先
        mForceLocalEyeMouth?.let { return it }
        val raw = try {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java, String::class.java)
            (method.invoke(null, PROP_EYE_MOUTH_SOURCE, EYE_MOUTH_SOURCE_DEFAULT) as? String)
                ?.trim()?.lowercase()
        } catch (_: Exception) {
            null
        }
        val source = raw?.takeIf { it.isNotEmpty() } ?: EYE_MOUTH_SOURCE_DEFAULT
        // 启动后首次读到变化时打一条日志，便于确认切换已生效
        if (source != mLastEyeMouthSource) {
            mLastEyeMouthSource = source
            Log.i(TAG, "eye/mouth source changed -> '$source' " +
                    "(${if (source == "local") "本地方案 EAR/MAR" else "算法方案 SDK"})")
        }
        return source == "local"
    }


    /**
     * 根据当前系统属性应用 dump 状态：
     * - enable：创建 dump 目录，设置 mDumpDir 并传给 FaceSDK
     * - disable：清空 mDumpDir，并置空 FaceSDK dump 路径
     */
    private fun applyDumpState(context: Context?) {
        val value = readDumpProp()
        mLastDumpPropValue = value
        if (isDumpPropEnabled(value)) {
            val dumpDir = File(context?.filesDir, "debugDump").apply { mkdirs() }
            mDumpDir = dumpDir.absolutePath
            // SDK 2.x 移除了 setDebugDumpPath（debug 信息改由 output tier 输出），
            // 这里只维护 App 侧 dump 目录。
            Log.i(TAG, "applyDumpState: enabled, dumpDir=$mDumpDir")
        } else {
            mDumpDir = null
            // 关闭 dump 后不再需要缓存帧（缓冲由帧池复用，避免残留 6MB）
            synchronized(this) {
                mLatestFrame = null
                mLatestW = 0
                mLatestH = 0
            }
            Log.i(TAG, "applyDumpState: disabled")
        }
    }

    /**
     * 帧驱动检测系统属性变化：由 [dumpOriginalFrame] 在收到每帧时调用。
     * 对比最近值，若 algorithm_face_dump_enable 变化则重新应用 dump 状态
     * （在 GL/帧线程执行，属性读取开销极小，可忽略）。
     */
    private fun checkDumpPropChange() {
        // 每帧读取 system property 会带来反射 + getenv 开销，这里按 1s 节流即可
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - mLastDumpPropCheckMs < DUMP_PROP_CHECK_INTERVAL_MS) return
        mLastDumpPropCheckMs = now
        val current = readDumpProp()
        val last = mLastDumpPropValue
        if (current != last) {
            Log.i(TAG, "prop change detected: '$last' -> '$current'")
            applyDumpState(mAppContext)
        }
    }
}
