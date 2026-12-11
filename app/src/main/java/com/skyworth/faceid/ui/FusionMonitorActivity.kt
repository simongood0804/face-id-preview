package com.skyworth.faceid.ui

import android.hardware.HardwareBuffer
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import com.skyworth.faceid.core.AlgoSession
import com.skyworth.faceid.core.FaceOverlayBridge
import com.skyworth.faceid.core.FrameSession
import com.skyworth.faceid.core.NativeFrameReader
import com.skyworth.faceid.fatigue.FatigueRuleLoader
import com.skyworth.faceid.bus.BusHub
import com.skyworth.faceid.bus.BusPublisher
import com.skyworth.faceid.signal.DistractionSourceStore
import com.skyworth.faceid.signal.SignalDispatcher
import com.skyworth.faceid.telemetry.LanTelemetryUi
import com.skyworth.faceid.zone.HeadRayZoneDetector
import com.skyworth.faceid.R

/**
 * 融合监测页（FACEP-018）。
 *
 * 聚合展示算法完整功能：人脸识别 / 疲劳检测 / 分心监测 / 行为监测。
 * - 使用**融合 flag** 一次推理同时获得全部能力；
 * - 右侧预览只绘制 **Y/P 两个头朝向罗盘**；
 * - 左侧面板分别展示识别 / 疲劳 / 行为 / 分心结果；
 * - **分心判定与分心监测页保持一致**：统一走 [SignalDispatcher] 的头姿射线
 *   （`HeadRayZoneDetector`：Y=680 平面判分心 + Z=750 平面取注意点位）。
 */
class FusionMonitorActivity : AppCompatActivity() {

    private val TAG = "FusionMonitorActivity"

    private lateinit var mSurface: GLSurfaceView

    /** 结果条目面板（与回放页录制模式共用同一布局与渲染口径）。 */
    private lateinit var mPanel: FusionResultPanel

    private var mAlgoSession: AlgoSession? = null
    private var mFrameSession: FrameSession? = null
    private var mBridge: FaceOverlayBridge? = null

    /**
     * 分心信号链路（与分心监测页一致）：头姿射线判定，非 SDK 的 `gazeDistracted`。
     */
    private var mDispatcher: SignalDispatcher? = null

    /** 头姿/视线局域网传输（UDP → PC Rerun 虚拟座舱）。 */
    private var mTelemetry: LanTelemetryUi? = null

