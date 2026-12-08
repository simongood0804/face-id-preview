package com.skyworth.faceid.core

import com.skyworth.faceid.algorithm.FrameProcessor
import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import com.skyworth.faceid.render.FaceOverlayView

/**
 * 算法结果 → 渲染桥接器（按模块分区）。
 *
 * 提案 FACEP-011 §4.6-C：把 [IFaceIDAlgorithm.FaceIDResult] 组装成
 * [FaceOverlayView.FaceBox]，并按模块只填充对应字段，避免跨模块数据污染
 * （识别 label 不污染疲劳显示、分心 zoneId 不污染识别显示）。
 *
 * 分区（[Module]）：
 * - [Module.RECOGNITION]：只填充人脸框/置信度/识别 label/5关键点；
 * - [Module.FATIGUE]：只填充人脸框 + 眼睛/嘴巴开合；
 * - [Module.DISTRACTION]：只填充人脸框 + 头姿/视线/分区/分心状态。
 *
 * 本类为**纯数据桥接**，不依赖 UI 控件（getString/Toast 等由调用方处理）；
 * 裁剪框/分心提示/人脸框设置经由持有的 [FaceOverlayView]。
 *
 * 线程安全：须在 UI 线程调用（操作 View）。
 */
class FaceOverlayBridge(
    private val overlayView: FaceOverlayView
) {

    private val TAG = "FaceOverlayBridge"

    /**
     * 最近一帧的**视线 Z 轴高度**（头姿射线与 Y=680mm 平面交点高度，mm），NaN=无效。
     * 由调用方（Activity）在每帧从 [com.skyworth.faceid.signal.SignalDispatcher] 同步。
     */
    @Volatile
    var gazeZHeight: Float = Float.NaN

    /**
     * 最近一帧命中的**分心点位编号**（2~6），-1=未命中。由调用方每帧同步。
     */
    @Volatile
    var pointId: Int = -1

    /** 功能模块分区。 */
    enum class Module { RECOGNITION, FATIGUE, DISTRACTION, BEHAVIOR, FUSION }

    /** 连续无人脸帧计数（画框防抖，与各页面文本防抖同口径）。 */
    private var mNoFaceCount = 0

    /** 清框所需的连续无人脸帧数（≈5×48ms ≈ 240ms，避免单帧漏检导致画面闪烁）。 */
    private val FACE_HIDE_THRESHOLD = 5

    /**
     * 更新裁剪窗口（黄色采样框）。
     * @param frameProcessor 算法帧处理器（提供裁剪偏移）。
     * @param size 裁剪尺寸（默认 900，与算法对齐）。
     */
    fun updateCropRect(frameProcessor: FrameProcessor, size: Int = 900) {
        val crop = android.graphics.RectF(
            frameProcessor.cropLeft.toFloat(),
            frameProcessor.cropTop.toFloat(),
            (frameProcessor.cropLeft + size).toFloat(),
            (frameProcessor.cropTop + size).toFloat()
        )
        overlayView.setCropRect(crop)
    }

    /**
     * 设置分心提示（固定位置，不随人脸移动）。
     */
    fun setDistracted(active: Boolean) {
        overlayView.setDistracted(active)
    }

    /**
     * 按模块分区组装并设置人脸框。
     *
     * @param result 算法结果。
     * @param distractActive 当前分心状态（DISTRACTION 模块使用）。
     * @param module 功能模块分区，决定填充哪些字段（数据隔离）。
     * @param frameW 帧宽（算法结果对应帧尺寸）。
     * @param frameH 帧高。
     */
    fun setFaces(
        result: IFaceIDAlgorithm.FaceIDResult,
        distractActive: Boolean,
        module: Module,
        frameW: Int,
        frameH: Int
    ) {
        val rect = result.faceRect
        if (rect == null) {
            // 无人脸防抖：连续 N 帧无结果才清框，单帧漏检时保持上一帧画面
            mNoFaceCount++
            if (mNoFaceCount >= FACE_HIDE_THRESHOLD) {
                overlayView.clearFaces()
            }
            return
        }
        mNoFaceCount = 0

        // 按模块设置绘制模式（FACEP-011 功能划分：只画本模块关注内容）
        overlayView.drawMode = when (module) {
            Module.RECOGNITION -> FaceOverlayView.DRAW_MODE_RECOGNITION
            Module.FATIGUE -> FaceOverlayView.DRAW_MODE_FATIGUE
            Module.DISTRACTION -> FaceOverlayView.DRAW_MODE_DISTRACTION
            Module.BEHAVIOR -> FaceOverlayView.DRAW_MODE_BEHAVIOR
            Module.FUSION -> FaceOverlayView.DRAW_MODE_FUSION
        }

        val box = buildFaceBox(rect, result, distractActive, module)
        overlayView.setFaces(listOf(box), frameW, frameH)
        overlayView.visibility = android.view.View.VISIBLE
    }

    /**
     * 清空人脸框（无人脸防抖隐藏）。
     */
    fun clearFaces() {
        overlayView.clearFaces()
    }

    /**
     * 把算法透传的 [IFaceIDAlgorithm.FaceIDResult.behaviorDetBoxes] 组装成可绘制的检测目标列表。
     *
     * face-sdk 1.0.6 的行为模型（YOLO11）输出多个小目标框（睁眼/闭眼/抽烟/打电话），
     * 每个框带类别与置信度。数量以 `behaviorDetCount` 为准，各类数组长度为其上限。
     *
     * @return 检测目标列表；无检测（未启用 BEHAVIOR 或该帧未检出）时返回 null。
     */
    private fun buildBehaviorDets(
        result: IFaceIDAlgorithm.FaceIDResult
    ): List<FaceOverlayView.FaceBox.BehaviorDet>? {
        val count = result.behaviorDetCount
        if (count <= 0) return null
        val boxes = result.behaviorDetBoxes ?: return null
        val classes = result.behaviorDetClasses
        val scores = result.behaviorDetScores
        val n = minOf(count, boxes.size)
        val out = ArrayList<FaceOverlayView.FaceBox.BehaviorDet>(n)
        for (i in 0 until n) {
            val b = boxes[i]
            if (b == null || b.size < 4) continue
            out.add(
                FaceOverlayView.FaceBox.BehaviorDet(
                    rect = android.graphics.RectF(b[0], b[1], b[2], b[3]),
                    classId = classes?.getOrNull(i) ?: -1,
                    score = scores?.getOrNull(i) ?: 0f
                )
            )
        }
        return out.ifEmpty { null }
    }

    /**
     * 组装左下角 6 罗盘的角度（**车辆系**口径，显示 Y+ 左 / P+ 抬头）。
     *
     * `[0]` = 头姿、`[1]` = 左眼、`[2]` = 右眼：
     * - 头姿：`headDirYaw / headDirPitch`（SDK 车辆系头朝向方向角，
     *   yaw 右+ → 取负为左+；pitch 低头- → 抬头+ 直接用）；
     * - 眼部：算法层由 `gazeWorldDir` 换算的车辆系角度（无效眼 NaN → 罗盘 N/A）。
     *
     * 外参基准标定后，车辆系角度以标定姿态为 0 点，前后移动不再污染显示。
     *
     * @return first = yaw 数组、second = pitch 数组（长度均为 3）
     */
    private fun buildDialAngles(
        result: IFaceIDAlgorithm.FaceIDResult
    ): Pair<FloatArray, FloatArray> {
        val headValid = result.headDirValid == 1f
        val yaw = floatArrayOf(
            if (headValid) -result.headDirYaw else Float.NaN,
            Float.NaN,
            Float.NaN
        )
        val pitch = floatArrayOf(
            if (headValid) result.headDirPitch else Float.NaN,
            Float.NaN,
            Float.NaN
        )
        val eyeYaw = result.eyeGazeYaw
        val eyePitch = result.eyeGazePitch
        for (eye in 0 until 2) {
            val eyeYawValue = eyeYaw?.getOrNull(eye)
            val eyePitchValue = eyePitch?.getOrNull(eye)
            if (eyeYawValue == null || !eyeYawValue.isFinite()) continue
            if (eyePitchValue == null || !eyePitchValue.isFinite()) continue
            yaw[1 + eye] = eyeYawValue
            pitch[1 + eye] = eyePitchValue
        }
        return Pair(yaw, pitch)
    }

    /**
     * 按模块组装 FaceBox（只填充对应字段，其余用默认值 → 数据隔离）。
     *
     * @param rect 非空人脸框（由调用方解包）。
     */
    private fun buildFaceBox(
        rect: android.graphics.RectF,
        result: IFaceIDAlgorithm.FaceIDResult,
        distractActive: Boolean,
        module: Module
    ): FaceOverlayView.FaceBox {
        val faceId = result.faceId
        // FACEP-012：unregistered（未录入）不显示名字标签，且按绿色 detected 框处理（有效人脸）
        val isNamed = faceId.isNotEmpty() && faceId != "detected" &&
            faceId != "spoof" && faceId != "unregistered"
        val overlayType = if (isNamed || faceId == "detected" || faceId == "unregistered")
            FaceOverlayView.FaceType.DETECTED
        else FaceOverlayView.FaceType.SPOOF

        // 6 罗盘角度（仅 DISTRACTION 使用，按需计算一次）
        val dialAngles = if (module == Module.DISTRACTION) buildDialAngles(result) else null

        return when (module) {
            Module.RECOGNITION -> FaceOverlayView.FaceBox(
                rect = rect,
                type = overlayType,
                confidence = result.confidence,
                // 已识别显示姓名；其余状态一律用中文，不显示英文标识
                label = when {
                    isNamed -> faceId
                    faceId == "unregistered" -> "未录入"
                    faceId == "detected" -> "检测到人脸"
                    faceId == "spoof" -> "疑似假脸"
                    else -> null
                },
                similarity = if (isNamed) result.matchSimilarity else -1f
            )

            Module.FATIGUE -> FaceOverlayView.FaceBox(
                rect = rect,
                type = overlayType,
                confidence = result.confidence,
                eyeOpen = result.eyeOpen,
                mouthOpen = result.mouthOpen,
                denseLandmarks = result.landmarks
            )

            Module.DISTRACTION -> FaceOverlayView.FaceBox(
                rect = rect,
                type = overlayType,
                confidence = result.confidence,
                // 5 关键点：分心需要绘制（头姿/视线箭头起点 + 紫色关键点）
                keypoints = result.keypoints,
                // 车辆系头姿角（外参基线标定后以标定姿态为 0 点）
                pitch = if (result.headDirValid == 1f) result.headDirPitch
                        else result.headposePitch,
                yaw = if (result.headDirValid == 1f) result.headDirYaw
                      else result.headposeYaw,
                roll = result.headHwRot?.getOrNull(2) ?: result.headposeRoll,
                gazeValid = result.gazeValid,
                gazeYaw = result.gazeYaw,
                gazePitch = result.gazePitch,
                gazeCalibrated = result.gazeCalibrated,
                gazeDistracted = if (distractActive) 1f else 0f,
                zoneId = result.zoneId,
                // 头姿射线判定输出：视线 Z 轴高度（Y=680 交点高度）+ 分心点位
                gazeZHeight = gazeZHeight,
                pointId = pointId,
                // face-sdk 1.0.3：MPIIGaze 眼图（右下角可视化）。
                // 1.0.7 的 eye.dlc 链路不产出该 patch（字段全 0），绘制自动跳过。
                eyePatch = result.eyePatch,
                eyePatchValid = result.eyePatchValid,
                // 头朝向相对正视基准的偏差（俯视小罗盘）
                headDeviation = result.headDeviation,
                // face-sdk 1.0.7：眼球转动中心几何视线（17 点 + 转动中心 + 单眼箭头）
                eyeLandmarks = result.eyeLandmarks,
                eyeLandmarksValid = result.eyeLandmarksValid,
                eyeIrisXY = result.eyeIrisXY,
                eyeIrisValid = result.eyeIrisValid,
                eyeCenterCam = result.eyeCenterCam,
                eyeGazeCam = result.gazeCamDir,
                // 左下角 6 罗盘：头姿 + 左右眼（相机系统一口径）
                dialYaw = dialAngles?.first,
                dialPitch = dialAngles?.second
            )

            // 行为监测：人脸框 + 行为检测目标框（face-sdk 1.0.6，粉色绘制）
            Module.BEHAVIOR -> FaceOverlayView.FaceBox(
                rect = rect,
                type = overlayType,
                confidence = result.confidence,
                behaviorDets = buildBehaviorDets(result)
            )

            // 融合监测（FACEP-018）：预览仅绘制头朝向罗盘（Y 偏航 / P 俯仰）。
            // 不画 68 点地标、人脸框、关键点，避免遮挡画面。
            Module.FUSION -> FaceOverlayView.FaceBox(
                rect = rect,
                type = overlayType,
                confidence = result.confidence,
                gazeDistracted = if (distractActive) 1f else 0f,
                zoneId = result.zoneId,
                // 头朝向相对正前方的偏差（Y/P 罗盘）
                headDeviation = result.headDeviation,
                // face-sdk 1.0.7：眼球转动中心几何视线（融合页同样绘制单眼箭头）
                eyeLandmarks = result.eyeLandmarks,
                eyeLandmarksValid = result.eyeLandmarksValid,
                eyeIrisXY = result.eyeIrisXY,
                eyeIrisValid = result.eyeIrisValid,
                eyeCenterCam = result.eyeCenterCam,
                eyeGazeCam = result.gazeCamDir
            )
        }
    }
}
