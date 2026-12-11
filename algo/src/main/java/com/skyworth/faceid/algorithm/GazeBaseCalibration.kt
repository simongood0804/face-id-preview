/*
 * Copyright (C) 2024 Skyworth. All rights reserved.
 */

package com.skyworth.faceid.algorithm

/**
 * 视线基准（base）标定结果快照。
 *
 * 视线采用几何模型 `gaze = normalize(虹膜中心 − 眼球转动中心)`，转动中心由
 * **一帧正视基准帧**标定（`FaceSDK.calibrateGazeCenter`）；相机外参基线由
 * `FaceSDK.calibrateCameraPose` 同步标定（含有效外眼角距尺度）。
 *
 * SDK 2.1 起整套标定状态可由 `exportGazeCalibJson` / `importGazeCalibJson`
 * 完整导出与回灌，因此 App 只持久化该 JSON（见 [GazeBaseStore]），
 * **不再保存基准帧原像素**。
 *
 * 未拍过本人基准时，SDK 会使用 zone-config 的 `gaze_rc` 段提供的数值默认基准，
 * 此时用 [isDefault] 标记，UI 展示为“配置默认值”。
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
 * @property isDefault 是否使用配置文件的数值默认基准（未拍过本人基准）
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
    val frames: Int = 0,
    val isDefault: Boolean = false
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
        "GazeBase(${if (isDefault) "默认" else eyeScope}, ${frameWidth}x$frameHeight, 帧数=$frames)"
}