    private var mAlgorithmEnabled = true
    private var mRendererSet = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_fusion_monitor)

        mSurface = findViewById(R.id.preview_surface)

        // 结果条目：共享布局 + 共享渲染（与回放页录制模式完全一致）
        mPanel = FusionResultPanel(this, findViewById(R.id.fusion_result_panel))

        findViewById<Button>(R.id.btn_back_home).setOnClickListener {
            finish()
        }

        // FACEP-019：疲劳/行为时序引擎统一挂在共享层 AlgoSession（不再本页自持实例）。
        // 本页只提供规则来源（assets/fatigue_rules.json），首次 acquire 时由共享层拉取，
        // 与独立疲劳/行为模块判定口径一致。
        val rule = FatigueRuleLoader.loadFromAssets(this)
        AlgoSession.get().fatigueRuleProvider = { rule }
        Log.i(TAG, "onCreate: fatigue rule provider set (levels=${rule.levels.size})")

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
        // 暂停 GLSurfaceView，停止 GLThread（避免渲染已释放的相机/算法资源导致 SIGSEGV）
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

    /** 装配并启动融合预览。 */
    private fun startPreview() {
        try {
            // 1. 算法会话：融合 flag（一次推理获得识别/疲劳/分心/行为全部能力）
            val algo = AlgoSession.get().acquire(applicationContext, FUSION_FLAG)
            mAlgoSession = algo

            // 2. 相机帧会话
            val frame = FrameSession.get(::readFrame)

            // 3. GL 渲染预览（须传 face_overlay，使 overlay 随 surface 等比缩放，否则画框错位）
            if (!mRendererSet) {
                frame.configureSurface(mSurface, findViewById(R.id.face_overlay))
                mRendererSet = true
            }

            // 4. acquire：引用计数 +1（attach FrameDistributor 驱动取流）
            frame.acquire(algo.frameProcessor()) { mAlgorithmEnabled }
            mFrameSession = frame

            // 渲染桥接（融合：仅 Y/P 两个头朝向罗盘 + 单眼几何视线箭头）
            mBridge = FaceOverlayBridge(findViewById(R.id.face_overlay))

            // 3D→2D 投影参数（绘制「转动中心 → 虹膜 → 视线箭头」）
            val overlayView = findViewById<com.skyworth.faceid.render.FaceOverlayView>(R.id.face_overlay)
            overlayView.setProjection(
                algo.algorithm().cameraIntrinsic(),
                algo.algorithm().cameraDistortion()
            )

            // 分心信号链路：与分心监测页保持完全一致（头姿射线判定，不用 SDK gazeDistracted）
            val hub = BusHub()
            val publisher = BusPublisher(hub)
            mDispatcher = SignalDispatcher(
                hub = hub,
                publisher = publisher,
                headRayDetector = HeadRayZoneDetector(),
                initialSource = DistractionSourceStore.load(this)
            )

            // 5. 算法结果回调 → 聚合展示识别/疲劳/分心/行为
            algo.setResultCallback { result ->
                mDispatcher?.processAlgorithmResult(result)
                mTelemetry?.offer(result)
                runOnUiThread { onAlgorithmResult(result) }
            }

            // 6. 打开相机
            if (!frame.open()) {
                Log.e(TAG, "startPreview: open camera failed")
            }
        } catch (e: Exception) {
            Log.e(TAG, "startPreview: failed", e)
        }
    }

    /** 解析一帧融合结果，聚合更新各面板 + 预览 overlay。 */
    private fun onAlgorithmResult(result: IFaceIDAlgorithm.FaceIDResult) {
        val frameW = mFrameSession?.frameDistributor()?.frameWidth ?: 1600
        val frameH = mFrameSession?.frameDistributor()?.frameHeight ?: 1300

        // 分心判定与分心监测页一致：取 SignalDispatcher（头姿射线）的结果，
        // 而非算法返回的 gazeDistracted。
        val dispatch = mDispatcher
        val distractActive = dispatch?.lastDistraction?.distracted ?: false

        // 1. 预览 overlay（融合：仅 Y/P 头朝向罗盘）
        mBridge?.setFaces(result, distractActive, FaceOverlayBridge.Module.FUSION, frameW, frameH)

        // 2. 结果条目：统一由共享面板渲染（与回放页录制模式同一套口径）
        mPanel.render(result, mAlgoSession, dispatch)
    }

    /** 停止预览并释放引用计数。 */
    private fun stopPreview() {
        try {
            mBridge?.clearFaces()
            mBridge = null
            mDispatcher?.close()
            mTelemetry?.stop()
            mFrameSession?.release()
            mAlgoSession?.setResultCallback(null)
            mAlgoSession?.release()
            mPanel.reset()
        } catch (e: Exception) {
            Log.e(TAG, "stopPreview: error", e)
        } finally {
            mDispatcher = null
            mFrameSession = null
            mAlgoSession = null
        }
    }

    /** JNI 帧读取（复用 NativeFrameReader 公共能力）。 */
    private fun readFrame(hwBuffer: HardwareBuffer, width: Int, height: Int, out: ByteArray): Boolean {
        return NativeFrameReader.readHardwareBufferRgb(hwBuffer, width, height, out)
    }

    companion object {
        /** 融合监测 flag：一次推理获得识别/疲劳/分心/行为/眼动融合全部能力。 */
        private val FUSION_FLAG =
            atlas.face.sdk.FaceFlag.DETECTION or
            atlas.face.sdk.FaceFlag.RECOGNITION or
            atlas.face.sdk.FaceFlag.LIVENESS or
            atlas.face.sdk.FaceFlag.HEADPOSE or
            atlas.face.sdk.FaceFlag.GAZE or
            atlas.face.sdk.FaceFlag.LANDMARK or
            atlas.face.sdk.FaceFlag.BEHAVIOR or
            atlas.face.sdk.FaceFlag.EYE_LANDMARK

        /** DMS zone 英文名（与 FaceOverlayView 对齐）。 */
        private val ZONE_NAMES = arrayOf(
            "FORWARD", "DRV_LEFT_KNEE", "DRV_RIGHT_KNEE", "DRV_BELT", "PASS_FOOTWELL",
            "PASS_SEAT", "GLOVEBOX", "DRV_LEFT_VENT", "DRV_RIGHT_VENT", "DASHBOARD",
            "STEERING_WHEEL", "GEAR_SELECTOR", "HVAC", "INFOTAINMENT", "CENTER_CONSOLE"
        )

        /** DMS zone 中文名。 */
        private val ZONE_NAMES_CN = arrayOf(
            "正视前方", "驾驶左膝", "驾驶右膝", "安全带", "副驾脚部",
            "副驾驶座", "手套箱", "驾驶左出风口", "驾驶右出风口", "仪表台",
            "方向盘", "挡位选择器", "空调面板", "信息娱乐屏", "中央扶手箱"
        )
    }
}
