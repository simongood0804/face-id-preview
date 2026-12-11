package com.skyworth.faceid.recording

import android.util.Log

/**
 * 预解压线程（FACEP-020 §5.2）：持续解压录像帧并填充 [FramePool]。
 *
 * 关键设计：
 * - 预解压速度（约 50fps）远高于播放消耗（10fps），池 0.2 秒内填满后大部分时间等待；
 * - **Delta 链维护**：保留上一帧解码结果作为下一帧的差分基准；
 * - **seek**：清空池并从最近的 KEY 帧重新解压（回溯代价见 §3.6）；
 * - 解压失败不中断线程，记录后跳到下一个 KEY 帧恢复。
 */
class FramePreDecoder(
    private val session: RecordingSession,
    private val pool: FramePool
) : Thread("FramePreDecoder") {

    companion object {
        private const val TAG = "FramePreDecoder"

        /** 池满时的等待间隔。 */
        private const val IDLE_SLEEP_MS = 20L

        /** 到达末尾后的等待间隔。 */
        private const val END_SLEEP_MS = 50L

        /** 连续解压失败的最大次数，超过后跳到下一个 KEY。 */
        private const val MAX_CONSECUTIVE_FAILURES = 3
    }

    private val frameBytes = session.meta()?.frameBytes ?: (1600 * 1300 * 2)

    /** 是否 raw 直存格式（v7 起）：无 delta 链、无 inflate、无 KEY 帧。 */
    private val rawMode: Boolean = session.meta()?.codec == RecordingSession.CODEC_NAME

    /** 压缩模式下的编解码器；raw 模式不创建（省约 12MB 缓冲）。 */
    private val codec: YuvFrameCodec? = if (rawMode) null else YuvFrameCodec(frameBytes)

    @Volatile private var mRunning = false
    @Volatile private var mSeekTarget = -1
    @Volatile private var mNextIndex = 0

    /** 页面不可见时暂停解码，避免后台持续读盘/分配帧缓冲。 */
    @Volatile private var mPaused = false

    /** 上一帧解码结果（Delta 基准），长度 frameBytes。 */
    private var mPrevFrame: ByteArray? = null
    private var mPrevIndex = -1

    private var mFailures = 0

    /** 是否已到达末尾（池中不再有新帧）。 */
    @Volatile var reachedEnd: Boolean = false
        private set

    init {
        priority = Thread.NORM_PRIORITY - 1
    }

    fun startDecoding(fromIndex: Int = 0) {
        mNextIndex = fromIndex
        mRunning = true
        start()
    }

    fun stopDecoding() {
        mRunning = false
        interrupt()
    }

    /** 暂停/恢复解码（页面 onPause/onResume）。暂停期间不读盘、不分配帧缓冲。 */
    fun pauseDecoding() {
        mPaused = true
    }

    fun resumeDecoding() {
        mPaused = false
    }

    /** 请求跳到指定帧：清空池，从最近 KEY 重新解压。 */
    fun seekTo(index: Int) {
        val count = session.frameCount()
        if (count <= 0) return
        mSeekTarget = index.coerceIn(0, count - 1)
        pool.clear()
        reachedEnd = false
    }

    override fun run() {
        while (mRunning) {
            try {
                // 0. 页面不可见：暂停期间不读盘、不分配帧缓冲
                if (mPaused) {
                    Thread.sleep(IDLE_SLEEP_MS)
                    continue
                }

                // 1. 处理 seek 请求
                val target = mSeekTarget
                if (target >= 0) {
                    mSeekTarget = -1
                    // raw 直存无 KEY 帧：直接定位到目标帧，无需回溯
                    val key = if (rawMode) target else findNearestKey(target)
                    mNextIndex = key
                    mPrevFrame = null
                    mPrevIndex = -1
                    mFailures = 0
                    reachedEnd = false
                    Log.i(TAG, "seek to $target -> key $key")
                }

                // 2. 后续帧已备够则等待
                //    注意用 readyAhead()（仅统计未消费帧）：用 size() 会把已播放的旧槽
                //    也算进去，池满后恒 >= capacity，解码线程将永久停摆（播放约 1 秒后冻结）。
                if (pool.readyAhead() >= pool.capacity()) {
                    Thread.sleep(IDLE_SLEEP_MS)
                    continue
                }

                // 3. 到达末尾
                if (mNextIndex >= session.frameCount()) {
                    reachedEnd = true
                    Thread.sleep(END_SLEEP_MS)
                    continue
                }

                // 4. 解压一帧
                val index = mNextIndex
                if (decodeOne(index)) {
                    mNextIndex = index + 1
                    mFailures = 0
                } else if (mNextIndex != index) {
                    // decodeOne 内部已重定位（delta 链断裂回溯到 KEY 帧）：
                    // 本轮不是失败，且**不能**再 ++，否则会跳过刚定位到的 KEY 帧
                    mFailures = 0
                } else {
                    mFailures++
                    if (mFailures >= MAX_CONSECUTIVE_FAILURES) {
                        if (rawMode) {
                            // raw 直存无 KEY 帧：跳过该帧继续，避免整段卡死
                            Log.w(TAG, "raw frame $mNextIndex failed, skip")
                            mNextIndex++
                            mFailures = 0
                        } else {
                            // 连续失败：跳到下一个 KEY 帧恢复
                            val recover = findNextKey(mNextIndex + 1)
                            Log.w(TAG, "decode failures at $mNextIndex, recover to key $recover")
                            mNextIndex = recover
                            mPrevFrame = null
                            mPrevIndex = -1
                            mFailures = 0
                            if (recover >= session.frameCount()) {
                                reachedEnd = true
                                Thread.sleep(END_SLEEP_MS)
                            }
                        }
                    } else {
                        Thread.sleep(20)
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                Log.e(TAG, "predecode loop error at $mNextIndex", e)
                try { Thread.sleep(100) } catch (_: InterruptedException) { break }
            }
        }
        codec?.release()
    }

    /** 解压第 index 帧并写入池。 */
    private fun decodeOne(index: Int): Boolean {
        val entry = session.indexAt(index) ?: return false

        // raw 直存（v7）：无 delta 链、无 inflate，直接读原始帧拷入池
        if (rawMode) {
            val payload = session.readPayload(entry) ?: return false
            if (payload.size < frameBytes) {
                Log.w(TAG, "raw frame $index short: ${payload.size} < $frameBytes")
                return false
            }
            val buf = pool.acquireForWrite(index) ?: return false
            return try {
                System.arraycopy(payload, 0, buf, 0, frameBytes)
                pool.commitWrite(buf)
                true
            } catch (e: Exception) {
                Log.w(TAG, "copy raw frame $index failed: ${e.message}")
                pool.abandonWrite(buf)
                false
            }
        }

        val codec = this.codec ?: return false
        val isKey = entry.isKey

        // DELTA 帧需要连续的前一帧
        if (!isKey && (mPrevIndex != index - 1 || mPrevFrame == null)) {
            // Delta 链断裂：回溯到最近 KEY（下一轮重新开始）。
            // 必须返回 false 且由调用方识别"已重定位"：若返回 true，外层会再 ++，
            // 把刚定位到的 KEY 帧跳过，导致下一轮又断裂、无限忙转（无 sleep）。
            val key = findNearestKey(index)
            Log.w(TAG, "delta chain broken at $index, rewind to key $key")
            mNextIndex = key
            mPrevFrame = null
            mPrevIndex = -1
            mFailures = 0
            return false
        }

        val payload = session.readPayload(entry) ?: return false
        val buf = pool.acquireForWrite(index) ?: return false

        return try {
            codec.decode(payload, payload.size, isKey, if (isKey) null else mPrevFrame, buf)
            pool.commitWrite(buf)

            // 保留一份作为下一帧 Delta 基准（池缓冲可能被复用，必须独立拷贝）
            mPrevFrame = buf.copyOf()
            mPrevIndex = index
            true
        } catch (e: Exception) {
            Log.w(TAG, "decode frame $index failed: ${e.message}")
            pool.abandonWrite(buf)
            false
        }
    }

    /** 往回找最近的 KEY 帧（含自身）。 */
    private fun findNearestKey(index: Int): Int {
        var i = index.coerceAtMost(session.frameCount() - 1)
        while (i > 0) {
            val e = session.indexAt(i) ?: return 0
            if (e.isKey) return i
            i--
        }
        return 0
    }

    /** 往后找下一个 KEY 帧。 */
    private fun findNextKey(from: Int): Int {
        val count = session.frameCount()
        var i = from
        while (i < count) {
            val e = session.indexAt(i) ?: return count
            if (e.isKey) return i
            i++
        }
        return count
    }
}
