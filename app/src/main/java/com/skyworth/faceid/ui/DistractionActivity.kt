package com.skyworth.faceid.ui

import android.hardware.HardwareBuffer
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.skyworth.faceid.render.FaceOverlayView
import com.skyworth.faceid.R
import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import com.skyworth.faceid.bus.BusHub
import com.skyworth.faceid.bus.BusPublisher
import com.skyworth.faceid.core.AlgoSession
import com.skyworth.faceid.core.FaceOverlayBridge
import com.skyworth.faceid.core.FrameSession
import com.skyworth.faceid.core.NativeFrameReader
import com.skyworth.faceid.signal.DistractionSource
import com.skyworth.faceid.signal.DistractionSourceStore
import com.skyworth.faceid.signal.SignalDispatcher
import com.skyworth.faceid.signal.VehicleSignalSource
import com.skyworth.faceid.telemetry.LanTelemetryUi
import com.skyworth.faceid.zone.HeadRayZoneDetector
import com.skyworth.faceid.zone.RegionConfigLoader

/**
 * 分心监测模块（FACEP-011 阶段四）。
 *
 * 复用公共基础设施：`AlgoSession`、`FrameSession`、`FaceOverlayBridge`（分心区）、
 * `SignalDispatcher`（车速分档 + 防抖）+ `VehicleSignalSource`（车速）。
 *
 * - 分心判定：算法结果经 `SignalDispatcher.processAlgorithmResult`（防抖 + 车速分档）；
 * - 车速显示：`VehicleSignalSource` 订阅车速，展示当前档位；
 * - 渲染只消费分心区字段（gazeDistracted/zoneId/头姿/视线，数据隔离 §4.6-B）。
 *
 * 生命周期：onStart 装配并 acquire，onStop release。
 */
class DistractionActivity : AppCompatActivity() {

    private val TAG = "DistractionActivity"

    private lateinit var mSurface: GLSurfaceView
    private lateinit var mDistractionText: TextView
    private lateinit var mSpeedText: TextView
    private lateinit var mSourceText: TextView

    /** 视线基准（base）状态文本。 */
    private lateinit var mGazeBaseText: TextView

    /** 「拍摄基准」按钮（采集期间置灰，防重复触发）。 */
    private lateinit var mCaptureBaseButton: Button

    /** 上一次刷新到 UI 的采集进度百分比（-1 = 未在采集，避免每帧 setText）。 */
    private var mLastGazeBasePercent = -1

    /** 左侧姿态明细（头姿 / 左右眼 / 融合 的 Y-P 角）。 */
    private lateinit var mPoseDetailText: TextView

    /** 上一次姿态明细文本（内容未变不刷 UI）。 */
    private var mLastPoseDetail: String? = null

    private var mAlgoSession: AlgoSession? = null
    private var mFrameSession: FrameSession? = null
    private var mBridge: FaceOverlayBridge? = null
    private var mDispatcher: SignalDispatcher? = null
    private var mVehicleSource: VehicleSignalSource? = null

    /** 头姿/视线局域网传输（UDP → PC Rerun 虚拟座舱）。 */
    private var mTelemetry: LanTelemetryUi? = null

    private var mAlgorithmEnabled = true

    /** 渲染器是否已设置（GLSurfaceView.setRenderer 仅能调用一次）。 */
    private var mRendererSet = false

