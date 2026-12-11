package com.skyworth.faceid.ui

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.skyworth.faceid.R
import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import com.skyworth.faceid.behavior.BehaviorStateMachine
import com.skyworth.faceid.core.AlgoSession
import com.skyworth.faceid.fatigue.FatigueRule
import com.skyworth.faceid.fatigue.FatigueStateMachine
import com.skyworth.faceid.signal.SignalDispatcher

/**
 * 融合算法结果面板（共享渲染层）。
 *
 * 融合监测页（FACEP-018）与回放页录制模式共用同一份条目布局
 * [R.layout.view_fusion_result_panel] 与同一套渲染口径，避免两处展示漂移。
 *
 * 覆盖条目：人脸识别 / 疲劳检测 / 眼嘴双方案详细状态 / 分心监测 /
 * 眼动融合视线（含眼基准）/ 行为监测。
 *
 * 数据来源全部为共享层，保证与融合监测页同源：
 * - 识别、眼嘴开合、视线：本帧 [IFaceIDAlgorithm.FaceIDResult]；
 * - 疲劳等级：[AlgoSession.lastFatigueOutput]（共享疲劳状态机输出）；
 * - 行为类别：[AlgoSession.lastBehaviorClass]（共享行为状态机输出）；
 * - 分心：[SignalDispatcher] 头姿射线判定结果。
 *
 * 线程约束：所有方法须在 UI 线程调用。
 */
class FusionResultPanel(context: Context, root: View) {

    private val ctx: Context = context

    private val mRecResult: TextView = root.findViewById(R.id.tv_rec_result)
    private val mRecConfidence: TextView = root.findViewById(R.id.tv_rec_confidence)
    private val mRecEnrolled: TextView = root.findViewById(R.id.tv_rec_enrolled)
    private val mFatigueLevel: TextView = root.findViewById(R.id.tv_fatigue_level)
    private val mFatigueEye: TextView = root.findViewById(R.id.tv_fatigue_eye)
    private val mFatigueMouth: TextView = root.findViewById(R.id.tv_fatigue_mouth)
    private val mDistractionZone: TextView = root.findViewById(R.id.tv_distraction_zone)
    private val mBehaviorResult: TextView = root.findViewById(R.id.tv_behavior_result)
    private val mEyeGazeText: TextView = root.findViewById(R.id.tv_gaze_eye)
    private val mEyeBaseStateText: TextView = root.findViewById(R.id.tv_eye_base_state)

    private val mSourceHint: TextView = root.findViewById(R.id.tv_source_hint)
    private val mSdkEye: TextView = root.findViewById(R.id.tv_sdk_eye)
    private val mSdkMouth: TextView = root.findViewById(R.id.tv_sdk_mouth)
    private val mSdkDet: TextView = root.findViewById(R.id.tv_sdk_det)
    private val mLocalEye: TextView = root.findViewById(R.id.tv_local_eye)
    private val mLocalMouth: TextView = root.findViewById(R.id.tv_local_mouth)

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

    init {
        // 眼嘴判定来源切换（与疲劳检测页共享 AlgoSession 状态，各页互相同步）
        val sw = root.findViewById<SwitchCompat>(R.id.sw_local_eye_mouth)
        sw.isChecked = AlgoSession.get().useLocalEyeMouth
        sw.setOnCheckedChangeListener { _, isChecked ->
            AlgoSession.get().useLocalEyeMouth = isChecked
        }
    }

