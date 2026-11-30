package com.skyworth.faceid.frame

/**
 * RGB 帧缓冲池。
 *
 * 背景：1600×1300 的 RGB888 每帧 6.2MB，逐帧 `ByteArray` 分配会带来明显的 GC
 * 压力（实测 HeapTaskDaemon 占 ~18% CPU）。这里按尺寸复用少量缓冲：
 * - 帧线程 `acquire` 后由 native 直接写入；
 * - 算法线程处理完（或被单槽替换丢弃）后 `release` 归还。
 *
 * 上限 [MAX_BUFFERS]：单槽流水线下最多「正在推理 1 张 + 排队 1 张」，第 3 张用于
 * 极端抖动；池耗尽时 `acquire` 返回 null，由调用方丢帧（绝不阻塞帧线程）。
 */
object RgbFramePool {

    /** 缓冲上限（1600×1300×3 ≈ 18.6MB）。 */
    private const val MAX_BUFFERS = 3

    private val mFree = ArrayList<ByteArray>(MAX_BUFFERS)
    private var mSize = 0
    private var mAllocated = 0

    /** 取一个长度 ≥ [need] 的缓冲；池耗尽返回 null。 */
    @Synchronized
    fun acquire(need: Int): ByteArray? {
        if (need <= 0) return null
        if (mSize != need) {
            // 分辨率变化：旧缓冲作废（仍在用的会在 release 时因尺寸不符被丢弃）
            mFree.clear()
            mSize = need
            mAllocated = 0
        }
        if (mFree.isNotEmpty()) return mFree.removeAt(mFree.size - 1)
        if (mAllocated >= MAX_BUFFERS) return null
        mAllocated++
        return ByteArray(need)
    }

    /** 归还缓冲（尺寸不符/池满则直接丢弃）。 */
    @Synchronized
    fun release(buf: ByteArray) {
        if (buf.size == mSize && mFree.size < MAX_BUFFERS && mFree.size < mAllocated) {
            mFree.add(buf)
        }
    }
}
