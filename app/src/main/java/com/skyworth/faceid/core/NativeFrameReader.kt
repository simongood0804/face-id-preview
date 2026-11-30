package com.skyworth.faceid.core

import android.hardware.HardwareBuffer
import android.util.Log

/**
 * HardwareBuffer 帧读取器（JNI）。
 *
 * 在 native 侧读取相机 HardwareBuffer 并**直接完成 UYVY → RGB888 转换**（NEON），
 * 返回算法可直接推理的 RGB 数据；黑帧检测也在 JNI 侧完成。
 *
 * 相比旧实现（memcpy 出 UYVY 到 Java，再在算法线程用 Kotlin 逐像素转 RGB）：
 * - 不再分配 width*height*2 的 UYVY 数组，省一次大块拷贝与 GC 压力；
 * - 转换由 NEON 完成，1600×1300 从 ~33ms 降到个位数 ms。
 *
 * 作为公共基础设施，供各功能模块（人脸识别/疲劳/分心/融合）复用。
 *
 * native 库 `hardware_buffer_reader` 由 CMake 构建（app/src/main/cpp/hardware_buffer_reader.cpp），
 * JNI 符号绑定本类。
 */
object NativeFrameReader {

    private const val TAG = "NativeFrameReader"

    init {
        try {
            System.loadLibrary("hardware_buffer_reader")
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "loadLibrary hardware_buffer_reader failed", e)
        }
    }

    /**
     * 读取 HardwareBuffer 并转换为 RGB888（写入调用方提供的复用数组）。
     *
     * @param out 目标缓冲（长度须 ≥ width*height*3），由 [RgbFramePool] 复用
     * @return true 成功；false = 黑帧/几何非法/容量不足
     */
    fun readHardwareBufferRgb(
        hwBuffer: HardwareBuffer, width: Int, height: Int, out: ByteArray
    ): Boolean {
        return try {
            nativeReadHardwareBufferRgbInto(hwBuffer, width, height, out)
        } catch (e: Exception) {
            Log.w(TAG, "readHardwareBufferRgb error", e)
            false
        }
    }

    /**
     * 读取 HardwareBuffer 并转换为 RGB888（返回新数组；保留给旧调用方）。
     */
    fun readHardwareBufferRgb(hwBuffer: HardwareBuffer, width: Int, height: Int): ByteArray? {
        return try {
            nativeReadHardwareBufferRgb(hwBuffer, width, height)
        } catch (e: Exception) {
            Log.w(TAG, "readHardwareBufferRgb error", e)
            null
        }
    }

    private external fun nativeReadHardwareBufferRgbInto(
        hwBuffer: HardwareBuffer, width: Int, height: Int, out: ByteArray
    ): Boolean

    private external fun nativeReadHardwareBufferRgb(
        hwBuffer: HardwareBuffer, width: Int, height: Int
    ): ByteArray?
}
