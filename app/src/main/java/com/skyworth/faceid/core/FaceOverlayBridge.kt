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
                pitch = result.headposePitch,
                yaw = result.headposeYaw,
                roll = result.headposeRoll,
                gazeValid = result.gazeValid,
                gazeYaw = result.gazeYaw,
                gazePitch = result.gazePitch,
                gazeCalibrated = result.gazeCalibrated,
                gazeDistracted = if (distractActive) 1f else 0f,
                zoneId = result.zoneId,
                // 头姿射线判定输出：视线 Z 轴高度（Y=680 交点高度）+ 分心点位
                gazeZHeight = gazeZHeight,
                pointId = pointId,
                // face-sdk 1.0.3：MPIIGaze 眼图（右下角可视化）
                eyePatch = result.eyePatch,
                eyePatchValid = result.eyePatchValid,
                // 头朝向相对正视基准的偏差（俯视小罗盘）
                headDeviation = result.headDeviation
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
                headDeviation = result.headDeviation
            )
        }
    }
}
