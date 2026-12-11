package com.skyworth.faceid.recording

import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * UYVY 原始帧的无损压缩编解码器（FACEP-020）。
 *
 * 方案：**帧间 Delta + zlib（Deflater/Inflater）**，零第三方依赖。
 *
 * - KEY 帧：直接压缩完整帧；
 * - DELTA 帧：先逐字节减去前一帧（`D[i] = F[i] - F[i-1]`），再压缩。
 *   DMS 场景画面主体静止，Delta 后产生大段连续 0x00，zlib 压缩率显著提升；
 * - 自适应：若 Delta 压缩结果接近原始大小（场景剧变），自动改用 KEY，保证最差不劣于单帧压缩。
 *
 * **无损保证**：decode(encode(frame)) 必须与 frame 逐字节相同（见单元测试）。
 *
 * 线程安全：**非线程安全**。录像线程与预解压线程各自持有一个实例。
 */
class YuvFrameCodec(private val frameBytes: Int) {

    companion object {
        /** DELTA 压缩结果超过原始大小的该比例时，判定为场景剧变，改用 KEY。 */
        private const val ADAPTIVE_KEY_RATIO = 0.8f
    }

    private val deflater = Deflater(Deflater.BEST_SPEED, false)
    private val inflater = Inflater(false)

    /** Delta 中间缓冲（复用，避免每帧分配 4.16MB）。 */
    private val deltaBuf = ByteArray(frameBytes)

    /** 压缩输出缓冲（复用）。 */
    private val compBuf = ByteArray(frameBytes + 4096)

    /** 最近一次 [encode] 是否为自适应切换的 KEY（诊断用）。 */
    @Volatile
    var lastEncodedAsKey: Boolean = false
        private set

    /**
     * 编码一帧。
     *
     * @param cur 当前帧原始数据，长度必须为 [frameBytes]
     * @param prev 前一帧原始数据；null 表示首帧（强制 KEY）
     * @param forceKey 是否强制 KEY 帧（周期性关键帧）
     * @return 压缩数据（**不含** 9 字节帧头）
     */
    fun encode(cur: ByteArray, prev: ByteArray?, forceKey: Boolean): ByteArray {
        require(cur.size == frameBytes) { "frame size ${cur.size} != $frameBytes" }

        if (forceKey || prev == null) {
            lastEncodedAsKey = true
            return compress(cur)
        }

        // 帧间差分
        for (i in 0 until frameBytes) {
            deltaBuf[i] = (cur[i].toInt() - prev[i].toInt()).toByte()
        }
        val deltaComp = compress(deltaBuf)

        // 自适应：Delta 收益不足时改用 KEY
        if (deltaComp.size >= (frameBytes * ADAPTIVE_KEY_RATIO).toInt()) {
            val keyComp = compress(cur)
            if (keyComp.size < deltaComp.size) {
                lastEncodedAsKey = true
                return keyComp
            }
        }
        lastEncodedAsKey = false
        return deltaComp
    }

    /**
     * 解码一帧。
     *
     * @param payload 压缩数据
     * @param payloadLen 有效长度
     * @param isKey 是否 KEY 帧
     * @param prev 前一帧**解码后**的原始数据；DELTA 帧必需，KEY 帧可为 null
     * @param out 输出缓冲，长度必须为 [frameBytes]
     */
    fun decode(payload: ByteArray, payloadLen: Int, isKey: Boolean, prev: ByteArray?, out: ByteArray) {
        require(out.size == frameBytes) { "out size ${out.size} != $frameBytes" }

        inflater.reset()
        inflater.setInput(payload, 0, payloadLen)

        if (isKey) {
            inflateInto(out)
        } else {
            if (prev == null) throw IOException("DELTA frame requires previous frame")
            inflateInto(deltaBuf)
            for (i in 0 until frameBytes) {
                out[i] = (prev[i].toInt() + deltaBuf[i].toInt()).toByte()
            }
        }
    }

    /** 解压到指定缓冲，长度必须精确匹配 [frameBytes]。 */
    private fun inflateInto(out: ByteArray) {
        var total = 0
        while (!inflater.finished() && total < frameBytes) {
            val n = inflater.inflate(out, total, frameBytes - total)
            if (n <= 0) {
                if (inflater.needsInput() || inflater.needsDictionary()) break
            }
            total += n
        }
        if (total != frameBytes) {
            throw IOException("inflate size mismatch: expected=$frameBytes actual=$total")
        }
    }

    /** zlib 压缩到复用缓冲，返回拷贝（长度精确）。 */
    private fun compress(src: ByteArray): ByteArray {
        deflater.reset()
        deflater.setInput(src, 0, src.size)
        deflater.finish()

        var total = 0
        while (!deflater.finished()) {
            val n = deflater.deflate(compBuf, total, compBuf.size - total)
            if (n <= 0) break
            total += n
            if (total >= compBuf.size) throw IOException("compressed output overflow")
        }
        return compBuf.copyOf(total)
    }

    /** 释放本地资源。 */
    fun release() {
        try { deflater.end() } catch (_: Exception) {}
        try { inflater.end() } catch (_: Exception) {}
    }
}
