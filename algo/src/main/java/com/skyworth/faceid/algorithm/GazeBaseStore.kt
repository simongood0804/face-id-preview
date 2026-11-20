/*
 * Copyright (C) 2024 Skyworth. All rights reserved.
 */

package com.skyworth.faceid.algorithm

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * 视线基准（base）标定帧的本地持久化。
 *
 * SDK 的眼球转动中心标定只能由「一帧图像」现场计算，没有 setter / 导出接口，
 * 所以持久化的是**标定用的那一帧原始像素**（`base_frame.bin`，含二进制头），
 * 另外用 `base_meta.json` 存人类可读的标定信息（时间、尺寸、虹膜像素）供 UI 展示。
 *
 * 目录：`filesDir/gaze_base/`
 *
 * 线程安全：读写在算法线程 / UI 线程均可能发生，方法内部无共享可变状态，
 * 文件写入先写临时文件再 `renameTo`，避免进程被杀时留下半个文件。
 */
object GazeBaseStore {

    private const val TAG = "GazeBaseStore"

    private const val DIR_NAME = "gaze_base"
    private const val FRAME_FILE = "base_frame.bin"
    private const val META_FILE = "base_meta.json"
    private const val TEMP_SUFFIX = ".tmp"

    /** 二进制头魔数 "GZBS"。 */
    private const val MAGIC = 0x475A4253

    /** 文件格式版本（头结构变化时递增）。 */
    private const val VERSION = 1

    /** 标定帧数据（原始像素 + 尺寸信息）。 */
    class FrameData(
        val data: ByteArray,
        val width: Int,
        val height: Int,
        val stride: Int,
        val format: Int
    )

    private fun baseDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    /**
     * 保存标定帧原始像素（覆盖旧文件）。
     *
     * @return true 表示落盘成功
     */
    fun saveFrame(
        context: Context,
        data: ByteArray,
        width: Int,
        height: Int,
        stride: Int,
        format: Int
    ): Boolean {
        return try {
            val target = File(baseDir(context), FRAME_FILE)
            val temp = File(target.parentFile, "$FRAME_FILE$TEMP_SUFFIX")
            DataOutputStream(temp.outputStream().buffered()).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeInt(width)
                out.writeInt(height)
                out.writeInt(stride)
                out.writeInt(format)
                out.writeInt(data.size)
                out.write(data)
                out.flush()
            }
            if (target.exists() && !target.delete()) {
                Log.w(TAG, "saveFrame: failed to remove old frame")
            }
            val ok = temp.renameTo(target)
            Log.i(TAG, "saveFrame: ok=$ok size=${data.size} ${width}x$height stride=$stride fmt=$format")
            ok
        } catch (e: Exception) {
            Log.e(TAG, "saveFrame: failed", e)
            false
        }
    }

    /** 读取标定帧；不存在或损坏时返回 null。 */
    fun loadFrame(context: Context): FrameData? {
        val file = File(baseDir(context), FRAME_FILE)
        if (!file.exists()) return null
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                if (magic != MAGIC || version != VERSION) {
                    Log.w(TAG, "loadFrame: bad header magic=0x${magic.toString(16)} ver=$version")
                    return null
                }
                val width = input.readInt()
                val height = input.readInt()
                val stride = input.readInt()
                val format = input.readInt()
                val size = input.readInt()
                if (width <= 0 || height <= 0 || size <= 0) {
                    Log.w(TAG, "loadFrame: invalid size w=$width h=$height bytes=$size")
                    return null
                }
                val data = ByteArray(size)
                input.readFully(data)
                Log.i(TAG, "loadFrame: ${width}x$height stride=$stride fmt=$format size=$size")
                FrameData(data, width, height, stride, format)
            }
        } catch (e: Exception) {
            Log.e(TAG, "loadFrame: failed", e)
            null
        }
    }

    /** 保存标定元信息（供 UI 展示，缺失不影响重新标定）。 */
    fun saveMeta(context: Context, calibration: GazeBaseCalibration): Boolean {
        return try {
            val json = JSONObject().apply {
                put("capturedAtMs", calibration.capturedAtMs)
                put("frameWidth", calibration.frameWidth)
                put("frameHeight", calibration.frameHeight)
                put("frameStride", calibration.frameStride)
                put("frameFormat", calibration.frameFormat)
                put("leftIrisX", calibration.leftIrisX.toDouble())
                put("leftIrisY", calibration.leftIrisY.toDouble())
                put("rightIrisX", calibration.rightIrisX.toDouble())
                put("rightIrisY", calibration.rightIrisY.toDouble())
                put("frames", calibration.frames)
            }
            File(baseDir(context), META_FILE).writeText(json.toString())
            true
        } catch (e: Exception) {
            Log.w(TAG, "saveMeta: failed", e)
            false
        }
    }

    /** 读取标定元信息；不存在或损坏时返回 null。 */
    fun loadMeta(context: Context): GazeBaseCalibration? {
        val file = File(baseDir(context), META_FILE)
        if (!file.exists()) return null
        return try {
            val json = JSONObject(file.readText())
            GazeBaseCalibration(
                capturedAtMs = json.optLong("capturedAtMs", 0L),
                frameWidth = json.optInt("frameWidth", 0),
                frameHeight = json.optInt("frameHeight", 0),
                frameStride = json.optInt("frameStride", 0),
                frameFormat = json.optInt("frameFormat", 0),
                leftIrisX = json.optDouble("leftIrisX", 0.0).toFloat(),
                leftIrisY = json.optDouble("leftIrisY", 0.0).toFloat(),
                rightIrisX = json.optDouble("rightIrisX", 0.0).toFloat(),
                rightIrisY = json.optDouble("rightIrisY", 0.0).toFloat(),
                frames = json.optInt("frames", 0)
            )
        } catch (e: Exception) {
            Log.w(TAG, "loadMeta: failed", e)
            null
        }
    }

    /** 是否已有可用的标定帧文件。 */
    fun hasBase(context: Context): Boolean =
        File(baseDir(context), FRAME_FILE).exists()

    /** 清除基准（标定帧 + 元信息）。 */
    fun clear(context: Context) {
        File(baseDir(context), FRAME_FILE).delete()
        File(baseDir(context), META_FILE).delete()
        Log.i(TAG, "clear: base removed")
    }
}
