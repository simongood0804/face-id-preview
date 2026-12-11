package com.skyworth.faceid.ui

import android.hardware.HardwareBuffer
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.skyworth.faceid.R
import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import com.skyworth.faceid.bus.BusHub
import com.skyworth.faceid.bus.BusPublisher
import com.skyworth.faceid.core.AlgoSession
import com.skyworth.faceid.core.FrameSession
import com.skyworth.faceid.core.NativeFrameReader
import com.skyworth.faceid.fatigue.FatigueRuleLoader
import com.skyworth.faceid.recording.FramePool
import com.skyworth.faceid.recording.FramePreDecoder
import com.skyworth.faceid.recording.PlaybackClock
import com.skyworth.faceid.recording.RecordingController
import com.skyworth.faceid.recording.RecordingRepository
import com.skyworth.faceid.recording.RecordingSession
import com.skyworth.faceid.render.FaceOverlayView
import com.skyworth.faceid.render.PlaybackRgbRenderer
import com.skyworth.faceid.signal.DistractionSourceStore
import com.skyworth.faceid.signal.SignalDispatcher
import com.skyworth.faceid.zone.HeadRayZoneDetector
import java.io.File

/**
 * 回放页（FACEP-020）：**播放模式 + 录制模式**双模式。
 *
 * **播放模式**：读取 `files/recordings/<会话>/`，由 [FramePreDecoder] 预解压到
 * [FramePool]，[PlaybackBufferProvider] 从池中取帧上屏（播放路径零解压）；
 * 面板数据来自 `results.jsonl`（录制时的结果，不重跑算法）。
 *
 * **录制模式**：复用 [FrameSession] 相机链路，算法结果经 `FrameProcessor` 回调，
 * 录像由 [AlgoSession.startRecording] 挂载，保证「录制帧 == 算法处理帧」。
 */
class PlaybackActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PlaybackActivity"

        /**
         * 回放页算法 flag：与融合监测一致，录制时能拿到全部结果。
         *
         * `EYE_LANDMARK`（eye.dlc 17 点）用于眼动融合视线与眼嘴双方案诊断，
         * 与融合监测页 [FusionMonitorActivity] 的 flag 保持一致。
         */
        private val RECORD_FLAG =
            atlas.face.sdk.FaceFlag.DETECTION or
            atlas.face.sdk.FaceFlag.RECOGNITION or
            atlas.face.sdk.FaceFlag.LIVENESS or
            atlas.face.sdk.FaceFlag.HEADPOSE or
            atlas.face.sdk.FaceFlag.GAZE or
            atlas.face.sdk.FaceFlag.LANDMARK or
            atlas.face.sdk.FaceFlag.BEHAVIOR or
            atlas.face.sdk.FaceFlag.EYE_LANDMARK

        private const val POOL_DEPTH = 10

        /** 算法就绪等待上限：超时则先开播（右栏稍后跟上），避免模型异常时画面不动。 */
        private const val ALGO_READY_TIMEOUT_MS = 3000L

        /** 算法驱动播放时首帧结果等待上限：超时退回时钟驱动，避免画面卡死。 */
        private const val ALGO_FIRST_FRAME_TIMEOUT_MS = 3000L

        /**
         * 判定"算法忙标志已过期"的阈值：超过它仍无结果，认为回调已丢失（被别的页面改写），
         * 允许复位 mAlgoBusy。单帧推理约 100ms，1s 足够宽松。
         */
        private const val ALGO_BUSY_STALE_MS = 1000L

        // 左右结果面板的行下标（识别/相似度/置信度/眼睛/嘴巴/疲劳/行为/分心）
        private const val ROW_FACE = 0
        private const val ROW_SIM = 1
        private const val ROW_CONF = 2
        private const val ROW_EYE = 3
        private const val ROW_MOUTH = 4
        private const val ROW_FATIGUE = 5
        private const val ROW_BEHAVIOR = 6
        private const val ROW_DISTRACT = 7
    }

    // ---- 公共 UI ----
    /** 播放模式渲染面（回放录像）。 */
    private lateinit var mPlaybackSurface: GLSurfaceView
    /** 录制模式渲染面（相机预览）。 */
    private lateinit var mRecordSurface: GLSurfaceView
    private lateinit var mOverlay: FaceOverlayView
    private lateinit var mTabPlayback: Button
    private lateinit var mTabRecord: Button
    private lateinit var mPlaybackPanel: View
    private lateinit var mRecordPanel: View
    private lateinit var mStatusText: TextView

    // ---- 播放模式 UI ----
    private lateinit var mSessionSpinner: Spinner
    private lateinit var mPlayBtn: Button
    private lateinit var mStepBackBtn: Button
    private lateinit var mStepFwdBtn: Button
    private lateinit var mSpeedBtn: Button
    private lateinit var mSeekBar: SeekBar
    private lateinit var mPositionText: TextView
    private lateinit var mDeleteBtn: Button

    // ---- 回放双栏：左 = 录制结果，右 = 当前算法返回 ----
    private lateinit var mRecordedPanel: View
    private lateinit var mLivePanel: View
    /** 左栏各行（录制时写入 results.jsonl 的结果）。 */
    private lateinit var mRecRows: Array<TextView>
    /** 右栏各行（当前算法对同一帧的实时返回）。 */
    private lateinit var mLiveRows: Array<TextView>
    /** 两侧标题（带当前帧号，便于确认左右对齐同一帧）。 */
    private lateinit var mRecTitle: TextView
    private lateinit var mLiveTitle: TextView

    // ---- 录制模式 UI ----
    private lateinit var mRecordBtn: Button
    private lateinit var mRecordInfo: TextView

    /** 录制模式左侧算法结果面板（与融合监测页同一共享布局）。 */
    private lateinit var mRecordResultPanel: View
    private lateinit var mResultPanel: FusionResultPanel

    // ---- 播放状态 ----
    private var mReader: RecordingSession? = null
    private var mPool: FramePool? = null
    private var mDecoder: FramePreDecoder? = null
    private var mClock: PlaybackClock? = null
    private var mPlaybackRenderer: PlaybackRgbRenderer? = null
    private var mRendererSet = false

    /** 回放模式下用于「重跑当前算法」的会话（与录制模式互斥）。 */
    private var mPlaybackAlgo: AlgoSession? = null
    /** 提交给算法的帧缓冲（单缓冲，靠 mAlgoBusy 保证上一帧处理完再复用）。 */
    @Volatile private var mAlgoFrame: ByteArray? = null
    /** 算法是否仍在处理上一帧（true 时跳过本帧提交，避免丢帧错位）。 */
    @Volatile private var mAlgoBusy = false
    /** 已提交、等待结果的那一帧帧号（-1=无）。左右两栏以它为准对齐。 */
    @Volatile private var mAlgoPendingIndex = -1

    /** 最近一次已出结果的帧号（-1=回放开始后尚未处理任何帧）。 */
    private var mLastLiveIndex = -1

    /** 会话打开后等待算法就绪再开播（保证校准轨迹从首帧复现）。 */
    @Volatile private var mPendingAutoPlay = false

    /** 首帧已提交、等其结果回来后立即开播（保证第 0 帧先被算法处理）。 */
    @Volatile private var mStartAfterFirstResult = false

    /**
     * 算法驱动播放：帧推进由算法结果控制。
     *
     * 第 i 帧结果回来时，画面（`pool.requestIndex`）、左栏（录制结果）、
     * 右栏（当前算法）一起切到第 i 帧，随后才提交第 i+1 帧。
     * 这样三者严格同帧，且算法逐帧演化（眼嘴校准滑动窗口）与录制时一致。
     */
    @Volatile private var mAlgoDriven = false

    /** 本次录像首帧处理前的眼嘴校准状态（重播/seek 回起点时恢复，保证开合度复现）。 */
    private var mCalibState: FloatArray? = null

    /** 最近一次发起提交的帧号（算法驱动下帧未解压好时的重试校验用）。 */
    @Volatile private var mPendingSubmitIndex = -1

    /**
     * true = 用录制时该帧的基准归一化；false = 由校准器自身逐帧演化。
     *
     * 顺序播放保持 false（验证算法自身演化）；seek 到中间帧后置 true
     * （校准器滑动窗口状态无法回退，只能改用录制基准）。
     */
    @Volatile private var mUseRecordedBaseline = false

    /**
     * 当前在算帧提交时的 seek 代次（对应 [PlaybackClock.seekSerial]）。
     *
     * 代次由时钟在**真正的 seekTo** 时自增；结果回来时若与当前代次不符，
     * 说明是 seek 之前提交的过期结果，丢弃以免把画面/面板拉回旧帧。
     */
    @Volatile private var mAlgoPendingGeneration = 0

    /**
     * 最近一次提交帧的时刻（uptime ms）。
     *
     * [attachPlaybackCallback] 复位 `mAlgoBusy` 时用它区分两种情况：
     * 帧确实还在算（不能动，否则单缓冲被覆盖）vs 回调已丢失（必须复位，否则永久卡住）。
     */
    @Volatile private var mAlgoSubmitAtMs = 0L

    /**
     * 会话代次：每次 [openSession] / [releasePlayback] 自增。
     *
     * 用于让上一个会话遗留的 `postDelayed`（3s 开播超时、首帧超时）失效——
     * 否则切换录像时旧定时器会提前消费新会话的 [mPendingAutoPlay]，
     * 导致新会话在算法未就绪时就开始时钟驱动播放（校准轨迹不从首帧复现）。
     */
    private var mSessionToken = 0

    /** 用户是否手动拖过进度条/单步：算法就绪后不再强制拉回第 0 帧。 */
    @Volatile private var mUserSeeked = false

    /** 当前录像的帧尺寸。 */
    private var mFrameW = 0
    private var mFrameH = 0

    // ---- 录制状态 ----
    private var mAlgoSession: AlgoSession? = null
    private var mFrameSession: FrameSession? = null

    /** 分心信号链路（与融合监测页一致：头姿射线判定）。 */
    private var mDispatcher: SignalDispatcher? = null

    /** record_surface 是否已配置过渲染器（setRenderer 只能调用一次）。 */
    private var mRecordRendererSet = false

    private var mMode = Mode.PLAYBACK
    private enum class Mode { PLAYBACK, RECORD }

    private val mHandler = Handler(Looper.getMainLooper())
    private val mRepository by lazy { RecordingRepository(recordingRoot()) }

    // ============================================================
    // 生命周期
    // ============================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_playback)

        // 疲劳/行为时序引擎挂在共享层 AlgoSession：本页同样注入规则来源，
        // 保证录制模式展示的疲劳等级与融合监测页口径一致（FACEP-019）。
        val rule = FatigueRuleLoader.loadFromAssets(this)
        AlgoSession.get().fatigueRuleProvider = { rule }

        bindViews()
        setupTabs()
        setupPlaybackControls()
        setupRecordControls()

        // 默认进入播放模式并加载最新录像
        switchToPlayback(firstTime = true)
    }

    override fun onPause() {
        super.onPause()
        if (mMode == Mode.PLAYBACK) mClock?.pause()
        // 后台不再读盘/分配帧缓冲
        mDecoder?.pauseDecoding()
        // 复位帧时钟：本页不再提交帧，但 AlgoSession 是进程级单例，
        // 若其他页面（实时预览）此时 acquire 并跑算法，会读到冻结的录像时间戳 t，
        // 表现为"时间不流逝"——行为永不确认、疲劳计时全部冻结。
        mPlaybackAlgo?.frameClockMs = -1L
        // GLSurfaceView.onPause()/onResume() 内部直接访问 mGLThread，
        // 未调用过 setRenderer() 的 surface 会 NPE，必须成对判断。
        if (mRendererSet) mPlaybackSurface.onPause()
        if (mRecordRendererSet) mRecordSurface.onPause()
    }

    override fun onResume() {
        super.onResume()
        // 只有已 setRenderer() 的 surface 才能 onResume，否则 GLThread 为 null 会 NPE
        if (mRendererSet) mPlaybackSurface.onResume()
        if (mRecordRendererSet) mRecordSurface.onResume()
        mDecoder?.resumeDecoding()
        // 其他页面（融合/行为等）会改写 AlgoSession 的全局结果回调，
        // 回到本页时重新挂上，否则右栏「当前算法」停止刷新。
        if (mMode == Mode.PLAYBACK) attachPlaybackCallback()
    }

    override fun onDestroy() {
        stopRecordingIfNeeded()
        // 录制模式下直接退出本页时也要归还算法引用（releaseRecordMode 幂等）
        releaseRecordMode()
        releasePlayback()
        // 清掉残留的 postDelayed（3s 开播/首帧超时/帧重试），避免持有已销毁的 Activity
        mHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ============================================================
    // UI 绑定
    // ============================================================

    private fun bindViews() {
        mPlaybackSurface = findViewById(R.id.playback_surface)
        mRecordSurface = findViewById(R.id.record_surface)
        mOverlay = findViewById(R.id.face_overlay)
        mTabPlayback = findViewById(R.id.btn_tab_playback)
        mTabRecord = findViewById(R.id.btn_tab_record)
        mPlaybackPanel = findViewById(R.id.layout_playback_panel)
        mRecordPanel = findViewById(R.id.layout_record_panel)
        mStatusText = findViewById(R.id.playback_status)

        mSessionSpinner = findViewById(R.id.spinner_session)
        mPlayBtn = findViewById(R.id.btn_play_pause)
        mStepBackBtn = findViewById(R.id.btn_step_back)
        mStepFwdBtn = findViewById(R.id.btn_step_forward)
        mSpeedBtn = findViewById(R.id.btn_speed)
        mSeekBar = findViewById(R.id.seek_bar)
        mPositionText = findViewById(R.id.text_position)
        mDeleteBtn = findViewById(R.id.btn_delete_session)

        mRecordedPanel = findViewById(R.id.playback_recorded_panel)
        mLivePanel = findViewById(R.id.playback_live_panel)
        mRecTitle = findViewById(R.id.tv_rec_title)
        mLiveTitle = findViewById(R.id.tv_live_title)
        mRecRows = arrayOf(
            findViewById(R.id.tv_rec_face),
            findViewById(R.id.tv_rec_sim),
            findViewById(R.id.tv_rec_conf),
            findViewById(R.id.tv_rec_eye),
            findViewById(R.id.tv_rec_mouth),
            findViewById(R.id.tv_rec_fatigue),
            findViewById(R.id.tv_rec_behavior),
            findViewById(R.id.tv_rec_distract)
        )
        mLiveRows = arrayOf(
            findViewById(R.id.tv_live_face),
            findViewById(R.id.tv_live_sim),
            findViewById(R.id.tv_live_conf),
            findViewById(R.id.tv_live_eye),
            findViewById(R.id.tv_live_mouth),
            findViewById(R.id.tv_live_fatigue),
            findViewById(R.id.tv_live_behavior),
            findViewById(R.id.tv_live_distract)
        )

        mRecordBtn = findViewById(R.id.btn_record)
        mRecordInfo = findViewById(R.id.text_record_info)
        mRecordResultPanel = findViewById(R.id.record_result_panel)
        // 结果条目：与融合监测页共用同一布局与渲染口径
        mResultPanel = FusionResultPanel(this, mRecordResultPanel)

        // 两个渲染面各需初始化一次 EGL 版本。
        // 注意：setRenderMode 必须在 setRenderer 之后调用，否则 GLThread 尚未创建会 NPE。
        mPlaybackSurface.setEGLContextClientVersion(2)
        mRecordSurface.setEGLContextClientVersion(2)

        // 关键：两个 GLSurfaceView 都必须在**任何可见性变化之前**完成 setRenderer。
        // 否则 SurfaceView.surfaceCreated() 时 GLThread 仍为 null，会抛
        // "GLThread.surfaceCreated() on a null object reference"，且画面永远不上屏。
        mPlaybackRenderer = PlaybackRgbRenderer().also { mPlaybackSurface.setRenderer(it) }
        mPlaybackSurface.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        mRendererSet = true

        // 录制面渲染器提前装配（仅绑定相机源，不打开相机；录制模式不再重复配置）
        FrameSession.get(::readFrame).configureSurface(mRecordSurface, mOverlay)
        mRecordRendererSet = true
    }

    private fun setupTabs() {
        mTabPlayback.setOnClickListener { switchToPlayback() }
        mTabRecord.setOnClickListener { switchToRecord() }
    }

    private fun setupPlaybackControls() {
        mSessionSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val sessions = sessionsCache
                if (position !in sessions.indices) return
                // 去重：refreshSessionList() 里 setAdapter 会触发本回调，
                // 紧接着还会显式 openSession(第一个)，不去重会把同一会话重建两次
                // （重复 acquire / reset 校准器 / 启停解码线程）
                if (sessions[position] == mCurrentSessionDir) return
                openSession(sessions[position])
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        mPlayBtn.setOnClickListener {
            val clock = mClock ?: return@setOnClickListener
            if (clock.state() != PlaybackClock.State.PLAYING && mPlaybackAlgo != null) {
                // 播放前先确保处于算法驱动：这样 play() 内部的 seekTo(0) 触发
                // onPlaybackFrame(0) 时才会恢复录制首帧的校准基准
                mAlgoDriven = true
                clock.driverControlled = true
            }
            clock.togglePlayPause()
            // 算法驱动：时钟不自动推进，恢复播放要主动继续提交
            if (mAlgoDriven && clock.state() == PlaybackClock.State.PLAYING) {
                submitAlgoFrame(clock.currentIndex() + 1)
            }
        }
        mStepBackBtn.setOnClickListener {
            mUserSeeked = true
            mClock?.step(-1)
        }
        mStepFwdBtn.setOnClickListener {
            mUserSeeked = true
            mClock?.step(1)
        }

        mSpeedBtn.setOnClickListener {
            val speeds = floatArrayOf(0.5f, 1.0f, 2.0f)
            val cur = mClock?.speed() ?: 1.0f
            val next = speeds[(speeds.indexOfFirst { it == cur }.coerceAtLeast(0) + 1) % speeds.size]
            mClock?.setSpeed(next)
            mSpeedBtn.text = "${next}x"
        }

        mSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val total = mClock?.frameCount() ?: 0
                if (total > 0) {
                    mUserSeeked = true
                    mClock?.seekTo(progress)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        mDeleteBtn.setOnClickListener { deleteCurrentSession() }
    }

    private fun setupRecordControls() {
        mRecordBtn.setOnClickListener {
            if (mAlgoSession?.isRecording() == true) {
                stopRecordingIfNeeded()
            } else {
                startRecording()
            }
        }
    }

    // ============================================================
    // 模式切换
    // ============================================================

    private fun switchToPlayback(firstTime: Boolean = false) {
        if (mMode == Mode.PLAYBACK && !firstTime) return
        if (mAlgoSession?.isRecording() == true) {
            Toast.makeText(this, "请先停止录制", Toast.LENGTH_SHORT).show()
            return
        }

        releaseRecordMode()

        mMode = Mode.PLAYBACK
        mTabPlayback.isSelected = true
        mTabRecord.isSelected = false
        mPlaybackPanel.visibility = View.VISIBLE
        mRecordPanel.visibility = View.GONE
        mPlaybackSurface.visibility = View.VISIBLE
        mRecordSurface.visibility = View.GONE
        mOverlay.visibility = View.GONE
        mRecordResultPanel.visibility = View.GONE
        mResultPanel.reset()
        // 回放双栏：左=录制结果，右=当前算法
        mRecordedPanel.visibility = View.VISIBLE
        mLivePanel.visibility = View.VISIBLE

        refreshSessionList()
    }

    private fun switchToRecord() {
        if (mMode == Mode.RECORD) return

        releasePlayback()

        mMode = Mode.RECORD
        mTabPlayback.isSelected = false
        mTabRecord.isSelected = true
        mPlaybackPanel.visibility = View.GONE
        mRecordPanel.visibility = View.VISIBLE
        mPlaybackSurface.visibility = View.GONE
        mRecordSurface.visibility = View.VISIBLE
        mOverlay.visibility = View.VISIBLE
        mRecordResultPanel.visibility = View.VISIBLE
        mRecordedPanel.visibility = View.GONE
        mLivePanel.visibility = View.GONE

        startRecordPreview()
    }

    // ============================================================
    // 播放模式实现
    // ============================================================

    private var sessionsCache: List<File> = emptyList()

    /** 当前已打开的会话目录（Spinner 回调与显式调用去重用）。 */
    private var mCurrentSessionDir: File? = null

    /** 刷新录像列表（时间倒序）。 */
    private fun refreshSessionList() {
        sessionsCache = mRepository.listSessions()
        val names = sessionsCache.map { it.name }.toMutableList()
        if (names.isEmpty()) {
            names.add("（无录像）")
            mStatusText.text = "暂无录像，切换到「录制」模式开始录制"
        } else {
            mStatusText.text = "共 ${names.size} 个录像"
        }

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        mSessionSpinner.adapter = adapter

        if (sessionsCache.isNotEmpty()) {
            openSession(sessionsCache[0])
        }
    }

    /** 打开一个录像会话并开始播放。 */
    private fun openSession(dir: File) {
        // 同一会话已打开且有效：直接复用，避免重复 acquire / 重建解码线程
        if (dir == mCurrentSessionDir && mReader != null) return

        releasePlayback()

        val session = RecordingSession(dir)
        if (!session.openForRead()) {
            mStatusText.text = "打开失败：${dir.name}"
            Log.e(TAG, "openSession failed: ${dir.name}")
            return
        }

        val meta = session.meta()
        if (meta == null) {
            mStatusText.text = "meta.json 无效"
            session.closeRead()
            return
        }
        // 帧字节数必须与宽高一致，否则池槽尺寸不对 → pollInto 恒失败 → 永久黑屏且无提示
        if (meta.frameBytes != meta.width * meta.height * 3) {
            mStatusText.text =
                "录像元信息异常：frameBytes(${meta.frameBytes}) ≠ ${meta.width}x${meta.height}x3"
            Log.e(TAG, "openSession bad meta: ${dir.name} $meta")
            session.closeRead()
            return
        }

        mReader = session
        mCurrentSessionDir = dir
        val pool = FramePool(POOL_DEPTH, meta.frameBytes)
        mPool = pool

        val decoder = FramePreDecoder(session, pool)
        mDecoder = decoder
        decoder.startDecoding(0)

        val clock = PlaybackClock(session, pool, decoder)
        mClock = clock
        clock.attach()
        clock.onFrameChanged = { index, resultLine ->
            runOnUiThread { onPlaybackFrame(index, resultLine, meta.frameCount) }
        }
        clock.onStateChanged = { state ->
            runOnUiThread {
                mPlayBtn.text = if (state == PlaybackClock.State.PLAYING) "暂停" else "播放"
            }
        }

        // 渲染器切换数据源（renderer 已在 bindViews 装配，不能重复 setRenderer）
        mPlaybackRenderer?.setSource(pool, meta.width, meta.height)

        // 当前算法重跑：同一份录像帧喂给共享算法会话，右栏展示其实时返回
        mFrameW = meta.width
        mFrameH = meta.height
        mCalibState = meta.eyeMouthCalib
        startPlaybackAlgo(meta.frameBytes, meta.eyeMouthCalib)

        mSeekBar.max = (meta.frameCount - 1).coerceAtLeast(0)
        mStatusText.text = "${dir.name}  ${meta.width}×${meta.height}  ${meta.frameCount} 帧"

        // 等算法就绪再开播：眼嘴校准轨迹必须从录制首帧开始复现；
        // 超时（模型异常）则先播，右栏稍后跟上。
        mPendingAutoPlay = true
        mUserSeeked = false
        val token = ++mSessionToken
        mHandler.postDelayed({
            // 会话已切换：旧定时器不得消费新会话的 mPendingAutoPlay
            if (token != mSessionToken) return@postDelayed
            autoPlayIfPending()
        }, ALGO_READY_TIMEOUT_MS)
    }

    /**
     * 算法就绪（或超时）后开始播放。
     *
     * 算法可用时进入**算法驱动**：先把第 0 帧送进算法，结果回来后画面与两栏一起
     * 切到第 0 帧，再推进第 1 帧 —— 保证「画面 / 左栏 / 右栏」三者同帧，且眼嘴校准
     * 滑动窗口逐帧演化，与录制时完全一致（开合度可复现）。
     *
     * 算法不可用或首帧超时则退回时钟驱动（画面照常走，右栏稍后跟上）。
     */
    private fun autoPlayIfPending() {
        if (!mPendingAutoPlay) return
        mPendingAutoPlay = false
        val clock = mClock ?: return

        if (mUserSeeked) {
            // 用户已手动拖过进度条/单步：尊重当前位置，不要拉回第 0 帧。
            // 走时钟驱动（右栏按当前帧追赶），避免打断用户定位。
            mAlgoDriven = false
            clock.driverControlled = false
            clock.play()
            val cur = clock.currentIndex()
            onPlaybackFrame(cur, mReader?.resultLineAt(cur), clock.frameCount())
            Log.i(TAG, "autoplay: user seeked, clock-driven from #$cur")
            return
        }

        if (clock.state() != PlaybackClock.State.IDLE) {
            // 用户已手动开播：先停住并回到起点，下面统一按算法驱动接管
            // （先置 driverControlled，避免 seekTo 里又按时间戳自动推进）
            clock.driverControlled = true
            clock.seekTo(0)
            clock.pause()
        }

        if (mPlaybackAlgo == null) {
            // 算法不可用：退回时钟驱动，直接开播，左栏跟随录像结果
            mAlgoDriven = false
            clock.driverControlled = false
            clock.play()
            onPlaybackFrame(0, mReader?.resultLineAt(0), clock.frameCount())
            Log.i(TAG, "autoplay: clock-driven (algo unavailable)")
            return
        }

        // 算法驱动：第 0 帧先进算法，结果回来后才切画面并推进下一帧
        mAlgoDriven = true
        clock.driverControlled = true
        mStartAfterFirstResult = true
        // 从头播：由校准器自身逐帧演化（不用录制基准）
        mUseRecordedBaseline = false
        mPlaybackAlgo?.setExternalBaseline(null)
        clock.markState(PlaybackClock.State.PLAYING)
        mPool?.requestIndex = 0
        submitAlgoFrame(0)
        Log.i(TAG, "autoplay: algo-driven, submit #0")

        // 兜底：首帧结果迟迟不来（解码异常等）则退回时钟驱动，避免画面卡死
        val token = mSessionToken
        mHandler.postDelayed({
            if (token != mSessionToken) return@postDelayed
            if (mStartAfterFirstResult) {
                mStartAfterFirstResult = false
                Log.w(TAG, "first-frame result timeout, fallback to clock-driven")
                mAlgoDriven = false
                mClock?.driverControlled = false
                mClock?.play()
            }
        }, ALGO_FIRST_FRAME_TIMEOUT_MS)
    }

    private fun onPlaybackFrame(index: Int, resultLine: String?, total: Int) {
        mSeekBar.progress = index
        val ms = mClock?.positionMs() ?: 0
        mPositionText.text = "${fmtMs(ms)} / ${fmtMs(mClock?.durationMs() ?: 0)}  (${index + 1}/$total)"

        mOverlay.clearFaces()

        if (mPlaybackAlgo == null) {
            // 算法未就绪（模型加载中）：左栏先跟随时钟，右栏保持空
            renderRecordedPanel(resultLine)
            clearLivePanel()
            updatePanelTitles(-1)
        }

        // 算法驱动下的 seek（顺序播放不会走这里）：
        // - 回到起点（重播 / seek 到 0）：恢复首帧快照，继续由算法自身逐帧演化
        // - seek 到中间帧：校准器滑动窗口状态无法回退，改用该帧的录制基准
        if (mAlgoDriven) {
            if (index == 0) {
                mUseRecordedBaseline = false
                if (!mAlgoBusy) {
                    mPlaybackAlgo?.algorithm()?.restoreEyeMouthCalibration(mCalibState)
                    Log.i(TAG, "seek to 0: restore calib snapshot, back to evolved baseline")
                }
            } else {
                mUseRecordedBaseline = true
                Log.i(TAG, "seek to #$index: use recorded baseline")
            }
        }

        // 提交该帧；左右两栏在结果回来时按**同一帧号**一起刷新
        submitAlgoFrame(index)
    }

    /**
     * 算法结果回调（UI 线程）。
     *
     * 算法驱动播放：第 i 帧结果回来时，**画面 + 左栏（录制结果）+ 右栏（当前算法）**
     * 一起切到第 i 帧，随后才提交第 i+1 帧。三者严格同帧，且算法逐帧演化
     * （眼嘴校准滑动窗口）与录制时一致，开合度可复现。
     *
     * @param fatigueLevel 该帧的疲劳等级（算法线程快照，不是全局最新值）
     * @param behaviorClass 该帧的时序确认行为（算法线程快照）
     */
    private fun onLiveResult(
        index: Int,
        result: IFaceIDAlgorithm.FaceIDResult,
        fatigueLevel: Int,
        behaviorClass: Int
    ) {
        if (index < 0) return

        mLastLiveIndex = index
        val line = mReader?.resultLineAt(index)

        if (mAlgoDriven) {
            // 画面切到该帧（渲染器读 pool.requestIndex），与两栏同步
            mPool?.requestIndex = index
            mClock?.syncPosition(index)
            mSeekBar.progress = index
            val ms = mClock?.positionMs() ?: 0
            mPositionText.text = "${fmtMs(ms)} / ${fmtMs(mClock?.durationMs() ?: 0)}  " +
                    "(${index + 1}/${mClock?.frameCount() ?: 0})"
            mOverlay.clearFaces()
        }

        renderRecordedPanel(line)
        renderLivePanel(result, fatigueLevel, behaviorClass)
        updatePanelTitles(index)

        // 对齐日志：同一帧号下录制值与当前算法值（每 5 帧一次，便于现场核对）
        if (index % 5 == 0) {
            val o = line?.let {
                try {
                    org.json.JSONObject(it)
                } catch (_: Exception) {
                    null
                }
            }
            Log.i(
                TAG,
                "align #$index req=${mPool?.requestIndex} driven=$mAlgoDriven " +
                        "rec[conf=${o?.optDouble("conf", -1.0)} " +
                        "mouth=${o?.optDouble("mouthRatio", -1.0)} beh=${o?.optInt("beh", -1)} " +
                        "raw=${o?.optInt("behRaw", -1)} fatigue=${o?.optInt("fatigue", -1)}] " +
                        "live[conf=${result.confidence} " +
                        "mouth=${result.mouthOpenRatio} beh=$behaviorClass fatigue=$fatigueLevel]"
            )
        }

        // 首帧门控解除（算法驱动下不再需要 play()，时钟由结果推进）
        if (mStartAfterFirstResult && index == 0) {
            mStartAfterFirstResult = false
        }

        if (mAlgoDriven) {
            // 算法驱动：仅播放中才推进下一帧（暂停后由用户操作触发）
            if (mClock?.state() == PlaybackClock.State.PLAYING) {
                val next = index + 1
                val total = mClock?.frameCount() ?: 0
                if (next < total) {
                    submitAlgoFrame(next)
                } else {
                    mClock?.markState(PlaybackClock.State.ENDED)
                    Log.i(TAG, "playback ended at #$index")
                }
            }
        } else {
            // 时钟驱动（算法不可用 / 首帧超时兜底）：追赶当前帧，面板最终与画面同帧
            val current = mClock?.currentIndex() ?: -1
            if (current >= 0 && current != index) submitAlgoFrame(current)
        }
    }

    /** 两侧标题带上当前对齐的帧号。 */
    private fun updatePanelTitles(index: Int) {
        val suffix = if (index >= 0) "  #$index" else ""
        mRecTitle.text = getString(R.string.playback_panel_recorded) + suffix
        mLiveTitle.text = getString(R.string.playback_panel_live) + suffix
    }

    // ============================================================
    // 回放双栏：左 = 录制结果（results.jsonl），右 = 当前算法返回
    // ============================================================

    /** 左栏：解析录制时写入的结果行（每项一行）。 */
    private fun renderRecordedPanel(line: String?) {
        val o = line?.let {
            try {
                org.json.JSONObject(it)
            } catch (_: Exception) {
                null
            }
        }
        if (o == null) {
            clearRecordedPanel()
            return
        }
        mRecRows[ROW_FACE].text = "识别：${faceName(o.optString("faceId", ""))}"
        mRecRows[ROW_SIM].text = "相似度：${fmtPct(o.optDouble("sim", -1.0).toFloat())}"
        mRecRows[ROW_CONF].text = "置信度：${fmtPct(o.optDouble("conf", 0.0).toFloat())}"
        mRecRows[ROW_EYE].text = "眼睛：${eyeText(o.optInt("eyeOpen", 0) == 1)}"
        mRecRows[ROW_MOUTH].text = "嘴巴：${mouthText(o.optInt("mouthOpen", 0) == 1)}" +
                "  开合度 ${fmtRatio(o.optDouble("mouthRatio", -1.0).toFloat())}"
        mRecRows[ROW_FATIGUE].text = "疲劳：${fatigueName(o.optInt("fatigue", 0))}"
        mRecRows[ROW_BEHAVIOR].text = "行为：${behaviorName(o.optInt("beh", 0))}"
        val zone = o.optInt("zone", -1)
        mRecRows[ROW_DISTRACT].text = "分心：${if (o.optInt("distract", 0) == 1) "分心" else "专注"}" +
                "  点位：${if (zone > 0) "点$zone" else "-"}"
    }

    private fun clearRecordedPanel() {
        mRecRows[ROW_FACE].text = "识别：--"
        mRecRows[ROW_SIM].text = "相似度：--"
        mRecRows[ROW_CONF].text = "置信度：--"
        mRecRows[ROW_EYE].text = "眼睛：--"
        mRecRows[ROW_MOUTH].text = "嘴巴：--"
        mRecRows[ROW_FATIGUE].text = "疲劳：--"
        mRecRows[ROW_BEHAVIOR].text = "行为：--"
        mRecRows[ROW_DISTRACT].text = "分心：--"
    }

    /** 重新挂接算法结果回调（AlgoSession 的回调是全局单例，可能被其他页面改写）。 */
    private fun attachPlaybackCallback() {
        val algo = mPlaybackAlgo ?: return
        // 回调被改写期间可能丢失过一帧结果：超时后复位占用标记避免永久卡住。
        // 但若该帧**仍在算**（刚提交不久）就不能复位：mAlgoFrame 是单缓冲，
        // 复位后再次 submitAlgoFrame 会覆盖算法线程正在读的数组，结果与帧错位。
        // 也**不清** mAlgoPendingIndex —— 若该帧结果随后回来，仍要靠它拿到正确帧号。
        val busyTooLong = mAlgoBusy &&
                SystemClock.uptimeMillis() - mAlgoSubmitAtMs > ALGO_BUSY_STALE_MS
        if (!mAlgoBusy || busyTooLong) {
            if (busyTooLong) Log.w(TAG, "algo busy stale, reset (no result for ${ALGO_BUSY_STALE_MS}ms)")
            mAlgoBusy = false
        }
        algo.setResultCallback { result ->
            // 推理已结束（processFrame 已返回），可安全复用帧缓冲
            val index = mAlgoPendingIndex
            val gen = mAlgoPendingGeneration
            mAlgoPendingIndex = -1
            mAlgoBusy = false
            // 本帧时序快照：feedTimingModules(result) 已在本回调之前执行，
            // 此刻 lastFatigueOutput / lastBehaviorClass 就是第 index 帧的判定，
            // 不能留到 UI 线程再读（那时可能已被下一帧覆盖）
            val fatigue = algo.lastFatigueOutput?.level?.ordinal ?: 0
            val beh = algo.lastBehaviorClass
            val curGen = mClock?.seekSerial ?: 0
            if (gen != curGen) {
                // seek 之后才回来的旧帧结果：丢弃画面/面板更新，改提交当前目标帧
                Log.i(TAG, "drop stale result #$index (gen=$gen, cur=$curGen)")
                runOnUiThread { submitAlgoFrame(mClock?.currentIndex() ?: 0) }
                return@setResultCallback
            }
            runOnUiThread { onLiveResult(index, result, fatigue, beh) }
        }
    }

    /**
     * 右栏：获取当前算法会话（回放模式独立于录制模式，二者互斥）。
     *
     * @param calibState 录制首帧前的眼嘴校准状态；非空时在 acquire（内部会 reset）之后恢复，
     *                   使同一帧的 eyeOpenRatio/mouthOpenRatio 与录制时同基准。
     */
    private fun startPlaybackAlgo(frameBytes: Int, calibState: FloatArray? = null) {
        val buf = ByteArray(frameBytes)
        mAlgoFrame = buf
        mAlgoBusy = false
        mPlaybackAlgo = null

        // 首次 acquire 会加载模型（秒级）：放后台线程，避免阻塞首帧渲染与 UI
        Thread({
            try {
                val algo = AlgoSession.get().acquire(applicationContext, RECORD_FLAG)
                runOnUiThread {
                    if (mAlgoFrame === buf) {
                        // acquire 内部 setFlagAndReset 会清空校准器，这里恢复录制时基准
                        algo.algorithm().restoreEyeMouthCalibration(calibState)
                        // 诊断：标记回放模式，日志里与录制（REC）逐帧对比 aperture / 基准
                        algo.setDiagTag("PLAY")
                        // 进入录像时钟域前清空时序状态机：它们是进程级常驻的，
                        // 残留的 nanoTime 量级计时（levelEnterMs / candidateSinceMs / events）
                        // 与录像 t（从 0 开始）不同域，会导致疲劳等级卡死、闭眼次数虚高。
                        algo.resetTimingModules()
                        mPlaybackAlgo = algo
                        attachPlaybackCallback()
                        Log.i(
                            TAG,
                            "playback algo ready, refCount=${algo.refCount()}, " +
                                    "calib=${calibState?.size ?: 0}"
                        )

                        // 就绪即开播（若仍在等待）；超时后才就绪则回到起点补齐校准轨迹
                        // （用户已手动定位时不抢位置）
                        autoPlayIfPending()
                        if (mLastLiveIndex < 0 && !mUserSeeked) {
                            val cur = mClock?.currentIndex() ?: 0
                            if (cur > 0) mClock?.seekTo(0)
                        }
                    } else {
                        // 会话已切换或页面已释放，归还引用
                        algo.release()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "startPlaybackAlgo failed", e)
                // 算法不可用：不阻塞播放，左栏照常跟随录像结果
                runOnUiThread { autoPlayIfPending() }
            }
        }, "playback-algo-init").start()
    }

    /**
     * 把指定帧拷入算法缓冲并提交；上一帧未处理完则跳过（避免结果与帧错位）。
     *
     * 暂停/seek 时没有后续帧回调，若该帧尚未解压好则定时重试。
     */
    private fun submitAlgoFrame(index: Int, retry: Int = 0) {
        val algo = mPlaybackAlgo ?: return
        val pool = mPool ?: return
        val buf = mAlgoFrame ?: return
        if (mAlgoBusy || mFrameW <= 0 || mFrameH <= 0) return

        mPendingSubmitIndex = index
        if (!pool.copyInto(index, buf)) {
            // 帧还没解压好：算法驱动下时钟不会自动推进，必须主动重试
            if (retry < 20) {
                mHandler.postDelayed({
                    if (!mAlgoBusy && mPendingSubmitIndex == index) {
                        submitAlgoFrame(index, retry + 1)
                    }
                }, 50)
            } else {
                // 该帧迟迟解不出来（预解码已跳过该帧 / 读盘异常）：跳过它继续算法驱动。
                // 不能退回时钟驱动——那样整段会变成跳帧播放，校准轨迹彻底对不上。
                val total = mClock?.frameCount() ?: 0
                val next = index + 1
                if (mAlgoDriven && mClock?.state() == PlaybackClock.State.PLAYING && next < total) {
                    Log.w(TAG, "submit #$index give up: skip to #$next")
                    submitAlgoFrame(next)
                } else {
                    Log.w(TAG, "submit #$index give up")
                }
            }
            return
        }

        // 顺序播放：清空外部基准，由校准器自身演化；
        // seek 到中间帧后：用该帧录制时的基准归一化
        algo.setExternalBaseline(
            if (mUseRecordedBaseline) mReader?.baselineAt(index) else null
        )

        // 时序判定时钟用**录像帧时间戳**：行为/疲劳的 2s 确认按录像时间轴重演。
        // 否则回放的单帧周期（解码 + 算法 + UI 往返）比录制时长，同样的 2000ms
        // 只对应更少的帧，回放会在更小的帧号上提前确认（与录制结果错位）。
        val frameT = mReader?.indexAt(index)?.t?.toLong() ?: -1L
        if (frameT < 0L && index % 50 == 0) {
            // 时间戳异常（index.bin 损坏）：会静默回退到墙钟，时钟域在同一段回放中跳变，
            // 状态机行为不可预期——打日志便于现场定位。
            Log.w(TAG, "bad frame timestamp at #$index: $frameT, fallback to wall clock")
        }
        algo.frameClockMs = frameT

        mAlgoBusy = true
        mAlgoSubmitAtMs = SystemClock.uptimeMillis()
        mAlgoPendingIndex = index
        mAlgoPendingGeneration = mClock?.seekSerial ?: 0
        algo.frameProcessor().submitFrame(buf, mFrameW, mFrameH)
    }

    /**
     * 右栏：渲染当前算法对同一帧的实时返回（每项一行）。
     *
     * @param fatigueLevel 该帧疲劳等级（随 result 一起快照，不用全局最新值）
     * @param behaviorClass 该帧时序确认行为（随 result 一起快照）
     */
    private fun renderLivePanel(
        result: IFaceIDAlgorithm.FaceIDResult,
        fatigueLevel: Int,
        behaviorClass: Int
    ) {
        mLiveRows[ROW_FACE].text = "识别：${faceName(result.faceId)}"
        mLiveRows[ROW_SIM].text = "相似度：${fmtPct(result.matchSimilarity)}"
        mLiveRows[ROW_CONF].text = "置信度：${fmtPct(result.confidence)}"
        mLiveRows[ROW_EYE].text = "眼睛：${eyeText(result.eyeOpen)}"
        mLiveRows[ROW_MOUTH].text =
            "嘴巴：${mouthText(result.mouthOpen)}  开合度 ${fmtRatio(result.mouthOpenRatio)}"
        mLiveRows[ROW_FATIGUE].text = "疲劳：${fatigueName(fatigueLevel)}"
        mLiveRows[ROW_BEHAVIOR].text = "行为：${behaviorName(behaviorClass)}"
        val zone = result.zoneId.toInt()
        mLiveRows[ROW_DISTRACT].text =
            "分心：${if (result.gazeDistracted >= 0.5f) "分心" else "专注"}" +
                    "  点位：${if (zone > 0) "点$zone" else "-"}"
    }

    private fun clearLivePanel() {
        mLiveRows[ROW_FACE].text = "识别：--"
        mLiveRows[ROW_SIM].text = "相似度：--"
        mLiveRows[ROW_CONF].text = "置信度：--"
        mLiveRows[ROW_EYE].text = "眼睛：--"
        mLiveRows[ROW_MOUTH].text = "嘴巴：--"
        mLiveRows[ROW_FATIGUE].text = "疲劳：--"
        mLiveRows[ROW_BEHAVIOR].text = "行为：--"
        mLiveRows[ROW_DISTRACT].text = "分心：--"
    }

    // ---- 公共格式化（两侧同口径） ----

    private fun faceName(faceId: String): String = when (faceId) {
        "" -> "无人脸"
        "detected" -> "检测到人脸"
        "spoof" -> "疑似假脸"
        "unregistered" -> "未录入"
        else -> faceId
    }

    private fun eyeText(open: Boolean): String =
        getString(if (open) R.string.fusion_eye_open else R.string.fusion_eye_closed)

    private fun mouthText(open: Boolean): String =
        getString(if (open) R.string.fusion_mouth_open else R.string.fusion_mouth_closed)

    private fun fatigueName(level: Int): String = when (level) {
        1 -> "轻度"
        2 -> "中度"
        3 -> "重度"
        else -> "正常"
    }

    private fun behaviorName(beh: Int): String = when (beh) {
        1 -> "抽烟"
        2 -> "打电话"
        else -> "正常"
    }

    /** 开合度：无效值（NaN/负数）显示 --。 */
    private fun fmtRatio(v: Float): String =
        if (v.isFinite() && v >= 0f) String.format("%.2f", v) else "--"

    private fun deleteCurrentSession() {
        val dir = mReader?.dir ?: return
        releasePlayback()
        if (mRepository.delete(dir)) {
            Toast.makeText(this, "已删除 ${dir.name}", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "删除失败：${dir.name}", Toast.LENGTH_SHORT).show()
            Log.w(TAG, "delete session failed: ${dir.name}")
        }
        refreshSessionList()
    }

    private fun releasePlayback() {
        // 让本会话遗留的 postDelayed 全部失效
        mSessionToken++
        mClock?.release()
        mClock = null
        mDecoder?.stopDecoding()
        mDecoder = null
        mPool?.clear()
        mPool = null
        mPlaybackRenderer?.clearSource()
        mReader?.closeRead()
        mReader = null
        mCurrentSessionDir = null
        mOverlay.clearFaces()

        // 释放回放模式下的算法会话（与录制模式互斥）
        mPlaybackAlgo?.setResultCallback(null)
        mPlaybackAlgo?.setDiagTag("")
        mPlaybackAlgo?.setExternalBaseline(null)
        // 复位帧时钟：否则后续实时/录制模式会沿用录像时间戳做时序判定
        mPlaybackAlgo?.frameClockMs = -1L
        // 离开录像时钟域前清空时序状态机：否则残留的录像 t（几万）与实时的
        // nanoTime（~1e10）相减会得到巨大正数，切回实时瞬间误判疲劳升级/退出。
        mPlaybackAlgo?.resetTimingModules()
        mPlaybackAlgo?.release()
        mPlaybackAlgo = null
        mAlgoFrame = null
        mAlgoBusy = false
        mAlgoPendingIndex = -1
        mLastLiveIndex = -1
        mPendingAutoPlay = false
        mStartAfterFirstResult = false
        mAlgoDriven = false
        mCalibState = null
        mPendingSubmitIndex = -1
        mAlgoPendingGeneration = 0
        mAlgoSubmitAtMs = 0L
        mUseRecordedBaseline = false
        mUserSeeked = false
        clearRecordedPanel()
        clearLivePanel()
        updatePanelTitles(-1)
    }

    // ============================================================
    // 录制模式实现
    // ============================================================

    private fun startRecordPreview() {
        try {
            val algo = AlgoSession.get().acquire(applicationContext, RECORD_FLAG)
            algo.setRecordingRoot(recordingRoot())
            mAlgoSession = algo

            val frame = FrameSession.get(::readFrame)
            // 录制模式使用独立的 record_surface（setRenderer 只能调用一次，
            // 二次进入录制模式时不可重复配置，否则抛 IllegalStateException）
            if (!mRecordRendererSet) {
                frame.configureSurface(mRecordSurface, mOverlay)
                mRecordRendererSet = true
            }
            frame.acquire(algo.frameProcessor()) { true }
            mFrameSession = frame

            // 分心信号链路：与融合监测页一致（头姿射线判定，不用 SDK gazeDistracted）
            val hub = BusHub()
            mDispatcher = SignalDispatcher(
                hub = hub,
                publisher = BusPublisher(hub),
                headRayDetector = HeadRayZoneDetector(),
                initialSource = DistractionSourceStore.load(this)
            )

            algo.setResultCallback { result ->
                mDispatcher?.processAlgorithmResult(result)
                runOnUiThread { onRecordResult(result) }
            }

            if (!frame.open()) {
                Log.e(TAG, "open camera failed")
                mRecordInfo.text = "相机打开失败"
            } else {
                mRecordInfo.text = "相机已就绪，点击开始录制"
            }
            mRecordBtn.text = "● 开始录制"
        } catch (e: Exception) {
            Log.e(TAG, "startRecordPreview failed", e)
            mRecordInfo.text = "初始化失败：${e.message}"
        }
    }

    private fun onRecordResult(result: IFaceIDAlgorithm.FaceIDResult) {
        val algo = mAlgoSession ?: return

        // 结果条目：与融合监测页共用同一布局与渲染口径（识别/疲劳/眼嘴/分心/视线/行为）
        mResultPanel.render(result, algo, mDispatcher)

        val faceId = result.faceId
        val name = when (faceId) {
            "" -> "无人脸"
            "unregistered" -> "未录入"
            "detected" -> "检测到人脸"
            "spoof" -> "疑似假脸"
            else -> faceId
        }
        val recording = algo.isRecording()
        val recText = if (recording) "● 录制中" else "未录制"
        mRecordInfo.text = "$recText  |  $name  相似度 ${fmtPct(result.matchSimilarity)}"
    }

    private fun startRecording() {
        val algo = mAlgoSession ?: return
        if (algo.startRecording()) {
            mRecordBtn.text = "■ 停止录制"
            mRecordInfo.text = "● 录制中"
            Toast.makeText(this, "开始录制", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "开始录制失败（检查存储空间）", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRecordingIfNeeded() {
        val algo = mAlgoSession ?: return
        if (!algo.isRecording()) return
        val summary = algo.stopRecording()
        mRecordBtn.text = "● 开始录制"
        if (summary != null) {
            mRecordInfo.text = "已保存 ${summary.frameCount} 帧 / ${fmtMs(summary.durationMs)}"
            Toast.makeText(this, "已保存 ${summary.frameCount} 帧", Toast.LENGTH_SHORT).show()
        } else {
            mRecordInfo.text = "录制时间过短，已丢弃"
        }
    }

    private fun releaseRecordMode() {
        stopRecordingIfNeeded()
        mFrameSession?.let {
            it.release()
        }
        mFrameSession = null
        mDispatcher?.close()
        mDispatcher = null
        mAlgoSession?.setResultCallback(null)
        // acquire 的引用必须归还：否则 refCount 只增不减，
        // 切到播放页后 acquire 会得到 refCount=2（录制残留 + 播放）
        mAlgoSession?.release()
        mAlgoSession = null
    }

    // ============================================================
    // 工具
    // ============================================================

    private fun recordingRoot(): File = File(filesDir, "recordings")

    private fun readFrame(hwBuffer: HardwareBuffer, width: Int, height: Int, out: ByteArray): Boolean =
        NativeFrameReader.readHardwareBufferRgb(hwBuffer, width, height, out)

    private fun fmtMs(ms: Long): String {
        val s = ms / 1000
        return String.format("%02d:%02d", s / 60, s % 60)
    }

    private fun fmtPct(v: Float): String =
        if (v >= 0f) String.format("%.1f%%", v * 100) else "--"
}
