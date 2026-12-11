package com.skyworth.faceid.ui

import android.content.Intent
import android.hardware.HardwareBuffer
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.skyworth.faceid.algorithm.FaceIDAlgorithmImpl
import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import com.skyworth.faceid.core.AlgoSession
import com.skyworth.faceid.core.FaceOverlayBridge
import com.skyworth.faceid.core.FrameSession
import com.skyworth.faceid.core.NativeFrameReader
import com.skyworth.faceid.R

/**
 * 人脸识别模块（FACEP-011 阶段二）。
 *
 * 复用公共基础设施：`AlgoSession`（算法单例+引用计数）、`FrameSession`（相机单例+引用计数）、
 * `FaceOverlayBridge`（识别区渲染）。
 *
 * - 识别由算法内部 `FaceEnrollmentManager` 驱动（自动录入/识别/替换）；
 * - 本模块只做相机预览 + 识别结果展示（人脸框/姓名/置信度）；
 * - 不依赖信号层（纯本地识别，FACEP-011 §3.2）。
 *
 * 生命周期：onStart 装配并 acquire，onStop release（引用计数归 0 才释放）。
 */
class RecognitionActivity : AppCompatActivity() {

    private val TAG = "RecognitionActivity"

    private lateinit var mSurface: GLSurfaceView
    private lateinit var mFaceIdText: TextView
    private lateinit var mEnrolledCountText: TextView
    private lateinit var mEnrollStatusText: TextView
    private lateinit var mStartEnrollBtn: Button
    private lateinit var mManageFacesBtn: Button
    private lateinit var mContinuousDumpBtn: Button
    private lateinit var mMoveDumpBtn: Button
    private lateinit var mDumpTimerText: TextView

    /** 连续 dump 采样总帧数（150 帧，三等分各 50 张）；仅 PNG/JPEG 模式使用。 */
    private val CONTINUOUS_DUMP_TOTAL_FRAMES = 150

    /** 视频 dump 累计录制时长（3 分钟）；VIDEO 模式按此倒计时，不看帧数。 */
    private val VIDEO_DUMP_DURATION_MS = FaceIDAlgorithmImpl.DEFAULT_VIDEO_DUMP_DURATION_MS

    /** 连续 dump 倒计时更新 Handler。 */
    private val mDumpCountDownHandler = Handler(Looper.getMainLooper())

    /** 连续 dump 剩余张数（PNG/JPEG）。 */
    @Volatile private var mDumpRemainingFrames = CONTINUOUS_DUMP_TOTAL_FRAMES

    private var mAlgoSession: AlgoSession? = null
    private var mFrameSession: FrameSession? = null
    private var mBridge: FaceOverlayBridge? = null

    private var mAlgorithmEnabled = true

    /** 当前识别显示（仅在人脸变化时更新，避免每帧刷 UI）。 */
    private var mLastFaceId: String = ""

    /** 连续无人脸帧计数（文本防抖，与画框防抖同口径）。 */
    private var mNoFaceCount = 0

    /** 当前已导入人脸数量（仅数量变化时更新，避免每帧刷 UI）。 */
    private var mLastEnrolledCount = -1

    /** 渲染器是否已设置（GLSurfaceView.setRenderer 仅能调用一次）。 */
    private var mRendererSet = false

    /** FACEP-012：是否处于手动录入模式。 */
    private var mIsEnrolling = false

    /** FACEP-012：命名弹框是否已弹出（避免每帧重复弹）。 */
    private var mEnrollDialogShown = false

    /** FACEP-012：多角度录入引导区（前 / 左 / 右三个按钮）。 */
    private lateinit var mEnrollSlotLayout: View

    /** FACEP-012：三个角度按钮，下标与算法槽位一致（0=前 / 1=左 / 2=右）。 */
    private val mSlotBtns = arrayOfNulls<Button>(SLOT_COUNT)

    /** FACEP-012：各角度是否已采集完成。 */
    private val mSlotCaptured = BooleanArray(SLOT_COUNT)

    /** FACEP-012：当前正在采集的角度；-1 表示未在采集。 */
    private var mActiveSlot = -1

