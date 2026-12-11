package com.skyworth.faceid.recording

import android.util.Log
import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 录像总控（FACEP-020）。
 *
 * 职责：
 * - 录制生命周期（start / stop / 分段）
 * - 算法线程回调 [onAlgorithmFrame] 只做**非阻塞入队**，压缩与写盘在独立线程
 * - 队列溢出时丢帧并计数，绝不反压算法线程
 *
 * **挂载点**：必须由 `FrameProcessor.processLoop()` 在**算法推理后**回调，
 * 保证「录制帧 == 算法处理帧」（不变式 I3），且 `results.jsonl` 与该帧结果严格对应。
 */
class RecordingController(
    private val repository: RecordingRepository,
    private val frameWidth: Int = DEFAULT_WIDTH,
    private val frameHeight: Int = DEFAULT_HEIGHT
) {

    /**
     * 帧数据格式。
     *
     * 当前 `FrameProcessor` 传入的是 **RGB888**（native 已从 UYVY 转换），
     * 因此录像存的是 RGB888 原始帧（每帧 `w*h*3` 字节），回放时可直接投喂算法，
     * 与录制时投喂的数据**逐字节一致**（不变式 I1）。
     */
    enum class FrameFormat { RGB888, UYVY422 }

    companion object {
        private const val TAG = "Recording"

        const val DEFAULT_WIDTH = 1600
        const val DEFAULT_HEIGHT = 1300

        /**
         * 录像队列深度。
         *
         * raw 直存每帧 6.24MB，写盘约 60MB/s（接近实测 86MB/s 上限的 70%），
         * 队列 4 帧（约 0.4 秒）吸收不了 IO 抖动，实测 22 秒丢 5 帧。
         * 8 帧约 1 秒缓冲，内存代价 +25MB；丢帧越少，回放时校准器
         * 演化次数与录制越接近。
         */
        private const val QUEUE_DEPTH = 8

        /** 单段最长 120 秒。 */
        private const val SEGMENT_MAX_MS = 120_000L

        /**
         * 单段最大字节数：**6 GB**（硬上限）。
         *
         * raw 直存每帧 6.24MB，只靠 [SEGMENT_MAX_MS] 无法保证不超限
         * （算法 10fps 时 120 秒就有 7.5GB），所以两者取先到者分段。
         * 6GB ≈ 1030 帧 ≈ 8fps 下 129 秒。
         */
        private const val SEGMENT_MAX_BYTES = 6L * 1024 * 1024 * 1024

        /** 单段最短 2 秒（低于此值丢弃）。 */
        private const val SEGMENT_MIN_MS = 2_000L

        /** KEY 帧间隔（帧数）。 */
        private const val KEY_INTERVAL = 20

        /** 索引 flush 间隔。 */
        private const val FLUSH_INTERVAL_MS = 2_000L

        /** 停止时等待写入线程排空的最长时间。 */
        private const val STOP_JOIN_MS = 5_000L
    }

    /** 单帧待写记录。 */
    private class RecordFrame(
        val data: ByteArray,
        val result: IFaceIDAlgorithm.FaceIDResult,
        val confirmedBehavior: Int,
        /** 本帧原始行为类别（检测聚合后、未时序确认；-1=无效）。 */
        val rawBehavior: Int,
        val fatigueLevel: Int,
        val tsMs: Long,
        /** 本帧处理前的眼嘴校准状态（仅首帧需要，回放复现开合度用）。 */
        val calibState: FloatArray? = null,
        /** 本帧处理完成后的基准 `[eyeHigh, eyeLow, mouthHigh, mouthLow]`（seek 后使用）。 */
        val baseline: FloatArray? = null
    )

    /** 单帧字节数：RGB888 = w*h*3（FrameProcessor 传入的是 RGB，非 UYVY）。 */
    private val frameBytes = frameWidth * frameHeight * 3

    private val queue = ArrayBlockingQueue<RecordFrame>(QUEUE_DEPTH)

    @Volatile private var mRecording = false
    @Volatile private var mWriter: RecordingWriter? = null
    @Volatile private var mSession: RecordingSession? = null
    @Volatile private var mDropped = 0

    /** 最近一次停止的摘要。 */
    @Volatile var lastSummary: RecordingSummary? = null
        private set

    /** 录像结果摘要。 */
    data class RecordingSummary(
        val dir: File,
        val frameCount: Int,
        val durationMs: Long,
        val droppedFrames: Int,
        val totalBytes: Long
    )

    fun isRecording(): Boolean = mRecording

    /** 当前录制会话目录；未录制返回 null。 */
    fun currentSessionDir(): File? = mSession?.dir

    /**
     * 开始录制。
     *
     * @return 成功返回 true；已在录制或创建目录失败返回 false
     */
    @Synchronized
    fun startRecording(): Boolean {
        if (mRecording) return false

        // 容量淘汰（先腾空间再录）
        repository.evictIfNeeded()

        val dir = repository.createSessionDir() ?: run {
            Log.e(TAG, "createSessionDir failed")
            return false
        }

        val session = RecordingSession(dir)
        try {
            session.openForWrite(
                width = frameWidth,
                height = frameHeight,
                frameBytes = frameBytes,
                keyInterval = KEY_INTERVAL,
                startTimeMs = System.currentTimeMillis()
            )
        } catch (e: Exception) {
            Log.e(TAG, "openForWrite failed", e)
            return false
        }

        mSession = session
        mDropped = 0
        queue.clear()
        mRecording = true

        val writer = RecordingWriter(session, System.currentTimeMillis())
        mWriter = writer
        writer.start()

        Log.i(TAG, "startRecording: ${dir.name}")
        return true
    }

    /**
     * 停止录制。
     *
     * @return 摘要；未在录制返回 null
     */
    @Synchronized
    fun stopRecording(): RecordingSummary? {
        if (!mRecording) return null
        mRecording = false

        val writer = mWriter
        val session = mSession
        mWriter = null

        writer?.shutdown()
        try {
            writer?.join(STOP_JOIN_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        queue.clear()

        val summary = session?.let {
            val frames = it.writtenFrameCount()
            // 一致性校验：第 i 帧 ⟷ results.jsonl 第 i 行，数量必须相等
            val results = it.writtenResultCount()
            if (frames != results) {
                Log.e(
                    TAG,
                    "frame/result MISALIGNED: index=$frames results=$results " +
                            "(${it.dir.name}) —— 结果与帧已错位，回放对齐将不可信"
                )
            } else if (frames > 0) {
                Log.i(TAG, "frame/result aligned: $frames 帧 / $results 行")
            }
            // 用最后一帧时间戳估算时长（writer 已 join，数据已落盘）
            val duration = if (frames > 0) it.lastAppendedTMs.toLong() else 0L
            if (frames > 0 && duration < SEGMENT_MIN_MS) {
                // 太短，丢弃
                it.closeAbnormal()
                repository.delete(it.dir)
                Log.i(TAG, "discard short session ${it.dir.name} (${duration}ms)")
                null
            } else {
                it.close(mDropped, duration)
                RecordingSummary(it.dir, frames, duration, mDropped, it.totalBytes())
            }
        }

        mSession = null
        lastSummary = summary
        Log.i(TAG, "stopRecording: ${summary?.dir?.name} frames=${summary?.frameCount} " +
                "dur=${summary?.durationMs}ms drop=${summary?.droppedFrames}")
        return summary
    }

    /**
     * 算法线程回调（**必须非阻塞**）。
     *
     * 由 `FrameProcessor.processLoop()` 在算法推理后调用。
     * 内部做 `data.copyOf()` 防御性拷贝，然后尝试入队；队列满则丢帧计数。
     */
    fun onAlgorithmFrame(
        data: ByteArray,
        result: IFaceIDAlgorithm.FaceIDResult,
        confirmedBehavior: Int,
        rawBehavior: Int,
        fatigueLevel: Int,
        calibState: FloatArray? = null,
        baseline: FloatArray? = null
    ) {
        if (!mRecording) return
        if (data.size != frameBytes) {
            // 尺寸不符时整帧丢弃（不写 index/result），三元组仍保持逐帧对齐；
            // 计入丢帧数，保证 meta.droppedFrames 反映真实丢弃量
            mDropped++
            Log.w(TAG, "frame size mismatch: ${data.size} != $frameBytes, skip (total=$mDropped)")
            return
        }

        val copy = data.copyOf()
        val rec = RecordFrame(
            copy, result, confirmedBehavior, rawBehavior, fatigueLevel,
            System.currentTimeMillis(), calibState, baseline
        )
        if (!queue.offer(rec)) {
            mDropped++
            if (mDropped % 10 == 1) {
                Log.w(TAG, "queue full, drop frame (total=$mDropped)")
            }
        }
    }

    // ============================================================
    // 写入线程
    // ============================================================

    private inner class RecordingWriter(
        private val session: RecordingSession,
        private val startMs: Long
    ) : Thread("RecordingWriter") {

        @Volatile private var mRunning = true

        init {
            priority = Thread.NORM_PRIORITY - 1
        }

        fun shutdown() {
            mRunning = false
        }

        override fun run() {
            var frameIndex = 0
            var lastFlushMs = System.currentTimeMillis()

            try {
                while (mRunning || queue.isNotEmpty()) {
                    val rec = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue

                    val tMs = (rec.tsMs - startMs).toInt()

                    // 分段：时长或字节数任一超限即结束本段
                    if (tMs >= SEGMENT_MAX_MS) {
                        Log.i(TAG, "segment full at ${tMs}ms, stop")
                        break
                    }
                    // 预留本帧大小，保证落盘后不超过 6GB 硬上限
                    if (session.writtenBytes() + frameBytes + 1024 >= SEGMENT_MAX_BYTES) {
                        Log.i(TAG, "segment full at ${session.writtenBytes()} bytes (6GB), stop")
                        break
                    }

                    // 不压缩直存：每帧 6.24MB RGB 原始数据（CODEC_NAME="raw"）。
                    // 放弃 deflate 是因为单线程 zlib 只能到 ~4.5fps，追不上算法 8fps，
                    // 直存后算法处理的每一帧都能落盘（回放校准轨迹才能完全复现）。
                    val off = session.appendFrame(rec.data, isKey = false, rawLen = frameBytes)
                    session.appendIndex(
                        tMs = tMs,
                        off = off,
                        totalLen = RecordingSession.FRAME_HEADER_BYTES + frameBytes,
                        type = 0
                    )

                    val record = FrameRecord.from(
                        i = frameIndex,
                        t = tMs,
                        result = rec.result,
                        confirmedBehavior = rec.confirmedBehavior,
                        rawBehavior = rec.rawBehavior,
                        fatigueLevel = rec.fatigueLevel
                    )
                    session.appendResult(record.toJsonLine())

                    // 逐帧基准：回放 seek 到该帧时直接取用（16 字节/帧）
                    session.appendBaseline(rec.baseline)

                    // 逐帧对齐日志：i（frames.bin 帧号）与结果必须同帧
                    if (frameIndex % 10 == 0) {
                        Log.i(
                            TAG,
                            "rec #$frameIndex t=${tMs}ms face=${record.faceId} " +
                                    "conf=${"%.3f".format(record.conf)} " +
                                    "eyeOpen=${record.eyeOpen} " +
                                    "mouth=${"%.3f".format(record.mouthRatio)} " +
                                    "beh=${record.beh} raw=${record.behRaw} fatigue=${record.fatigue}"
                        )
                    }

                    // 记录首个能拿到快照的帧处理前的眼嘴校准状态（回放恢复基准用）。
                    // 不再限定 frameIndex == 0：首帧快照可能因开关切换竞态而为 null，
                    // setCalibState 内部只取第一次非空值，不会覆盖。
                    if (rec.calibState != null) {
                        session.setCalibState(rec.calibState)
                    }

                    frameIndex++

                    val now = System.currentTimeMillis()
                    if (now - lastFlushMs >= FLUSH_INTERVAL_MS) {
                        session.flush()
                        lastFlushMs = now
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "writer error at frame $frameIndex", e)
            } finally {
                session.flush()
            }
        }
    }
}
