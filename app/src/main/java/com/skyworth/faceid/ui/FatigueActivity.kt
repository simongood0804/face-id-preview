package com.skyworth.faceid.ui

import android.graphics.Color
import android.hardware.HardwareBuffer
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.skyworth.faceid.R
import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import com.skyworth.faceid.core.AlgoSession
import com.skyworth.faceid.core.FaceOverlayBridge
import com.skyworth.faceid.core.FrameSession
import com.skyworth.faceid.core.NativeFrameReader
import com.skyworth.faceid.fatigue.FatigueRule
import com.skyworth.faceid.fatigue.FatigueRuleLoader
import com.skyworth.faceid.fatigue.FatigueStateMachine
import com.skyworth.faceid.signal.DoorSignalSource

/**
 * 疲劳监测模块（FACEP-011 阶段三 / FACEP-015 配置化分级）。
 *
 * 复用公共基础设施：`AlgoSession`（含眼嘴管线 + **共享疲劳状态机**）、`FrameSession`、
 * `FaceOverlayBridge`（疲劳区）。
 *
 * - **疲劳判定下沉 `:algo`**（FACEP-015）：规则从 `assets/fatigue_rules.json` 加载
 *   （[FatigueRuleLoader]），判定由 [FatigueStateMachine] 完成——三级疲劳（轻度/中度/重度）
 *   覆盖升级、逐级退出、窗口统计、无人脸复位；
 * - **FACEP-019 共享化**：状态机**挂在 [AlgoSession]**（算法结果入口统一喂入），本页只提供
 *   规则来源并读取 `lastFatigueOutput` 渲染，不再自持实例，与融合监测页判定口径一致；
 * - **渲染**（FACEP-015 §4.3）：左上角状态指示灯（正常绿/轻度黄/中度橙/重度红）+ 状态文本，
 *   下方闭眼/哈欠描述 + 诊断统计区（当前命中条件与窗口计数，不跳变，便于观察规则影响）；
 * - 门信号（[DoorSignalSource]）：门开触发眼/嘴校准复位 + 时序模块复位（换驾驶员重校）。
 *
 * 生命周期：onStart 装配并 acquire，onStop release。
 */
class FatigueActivity : AppCompatActivity() {

    private val TAG = "FatigueActivity"

    private lateinit var mSurface: GLSurfaceView
    private lateinit var mIndicator: View
    private lateinit var mFatigueText: TextView
    private lateinit var mEyeDesc: TextView
    private lateinit var mMouthDesc: TextView
    private lateinit var mDiagLevel: TextView
    private lateinit var mDiagStats: TextView
    private lateinit var mDiagCont: TextView

    // ===== 眼嘴双方案详细状态（方案对比诊断） =====
    private lateinit var mSourceHint: TextView
    private lateinit var mSdkEye: TextView
    private lateinit var mSdkMouth: TextView
    private lateinit var mSdkDet: TextView
    private lateinit var mLocalEye: TextView
    private lateinit var mLocalMouth: TextView

    private var mAlgoSession: AlgoSession? = null
    private var mFrameSession: FrameSession? = null
    private var mBridge: FaceOverlayBridge? = null
    private var mDoorSource: DoorSignalSource? = null

    private var mAlgorithmEnabled = true

