/*
 * Copyright (C) 2024 Skyworth. All rights reserved.
 */

package com.skyworth.faceid.algorithm

/**
 * 视线基准（base）标定结果快照。
 *
 * face-sdk 1.0.7 起，视线改为几何模型 `gaze = normalize(虹膜中心 - 眼球转动中心)`，
 * 转动中心由**一帧正视图**标定（`FaceSDK.calibrateGazeCenter`），SDK 侧不可序列化。
 * 因此本 App 的做法是：
 * 1. 采集阶段挑一帧质量最好的正视帧；
 * 2. 用该帧调 SDK 标定；
 * 3. 把**该帧原始像素**（连同宽高/stride/格式）落盘，下次初始化时原样回灌重新标定。
 *
 * 本类只描述「标定成功时的现场信息」，供 UI 展示与持久化元数据用。
 *
 * @property capturedAtMs 标定完成时间（`System.currentTimeMillis()`）
 * @property frameWidth 标定帧宽（像素）
 * @property frameHeight 标定帧高（像素）
 * @property frameStride 标定帧行跨度（0 = 紧凑排列）
 * @property frameFormat 标定帧格式（`atlas.face.sdk.FaceImage.FACE_FMT_*`）
 * @property leftIrisX 标定帧左眼虹膜中心 X（像素，0 表示未取到）
 * @property leftIrisY 标定帧左眼虹膜中心 Y（像素）
 * @property rightIrisX 标定帧右眼虹膜中心 X（像素）
 * @property rightIrisY 标定帧右眼虹膜中心 Y（像素）
 * @property frames 参与挑选的候选帧数（采集窗口内两眼几何可信的帧数）
 */
data class GazeBaseCalibration(
    val capturedAtMs: Long,
    val frameWidth: Int,
    val frameHeight: Int,
    val frameStride: Int,
    val frameFormat: Int,
    val leftIrisX: Float = 0f,
    val leftIrisY: Float = 0f,
    val rightIrisX: Float = 0f,
    val rightIrisY: Float = 0f,
    val frames: Int = 0
) {
    /** 左眼虹膜像素是否可用（标定帧里取到了该眼）。 */
    val hasLeftIris: Boolean get() = leftIrisX > 0f && leftIrisY > 0f

    /** 右眼虹膜像素是否可用。 */
    val hasRightIris: Boolean get() = rightIrisX > 0f && rightIrisY > 0f

    /** 采集口径描述（两眼/单眼），供 UI 展示。 */
    val eyeScope: String
        get() = when {
            hasLeftIris && hasRightIris -> "双眼"
            hasLeftIris || hasRightIris -> "单眼"
            else -> "未知"
        }

    override fun toString(): String =
        "GazeBase(${eyeScope}, ${frameWidth}x$frameHeight, 帧数=$frames)"
}
