package com.skyworth.faceid.recording

/**
 * 就绪帧池（FACEP-020 §5.2）：预解压线程生产，渲染/算法链路消费。
 *
 * 核心价值：**播放路径零解压**。预解压速度（约 50fps）远高于播放消耗（10fps），
 * 池始终充盈，消费方 `poll` 直接拿到已解压的原始 UYVY 帧。
 *
 * 设计要点：
 * - 帧缓冲**预分配**，避免每帧 `new ByteArray(4.16MB)` 触发 GC；
 * - 按**帧号**匹配而非按顺序，因渲染与算法两条链路消费速度可能略有差异；
 * - `requestIndex` 由播放时钟设置，渲染器据此取对应帧。
 */
class FramePool(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val frameBytes: Int
) {

    companion object {
        /** 默认池深度（10 帧 ≈ 1 秒，约 41.6MB @1600×1300）。 */
        const val DEFAULT_CAPACITY = 10
    }

    /** 池槽位。 */
    private class Slot(val buf: ByteArray) {
        @Volatile var frameIndex = -1
        @Volatile var ready = false
        @Volatile var writing = false
        /** 申请该槽时池的代次，用于丢弃 [clear] 之后才写完的旧帧。 */
        @Volatile var serial = 0
    }

    private val slots = Array(capacity) { Slot(ByteArray(frameBytes)) }
    private val lock = Object()

    /**
     * 清空代次：每次 [clear] 自增。
     *
     * `clear()` 不能回收 `writing=true` 的槽（生产者正在写），该槽写完后
     * `frameIndex` 仍是 seek 前的旧帧号且 `ready=true`，会被 [readyAhead] 当成
     * "前向就绪"计入——池看起来满 10 帧，实际可用只有 9 帧，且这个僵尸帧要等到
     * 播放进度越过它才可能被覆盖。用代次在 [commitWrite] 时直接丢弃它。
     */
    private var clearSerial = 0

    /** 消费者当前请求的帧号（由播放时钟设置）。 */
    @Volatile
    var requestIndex: Int = 0

    /** 已就绪帧数（含已被播放消费、等待回收的旧帧）。 */
    fun size(): Int = synchronized(lock) { slots.count { it.ready } }

    /**
     * 尚未被播放消费的就绪帧数（`frameIndex >= requestIndex`）。
     *
     * 预解压线程用它判断"后续帧是否已备够"：若改用 [size]，已播放的旧槽也被计入，
     * 池填满后 `size()` 恒等于容量 → 解码线程永久等待，画面会在播完池内帧后冻结。
     */
    fun readyAhead(): Int = synchronized(lock) {
        slots.count { it.ready && it.frameIndex >= requestIndex }
    }

    fun capacity(): Int = capacity

    fun frameBytes(): Int = frameBytes

    /**
     * 生产者：申请一个可写槽位。
     *
     * 优先复用同一帧号的旧槽（重解压场景），否则找空槽，再否则找最旧的可覆盖槽。
     *
     * @return 可写缓冲；池满且无法覆盖时返回 null
     */
    fun acquireForWrite(targetIndex: Int, timeoutMs: Long = 500): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (true) {
                // 1. 已有该帧号的槽（重解压）→ 直接复用
                slots.firstOrNull { it.frameIndex == targetIndex && it.ready }?.let {
                    it.ready = false
                    it.writing = true
                    it.serial = clearSerial
                    return it.buf
                }
                // 2. 空槽
                slots.firstOrNull { it.frameIndex < 0 && !it.writing }?.let {
                    it.frameIndex = targetIndex
                    it.writing = true
                    it.serial = clearSerial
                    return it.buf
                }
                // 3. 已被消费的旧槽（帧号 < 请求帧号）
                slots.firstOrNull { it.ready && it.frameIndex < requestIndex }?.let {
                    it.ready = false
                    it.frameIndex = targetIndex
                    it.writing = true
                    it.serial = clearSerial
                    return it.buf
                }
                // 4. 等待
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) return null
                try {
                    lock.wait(minOf(remain, 50))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
    }

    /** 生产者：标记槽位已就绪。 */
    fun commitWrite(buf: ByteArray) {
        synchronized(lock) {
            slots.firstOrNull { it.buf === buf }?.let {
                if (it.serial != clearSerial) {
                    // 该槽是在 clear() 之前申请的：期间已 seek，写入内容属于旧位置，丢弃
                    it.ready = false
                    it.writing = false
                    it.frameIndex = -1
                } else {
                    it.ready = true
                    it.writing = false
                }
            }
            lock.notifyAll()
        }
    }

    /** 生产者：放弃写入（解压失败时）。 */
    fun abandonWrite(buf: ByteArray) {
        synchronized(lock) {
            slots.firstOrNull { it.buf === buf }?.let {
                it.ready = false
                it.writing = false
                it.frameIndex = -1
            }
            lock.notifyAll()
        }
    }

    /**
     * 消费者：取指定帧号的数据。
     *
     * @return 已解压缓冲（**只读**，调用方不得修改）；未就绪返回 null
     */
    fun poll(frameIndex: Int): ByteArray? {
        synchronized(lock) {
            return slots.firstOrNull { it.frameIndex == frameIndex && it.ready }?.buf
        }
    }

    /** 消费者：取当前请求帧的数据。 */
    fun pollRequested(): ByteArray? = poll(requestIndex)

    /**
     * 消费者：把指定帧号的数据拷入调用方数组（锁内完成，避免与生产者复用同一槽竞争）。
     *
     * @param dst 目标数组，容量必须 >= 帧字节数
     * @return 帧未就绪或容量不足返回 false
     */
    fun copyInto(frameIndex: Int, dst: ByteArray): Boolean {
        synchronized(lock) {
            val slot = slots.firstOrNull { it.frameIndex == frameIndex && it.ready } ?: return false
            if (dst.size < slot.buf.size) return false
            System.arraycopy(slot.buf, 0, dst, 0, slot.buf.size)
            return true
        }
    }

    /**
     * 消费者：把指定帧号的数据**拷入**调用方缓冲（在锁内完成，避免与生产者复用同一槽
     * 产生读写竞争）。
     *
     * @param dst 目标缓冲，会先 clear() 再写入 [length] 字节，写入后 position=0
     * @param length 期望字节数（通常为 width*height*3）
     * @return 帧未就绪或尺寸不符返回 false
     */
    fun pollInto(frameIndex: Int, dst: java.nio.ByteBuffer, length: Int): Boolean {
        synchronized(lock) {
            val slot = slots.firstOrNull { it.frameIndex == frameIndex && it.ready } ?: return false
            if (slot.buf.size < length) return false
            dst.clear()
            dst.put(slot.buf, 0, length)
            dst.position(0)
            return true
        }
    }

    /** 清空（seek 时调用）。正在写入的槽由 [clearSerial] 在 [commitWrite] 时兜底丢弃。 */
    fun clear() {
        synchronized(lock) {
            clearSerial++
            for (s in slots) {
                if (!s.writing) {
                    s.ready = false
                    s.frameIndex = -1
                }
            }
            lock.notifyAll()
        }
    }

    /** 已就绪的帧号集合（诊断用）。 */
    fun readyIndices(): List<Int> = synchronized(lock) {
        slots.filter { it.ready }.map { it.frameIndex }.sorted()
    }
}