    /** FACEP-012：已处理的采集完成事件计数（重复采集也能被识别）。 */
    private var mHandledFinishCounter = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_recognition)

        mSurface = findViewById(R.id.preview_surface)
        mFaceIdText = findViewById(R.id.tv_face_id)
        mEnrolledCountText = findViewById(R.id.tv_enrolled_count)
        mEnrollStatusText = findViewById(R.id.tv_enroll_status)
        mStartEnrollBtn = findViewById(R.id.btn_start_enroll)
        mManageFacesBtn = findViewById(R.id.btn_manage_faces)
        findViewById<Button>(R.id.btn_back_home).setOnClickListener {
            finish()
        }

        mEnrollSlotLayout = findViewById(R.id.layout_enroll_slots)
        val slotIds = intArrayOf(
            R.id.btn_enroll_slot_front,
            R.id.btn_enroll_slot_left,
            R.id.btn_enroll_slot_right
        )
        for (slot in 0 until SLOT_COUNT) {
            val btn = findViewById<Button>(slotIds[slot])
            btn.setOnClickListener { onSlotClick(slot) }
            mSlotBtns[slot] = btn
        }

        mStartEnrollBtn.setOnClickListener { onStartEnrollClick() }
        // 人脸管理改为独立页面（FaceManageActivity）
        mManageFacesBtn.setOnClickListener {
            startActivity(Intent(this, FaceManageActivity::class.java))
        }

        // FACEP-011：恢复 dump 调试功能（dump原图/导出/清除）
        findViewById<Button>(R.id.btn_dump).setOnClickListener { onDumpClick() }
        mMoveDumpBtn = findViewById(R.id.btn_move_dump)
        mMoveDumpBtn.setOnClickListener { onMoveDumpClick() }
        findViewById<Button>(R.id.btn_clear_dump).setOnClickListener { onClearDumpClick() }
        // 连续 dump（最快 5fps，保存驱动采样；点击后置灰显示"连续dump中"，完成恢复）
        mContinuousDumpBtn = findViewById(R.id.btn_dump_continuous)
        mContinuousDumpBtn.setOnClickListener { onContinuousDumpClick() }
        mDumpTimerText = findViewById(R.id.tv_dump_timer)

        Log.i(TAG, "onCreate: done")
    }

    override fun onResume() {
        super.onResume()
        mSurface.onResume()
        // 从人脸管理页返回后刷新已导入数量（可能发生删除）
        updateEnrolledCount()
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

    override fun onDestroy() {
        // 连续 dump 进行中时停止，避免后台线程持续采集/回调
        dumpAlgo()?.takeIf { it.isContinuousDumpActive() }?.stopContinuousDump()
        stopPreview()
        super.onDestroy()
    }

    /** 装配并启动相机预览 + 算法会话（FACEP-011 §4.6-A 单例+引用计数）。 */
    private fun startPreview() {
        try {
            // 1. 算法会话（单例，引用计数 +1；只跑识别相关模型，FACEP-011 功能划分）
            val algo = AlgoSession.get().acquire(applicationContext, RECOGNITION_FLAG)
            mAlgoSession = algo

            // 2. 相机帧会话（单例）
            val frame = FrameSession.get(::readFrame)

            // 3. GL 渲染预览（renderer 每次新建，按实际帧尺寸等比适配；仅配置一次）
            //    顺序要求：configureSurface 须在 acquire（attach FrameDistributor）之前，
            //    以便 attach 链式保留 onFrameSizeChanged（更新 frameWidth + 触发适配）。
            if (!mRendererSet) {
                frame.configureSurface(mSurface, findViewById(R.id.face_overlay))
                mRendererSet = true
            }

            // 4. acquire：引用计数 +1，注入 JNI 帧读取回调（attach FrameDistributor）
            frame.acquire(algo.frameProcessor()) { mAlgorithmEnabled }
            mFrameSession = frame

            // 4. 渲染桥接（识别区）
            mBridge = FaceOverlayBridge(findViewById(R.id.face_overlay))

            // 5. 注入算法结果回调 → 识别展示
            algo.setResultCallback { result ->
                runOnUiThread { onAlgorithmResult(result) }
            }

            // 进入页面立即刷新一次已导入数量（不依赖首帧算法结果）
            updateEnrolledCount()

            // 6. 打开相机
            if (!frame.open()) {
                Log.e(TAG, "startPreview: open camera failed")
                mFaceIdText.text = "相机打开失败"
            }
        } catch (e: Exception) {
            Log.e(TAG, "startPreview: failed", e)
        }
    }

    /** 停止预览并释放引用计数。 */
    private fun stopPreview() {
        // 若处于录入模式，先退出并恢复 UI（隐藏角度按钮、复位"开始录入"文字），
        // 否则下次进入页面会残留三个已采集/采集中按钮却无法操作
        if (mIsEnrolling) {
            mAlgoSession?.algorithm()?.stopManualEnrollment()
            exitEnrollment()
        }
        try {
            mBridge?.clearFaces()
            mFrameSession?.release()
            mAlgoSession?.setResultCallback(null)
            mAlgoSession?.release()
        } catch (e: Exception) {
            Log.e(TAG, "stopPreview: error", e)
        } finally {
            mBridge = null
            mFrameSession = null
            mAlgoSession = null
        }
    }

    /** 算法结果回调（识别区桥接 + 识别文本展示 + 录入采集）。 */
    private fun onAlgorithmResult(result: IFaceIDAlgorithm.FaceIDResult) {
        // 算法结果已修正回原图空间（1600×1300），用原图尺寸缩放显示（FACEP-011 裁剪映射）
        val distributor = mFrameSession?.frameDistributor()
        val imgW = distributor?.frameWidth ?: ORIGINAL_WIDTH
        val imgH = distributor?.frameHeight ?: ORIGINAL_HEIGHT
        mBridge?.setFaces(result, false, FaceOverlayBridge.Module.RECOGNITION, imgW, imgH)

        // FACEP-012：录入模式下刷新各角度采集状态；三个角度齐备 → 弹命名框
        if (mIsEnrolling) {
            refreshSlotProgress()
            if (!mEnrollDialogShown && isAllSlotsCaptured()) {
                mEnrollDialogShown = true
                showNameDialog()
            }
            return
        }

        val faceId = result.faceId
        // 无人脸防抖：连续 N 帧无结果才切到"无人脸"，单帧漏检保持上一帧显示
        if (faceId.isEmpty()) {
            mNoFaceCount++
            if (mNoFaceCount < FACE_HIDE_THRESHOLD) {
                updateEnrolledCount()
                return
            }
        } else {
            mNoFaceCount = 0
        }
        if (faceId != mLastFaceId) {
            mLastFaceId = faceId
            mFaceIdText.text = when {
                faceId.isEmpty() -> "无人脸"
                faceId == "detected" -> "检测到人脸"
                faceId == "spoof" -> "疑似假脸"
                faceId == "unregistered" -> getString(R.string.unregistered_face)
                else -> "识别: $faceId"
            }
        }

        // 刷新已导入人脸数量（仅数量变化时更新）
        updateEnrolledCount()
    }

    // ============================================================
    // FACEP-011：dump 调试功能（恢复，仅识别页提供入口）
    // ============================================================

    /** 获取算法具体类以调用 dump 方法（AlgoSession.algorithm() 返回接口类型）。 */
    private fun dumpAlgo(): FaceIDAlgorithmImpl? = mAlgoSession?.algorithm() as? FaceIDAlgorithmImpl

    /**
     * 手动触发 dump：后台保存最近一帧原始图像为 PNG，完成后 Toast 提示。
     * 若系统属性 algorithm_face_dump_enable 未启用，弹框提示。
     */
    private fun onDumpClick() {
        val algo = dumpAlgo()
        if (algo == null) {
            Toast.makeText(this, "dump: algorithm not initialized", Toast.LENGTH_SHORT).show()
            return
        }
        if (!algo.isDumpAvailable()) {
            Toast.makeText(
                this,
                "dump: system property disabled, set algorithm_face_dump_enable first",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        algo.triggerManualDump { ok ->
            val msg = if (ok) "dump: saved" else "dump: failed"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        Log.i(TAG, "onDumpClick: manual dump triggered")
    }

    /**
     * 连续 dump：点击后先弹二次确认弹框选择输出格式（PNG / JPEG / 视频），
     * 再按所选模式启动连续 dump（默认 150 帧，采满自然结束）。
     */
    private fun onContinuousDumpClick() {
        val algo = dumpAlgo()
        if (algo == null) {
            Toast.makeText(this, "dump: algorithm not initialized", Toast.LENGTH_SHORT).show()
            return
        }
        if (algo.isContinuousDumpActive()) return
        if (!algo.isDumpAvailable()) {
            Toast.makeText(
                this,
                "dump: system property disabled, set algorithm_face_dump_enable first",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        // 二次确认弹框：选择连续 dump 输出格式
        val options = arrayOf(
            getString(R.string.dump_mode_png),
            getString(R.string.dump_mode_jpeg),
            getString(R.string.dump_mode_video)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.dump_mode_title)
            .setItems(options) { _, which ->
                val mode = when (which) {
                    0 -> FaceIDAlgorithmImpl.ContinuousDumpMode.PNG
                    1 -> FaceIDAlgorithmImpl.ContinuousDumpMode.JPEG
                    else -> FaceIDAlgorithmImpl.ContinuousDumpMode.VIDEO
                }
                startContinuousDumpWith(mode)
            }
            .setNegativeButton(R.string.enroll_cancel, null)
            .show()
    }

    /** 按所选模式启动连续 dump。 */
    private fun startContinuousDumpWith(mode: FaceIDAlgorithmImpl.ContinuousDumpMode) {
        val algo = dumpAlgo() ?: return
        // 置灰按钮 + 显示进行中
        mContinuousDumpBtn.isEnabled = false
        mContinuousDumpBtn.setText(R.string.btn_dump_continuous_active)
        Log.i(TAG, "startContinuousDumpWith: mode=$mode total=${CONTINUOUS_DUMP_TOTAL_FRAMES} frames " +
                "videoDurationMs=$VIDEO_DUMP_DURATION_MS")

        val started = algo.startContinuousDump(
            totalFrames = CONTINUOUS_DUMP_TOTAL_FRAMES,
            intervalMs = 200,
            mode = mode,
            videoDurationMs = VIDEO_DUMP_DURATION_MS
        ) {
            // 完成后恢复按钮（主线程）；展示实际保存帧数（与倒计时口径一致）
            val saved = algo.getContinuousSavedCount()
            mContinuousDumpBtn.isEnabled = true
            mContinuousDumpBtn.setText(R.string.btn_dump_continuous)
            stopDumpCountdown()   // 停止倒计时 + 隐藏提示
            val label = when (mode) {
                FaceIDAlgorithmImpl.ContinuousDumpMode.VIDEO ->
                    "视频录制完成（3 分钟，共 $saved 帧）"
                else -> "连续dump完成: 保存 $saved 帧"
            }
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
            Log.i(TAG, "startContinuousDumpWith: finished mode=$mode saved=$saved")
        }
        if (!started) {
            // 启动失败，恢复按钮
            mContinuousDumpBtn.isEnabled = true
            mContinuousDumpBtn.setText(R.string.btn_dump_continuous)
        } else {
            startDumpCountdown(mode)   // 启动左上角倒计时 + 动作提示
        }
    }

    /**
     * 启动连续 dump 倒计时：每秒更新左上角提示。
     *
     * - **VIDEO 模式**：显示**剩余时间**（累计 3 分钟倒计时），三等分提示动作；
     * - **PNG/JPEG 模式**：显示**剩余张数**（总 150 张，三等分各 50 张）。
     */
    private fun startDumpCountdown(mode: FaceIDAlgorithmImpl.ContinuousDumpMode) {
        mDumpCountdownMode = mode
        mDumpRemainingFrames = CONTINUOUS_DUMP_TOTAL_FRAMES
        mDumpTimerText.visibility = TextView.VISIBLE
        mDumpCountDownHandler.removeCallbacksAndMessages(null)
        mDumpCountDownHandler.post(mDumpCountdownRunnable)
    }

    /** 停止倒计时并隐藏提示。 */
    private fun stopDumpCountdown() {
        mDumpCountDownHandler.removeCallbacksAndMessages(null)
        mDumpTimerText.visibility = TextView.GONE
    }

    /** 当前倒计时模式（决定按"剩余秒数"还是"剩余张数"显示）。 */
    @Volatile private var mDumpCountdownMode = FaceIDAlgorithmImpl.ContinuousDumpMode.PNG

    private val mDumpCountdownRunnable = object : Runnable {
        override fun run() {
            val algo = dumpAlgo()
            if (mDumpCountdownMode == FaceIDAlgorithmImpl.ContinuousDumpMode.VIDEO) {
                // ── VIDEO：按累计时长倒计时（剩余秒数），三段时间三等分 ──
                val remainMs = algo?.getVideoDumpRemainingMs() ?: 0L
                if (remainMs <= 0L) return
                val remainSec = ((remainMs + 999) / 1000).coerceAtLeast(0)   // 向上取整
                val totalSec = VIDEO_DUMP_DURATION_MS / 1000
                val third = totalSec / 3
                // 剩余 > 2/3 → 坐好；2/3~1/3 → 打电话；≤1/3 → 抽烟
                val action = when {
                    remainSec > third * 2 -> getString(R.string.dump_action_sit)
                    remainSec > third -> getString(R.string.dump_action_call)
                    else -> getString(R.string.dump_action_smoke)
                }
                mDumpTimerText.text = getString(R.string.dump_timer_video_format, remainSec, action)
            } else {
                // ── PNG/JPEG：按剩余张数倒计时（总 150 张，各 50）──
                if (mDumpRemainingFrames <= 0) return
                // 剩余张数 = 总帧数 - 实际保存成功帧数（与磁盘文件数一致，避免按采样计数跳动）
                val saved = algo?.getContinuousSavedCount() ?: 0
                val remaining = (CONTINUOUS_DUMP_TOTAL_FRAMES - saved).coerceAtLeast(0)
                // 按剩余张数三等分（总 150，各 50）：>100 坐好，50~100 打电话，≤50 抽烟
                val action = when {
                    remaining > 100 -> getString(R.string.dump_action_sit)
                    remaining > 50 -> getString(R.string.dump_action_call)
                    else -> getString(R.string.dump_action_smoke)
                }
                mDumpTimerText.text = getString(R.string.dump_timer_format, remaining, action)
                mDumpRemainingFrames = remaining
            }
            mDumpCountDownHandler.postDelayed(this, 1000L)
        }
    }

    /** 清除 debugDump 文件夹内容，并删除 /sdcard/debugDmsDump。 */
    private fun onClearDumpClick() {
        val algo = dumpAlgo()
        if (algo == null) {
            Toast.makeText(this, "clear dump: algorithm not initialized", Toast.LENGTH_SHORT).show()
            return
        }
        algo.clearDumpDirs { ok ->
            val msg = if (ok) "clear dump: done" else "clear dump: failed"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        Log.i(TAG, "onClearDumpClick: clear triggered")
    }

    /** 将 debugDump 中的 png 移动到 /sdcard/debugDmsDump。 */
    private fun onMoveDumpClick() {
        val algo = dumpAlgo()
        if (algo == null) {
            Toast.makeText(this, "move dump: algorithm not initialized", Toast.LENGTH_SHORT).show()
            return
        }
        // 导出中：置灰按钮 + 显示"导出中"，防重复触发，完成后再恢复
        if (!mMoveDumpBtn.isEnabled) return   // 防重复
        mMoveDumpBtn.isEnabled = false
        mMoveDumpBtn.setText(R.string.btn_move_dump_active)
        Log.i(TAG, "onMoveDumpClick: move triggered")
        algo.moveDumpPngToSdcard { ok ->
            // 完成后恢复按钮（主线程回调）
            mMoveDumpBtn.isEnabled = true
            mMoveDumpBtn.setText(R.string.btn_move_dump)
            val msg = if (ok) "move dump: done" else "move dump: failed"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // ============================================================
    // FACEP-012：手动录入 / 人脸管理
    // ============================================================

    /** 「开始录入 / 取消录入」按钮：先显示前 / 左 / 右三个引导按钮，不立即采集。 */
    private fun onStartEnrollClick() {
        val algo = mAlgoSession?.algorithm() ?: return
        if (!mIsEnrolling) {
            algo.startManualEnrollment()
            mIsEnrolling = true
            mEnrollDialogShown = false
            resetSlotButtons()
            mEnrollStatusText.visibility = View.VISIBLE
            mEnrollStatusText.text = getString(R.string.enroll_slot_hint)
            mEnrollSlotLayout.visibility = View.VISIBLE
            mStartEnrollBtn.text = getString(R.string.enroll_cancel)
            mFaceIdText.text = getString(R.string.enroll_slot_hint)
            Log.i(TAG, "manual enrollment started")
        } else {
            algo.cancelSlotCapture()
            algo.stopManualEnrollment()
            exitEnrollment()
        }
    }

    /**
     * 点击某个角度按钮：开始（或重新开始）采集该角度；正在采集该角度则取消。
     *
     * 已采集过的角度再次点击 = 重新采集，完成后覆盖旧模板。
     */
    private fun onSlotClick(slot: Int) {
        val algo = mAlgoSession?.algorithm() ?: return
        if (!mIsEnrolling) return

        // 再次点击正在采集的角度 = 取消本次采集（已采集的旧模板保留）
        if (mActiveSlot == slot) {
            algo.cancelSlotCapture()
            mActiveSlot = -1
            updateSlotButton(slot)
            mEnrollStatusText.text = getString(R.string.enroll_slot_hint)
            return
        }

        if (!algo.startSlotCapture(slot)) return
        // 切换角度时恢复上一个按钮文案
        if (mActiveSlot >= 0 && mActiveSlot != slot) {
            updateSlotButton(mActiveSlot)
        }
        mActiveSlot = slot
        mSlotBtns[slot]?.text = getString(R.string.enroll_slot_capturing)
        mEnrollStatusText.text = getString(R.string.enroll_slot_active, slotLabel(slot))
        Log.i(TAG, "slot capture started: $slot")
    }

    /** 按算法侧的完成事件刷新三个按钮与状态文案（每帧调用，仅事件变化时更新）。 */
    private fun refreshSlotProgress() {
        val algo = mAlgoSession?.algorithm() ?: return
        val counter = algo.finishedCounter()
        if (counter != mHandledFinishCounter) {
            mHandledFinishCounter = counter
            val slot = algo.lastFinishedSlot()
            if (slot in 0 until SLOT_COUNT) {
                mSlotCaptured[slot] = true
                mSlotBtns[slot]?.text = getString(R.string.enroll_slot_done, slotLabel(slot))
                if (mActiveSlot == slot) mActiveSlot = -1
                mEnrollStatusText.text = getString(R.string.enroll_slot_finished, slotLabel(slot))
                Log.i(TAG, "slot captured: $slot")
            }
        }
        if (mActiveSlot < 0 && mSlotCaptured.all { it }) {
            mEnrollStatusText.text = getString(R.string.enroll_slot_all_done)
        }
    }

    /** 按采集状态刷新单个角度按钮文案（已采集显示 ✓，未采集显示角度名）。 */
    private fun updateSlotButton(slot: Int) {
        mSlotBtns[slot]?.text = if (mSlotCaptured[slot]) {
            getString(R.string.enroll_slot_done, slotLabel(slot))
        } else {
            slotLabel(slot)
        }
    }

    /** 重置三个角度按钮到未采集状态，并同步完成事件游标。 */
    private fun resetSlotButtons() {
        mActiveSlot = -1
        mHandledFinishCounter = mAlgoSession?.algorithm()?.finishedCounter() ?: 0
        for (slot in 0 until SLOT_COUNT) {
            mSlotCaptured[slot] = false
            mSlotBtns[slot]?.text = slotLabel(slot)
        }
    }

    /** 角度槽位对应的名称文案。 */
    private fun slotLabel(slot: Int): String = getString(
        when (slot) {
            SLOT_FRONT -> R.string.enroll_slot_front
            SLOT_LEFT -> R.string.enroll_slot_left
            else -> R.string.enroll_slot_right
        }
    )

    /** 三个角度是否全部采集完成（算法侧判定）。 */
    private fun isAllSlotsCaptured(): Boolean =
        mAlgoSession?.algorithm()?.isAllSlotsCaptured() ?: false

    /** 退出录入模式（取消或保存完成），恢复 UI。 */
    private fun exitEnrollment() {
        mIsEnrolling = false
        mEnrollDialogShown = false
        mActiveSlot = -1
        mEnrollSlotLayout.visibility = View.GONE
        mEnrollStatusText.visibility = View.GONE
        mStartEnrollBtn.text = getString(R.string.btn_start_enroll)
        mFaceIdText.text = getString(R.string.face_id_label)
        mLastFaceId = ""
        Log.i(TAG, "manual enrollment ended")
    }

    /** 弹出命名对话框（录入采集成功）。 */
    private fun showNameDialog() {
        if (mAlgoSession?.algorithm() == null) {
            // 算法未就绪：重置标志，避免重复弹框
            mEnrollDialogShown = false
            return
        }
        val input = EditText(this)
        input.hint = getString(R.string.enroll_name_hint)
        input.textSize = 14f
        // 限制输入框宽度，避免车机大屏下弹框过宽
        val editWidth = (resources.displayMetrics.density * 260).toInt()
        input.width = editWidth
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.enroll_prompt)
            .setView(input)
            .setPositiveButton(R.string.enroll_confirm, null)
            .setNegativeButton(R.string.enroll_cancel, null)
            .create()
        // 确认时校验并保存；失败则保持弹框，不退出录入
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this, R.string.enroll_name_empty, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val algo = mAlgoSession?.algorithm() ?: return@setOnClickListener
                if (!algo.addEnrolledFace(name)) {
                    Toast.makeText(this, R.string.enroll_name_duplicate, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                dialog.dismiss()
                Toast.makeText(this, R.string.enroll_captured, Toast.LENGTH_SHORT).show()
                algo.stopManualEnrollment()
                exitEnrollment()
                updateEnrolledCount()
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                dialog.dismiss()
                mAlgoSession?.algorithm()?.stopManualEnrollment()
                exitEnrollment()
            }
        }
        dialog.setOnDismissListener {
            // 若未通过确认/取消正常退出（如点击外部），也结束录入模式
            mEnrollDialogShown = false
            if (mIsEnrolling) {
                mAlgoSession?.algorithm()?.stopManualEnrollment()
                exitEnrollment()
            }
        }
        dialog.show()
        shrinkDialog(dialog)
    }

    /** 缩小 AlertDialog 窗口宽度（车机大屏下默认弹框过宽）。 */
    private fun shrinkDialog(dialog: AlertDialog) {
        dialog.window?.let { w ->
            val width = (resources.displayMetrics.density * 360).toInt()
            w.setLayout(width, android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
    }

    /** 更新已导入人脸数量展示。 */
    private fun updateEnrolledCount() {
        val count = mAlgoSession?.algorithm()?.getEnrolledCount() ?: 0
        if (count != mLastEnrolledCount) {
            mLastEnrolledCount = count
            mEnrolledCountText.text = getString(R.string.enrolled_count_format, count)
        }
    }

    /** JNI 帧读取（复用 NativeFrameReader 公共能力，写入调用方提供的复用缓冲）。 */
    private fun readFrame(hwBuffer: HardwareBuffer, width: Int, height: Int, out: ByteArray): Boolean {
        return NativeFrameReader.readHardwareBufferRgb(hwBuffer, width, height, out)
    }

    companion object {
        /** FACEP-012：录入角度槽位（与算法侧 FaceEnrollmentManager.SLOT_* 保持一致）。 */
        private const val SLOT_FRONT = 0
        private const val SLOT_LEFT = 1
        private const val SLOT_RIGHT = 2
        private const val SLOT_COUNT = 3

        /** 无人脸防抖：连续无结果帧数达到该值才切换显示（≈5×48ms ≈ 240ms）。 */
        private const val FACE_HIDE_THRESHOLD = 5

        /** 原始帧尺寸（DMS 摄像头），算法结果坐标基于此缩放显示。 */
        private const val ORIGINAL_WIDTH = 1600
        private const val ORIGINAL_HEIGHT = 1300

        /** 人脸识别模块的算法流程（只跑识别相关，不跑疲劳/分心的头姿/视线）。 */
        private val RECOGNITION_FLAG = atlas.face.sdk.FaceFlag.DETECTION or
            atlas.face.sdk.FaceFlag.RECOGNITION or
            atlas.face.sdk.FaceFlag.LIVENESS or
            atlas.face.sdk.FaceFlag.LANDMARK
    }
}
