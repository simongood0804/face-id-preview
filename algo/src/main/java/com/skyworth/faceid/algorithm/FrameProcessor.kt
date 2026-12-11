package com.skyworth.faceid.algorithm

import java.util.concurrent.ExecutorService
import java.util.logging.Level
import java.util.logging.Logger

/**
 * 帧数据处理管理器（单槽替换 + 全图推理）。
 *
 * 帧线程读取 HardwareBuffer 并在 native 侧直接转成 RGB888 后传给此处理器，
 * 算法线程只负责推理。
 *
 * 取消图像裁切（FACEP-011 迭代）：直接用原图（1600×1300）做算法推演，
 * 因此算法返回的人脸框/关键点/地标坐标天然为原图空间，**无需再做点位映射转换**
 * （不再需要裁剪偏移修正）。
 *
 * 帧处理效率观测：每处理 [PERF_REPORT_INTERVAL] 帧输出一次 `[PERF]` 摘要日志
 * （native 转换/推理平均与最大耗时、处理帧间隔与折算 FPS、单槽替换累计丢帧数），
 * 供设备端抓 logcat 评估当前帧处理效率。
 */
class FrameProcessor(
    private val mAlgorithm: IFaceIDAlgorithm,
    private val mExecutor: ExecutorService,
    private val mCallback: (IFaceIDAlgorithm.FaceIDResult) -> Unit
) {
    private val logger = Logger.getLogger("FrameProcessor")

    companion object {
        /** 性能摘要输出间隔（帧数），每 N 帧输出一次 [PERF] 汇总。 */
        private const val PERF_REPORT_INTERVAL = 30
    }

    /**
     * 裁剪偏移（保留字段兼容旧引用，全图推理下恒为 0，表示无偏移）。
     * 注意：`FaceOverlayBridge.updateCropRect` / `PreviewActivity` 仍引用此字段，
     * 取消裁切后不再更新，保持 0 即可（对应方法已不再被模块调用）。
     */
    @Volatile
    var cropLeft: Int = 0

    @Volatile
    var cropTop: Int = 0

    private data class PendingFrame(
        val data: ByteArray,
        val w: Int, val h: Int,
        /** 帧线程读取 + native UYVY→RGB 的耗时（用于 [PERF] 统计）。 */
        val prepMs: Long,
        /** EVS 回调收到该帧的时刻（elapsedRealtime，用于端到端链路耗时）。 */
        val recvMs: Long,
        /** 处理完（或被单槽替换丢弃）后归还缓冲；null = 调用方自行管理。 */
        val onRelease: ((ByteArray) -> Unit)? = null
    )

    @Volatile private var mPending: PendingFrame? = null
    @Volatile private var mProcessing = false

    /**
     * 录像回调（FACEP-020）：在算法推理后调用，携带**投喂算法的同一份 RGB 帧**与结果。
     *
     * 挂载点必须在 [processLoop] 取到 [PendingFrame] 之后、推理完成之时：
     * - 在 [submitFrame] 挂会录到被单槽替换丢弃的帧（相机 20fps、算法消费约 10fps），
     *   导致 `results.jsonl` 与 `frames.bin` 无法逐帧对齐；
     * - 在推理前挂则拿不到该帧结果。
     *
     * 实现方**必须非阻塞**（内部只入队），不得在此做压缩/写盘。
     */
    @Volatile
    private var mRecordingListener: ((
        data: ByteArray, w: Int, h: Int,
        result: IFaceIDAlgorithm.FaceIDResult
    ) -> Unit)? = null

    /** 设置录像回调；传 null 表示停止录像。 */
    fun setRecordingListener(listener: ((
        data: ByteArray, w: Int, h: Int,
        result: IFaceIDAlgorithm.FaceIDResult
    ) -> Unit)?) {
        mRecordingListener = listener
        logger.info("recording listener ${if (listener != null) "attached" else "detached"}")
    }

    // ---- 帧处理效率统计（仅在算法线程访问；mPerfDropped 另在 submitFrame 同步块内写） ----
    private var mPerfCount = 0
    private var mPerfConvertSumMs = 0L
    private var mPerfInferSumMs = 0L
    private var mPerfMaxConvertMs = 0L
    private var mPerfMaxInferMs = 0L
    private var mPerfIntervalSumMs = 0L
    private var mPerfIntervalCount = 0L
    private var mPerfLastDoneMs = 0L
    private var mPerfLatencySumMs = 0L
    private var mPerfMaxLatencyMs = 0L
    private var mPerfLatencyCount = 0L
    private var mPerfDropped = 0L   // 单槽被覆盖 = 丢帧（累计）

    init {
        logger.info("FrameProcessor started (full-frame inference, no crop)")
    }

    /**
     * 提交一帧 RGB888 数据。
     *
     * @param data   RGB888（width*height*3），由 [FrameDistributor] 在帧线程用 native 转换得到
     * @param prepMs 该帧读取 + 转换耗时（帧线程测得），仅用于 [PERF] 统计
     * @param recvMs EVS 回调收到该帧的时刻（elapsedRealtime），用于端到端链路耗时
     * @param onRelease 处理完/被丢弃后归还缓冲（配合 RgbFramePool 复用）
     */
    fun submitFrame(data: ByteArray, w: Int, h: Int, prepMs: Long = 0, recvMs: Long = 0,
                    onRelease: ((ByteArray) -> Unit)? = null) {
        // 原图 dump：收到完整 RGB 帧时，dump 未裁剪的原始画面
        mAlgorithm.dumpOriginalFrame(data, w, h)

        synchronized(this) {
            // 上一帧尚未取走、新帧又到 → 旧帧被单槽覆盖，记一次丢帧并归还其缓冲
            val old = mPending
            if (mProcessing && old != null) {
                mPerfDropped++
                old.onRelease?.invoke(old.data)
            }
            mPending = PendingFrame(data, w, h, prepMs, recvMs, onRelease)
            if (!mProcessing) {
                mProcessing = true
                mExecutor.submit { processLoop() }
            }
        }
    }

    private fun processLoop() {
        while (true) {
            try {
                val p: PendingFrame
                synchronized(this) {
                    p = mPending ?: run { mProcessing = false; return }
                    mPending = null
                }

                try {
                    // 帧线程已在 native 侧转好 RGB888，这里直接原图推理。
                    // 坐标天然为原图空间，无需裁剪偏移修正（offset 置 0）。
                    val rgb = p.data
                    val tInfer0 = System.currentTimeMillis()

                    mAlgorithm.setCropOffset(0, 0)
                    val result = mAlgorithm.processFrame(rgb, p.w, p.h, 0)
                    val tDone = System.currentTimeMillis()

                    val convertMs = p.prepMs
                    val inferMs = tDone - tInfer0
                    collectPerfStats(convertMs, inferMs, tDone)

                    logger.fine("full ${p.w}x${p.h} prep=${convertMs}ms infer=${inferMs}ms face=${result.faceId}")

                    // 模块回调**必须先于**录像回调：AlgoSession 在 mCallback 内先执行
                    // feedTimingModules(result)，之后 lastBehaviorClass / lastFatigueOutput
                    // 才属于本帧。若录像回调放在前面，results.jsonl 第 i 行记录的行为/疲劳
                    // 实际是第 i-1 帧的判定（整体错位一帧）。
                    try { mCallback(result) } catch (e: Exception) { logger.log(Level.SEVERE, "cb error", e) }

                    // FACEP-020 录像：携带该帧原始 RGB 数据与算法结果（实现方须非阻塞）
                    try {
                        mRecordingListener?.invoke(rgb, p.w, p.h, result)
                    } catch (e: Exception) {
                        logger.log(Level.WARNING, "recording listener error", e)
                    }

                    // 端到端链路：EVS 回调收到帧 → 算法结果回调返回（不含 UI 线程派发）
                    if (p.recvMs > 0) {
                        val latencyMs = android.os.SystemClock.elapsedRealtime() - p.recvMs
                        mPerfLatencySumMs += latencyMs
                        if (latencyMs > mPerfMaxLatencyMs) mPerfMaxLatencyMs = latencyMs
                        mPerfLatencyCount++
                    }
                } finally {
                    // 推理/回调结束，归还复用缓冲（异常路径也归还）
                    p.onRelease?.invoke(p.data)
                }
            } catch (e: Exception) {
                logger.log(Level.SEVERE, "loop error", e)
                val leftover = synchronized(this) {
                    val x = mPending
                    mPending = null
                    mProcessing = false
                    x
                }
                leftover?.onRelease?.invoke(leftover.data)
                return
            }
        }
    }

    /** 累加性能指标，每 [PERF_REPORT_INTERVAL] 帧输出一次 [PERF] 摘要。 */
    private fun collectPerfStats(convertMs: Long, inferMs: Long, doneMs: Long) {
        mPerfCount++
        mPerfConvertSumMs += convertMs
        mPerfInferSumMs += inferMs
        if (convertMs > mPerfMaxConvertMs) mPerfMaxConvertMs = convertMs
        if (inferMs > mPerfMaxInferMs) mPerfMaxInferMs = inferMs
        if (mPerfLastDoneMs > 0) {
            mPerfIntervalSumMs += doneMs - mPerfLastDoneMs
            mPerfIntervalCount++
        }
        mPerfLastDoneMs = doneMs

        if (mPerfCount >= PERF_REPORT_INTERVAL) {
            val avgConvert = mPerfConvertSumMs.toFloat() / mPerfCount
            val avgInfer = mPerfInferSumMs.toFloat() / mPerfCount
            val avgInterval = if (mPerfIntervalCount > 0) mPerfIntervalSumMs.toFloat() / mPerfIntervalCount else 0f
            val fps = if (avgInterval > 0) 1000f / avgInterval else 0f
            val avgLatency = if (mPerfLatencyCount > 0) mPerfLatencySumMs.toFloat() / mPerfLatencyCount else 0f
            logger.info(
                "[PERF] ${PERF_REPORT_INTERVAL}帧汇总: 转换(native) avg=${"%.1f".format(avgConvert)}ms max=${mPerfMaxConvertMs}ms | " +
                        "推理 avg=${"%.1f".format(avgInfer)}ms max=${mPerfMaxInferMs}ms | " +
                        "帧间隔 avg=${"%.1f".format(avgInterval)}ms (~${"%.1f".format(fps)}fps) | " +
                        "链路(EVS→结果) avg=${"%.1f".format(avgLatency)}ms max=${mPerfMaxLatencyMs}ms | " +
                        "累计丢帧=${mPerfDropped}"
            )
            mPerfCount = 0
            mPerfConvertSumMs = 0; mPerfInferSumMs = 0
            mPerfMaxConvertMs = 0; mPerfMaxInferMs = 0
            mPerfIntervalSumMs = 0; mPerfIntervalCount = 0
            mPerfLatencySumMs = 0; mPerfMaxLatencyMs = 0; mPerfLatencyCount = 0
        }
    }
}