    /** 渲染器是否已设置（GLSurfaceView.setRenderer 仅能调用一次）。 */
    private var mRendererSet = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_fatigue)

        mSurface = findViewById(R.id.preview_surface)
        mIndicator = findViewById(R.id.indicator_light)
        mFatigueText = findViewById(R.id.tv_fatigue)
        mEyeDesc = findViewById(R.id.tv_eye_desc)
        mMouthDesc = findViewById(R.id.tv_mouth_desc)
        mDiagLevel = findViewById(R.id.tv_diag_level)
        mDiagStats = findViewById(R.id.tv_diag_stats)
        mDiagCont = findViewById(R.id.tv_diag_cont)

        mSourceHint = findViewById(R.id.tv_source_hint)
        mSdkEye = findViewById(R.id.tv_sdk_eye)
        mSdkMouth = findViewById(R.id.tv_sdk_mouth)
        mSdkDet = findViewById(R.id.tv_sdk_det)
        mLocalEye = findViewById(R.id.tv_local_eye)
        mLocalMouth = findViewById(R.id.tv_local_mouth)

        // 眼嘴判定来源切换（方案对比）：开=本地 68 点，关=算法输出（默认）
        val swLocalEyeMouth = findViewById<SwitchCompat>(R.id.sw_local_eye_mouth)
        swLocalEyeMouth.isChecked = AlgoSession.get().useLocalEyeMouth
        swLocalEyeMouth.setOnCheckedChangeListener { _, isChecked ->
            AlgoSession.get().useLocalEyeMouth = isChecked
            Log.i(TAG, "switch local eye/mouth -> $isChecked")
        }

        findViewById<Button>(R.id.btn_back_home).setOnClickListener { finish() }

        // FACEP-019：疲劳判定引擎统一挂在共享层 AlgoSession（不再本页自持实例）。
        // 本页只负责**提供规则来源**（assets/fatigue_rules.json；缺失/损坏回退默认），
        // 首次 acquire 时由共享层拉取生效，保证各页疲劳判定口径一致。
        val rule = FatigueRuleLoader.loadFromAssets(this)
        AlgoSession.get().fatigueRuleProvider = { rule }
        Log.i(TAG, "onCreate: fatigue rule provider set (levels=${rule.levels.size})")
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
        super.onDestroy()
    }

    /** 装配并启动预览 + 疲劳判定（FACEP-011 §4.6-A 单例+引用计数）。 */
    private fun startPreview() {
        try {
            val algo = AlgoSession.get().acquire(applicationContext, FATIGUE_FLAG)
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

            // 门信号：门开 → 眼/嘴校准复位 + 时序模块复位（换驾驶员重校，§4.6-B 全局事件；
            // FACEP-015 中危修复：避免换人后沿用上一位驾驶员的疲劳累计）
            mDoorSource = DoorSignalSource(this).also { ds ->
                ds.onDoorChanged = { door ->
                    if (door.isOpen) {
                        Log.i(TAG, "door open, reset calibration & timing modules")
                        algo.onDoorOpened()
                        // FACEP-019：行为/疲劳状态机在共享层，统一复位
                        algo.resetTimingModules()
                    }
                }
                ds.connect()
            }

            algo.setResultCallback { result ->
                runOnUiThread { onAlgorithmResult(result) }
            }

            if (!frame.open()) {
                Log.e(TAG, "startPreview: open camera failed")
                mFatigueText.text = "相机打开失败"
            }
        } catch (e: Exception) {
            Log.e(TAG, "startPreview: failed", e)
        }
    }

    /** 停止预览并释放。 */
    private fun stopPreview() {
        try {
            mBridge?.clearFaces()
            mDoorSource?.disconnect()
            mFrameSession?.release()
            mAlgoSession?.setResultCallback(null)
            mAlgoSession?.release()
        } catch (e: Exception) {
            Log.e(TAG, "stopPreview: error", e)
        } finally {
            mDoorSource = null
            mBridge = null
            mFrameSession = null
            mAlgoSession = null
        }
    }

    /**
     * 算法结果回调：疲劳区桥接 + 读取共享层疲劳判定结果（FACEP-015 / FACEP-019）。
     *
     * 疲劳状态机已统一挂在 [AlgoSession]（算法结果入口喂入），本页不再自己 update，
     * 只取 [AlgoSession.lastFatigueOutput] 渲染，保证与融合监测页判定完全一致。
     */
    private fun onAlgorithmResult(result: IFaceIDAlgorithm.FaceIDResult) {
        // 算法结果已修正回原图空间（1600×1300），用原图尺寸缩放显示（FACEP-011 裁剪映射）
        val distributor = mFrameSession?.frameDistributor()
        val imgW = distributor?.frameWidth ?: ORIGINAL_WIDTH
        val imgH = distributor?.frameHeight ?: ORIGINAL_HEIGHT
        mBridge?.setFaces(result, false, FaceOverlayBridge.Module.FATIGUE, imgW, imgH)

        // FACEP-019：读取共享层疲劳输出（含闭眼/哈欠/窗口统计/无人脸复位诊断）
        val out = mAlgoSession?.lastFatigueOutput ?: return
        renderFatigue(out)
    }

    /** FACEP-015 §4.3：按疲劳等级渲染指示灯/状态文本/闭眼/哈欠描述/诊断统计。 */
    private fun renderFatigue(out: FatigueStateMachine.FatigueOutput) {
        val level = out.level
        val color = when (level) {
            FatigueRule.Level.NONE -> Color.rgb(0x00, 0xFF, 0x00)
            FatigueRule.Level.LIGHT -> Color.rgb(0xFF, 0xFF, 0x00)
            FatigueRule.Level.MODERATE -> Color.rgb(0xFF, 0xA5, 0x00)
            FatigueRule.Level.SEVERE -> Color.rgb(0xFF, 0x00, 0x00)
        }
        mIndicator.setBackgroundColor(color)
        mIndicator.invalidate()
        mFatigueText.setTextColor(color)
        mFatigueText.text = when (level) {
            FatigueRule.Level.NONE -> getString(R.string.fatigue_status_ok)
            FatigueRule.Level.LIGHT -> getString(R.string.fatigue_status_light)
            FatigueRule.Level.MODERATE -> getString(R.string.fatigue_status_moderate)
            FatigueRule.Level.SEVERE -> getString(R.string.fatigue_status_severe)
        }

        // 闭眼状态描述（不跳变，实时刷新）
        mEyeDesc.text = if (out.curEyeCloseMs > 0) {
            getString(R.string.fatigue_desc_eye_closed, out.curEyeCloseMs)
        } else {
            getString(R.string.fatigue_desc_eye_open)
        }

        // 哈欠状态描述
        mMouthDesc.text = if (out.curYawnMs > 0) {
            getString(R.string.fatigue_desc_mouth_open, out.mouthOpenRatio, out.curYawnMs)
        } else {
            getString(R.string.fatigue_desc_mouth_closed)
        }

        // 诊断统计区（当前命中条件 + 窗口计数 + 连续时长）
        val levelName = levelText(level)
        val condition = out.matchedCondition ?: "-"
        mDiagLevel.text = getString(R.string.fatigue_diag_level, levelName, condition)
        mDiagStats.text = getString(R.string.fatigue_diag_stats,
            out.eyeCloseCount60s, out.eyeCloseCount20s, out.yawnCount60s)
        mDiagCont.text = getString(R.string.fatigue_diag_cont,
            out.curEyeCloseMs, out.curYawnMs, out.curNoFaceMs)

        renderEyeMouthDetail(out)
    }

    /**
     * 渲染"眼嘴双方案详细状态"（方案对比诊断区）。
     *
     * 数据来源：`AlgoSession.lastResult`（最近一帧完整算法结果），包含
     * - 算法方案（face-sdk 1.0.6）：`eyeOpen`/`mouthOpen` 布尔、睁/闭眼置信度、
     *   `mouthOpenRatioSdk`、`behaviorMode`、`behaviorDetCount`；
     * - 本地方案（68 点）：`eyeOpenLocal`/`mouthOpenLocal` 布尔、EAR/MAR 归一化开合度。
     */
    private fun renderEyeMouthDetail(out: FatigueStateMachine.FatigueOutput) {
        val r = mAlgoSession?.lastResult

        // 当前生效来源
        val useLocal = mAlgoSession?.useLocalEyeMouth ?: false
        mSourceHint.text = if (useLocal) {
            "当前生效：本地 68 点（EAR/MAR）"
        } else {
            "当前生效：算法输出（SDK YOLO11）"
        }

        if (r == null) {
            mSdkEye.text = "算法 眼睛：-"
            mSdkMouth.text = "算法 嘴巴：-"
            mSdkDet.text = "算法 检测：-"
            mLocalEye.text = "本地 眼睛：-"
            mLocalMouth.text = "本地 嘴巴：-"
            return
        }

        // ===== 算法方案（透传字段）=====
        val sdkEye = if (r.eyeOpen) "睁眼" else "闭眼"
        val openScore = r.eyeOpenScore
        val closedScore = r.eyeClosedScore
        mSdkEye.text = buildString {
            append("算法 眼睛：").append(sdkEye)
            append("  分[睁=").append(fmtScore(openScore))
            append(" 闭=").append(fmtScore(closedScore)).append(']')
        }
        mSdkMouth.text = "算法 嘴巴：${if (r.mouthOpen) "张嘴" else "闭嘴"}" +
                "  ratio=${"%.2f".format(r.mouthOpenRatioSdk)}"
        mSdkDet.text = "算法 检测：mode=${r.behaviorMode}" +
                "  detCnt=${r.behaviorDetCount}" +
                (if (r.behaviorDetCount > 0) "" else "（该帧未检出眼部目标）")

        // ===== 本地方案（68 点 EAR/MAR）=====
        val localValid = r.eyeMouthLocalValid
        val localEyeState = when {
            !localValid -> "无效"
            r.eyeOpenLocal -> "睁眼"
            else -> "闭眼"
        }
        mLocalEye.text = "本地 眼睛：$localEyeState" +
                "  开合度=${"%.2f".format(out.eyeOpenRatio)}"
        val localMouthState = when {
            !localValid -> "无效"
            r.mouthOpenLocal -> "张嘴"
            else -> "闭嘴"
        }
        mLocalMouth.text = "本地 嘴巴：$localMouthState" +
                "  开合度=${"%.2f".format(out.mouthOpenRatio)}" +
                if (localValid) "" else "（68 点不全）"
    }

    /** 置信度格式化：<0 表示该类别未检出。 */
    private fun fmtScore(v: Float): String = if (v < 0f) "--" else "%.2f".format(v)

    private fun levelText(level: FatigueRule.Level): String = when (level) {
        FatigueRule.Level.NONE -> "正常"
        FatigueRule.Level.LIGHT -> "轻度疲劳"
        FatigueRule.Level.MODERATE -> "中度疲劳"
        FatigueRule.Level.SEVERE -> "重度疲劳"
    }

    /** JNI 帧读取（复用 NativeFrameReader，写入调用方提供的复用缓冲）。 */
    private fun readFrame(hwBuffer: HardwareBuffer, width: Int, height: Int, out: ByteArray): Boolean {
        return NativeFrameReader.readHardwareBufferRgb(hwBuffer, width, height, out)
    }

    companion object {
        /** 原始帧尺寸（DMS 摄像头），算法结果坐标基于此缩放显示。 */
        private const val ORIGINAL_WIDTH = 1600
        private const val ORIGINAL_HEIGHT = 1300

        /** 疲劳监测模块算法流程（只需检测 + 68点眼嘴开合，不需识别/头姿/视线）。 */
        // face-sdk 1.0.6：睁闭眼（OPEN_EYE/CLOSED_EYE）与张嘴（mouthOpen）均由 BEHAVIOR 节点输出，
        // 疲劳判定依赖这些结果，故必须启用 BEHAVIOR；未启用时 behaviorDetCount 恒为 0、
        // eyeOpenScore/eyeClosedScore 恒为 -1，算法方案的眼睛/嘴巴状态将不可用。
        private val FATIGUE_FLAG = atlas.face.sdk.FaceFlag.DETECTION or
            atlas.face.sdk.FaceFlag.LANDMARK or
            atlas.face.sdk.FaceFlag.BEHAVIOR
    }
}
