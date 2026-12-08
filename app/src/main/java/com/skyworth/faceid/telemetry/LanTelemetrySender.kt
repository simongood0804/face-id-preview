package com.skyworth.faceid.telemetry

import android.util.Log
import com.skyworth.faceid.core.PushTarget
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicReference

/**
 * 头姿 / 视线 UDP 发送器（局域网 → PC 上的 Rerun 虚拟座舱）。
 *
 * 设计要点：
 * - **不阻塞算法回调线程**：[offer] 只替换 `latest` 引用并唤醒后台线程，转换在 [HeadGazeSample.from]
 *   里完成但仍很短；真正的 `send` 全在后台单线程。
 * - **只发最新帧**：算法回调比网络快时自动丢旧帧，不排队、不积压。
 * - **可安全重复 stop**：Activity `onStop/onDestroy` 都会调用。
 *
 * 目标地址来自 [PushTarget.host]，端口固定 [PushTarget.TELEMETRY_PORT]（默认 9100）。
 */
class LanTelemetrySender(
    private val host: String,
    private val port: Int = PushTarget.TELEMETRY_PORT,
) {

    private val latest = AtomicReference<HeadGazeSample?>(null)
    private val lock = Object()

    @Volatile
    private var running = false

    @Volatile
    private var socket: DatagramSocket? = null

    private var thread: Thread? = null

    /** 已成功发出的 datagram 数（UI 状态行用）。 */
    @Volatile
    var packetsSent = 0L
        private set

    /** 最近一次发送异常（null = 正常）；DNS 失败、网络不可达等都会记录。 */
    @Volatile
    var lastError: String? = null
        private set

    /** 目标描述（`host:port`），UI 直接显示。 */
    val destination: String get() = "$host:$port"

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runLoop() }, "lan-telemetry").apply {
            isDaemon = true
            start()
        }
    }

    /** 提交一帧；未启动时直接丢弃。任意线程可调用。 */
    fun offer(sample: HeadGazeSample) {
        if (!running) return
        latest.set(sample)
        synchronized(lock) { lock.notifyAll() }
    }

    fun stop() {
        if (!running && thread == null) return
        running = false
        synchronized(lock) { lock.notifyAll() }
        socket?.close()
        socket = null
        thread?.let { t ->
            if (t !== Thread.currentThread()) t.join(300)
        }
        thread = null
        latest.set(null)
    }

    private fun runLoop() {
        var sock: DatagramSocket? = null
        try {
            val addr = InetAddress.getByName(host)
            sock = DatagramSocket()
            socket = sock
            Log.i(TAG, "telemetry -> $destination")
            while (running) {
                val sample = latest.getAndSet(null)
                if (sample == null) {
                    // 等待新帧（最长 100ms，兼顾 stop 的及时性）
                    synchronized(lock) { lock.wait(100) }
                    continue
                }
                val payload = sample.toJson().toByteArray(Charsets.UTF_8)
                sock.send(DatagramPacket(payload, payload.size, addr, port))
                packetsSent++
            }
        } catch (e: InterruptedException) {
            // 正常停止
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "send failed: ${e.message}\nTarget: $destination", e)
        } finally {
            running = false
            try {
                sock?.close()
            } catch (_: Exception) {
                // 忽略 close 异常
            }
            socket = null
        }
    }

    private companion object {
        const val TAG = "LanTelemetrySender"
    }
}
