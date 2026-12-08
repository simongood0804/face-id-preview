/*
 * Copyright (C) 2024 Skyworth. All rights reserved.
 */

package com.skyworth.faceid.algorithm

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * 视线标定的本地持久化（SDK 2.1 设计）。
 *
 * SDK 自 2.1 起提供 `exportGazeCalibJson` / `importGazeCalibJson`，整套标定状态
 * （相机→车辆外参基线、眼球转动中心、有效外眼角距尺度）都可由**一个 JSON 字符串**
 * 完整导出与回灌，因此 App 不再需要保存基准帧原像素再回放重标。
 *
 * 目录：`filesDir/gaze_base/`
 * - `gaze_calib.json`：SDK 导出的标定状态（启动时 import 回去）
 * - `base_meta.json` ：App 侧元信息（标定时间、采集帧数、虹膜像素，供 UI 展示）
 *
 * 读写均先写临时文件再 `renameTo`，避免进程被杀时留下半个文件。
 */
object GazeBaseStore {

    private const val TAG = "GazeBaseStore"

    private const val DIR_NAME = "gaze_base"
    private const val CALIB_FILE = "gaze_calib.json"
    private const val META_FILE = "base_meta.json"
    private const val TEMP_SUFFIX = ".tmp"

    /** 旧版本（≤1.0.9）持久化的基准帧文件，SDK 2.1 起不再使用。 */
    private const val LEGACY_FRAME_FILE = "base_frame.bin"

    private fun baseDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    /**
     * 保存 SDK 导出的标定 JSON（覆盖旧文件）。
     *
     * @return true 表示落盘成功
     */
    fun saveCalibJson(context: Context, json: String): Boolean {
        return try {
            val target = File(baseDir(context), CALIB_FILE)
            val temp = File(target.parentFile, "$CALIB_FILE$TEMP_SUFFIX")
            temp.writeText(json)
            if (target.exists() && !target.delete()) {
                Log.w(TAG, "saveCalibJson: failed to remove old file")
            }
            val ok = temp.renameTo(target)
            Log.i(TAG, "saveCalibJson: ok=$ok bytes=${json.length}")
            ok
        } catch (e: Exception) {
            Log.e(TAG, "saveCalibJson: failed", e)
            false
        }
    }

    /** 读取标定 JSON；不存在或为空时返回 null。 */
    fun loadCalibJson(context: Context): String? {
        val file = File(baseDir(context), CALIB_FILE)
        if (!file.exists()) return null
        return try {
            val text = file.readText()
            if (text.isBlank()) null else text
        } catch (e: Exception) {
            Log.e(TAG, "loadCalibJson: failed", e)
            null
        }
    }

    /** 保存标定元信息（供 UI 展示，缺失不影响标定恢复）。 */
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

    /** 是否已有可用的标定文件。 */
    fun hasCalib(context: Context): Boolean =
        File(baseDir(context), CALIB_FILE).exists()

    /** 清除标定（标定 JSON + 元信息）。 */
    fun clear(context: Context) {
        File(baseDir(context), CALIB_FILE).delete()
        File(baseDir(context), META_FILE).delete()
        Log.i(TAG, "clear: calibration removed")
    }

    /**
     * 清理旧版本（≤1.0.9）遗留的基准帧文件。
     *
     * 老方案持久化 `base_frame.bin`（数 MB）并在启动时回放重标；SDK 2.1 起
     * 标定状态由 JSON 导出/导入，该文件不再使用，启动时删掉以释放空间。
     */
    fun clearLegacyFrame(context: Context) {
        val legacy = File(baseDir(context), LEGACY_FRAME_FILE)
        if (!legacy.exists()) return
        val size = legacy.length()
        val removed = legacy.delete()
        Log.i(TAG, "clearLegacyFrame: removed=$removed bytes=$size")
    }
}