    /** 连续无人脸帧计数（文本防抖，与画框防抖同口径）。 */
    private var mNoFaceCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_distraction)

        mSurface = findViewById(R.id.preview_surface)
        mDistractionText = findViewById(R.id.tv_distraction)
        mSpeedText = findViewById(R.id.tv_speed)
        mSourceText = findViewById(R.id.tv_distraction_source)
        mGazeBaseText = findViewById(R.id.tv_gaze_base)
        mCaptureBaseButton = findViewById(R.id.btn_capture_gaze_base)
        mPoseDetailText = findViewById(R.id.tv_pose_detail)
        findViewById<Button>(R.id.btn_back_home).setOnClickListener { finish() }
        // FACEP-016：点击切换分心数据源（SDK/SELF），即时生效 + 持久化
        mSourceText.setOnClickListener { toggleDistractionSource() }
        // face-sdk 1.0.7：拍摄基准——标定眼球转动中心（几何视线），
        // 结果进程内共享，融合监测页直接复用，无需重复标定
        mCaptureBaseButton.setOnClickListener { startGazeBaseCapture() }

        // 局域网传输：开始/停止 + 目标地址（PC 上的 Rerun 虚拟座舱）
        mTelemetry = LanTelemetryUi(
            this,
            findViewById(R.id.btn_lan_telemetry),
            findViewById(R.id.btn_lan_target),
            findViewById(R.id.tv_lan_status)
        )

        Log.i(TAG, "onCreate: done")
    }

    override fun onStart() {
        super.onStart()
        startPreview()
    }

    override fun onStop() {
        stopPreview()
        super.onStop()
    }

    override fun onPause() {
        // 暂停 GLSurfaceView，停止 GLThread（避免渲染已释放资源 SIGSEGV）
        mSurface.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        mSurface.onResume()
    }

    override fun onDestroy() {
        stopPreview()
        mTelemetry?.dispose()
        mTelemetry = null
        super.onDestroy()
    }

    /** 装配并启动预览 + 分心判定（FACEP-011 §4.6-A 单例+引用计数）。 */
    private fun startPreview() {
        try {
            val algo = AlgoSession.get().acquire(applicationContext, DISTRACTION_FLAG)
            mAlgoSession = algo

            val frame = FrameSession.get(::readFrame)

            // 顺序要求：configureSurface 须在 acquire（attach FrameDistributor）之前，
            // 以便 attach 链式保留 onFrameSizeChanged（更新 frameWidth + 触发按实际帧尺寸适配）。
            if (!mRendererSet) {
                frame.configureSurface(mSurface, findViewById(R.id.face_overlay))
                mRendererSet = true
            }

            frame.acquire(algo.frameProcessor()) { mAlgorithmEnabled }
            mFrameSession = frame
            mBridge = FaceOverlayBridge(findViewById(R.id.face_overlay))

            // 分心信号链路（直接路径：算法结果 → processAlgorithmResult）
            val hub = BusHub()
            val publisher = BusPublisher(hub)
            // FACEP-016：自研视线落点判定器（SELF 源）+ 数据源开关（默认 SDK，持久化读取）
            // 区域配置从 assets 的 zone_regions.json 解析（4 点四边形，后续可改）。
            mDispatcher = SignalDispatcher(
                hub = hub,
                publisher = publisher,
                // 分心判定唯一来源：头姿射线 + Y=680/Z=750 平面 + 最近注意点位
                headRayDetector = HeadRayZoneDetector(),
                initialSource = DistractionSourceStore.load(this)
            )
            updateDistractionSource()   // 初始化显示当前数据源

            // 车速源
            mVehicleSource = VehicleSignalSource(this).also { vs ->
                vs.onSpeedChanged = { speed ->
                    mDispatcher?.processVehicleSpeed(speed)
                    // 转发给算法侧：按车速分档下发法规分心时长阈值给 SDK
                    algo.algorithm().setVehicleSpeed(speed.speedKmh)
                    runOnUiThread { updateSpeedText() }
                }
                vs.connect()
            }

            // 3D→2D 投影参数：绘制「转动中心 → 虹膜 → 视线箭头」用（内参 + 畸变）
            val overlayView = findViewById<FaceOverlayView>(R.id.face_overlay)
            overlayView.setProjection(
                algo.algorithm().cameraIntrinsic(),
                algo.algorithm().cameraDistortion()
            )

            // 基准标定完成回调（算法线程 → 切 UI 线程）
            algo.algorithm().onGazeBaseChanged = { calibration ->
                runOnUiThread {
                    mCaptureBaseButton.isEnabled = true
                    mCaptureBaseButton.setText(R.string.gaze_base_btn_capture)
                    mLastGazeBasePercent = -1
                    updateGazeBaseText(algo)
                    Toast.makeText(
                        this,
                        getString(
                            R.string.gaze_base_saved,
                            calibration.eyeScope,
                            calibration.frames
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            // 进入页面时刷新已恢复的基准状态（进程重启后由算法初始化自动回灌）
            updateGazeBaseText(algo)

            algo.setResultCallback { result ->
                mDispatcher?.processAlgorithmResult(result)
                updateGazeBaseProgress(algo)
                mTelemetry?.offer(result)
                runOnUiThread { onAlgorithmResult(result) }
            }

            if (!frame.open()) {
                Log.e(TAG, "startPreview: open camera failed")
                mDistractionText.text = "相机打开失败"
            }
        } catch (e: Exception) {
            Log.e(TAG, "startPreview: failed", e)
        }
    }

    // ============================================================
    // 视线基准（base）标定
    // ============================================================

    /**
     * 点击「拍摄基准」：开始采集。
     *
     * 算法层会延迟 1s（给驾驶员摆正头部的时间）后在 3s 窗口内挑一帧**两眼虹膜几何
     * 均可信、头姿最正**的帧，调 SDK 标定眼球转动中心；成功后把该帧原始像素落盘，
     * 进程重启时自动回灌重新标定。标定结果进程内共享，融合监测页无需重复拍摄。
     */
    private fun startGazeBaseCapture() {
        val session = mAlgoSession ?: run {
            Log.w(TAG, "startGazeBaseCapture: algo session not ready")
            return
        }
        session.algorithm().beginGazeBaseCapture()
        mLastGazeBasePercent = 0
        mCaptureBaseButton.isEnabled = false
        mCaptureBaseButton.setText(R.string.gaze_base_btn_capturing)
        mGazeBaseText.setText(getString(R.string.gaze_base_capturing, 0))
        Log.i(TAG, "startGazeBaseCapture: started")
    }

    /**
     * 采集进度刷新（**算法线程**调用，仅百分比变化时切 UI 线程）。
     */
    private fun updateGazeBaseProgress(session: AlgoSession) {
        val algorithm = session.algorithm()
        if (!algorithm.isGazeBaseCapturing()) {
            // 采集刚结束（成功/失败）：恢复按钮并刷新状态文本
            if (mLastGazeBasePercent != -1) {
                mLastGazeBasePercent = -1
                runOnUiThread {
                    mCaptureBaseButton.isEnabled = true
                    mCaptureBaseButton.setText(R.string.gaze_base_btn_capture)
                    updateGazeBaseText(session)
                }
            }
            return
        }
        val percent = (algorithm.gazeBaseProgress() * 100f).toInt().coerceIn(0, 100)
        if (percent == mLastGazeBasePercent) return
        mLastGazeBasePercent = percent
        runOnUiThread { mGazeBaseText.text = getString(R.string.gaze_base_capturing, percent) }
    }

    /** 刷新基准状态文本（已标定显示采集口径与帧数；未标定/失败给操作提示）。 */
    private fun updateGazeBaseText(session: AlgoSession?) {
        val algorithm = session?.algorithm() ?: return
        val base = algorithm.currentGazeBase()
        mGazeBaseText.text = if (base != null) {
            if (base.isDefault) {
                getString(R.string.gaze_base_default)
            } else {
                getString(R.string.gaze_base_saved, base.eyeScope, base.frames)
            }
        } else {
            val reason = algorithm.gazeBaseRejectReason()
            if (reason != null) {
                getString(R.string.gaze_base_failed, reason)
            } else {
                getString(R.string.gaze_base_none)
            }
        }
    }

    /** 停止预览并释放。 */
    private fun stopPreview() {
        try {
            // 采集未完成就离开页面：取消，避免下次进入残留采集状态
            mAlgoSession?.algorithm()?.cancelGazeBaseCapture()
            mAlgoSession?.algorithm()?.onGazeBaseChanged = null
            mCaptureBaseButton.isEnabled = true
            mCaptureBaseButton.setText(R.string.gaze_base_btn_capture)
            mBridge?.clearFaces()
            mVehicleSource?.disconnect()
            mDispatcher?.close()
            mTelemetry?.stop()
            mFrameSession?.release()
            mAlgoSession?.setResultCallback(null)
            mAlgoSession?.release()
        } catch (e: Exception) {
            Log.e(TAG, "stopPreview: error", e)
        } finally {
            mVehicleSource = null
            mDispatcher = null
            mBridge = null
            mFrameSession = null
            mAlgoSession = null
        }
    }

    /** 算法结果回调：分心区桥接 + 分心状态展示。 */
    private fun onAlgorithmResult(result: IFaceIDAlgorithm.FaceIDResult) {
        val dispatch = mDispatcher
        val distractActive = dispatch?.lastDistraction?.distracted ?: false
        // 同步头姿射线判定输出（视线 Z 轴高度 + 分心点位）供叠加层显示
        mBridge?.let { b ->
            b.gazeZHeight = dispatch?.lastGazeZHeight ?: Float.NaN
            b.pointId = dispatch?.lastPointId ?: -1
        }
        // 算法结果已修正回原图空间（1600×1300），用原图尺寸缩放显示（FACEP-011 裁剪映射）
        val distributor = mFrameSession?.frameDistributor()
        val imgW = distributor?.frameWidth ?: ORIGINAL_WIDTH
        val imgH = distributor?.frameHeight ?: ORIGINAL_HEIGHT
        mBridge?.setFaces(result, distractActive, FaceOverlayBridge.Module.DISTRACTION,
            imgW, imgH)

        if (result.faceRect == null) {
            // 无人脸防抖：连续 N 帧无人脸才回落"专注"，单帧漏检保持上一帧显示
            mNoFaceCount++
            if (mNoFaceCount < FACE_HIDE_THRESHOLD) return
            mDistractionText.setTextColor(0xFF00FF00.toInt())
            mDistractionText.setText(R.string.distraction_status_ok)
            updatePoseDetail(null)
            return
        }
        mNoFaceCount = 0

        // 左侧姿态明细：头姿 / 左右眼视线 / 融合（相机系 Y-P 角）
        updatePoseDetail(result)

        if (distractActive) {
            mDistractionText.setTextColor(0xFFFF0000.toInt())
            mDistractionText.setText(R.string.distraction_status_active)
        } else {
            mDistractionText.setTextColor(0xFF00FF00.toInt())
            mDistractionText.setText(R.string.distraction_status_ok)
        }
    }

    /**
     * 刷新左侧姿态明细（**UI 线程**）。
     *
     * 统一用**车辆系**口径（Y+ 向左、P+ 抬头），与左下角 6 个罗盘一致：
     * - 头姿：`headDirYaw / headDirPitch`（SDK 车辆系头朝向方向角；
     *   外参基线标定后以标定姿态为 0 点，前后移动不再污染显示）
     * - 左右眼：`eyeGazeYaw / eyeGazePitch`（由车辆系 `gazeWorldDir` 换算；
     *   该眼虹膜几何不可信时为 NaN → 显示 `--`）
     * - 视线：`gazeVehicleYaw / gazeVehiclePitch`（两眼车辆系视线平均；
     *   兜底帧标注「兜底」）
     *
     * @param result 本帧结果；null 表示无人脸（全部显示 --）
     */
    private fun updatePoseDetail(result: IFaceIDAlgorithm.FaceIDResult?) {
        val headValid = result != null && result.headDirValid == 1f
        // headDirYaw 右+ → 显示口径左+（取负）；headDirPitch 低头- → 抬头+ 直接用
        val headYaw = if (headValid) result?.headDirYaw?.let { -it } else null
        val headPitch = if (headValid) result?.headDirPitch else null
        val leftYaw = result?.eyeGazeYaw?.getOrNull(0)
        val leftPitch = result?.eyeGazePitch?.getOrNull(0)
        val rightYaw = result?.eyeGazeYaw?.getOrNull(1)
        val rightPitch = result?.eyeGazePitch?.getOrNull(1)
        val fusedYaw = result?.gazeVehicleYaw
        val fusedPitch = result?.gazeVehiclePitch
        val fusedLabel = getString(R.string.pose_detail_fused) +
            if (result?.gazeFallback == true) "(兜底)" else ""

        val text = buildString {
            append(getString(R.string.pose_detail_title)).append('\n')
            append(poseRow(getString(R.string.pose_detail_head), headYaw, headPitch)).append('\n')
            append(poseRow(getString(R.string.pose_detail_left_eye), leftYaw, leftPitch)).append('\n')
            append(poseRow(getString(R.string.pose_detail_right_eye), rightYaw, rightPitch)).append('\n')
            append(poseRow(fusedLabel, fusedYaw, fusedPitch))
        }
        if (text == mLastPoseDetail) return
        mLastPoseDetail = text
        mPoseDetailText.text = text
    }

    /** 单行姿态文本：`标签  Y +12.3  P  -4.5`（无效值显示 --）。 */
    private fun poseRow(label: String, yaw: Float?, pitch: Float?): String =
        getString(R.string.pose_detail_row, label, angleText(yaw), angleText(pitch))

    /** 角度格式化：无效/NaN 显示 `--`，有效显示带符号的 1 位小数。 */
    private fun angleText(value: Float?): String =
        if (value == null || !value.isFinite()) "--" else "%+.1f".format(value)

    /**
     * FACEP-016：点击切换分心数据源（SDK ↔ SELF），即时生效 + 持久化（重启保留）。
     */
    private fun toggleDistractionSource() {
        val dispatcher = mDispatcher ?: return
        val next = if (dispatcher.distractionSource == DistractionSource.SDK) {
            DistractionSource.SELF
        } else {
            DistractionSource.SDK
        }
        dispatcher.setDistractionSource(next)
        DistractionSourceStore.save(this, next)   // 持久化，重启保留
        updateDistractionSource()
        Log.i(TAG, "distraction source -> $next")
    }

    /** 更新数据源显示文本。 */
    private fun updateDistractionSource() {
        val source = mDispatcher?.distractionSource ?: DistractionSource.SDK
        mSourceText.text = if (source == DistractionSource.SDK) {
            "SRC:SDK(算法) 点击切换"
        } else {
            "SRC:SELF(自研) 点击切换"
        }
    }

    /** 更新车速显示。 */
    private fun updateSpeedText() {
        val speed = mDispatcher?.currentSpeedKmh ?: -1f
        mSpeedText.text = if (speed < 0f) {
            getString(R.string.distraction_speed_na)
        } else {
            "车速：%.1f km/h".format(speed)
        }
    }

    /** JNI 帧读取（复用 NativeFrameReader，写入调用方提供的复用缓冲）。 */
    private fun readFrame(hwBuffer: HardwareBuffer, width: Int, height: Int, out: ByteArray): Boolean {
        return NativeFrameReader.readHardwareBufferRgb(hwBuffer, width, height, out)
    }

    companion object {
        /** 原始帧尺寸（DMS 摄像头），算法结果坐标基于此缩放显示。 */
        private const val ORIGINAL_WIDTH = 1600
        private const val ORIGINAL_HEIGHT = 1300

        /** 无人脸防抖：连续无结果帧数达到该值才切换显示（≈5×48ms ≈ 240ms）。 */
        private const val FACE_HIDE_THRESHOLD = 5

        /**
         * 分心监测模块算法流程（检测 + 头姿坐标系 + 视线 + 关键五点）。
         *
         * `EYE_LANDMARK`：eye.dlc 17 点眼部 + 眼球转动中心几何视线，输出
         * `eyeCenterCam` / `eyeIrisXY` / `gazeCamDir`；只有 manifest 提供
         * `eye_landmark` 模型时才会真正启用。
         */
        private val DISTRACTION_FLAG = atlas.face.sdk.FaceFlag.DETECTION or
            atlas.face.sdk.FaceFlag.HEADPOSE or
            atlas.face.sdk.FaceFlag.GAZE or
            atlas.face.sdk.FaceFlag.LANDMARK or
            atlas.face.sdk.FaceFlag.EYE_LANDMARK
    }
}
