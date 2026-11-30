package com.skyworth.faceid.ui

import android.hardware.HardwareBuffer
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import com.skyworth.faceid.behavior.BehaviorStateMachine
import com.skyworth.faceid.core.AlgoSession
import com.skyworth.faceid.core.FaceOverlayBridge
import com.skyworth.faceid.core.FrameSession
import com.skyworth.faceid.core.NativeFrameReader
import com.skyworth.faceid.fatigue.FatigueRule
import com.skyworth.faceid.fatigue.FatigueRuleLoader
import com.skyworth.faceid.fatigue.FatigueStateMachine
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

    // 左侧信息面板
    private lateinit var mRecResult: TextView
    private lateinit var mRecConfidence: TextView
    private lateinit var mRecEnrolled: TextView
    private lateinit var mFatigueLevel: TextView
    private lateinit var mFatigueEye: TextView
    private lateinit var mFatigueMouth: TextView
    private lateinit var mDistractionZone: TextView
    private lateinit var mBehaviorResult: TextView

    /** 眼动融合视线（眼球转动中心几何视线：眼 17 点 + 头姿）。 */
    private lateinit var mEyeGazeText: TextView

    /** 眼基准状态：本页直接复用分心页标定结果，不重复采集。 */
    private lateinit var mEyeBaseStateText: TextView

    // ===== 眼嘴双方案详细状态（与疲劳检测页一致） =====
    private lateinit var mSourceHint: TextView
    private lateinit var mSdkEye: TextView
    private lateinit var mSdkMouth: TextView
    private lateinit var mSdkDet: TextView
    private lateinit var mLocalEye: TextView
    private lateinit var mLocalMouth: TextView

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

    /** 最近一次**确认后**的行为类别（仅变化时刷新 UI；-1=未初始化）。 */
    private var mLastBehaviorClass = -1

    /** 最近一次分心点位编号（仅变化时刷新；-1=未命中）。 */
    private var mLastZone = -1

    /** 最近一次分心标志（仅变化时刷新）。 */
    private var mLastDistracted = false

    /** 最近一次已录入数量（仅数量变化时刷新，避免每帧刷 UI）。 */
    private var mLastEnrolledCount = -1

    /** 无人脸连续计数（用于识别区"未检测到"展示）。 */
    private var mNoFaceCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_fusion_monitor)

        mSurface = findViewById(R.id.preview_surface)

        mRecResult = findViewById(R.id.tv_rec_result)
        mRecConfidence = findViewById(R.id.tv_rec_confidence)
        mRecEnrolled = findViewById(R.id.tv_rec_enrolled)
        mFatigueLevel = findViewById(R.id.tv_fatigue_level)
        mFatigueEye = findViewById(R.id.tv_fatigue_eye)
        mFatigueMouth = findViewById(R.id.tv_fatigue_mouth)
        mDistractionZone = findViewById(R.id.tv_distraction_zone)
        mBehaviorResult = findViewById(R.id.tv_behavior_result)
        mEyeGazeText = findViewById(R.id.tv_gaze_eye)
        mEyeBaseStateText = findViewById(R.id.tv_eye_base_state)

        mSourceHint = findViewById(R.id.tv_source_hint)
        mSdkEye = findViewById(R.id.tv_sdk_eye)
        mSdkMouth = findViewById(R.id.tv_sdk_mouth)
        mSdkDet = findViewById(R.id.tv_sdk_det)
        mLocalEye = findViewById(R.id.tv_local_eye)
        mLocalMouth = findViewById(R.id.tv_local_mouth)

        // 眼嘴判定来源切换（与疲劳检测页共享 AlgoSession 状态，两页互相同步）
        val swLocalEyeMouth = findViewById<SwitchCompat>(R.id.sw_local_eye_mouth)
        swLocalEyeMouth.isChecked = AlgoSession.get().useLocalEyeMouth
        swLocalEyeMouth.setOnCheckedChangeListener { _, isChecked ->
            AlgoSession.get().useLocalEyeMouth = isChecked
            Log.i(TAG, "switch local eye/mouth -> $isChecked")
        }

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

        // 疲劳判定：由共享层 AlgoSession 在算法结果入口统一喂入（FACEP-019），
        // 本页只读取输出，不再自己 update；hasFace 用于面板展示与无人脸防抖。
        val hasFace = result.faceRect != null
        val fatigueOut = mAlgoSession?.lastFatigueOutput

        if (!hasFace) {
            // 无人脸：清空 overlay（setFaces 内部已 clearFaces）；各面板防抖置为"未检测到"
            mNoFaceCount++
            if (mNoFaceCount >= 5) {
                mRecResult.text = getString(R.string.fusion_no_face)
                mRecConfidence.text = ""
                mFatigueLevel.text = ""
                mFatigueEye.text = ""
                mFatigueMouth.text = ""
                mBehaviorResult.text = ""
                mDistractionZone.text = ""
                mEyeGazeText.text = ""
                // 重置"仅变化刷新"的缓存，避免重检测到人脸但值相同时不刷新
                mLastZone = -1
                mLastBehaviorClass = -1
            }
            return
        }
        mNoFaceCount = 0

        // 2. 人脸识别结果
        updateRecognitionPanel(result)

        // 3. 疲劳结果（外部状态机判定的多级疲劳等级 + 实时开合度）
        updateFatiguePanel(result, fatigueOut)

        // 4. 分心面板（与分心监测页同源：头姿射线判定）
        updateDistractionPanel()

        // 5. 眼动融合视线 + 眼基准状态（基准由分心监测页拍摄，本页直接复用）
        updateEyeGazePanel(result)

        // 6. 行为结果（仅变化刷新）
        updateBehaviorPanel(result)
    }

    /**
     * 眼动融合视线面板。
     *
     * `gazeYaw/gazePitch` 是 SDK 内「eye.dlc 17 点眼部 + 头姿」融合后的**相机系**
     * 绝对视线角（pitch 正 = 低头）；标定眼球转动中心后为几何模型
     * `normalize(虹膜中心 − 转动中心)` 的输出，`gazeFallback` 表示该帧眼部数据
     * 不足、已退化为纯头姿。中性基准只在分心监测页拍摄一次，这里读共享实例。
     */
    private fun updateEyeGazePanel(result: IFaceIDAlgorithm.FaceIDResult) {
        val channelText = if (result.gazeFallback) {
            getString(R.string.fusion_gaze_fallback)
        } else {
            getString(R.string.fusion_gaze_eye_only)
        }
        // 车辆系融合视线（外参基线标定后以标定姿态为 0 点；NaN 时回退相机系值）
        val gazeYaw = if (result.gazeVehicleYaw.isFinite()) {
            result.gazeVehicleYaw
        } else {
            result.gazeYaw
        }
        val gazePitch = if (result.gazeVehiclePitch.isFinite()) {
            result.gazeVehiclePitch
        } else {
            result.gazePitch
        }
        val gazeText = getString(
            R.string.fusion_gaze_eye,
            gazeYaw,
            gazePitch,
            channelText
        )
        if (mEyeGazeText.text?.toString() != gazeText) {
            mEyeGazeText.text = gazeText
        }

        val base = mAlgoSession?.algorithm()?.currentGazeBase()
        val scope = if (base?.eyeScope == "单眼") {
            getString(R.string.fusion_eye_scope_single)
        } else {
            getString(R.string.fusion_eye_scope_dual)
        }
        val baseText = when {
            base == null -> getString(R.string.fusion_eye_base_none)
            base.isDefault -> getString(R.string.fusion_eye_base_default)
            else -> getString(R.string.fusion_eye_base_ready, scope, base.frames)
        }
        if (mEyeBaseStateText.text?.toString() != baseText) {
            mEyeBaseStateText.text = baseText
        }
    }

    /** 人脸识别面板。 */
    private fun updateRecognitionPanel(result: IFaceIDAlgorithm.FaceIDResult) {
        val faceId = result.faceId

        // 已录入数：仅在数量变化时刷新（getCount 内存计数，但避免每帧 setText）
        val enrolledTotal = mAlgoSession?.algorithm()?.getEnrolledCount() ?: 0
        if (enrolledTotal != mLastEnrolledCount) {
            mLastEnrolledCount = enrolledTotal
            mRecEnrolled.text = getString(R.string.fusion_rec_enrolled, enrolledTotal)
        }

        // 识别结果：无人脸时防抖置"未检测到"（mRecResult/mRecConfidence 由外层处理）
        if (faceId.isEmpty()) {
            return
        }
        // faceId 语义：detected(未录入)/spoof(疑似假脸)/unregistered(有效未录入)/姓名
        val displayName = when (faceId) {
            "detected" -> "检测到人脸"
            "spoof" -> "疑似假脸"
            "unregistered" -> "未录入"
            else -> faceId
        }
        mRecResult.text = getString(R.string.fusion_rec_face, displayName)
        // 置信度（检测）与相似度（比对）同时展示；未匹配时相似度显示 --
        val simText = if (result.matchSimilarity >= 0f) {
            String.format("%.1f%%", result.matchSimilarity * 100f)
        } else {
            "--"
        }
        mRecConfidence.text = getString(R.string.fusion_rec_conf_sim,
            String.format("%.1f%%", result.confidence * 100f), simText)
    }

    /** 疲劳面板（外部状态机判定的多级等级 + 实时开合度/眼嘴状态 + 双方案诊断）。 */
    private fun updateFatiguePanel(result: IFaceIDAlgorithm.FaceIDResult,
                                   fatigueOut: FatigueStateMachine.FatigueOutput?) {
        val eyeText = if (result.eyeOpen) getString(R.string.fusion_eye_open)
            else getString(R.string.fusion_eye_closed)
        val mouthText = if (result.mouthOpen) getString(R.string.fusion_mouth_open)
            else getString(R.string.fusion_mouth_closed)

        mFatigueEye.text = getString(R.string.fusion_fatigue_eye, eyeText, result.eyeOpenRatio)
        mFatigueMouth.text = getString(R.string.fusion_fatigue_mouth, mouthText, result.mouthOpenRatio)

        // 疲劳等级：复用外部引擎(轻度/中度/重度/正常)的判定结果。
        val levelName = fatigueOut?.let { levelText(it.level) } ?: "正常"
        mFatigueLevel.text = getString(R.string.fusion_fatigue_level, levelName)

        renderEyeMouthDetail(result, fatigueOut)
    }

    /**
     * 渲染"眼嘴双方案详细状态"（与疲劳检测页口径一致）。
     *
     * 算法方案取 face-sdk 1.0.6 透传字段（睁/闭眼置信度、mouthOpenRatio、检测计数），
     * 本地方案取 68 点 EAR/MAR 归一化开合度。
     */
    private fun renderEyeMouthDetail(result: IFaceIDAlgorithm.FaceIDResult,
                                     fatigueOut: FatigueStateMachine.FatigueOutput?) {
        val useLocal = mAlgoSession?.useLocalEyeMouth ?: false
        mSourceHint.text = if (useLocal) "当前生效：本地 68 点（EAR/MAR）"
        else "当前生效：算法输出（SDK YOLO11）"

        // 算法方案（透传字段）
        mSdkEye.text = buildString {
            append("算法 眼睛：").append(if (result.eyeOpen) "睁眼" else "闭眼")
            append("  分[睁=").append(fmtScore(result.eyeOpenScore))
            append(" 闭=").append(fmtScore(result.eyeClosedScore)).append(']')
        }
        mSdkMouth.text = "算法 嘴巴：${if (result.mouthOpen) "张嘴" else "闭嘴"}" +
                "  ratio=${"%.2f".format(result.mouthOpenRatioSdk)}"
        mSdkDet.text = "算法 检测：mode=${result.behaviorMode}" +
                "  detCnt=${result.behaviorDetCount}" +
                (if (result.behaviorDetCount > 0) "" else "（该帧未检出眼部目标）")

        // 本地方案（68 点 EAR/MAR）
        val localValid = result.eyeMouthLocalValid
        mLocalEye.text = "本地 眼睛：" + when {
            !localValid -> "无效"
            result.eyeOpenLocal -> "睁眼"
            else -> "闭眼"
        } + "  开合度=${"%.2f".format(fatigueOut?.eyeOpenRatio ?: result.eyeOpenRatio)}"
        mLocalMouth.text = "本地 嘴巴：" + when {
            !localValid -> "无效"
            result.mouthOpenLocal -> "张嘴"
            else -> "闭嘴"
        } + "  开合度=${"%.2f".format(fatigueOut?.mouthOpenRatio ?: result.mouthOpenRatio)}" +
                if (localValid) "" else "（68 点不全）"
    }

    /** 置信度格式化：<0 表示该类别未检出。 */
    private fun fmtScore(v: Float): String = if (v < 0f) "--" else "%.2f".format(v)

    /** 疲劳等级中文名（与独立疲劳模块 FatigueActivity 一致）。 */
    private fun levelText(level: FatigueRule.Level): String = when (level) {
        FatigueRule.Level.NONE -> "正常"
        FatigueRule.Level.LIGHT -> "轻度疲劳"
        FatigueRule.Level.MODERATE -> "中度疲劳"
        FatigueRule.Level.SEVERE -> "重度疲劳"
    }

    /**
     * 分心面板（仅变化刷新）。
     *
     * 判定与分心监测页保持一致：使用 [SignalDispatcher] 头姿射线的结果
     * （`lastDistraction.distracted` + `lastPointId`），不再使用 SDK 的
     * `gazeDistracted` / `zoneId`。
     */
    private fun updateDistractionPanel() {
        val dispatch = mDispatcher ?: return
        val distracted = dispatch.lastDistraction?.distracted ?: false
        val pointId = dispatch.lastPointId
        val zHeight = dispatch.lastGazeZHeight

        if (distracted == mLastDistracted && pointId == mLastZone) return
        mLastDistracted = distracted
        mLastZone = pointId

        val distText = if (distracted) "⚠ 分心" else "专注"
        val pointText = if (pointId > 0) "点$pointId" else "-"
        val zText = if (zHeight.isNaN()) "--" else "%.0fmm".format(zHeight)
        mDistractionZone.text = getString(R.string.fusion_zone_hint,
            "$distText | 点位:$pointText | gazeZ:$zText")
    }

    /**
     * 行为结果面板（仅确认类别变化时刷新）。
     *
     * **时序判定与行为监测页同源**（FACEP-019）：状态机在共享层 [AlgoSession] 的算法
     * 结果入口统一喂入，本页只读取 [AlgoSession.lastBehaviorClass]，**逻辑天然一致**，
     * 不存在"两处各持实例导致判定漂移"的问题。
     */
    private fun updateBehaviorPanel(result: IFaceIDAlgorithm.FaceIDResult) {
        val rawClass = result.behaviorClass

        // 无人脸：以人脸框为准（behaviorClass 在 YOLO11 检测模式下恒为 0，不能用于判断有效性）
        // 共享状态机内部已复位，这里仅同步 UI 为"正常"
        if (result.faceRect == null) {
            if (mLastBehaviorClass != -1) {
                mLastBehaviorClass = -1
                mBehaviorResult.text = getString(R.string.fusion_behavior_class,
                    getString(R.string.behavior_normal))
            }
            return
        }

        // 读取共享层时序确认结果（与行为监测页同源）
        val confirmed = mAlgoSession?.lastBehaviorClass ?: BehaviorStateMachine.CLASS_NORMAL
        if (confirmed == mLastBehaviorClass) return
        mLastBehaviorClass = confirmed

        val text = when (confirmed) {
            BehaviorStateMachine.CLASS_SMOKING -> getString(R.string.behavior_smoking)
            BehaviorStateMachine.CLASS_PHONE -> getString(R.string.behavior_calling)
            BehaviorStateMachine.CLASS_NORMAL -> getString(R.string.behavior_normal)
            else -> getString(R.string.behavior_unknown)
        }
        mBehaviorResult.text = getString(R.string.fusion_behavior_class, text)
        Log.i(TAG, "behavior: raw=${rawClass.toInt()} confirmed=$confirmed text=$text")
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
