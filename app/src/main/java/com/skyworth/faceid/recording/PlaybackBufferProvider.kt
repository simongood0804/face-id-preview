package com.skyworth.faceid.recording

import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.util.Log
import com.android.car.evs.EvsBufferDesc
import com.android.car.evs.EvsBufferProvider

/**
 * 回放渲染数据源（FACEP-020 §5.3）。
 *
 * 实现 EVS 渲染器的 [EvsBufferProvider]，把 [FramePool] 中已解压的原始帧
 * 包装成 [EvsBufferDesc] 交给 `EvsGL20CameraRenderer` 上屏。
 *
 * **播放路径零解压**：帧由 [FramePreDecoder] 提前解压好放入池中，本类只做
 * 「取帧 → 转 ARGB → 写 HardwareBuffer → 包装」，不做 inflate/delta 还原。
 *
 * 帧格式：录像存 **RGB888**（与算法输入一致），写入 `RGBA_8888` 的 HardwareBuffer。
 * 转 ARGB 的耗时约 8~12ms/帧（1600×1300），10fps 下可接受。
 */
class PlaybackBufferProvider(
    private val pool: FramePool,
    private val width: Int,
    private val height: Int
) : EvsBufferProvider {

    companion object {
        private const val TAG = "PlaybackBufProvider"

        /** 复用缓冲数量（避免渲染器持有上一帧时被覆盖）。 */
        private const val BUFFER_COUNT = 3
    }

    private class FrameSlot {
        var hwBuffer: HardwareBuffer? = null
        var bitmap: Bitmap? = null
        var frameIndex = -1
    }

    private val slots = Array(BUFFER_COUNT) { FrameSlot() }
    private var slotCursor = 0

    /** 复用的 int 像素缓冲，避免每帧分配 width*height*4。 */
    private val mPixels = IntArray(width * height)

    /** 是否已至少输出过一帧（用于"帧未就绪时保持上一帧"）。 */
    private var mHasOutput = false

    init {
        for (slot in slots) {
            try {
                val hw = HardwareBuffer.create(
                    width, height,
                    HardwareBuffer.RGBA_8888, 1,
                    HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_WRITE_OFTEN
                )
                slot.hwBuffer = hw
                slot.bitmap = Bitmap.wrapHardwareBuffer(hw, null)
            } catch (e: Exception) {
                Log.e(TAG, "create HardwareBuffer ${width}x${height} failed", e)
            }
        }
    }

    override fun getNewFrame(): EvsBufferDesc? {
        val target = pool.requestIndex

        // 1. 若该帧已渲染过，复用对应 buffer（不重复转换）
        slots.firstOrNull { it.frameIndex == target && it.hwBuffer != null }?.let {
            return wrap(it)
        }

        // 2. 从池中取已解压帧
        val rgb = pool.poll(target)
        if (rgb == null) {
            // 帧未就绪：保持上一帧画面；从未输出过则返回 null（渲染器显示黑）
            return if (mHasOutput) {
                slots.firstOrNull { it.frameIndex >= 0 && it.hwBuffer != null }?.let { wrap(it) }
            } else {
                null
            }
        }

        // 3. 写入一个空闲槽
        val slot = slots[slotCursor]
        slotCursor = (slotCursor + 1) % BUFFER_COUNT
        val hw = slot.hwBuffer ?: return null

        return try {
            rgb888ToArgb(rgb, mPixels)
            slot.bitmap?.setPixels(mPixels, 0, width, 0, 0, width, height)
            slot.frameIndex = target
            mHasOutput = true
            wrap(slot)
        } catch (e: Exception) {
            Log.e(TAG, "render frame $target failed", e)
            null
        }
    }

    /** 释放全部 HardwareBuffer。 */
    fun release() {
        for (slot in slots) {
            try { slot.hwBuffer?.close() } catch (_: Exception) {}
            slot.hwBuffer = null
            slot.bitmap = null
            slot.frameIndex = -1
        }
        mHasOutput = false
    }

    private fun wrap(slot: FrameSlot): EvsBufferDesc? {
        val hw = slot.hwBuffer ?: return null
        val desc = EvsBufferDesc()
        desc.queue(slot.frameIndex, hw, 0L)
        return desc
    }

    /** RGB888 → ARGB_8888（不透明）。 */
    private fun rgb888ToArgb(rgb: ByteArray, out: IntArray) {
        val n = minOf(out.size, rgb.size / 3)
        var src = 0
        for (i in 0 until n) {
            val r = rgb[src].toInt() and 0xFF
            val g = rgb[src + 1].toInt() and 0xFF
            val b = rgb[src + 2].toInt() and 0xFF
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            src += 3
        }
    }
}
