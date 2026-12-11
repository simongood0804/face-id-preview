package com.skyworth.faceid.recording

import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * 播放时钟（FACEP-020 §5.5）：按 `index.bin` 的真实时间戳推进帧号。
 *
 * 播放路径只负责"什么时候播第几帧"，帧数据由 [FramePool] 提前备好，**无解压开销**。
 *
 * 使用真实时间戳（而非固定 100ms）的原因：算法节拍可能波动（8~11fps），
 * 按 `t` 差值调度可避免快放/慢放。
 */
class PlaybackClock(
    private val session: RecordingSession,
    private val pool: FramePool,
    private val decoder: FramePreDecoder
) {

    companion object {
        private const val TAG = "PlaybackClock"
    }

    enum class State { IDLE, PLAYING, PAUSED, ENDED }

    /** 帧切换回调（主线程）：参数为当前帧号与对应结果行（可能为 null）。 */
    var onFrameChanged: ((index: Int, resultLine: String?) -> Unit)? = null

    /** 状态变化回调（主线程）。 */
    var onStateChanged: ((State) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var mState = State.IDLE
    @Volatile private var mSpeed = 1.0f
    private var mIndex = 0
    private var mCount = 0

    /** 总时长缓存：原来每帧都重读最后一帧索引（进度文本一帧调两次）。 */
    private var mDurationMs = 0L

    /**
     * 外部驱动模式（算法驱动播放）。
     *
     * 为 `true` 时 [play] / [seekTo] 不再按时间戳自动调度下一帧，
     * 帧推进完全由外部（回放页在收到第 i 帧算法结果后）控制，
     * 从而保证「画面 + 左栏 + 右栏」三者严格同帧。
     */
    @Volatile var driverControlled = false

    /**
     * seek 代次：**每次 [seekTo] 自增**（自动推进的帧切换不会改它）。
     *
     * 回放页用它丢弃"seek 之前提交、seek 之后才回来"的过期算法结果。
     * 注意不能放在帧切换回调里自增——时钟驱动下每帧都会触发，会把所有结果都判成过期。
     */
    @Volatile var seekSerial = 0
        private set

    /** 初始化（打开会话后调用一次）。 */
    fun attach() {
        mCount = session.frameCount()
        mIndex = 0
        pool.requestIndex = 0
        mDurationMs = if (mCount > 0) (session.indexAt(mCount - 1)?.t ?: 0).toLong() else 0L
        setState(State.IDLE)
    }

    fun state(): State = mState

    fun currentIndex(): Int = mIndex

    /**
     * 外部驱动：仅同步当前帧号（用于 [positionMs] / [currentIndex]），
     * **不**改 `pool.requestIndex`、**不**触发 [onFrameChanged]。
     *
     * 算法驱动播放时，画面切帧由回放页在结果回来时显式设置 `pool.requestIndex`。
     */
    fun syncPosition(index: Int) {
        mIndex = index.coerceIn(0, maxOf(0, mCount - 1))
    }

    /** 外部驱动：显式标记播放状态（IDLE/PLAYING/PAUSED/ENDED）。 */
    fun markState(s: State) {
        setState(s)
    }

    fun frameCount(): Int = mCount

    fun speed(): Float = mSpeed

    /** 总时长（ms），取最后一帧时间戳（[attach] 时算好，避免每帧重复读索引）。 */
    fun durationMs(): Long = mDurationMs

    /** 当前位置（ms）。 */
    fun positionMs(): Long {
        if (mCount <= 0) return 0
        return (session.indexAt(mIndex)?.t ?: 0).toLong()
    }

    fun play() {
        if (mCount <= 0) return
        // 幂等：已播放中再调一次会额外 postDelayed 一个推进任务，导致速度翻倍
        if (mState == State.PLAYING) return
        if (mState == State.ENDED) seekTo(0)
        setState(State.PLAYING)
        scheduleNext()
    }

    fun pause() {
        if (mState == State.PLAYING) {
            handler.removeCallbacksAndMessages(null)
            setState(State.PAUSED)
        }
    }

    fun togglePlayPause() {
        if (mState == State.PLAYING) pause() else play()
    }

    fun setSpeed(s: Float) {
        mSpeed = s.coerceIn(0.25f, 4f)
        if (mState == State.PLAYING) {
            handler.removeCallbacksAndMessages(null)
            scheduleNext()
        }
    }

    /** 跳转到指定帧。 */
    fun seekTo(index: Int) {
        if (mCount <= 0) return
        handler.removeCallbacksAndMessages(null)
        seekSerial++
        val target = index.coerceIn(0, mCount - 1)
        mIndex = target
        pool.requestIndex = target
        decoder.seekTo(target)
        if (mState == State.ENDED) setState(State.PAUSED)
        notifyFrame(target)
        if (mState == State.PLAYING) scheduleNext()
    }

    /** 按毫秒位置跳转（进度条用）。 */
    fun seekToPositionMs(ms: Long) {
        if (mCount <= 0) return
        var lo = 0
        var hi = mCount - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            val t = session.indexAt(mid)?.t ?: 0
            if (t < ms) lo = mid + 1 else hi = mid
        }
        seekTo(lo)
    }

    /** 单步（正/负）。 */
    fun step(delta: Int) {
        seekTo(mIndex + delta)
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        mState = State.IDLE
        onFrameChanged = null
        onStateChanged = null
    }

    private fun scheduleNext() {
        if (mState != State.PLAYING) return
        // 算法驱动：帧推进由回放页在结果回调里控制，这里不按时间戳调度
        if (driverControlled) return
        val next = mIndex + 1
        if (next >= mCount) {
            setState(State.ENDED)
            return
        }
        val curT = session.indexAt(mIndex)?.t ?: 0
        val nextT = session.indexAt(next)?.t ?: (curT + 100)
        val delay = (((nextT - curT).coerceAtLeast(1)) / mSpeed).toLong()

        handler.postDelayed({
            if (mState != State.PLAYING) return@postDelayed
            mIndex = next
            pool.requestIndex = next
            notifyFrame(next)
            scheduleNext()
        }, delay)
    }

    private fun notifyFrame(index: Int) {
        val line = session.resultLineAt(index)
        onFrameChanged?.invoke(index, line)
    }

    private fun setState(s: State) {
        if (mState == s) return
        mState = s
        Log.d(TAG, "state -> $s (index=$mIndex/$mCount)")
        onStateChanged?.invoke(s)
    }
}