    /**
     * 渲染一帧算法结果。
     *
     * @param result     本帧算法结果
     * @param session    共享算法会话（读取疲劳/行为时序判定与已录入数）
     * @param dispatcher 分心信号分发器（头姿射线判定）；null 时保留上一帧分心展示
     */
    fun render(
        result: IFaceIDAlgorithm.FaceIDResult,
        session: AlgoSession?,
        dispatcher: SignalDispatcher?
    ) {
        // 疲劳判定：由共享层 AlgoSession 在算法结果入口统一喂入（FACEP-019），
        // 面板只读取输出，不再自己 update；hasFace 用于面板展示与无人脸防抖。
        val hasFace = result.faceRect != null
        val fatigueOut = session?.lastFatigueOutput

        if (!hasFace) {
            // 无人脸：各面板防抖置为"未检测到"
            mNoFaceCount++
            if (mNoFaceCount >= NO_FACE_THRESHOLD) {
                mRecResult.text = ctx.getString(R.string.fusion_no_face)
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

        updateRecognitionPanel(result, session)
        updateFatiguePanel(result, session, fatigueOut)
        updateDistractionPanel(dispatcher)
        updateEyeGazePanel(result, session)
        updateBehaviorPanel(result, session)
    }

    /** 清空所有结果条目（页面停止预览时调用）。 */
    fun reset() {
        mNoFaceCount = 0
        mLastBehaviorClass = -1
        mLastZone = -1
        mLastDistracted = false
        mLastEnrolledCount = -1
        mRecResult.text = ctx.getString(R.string.fusion_no_face)
        mRecConfidence.text = ""
        mRecEnrolled.text = ""
        mFatigueLevel.text = ""
        mFatigueEye.text = ""
        mFatigueMouth.text = ""
        mDistractionZone.text = ""
        mBehaviorResult.text = ""
        mEyeGazeText.text = ""
        mEyeBaseStateText.text = ctx.getString(R.string.fusion_eye_base_none)
        mSourceHint.text = ""
        mSdkEye.text = ""
        mSdkMouth.text = ""
        mSdkDet.text = ""
        mLocalEye.text = ""
        mLocalMouth.text = ""
    }

    /**
     * 眼动融合视线面板。
     *
     * `gazeYaw/gazePitch` 是 SDK 内「eye.dlc 17 点眼部 + 头姿」融合后的**相机系**
     * 绝对视线角（pitch 正 = 低头）；标定眼球转动中心后为几何模型
     * `normalize(虹膜中心 − 转动中心)` 的输出，`gazeFallback` 表示该帧眼部数据
     * 不足、已退化为纯头姿。中性基准只在分心监测页拍摄一次，这里读共享实例。
     */
    private fun updateEyeGazePanel(result: IFaceIDAlgorithm.FaceIDResult, session: AlgoSession?) {
        val channelText = if (result.gazeFallback) {
            ctx.getString(R.string.fusion_gaze_fallback)
        } else {
            ctx.getString(R.string.fusion_gaze_eye_only)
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
        val gazeText = ctx.getString(
            R.string.fusion_gaze_eye,
            gazeYaw,
            gazePitch,
            channelText
        )
        if (mEyeGazeText.text?.toString() != gazeText) {
            mEyeGazeText.text = gazeText
        }

        val base = session?.algorithm()?.currentGazeBase()
        val scope = if (base?.eyeScope == "单眼") {
            ctx.getString(R.string.fusion_eye_scope_single)
        } else {
            ctx.getString(R.string.fusion_eye_scope_dual)
        }
        val baseText = when {
            base == null -> ctx.getString(R.string.fusion_eye_base_none)
            base.isDefault -> ctx.getString(R.string.fusion_eye_base_default)
            else -> ctx.getString(R.string.fusion_eye_base_ready, scope, base.frames)
        }
        if (mEyeBaseStateText.text?.toString() != baseText) {
            mEyeBaseStateText.text = baseText
        }
    }

    /** 人脸识别面板。 */
    private fun updateRecognitionPanel(result: IFaceIDAlgorithm.FaceIDResult, session: AlgoSession?) {
        val faceId = result.faceId

        // 已录入数：仅在数量变化时刷新（getCount 内存计数，但避免每帧 setText）
        val enrolledTotal = session?.algorithm()?.getEnrolledCount() ?: 0
        if (enrolledTotal != mLastEnrolledCount) {
            mLastEnrolledCount = enrolledTotal
            mRecEnrolled.text = ctx.getString(R.string.fusion_rec_enrolled, enrolledTotal)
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
        mRecResult.text = ctx.getString(R.string.fusion_rec_face, displayName)
        // 置信度（检测）与相似度（比对）同时展示；未匹配时相似度显示 --
        val simText = if (result.matchSimilarity >= 0f) {
            String.format("%.1f%%", result.matchSimilarity * 100f)
        } else {
            "--"
        }
        mRecConfidence.text = ctx.getString(
            R.string.fusion_rec_conf_sim,
            String.format("%.1f%%", result.confidence * 100f),
            simText
        )
    }

    /** 疲劳面板（外部状态机判定的多级等级 + 实时开合度/眼嘴状态 + 双方案诊断）。 */
    private fun updateFatiguePanel(
        result: IFaceIDAlgorithm.FaceIDResult,
        session: AlgoSession?,
        fatigueOut: FatigueStateMachine.FatigueOutput?
    ) {
        val eyeText = if (result.eyeOpen) ctx.getString(R.string.fusion_eye_open)
        else ctx.getString(R.string.fusion_eye_closed)
        val mouthText = if (result.mouthOpen) ctx.getString(R.string.fusion_mouth_open)
        else ctx.getString(R.string.fusion_mouth_closed)

        mFatigueEye.text = ctx.getString(R.string.fusion_fatigue_eye, eyeText)
        mFatigueMouth.text = ctx.getString(R.string.fusion_fatigue_mouth, mouthText, result.mouthOpenRatio)

        // 疲劳等级：复用外部引擎(轻度/中度/重度/正常)的判定结果。
        val levelName = fatigueOut?.let { levelText(it.level) } ?: "正常"
        mFatigueLevel.text = ctx.getString(R.string.fusion_fatigue_level, levelName)

        renderEyeMouthDetail(result, session, fatigueOut)
    }

    /**
     * 渲染"眼嘴双方案详细状态"（与疲劳检测页口径一致）。
     *
     * 算法方案取 face-sdk 1.0.6 透传字段（睁/闭眼置信度、mouthOpenRatio、检测计数），
     * 本地方案取 68 点 EAR/MAR 归一化开合度。
     */
    private fun renderEyeMouthDetail(
        result: IFaceIDAlgorithm.FaceIDResult,
        session: AlgoSession?,
        fatigueOut: FatigueStateMachine.FatigueOutput?
    ) {
        val useLocal = session?.useLocalEyeMouth ?: false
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
        }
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
    private fun updateDistractionPanel(dispatcher: SignalDispatcher?) {
        val dispatch = dispatcher ?: return
        val distracted = dispatch.lastDistraction?.distracted ?: false
        val pointId = dispatch.lastPointId
        val zHeight = dispatch.lastGazeZHeight

        if (distracted == mLastDistracted && pointId == mLastZone) return
        mLastDistracted = distracted
        mLastZone = pointId

        val distText = if (distracted) "⚠ 分心" else "专注"
        val pointText = if (pointId > 0) "点$pointId" else "-"
        val zText = if (zHeight.isNaN()) "--" else "%.0fmm".format(zHeight)
        mDistractionZone.text = ctx.getString(
            R.string.fusion_zone_hint,
            "$distText | 点位:$pointText | gazeZ:$zText"
        )
    }

    /**
     * 行为结果面板（仅确认类别变化时刷新）。
     *
     * **时序判定与行为监测页同源**（FACEP-019）：状态机在共享层 [AlgoSession] 的算法
     * 结果入口统一喂入，面板只读取 [AlgoSession.lastBehaviorClass]，**逻辑天然一致**。
     */
    private fun updateBehaviorPanel(result: IFaceIDAlgorithm.FaceIDResult, session: AlgoSession?) {
        // 无人脸：以人脸框为准（behaviorClass 在 YOLO11 检测模式下恒为 0，不能用于判断有效性）
        if (result.faceRect == null) {
            if (mLastBehaviorClass != -1) {
                mLastBehaviorClass = -1
                mBehaviorResult.text = ctx.getString(
                    R.string.fusion_behavior_class,
                    ctx.getString(R.string.behavior_normal)
                )
            }
            return
        }

        // 读取共享层时序确认结果（与行为监测页同源）
        val confirmed = session?.lastBehaviorClass ?: BehaviorStateMachine.CLASS_NORMAL
        if (confirmed == mLastBehaviorClass) return
        mLastBehaviorClass = confirmed

        val text = when (confirmed) {
            BehaviorStateMachine.CLASS_SMOKING -> ctx.getString(R.string.behavior_smoking)
            BehaviorStateMachine.CLASS_PHONE -> ctx.getString(R.string.behavior_calling)
            BehaviorStateMachine.CLASS_NORMAL -> ctx.getString(R.string.behavior_normal)
            else -> ctx.getString(R.string.behavior_unknown)
        }
        mBehaviorResult.text = ctx.getString(R.string.fusion_behavior_class, text)
    }

    companion object {
        /** 无人脸防抖帧数：连续 N 帧无人脸才回落"未检测到"。 */
        private const val NO_FACE_THRESHOLD = 5
    }
}
