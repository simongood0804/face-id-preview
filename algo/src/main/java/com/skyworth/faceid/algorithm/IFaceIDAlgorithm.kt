/*
 * Copyright (C) 2024 Skyworth. All rights reserved.
 */

package com.skyworth.faceid.algorithm

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF

/**
 * Face ID 算法抽象接口。
 *
 * 算法团队需实现此接口，业务层通过此接口与算法完全解耦。
 *
 * 数据流约定：
 * - 输入：原始帧数据 (YUV/NV21/RGBA) + 宽高 + 格式标识
 * - 输出：[FaceIDResult] 包含 faceId、置信度、人脸框、处理后帧数据
 *
 * 线程安全：实现类需保证 [processFrame] 的线程安全。
 */
interface IFaceIDAlgorithm {

    /**
     * 算法处理结果。
     *
     * 包含 Face ID 识别结果的全部信息，用于预览渲染和 UI 展示。
     * 不可变：构造函数对 [processedData] 做防御性拷贝。
     */
    class FaceIDResult @JvmOverloads constructor(
        /** Face ID 唯一标识（空字符串表示未检测到人脸）。 */
        faceId: String? = "",
        /** 置信度 (0.0 ~ 1.0)。 */
        confidence: Float = 0f,
        /** 人脸框坐标（用于画框），null 表示未检测到人脸。 */
        val faceRect: RectF? = null,
        /** 处理后的帧数据（算法绘制人脸框后的数据）。 */
        processedData: ByteArray? = null,
        /** 人脸密集地标（可选），null 表示未提供。 */
        val landmarks: List<PointF>? = null,
        /** 是否为新录入的人脸。 */
        val isNewEnrollment: Boolean = false,
        /** FACEP-012：手动录入模式下已采集到可命名的稳定人脸帧（可弹框命名）。 */
        val enrollmentReady: Boolean = false,
        /** 5 个面部关键点（左眼、右眼、鼻尖、左嘴角、右嘴角）。 */
        val keypoints: List<PointF>? = null,
        /** 头部姿态：俯仰角（Pitch），单位度。 */
        val headposePitch: Float = 0f,
        /** 头部姿态：偏航角（Yaw），单位度。 */
        val headposeYaw: Float = 0f,
        /** 头部姿态：翻滚角（Roll），单位度。 */
        val headposeRoll: Float = 0f,
        /** 视线是否有效（1=有效，0=无效）。 */
        val gazeValid: Float = 0f,
        /** 视线偏航角（Yaw），单位度。 */
        val gazeYaw: Float = 0f,
        /** 视线俯仰角（Pitch），单位度。 */
        val gazePitch: Float = 0f,
        /** 是否分心（1=分心，0=专注）。 */
        val gazeDistracted: Float = 0f,
        /** 是否已标定（1=已标定，0=未标定）。 */
        val gazeCalibrated: Float = 0f,
        /** 分心综合分数（0.0 ~ 1.0）。 */
        val distractionScore: Float = 0f,
        /** 分心-头部姿态分数。 */
        val distractionHpScore: Float = 0f,
        /** 分心-视线分数。 */
        val distractionGazeScore: Float = 0f,
        /** DMS 分区 ID。 */
        val zoneId: Float = 0f,
        /** DMS 分区置信度。 */
        val zoneConfidence: Float = 0f,
        /** 眼睛是否睁开（true=睁眼，false=闭眼）。基于 68 点 EAR + 时序防抖判定。 */
        val eyeOpen: Boolean = false,
        /** 嘴巴是否张开（true=张嘴，false=闭嘴）。基于 68 点 MAR + 时序防抖判定。 */
        val mouthOpen: Boolean = false,
        // 注：原 `eyeOpenRatio`（眼睛连续开合度）已移除，不再对外输出。
        // 睁/闭眼只看上面的 `eyeOpen` 布尔（SDK YOLO11 检测或本地滞回），避免与几何开合度
        // 同屏显示出现「开合度 0.06 睁眼 / 1.00 闭眼」这类矛盾。该量仍在算法内部用于本地
        // 滞回判定（EYE_CLOSE_RATIO/EYE_OPEN_RATIO）与诊断日志。
        /** 嘴部连续开合度（0~1，1=全张；FACEP-015 打哈欠判定用，未检测人脸/地标缺失时=0）。 */
        val mouthOpenRatio: Float = 0f,
        /** 活体得分（AAR FaceResult.liveness 透传；<0=不可用，>0.5=活体，否则疑似 spoof）。 */
        val liveness: Float = 0f,
        /** 结果包含哪些模型输出（AAR FaceResult.flags 位标志透传）。 */
        val flags: Int = 0,
        /** 头部姿态 6D 旋转（AAR FaceResult.headPose6d，3 或 6 元素）。 */
        val headPose6d: FloatArray? = null,
        /** 头部姿态有效性（AAR FaceResult.headValid，1=有效，0=无效）。 */
        val headValid: Int = 0,
        /** 球面视线-偏航角（旧 SDK 口径；SDK 2.1 起已移除，保留占位以兼容旧调用）。 */
        val sphereYaw: Float = 0f,
        /** 球面视线-俯仰角（旧 SDK 口径；SDK 2.1 起已移除）。 */
        val spherePitch: Float = 0f,
        /** 球面视线-3 区域命中标记（旧 SDK 口径；SDK 2.1 起已移除）。 */
        val area3Hit: Float = 0f,
        /** 球面视线-有效性（旧 SDK 口径；SDK 2.1 起已移除）。 */
        val sphereValid: Float = 0f,
        // ===== face-sdk 1.0.3 新增字段（当前仅透传备用，业务逻辑尚未消费）=====
        /**
         * MPIIGaze 每眼视线单位向量-相机系（AAR FaceResult.gazeCamDir）。
         * 形状 [2][3]，[0]=左眼、[1]=右眼；+x 右 / +y 下 / +z 前。
         * 有效性：flags&FACE_FLAG_GAZE 且 eyePatchValid 对应位为 1；
         * 模型失效时该眼全 0（无回退值）。
         */
        val gazeCamDir: Array<FloatArray>? = null,
        /**
         * 头朝向相对**正视基准**的偏差角 `[pitch, yaw, roll]`（度）。
         *
         * 依据文档：正视图时 `R_hw = R_wcᵀ·R_hc_fwd = I`，即"端正朝前"对应 F→W 旋转
         * 为单位阵（欧拉角 0）。故取 `head_hw_rot` 本身即为相对正前方的偏差。
         *
         * 语义（车辆系 X右/Y前/Z上）：
         * - `[0] pitch`：**抬头为正 / 低头为负**
         * - `[1] yaw`：**右转为正 / 左转为负**
         * - `[2] roll`：**头部向右侧倾为正**
         *
         * 供 UI 绘制"俯视小罗盘"（头朝向正向示意）。缺 F→W 头姿时为 null。
         */
        val headDeviation: FloatArray? = null,
        /**
         * MPIIGaze 每眼视线单位向量-世界（车辆）系（AAR FaceResult.gazeWorldDir）。
         * 形状 [2][3]，[0]=左眼、[1]=右眼；世界系 X 右 / Y 前 / Z 上。
         * 仅旋转无平移：v_w = R_wc^T · v_c。
         * 有效性：需 gazeWorldValid == 1（相机→世界外参已设置）。
         */
        val gazeWorldDir: Array<FloatArray>? = null,
        /** 相机→世界外参是否已设置（AAR FaceResult.gazeWorldValid，1=已设置，world 系字段才有效）。 */
        val gazeWorldValid: Int = 0,
        /**
         * MPIIGaze 每眼眼中心 3D 坐标-相机系（AAR FaceResult.eyeCenterCam），单位毫米。
         * 形状 [2][3]，[0]=左眼、[1]=右眼；XY 来自 68 点眼角中点反投影射线（含去畸变迭代），
         * Z 来自 solvePnP 深度。有效性同 eyePatchValid 对应位。
         */
        val eyeCenterCam: Array<FloatArray>? = null,
        /**
         * 每眼眼中心 3D 坐标-世界（车辆）系（AAR FaceResult.eyeCenterWorld），单位毫米。
         * 形状 [2][3]，P_w = R_wc^T·(P_c - t_wc)（含平移）。需 gazeWorldValid == 1。
         */
        val eyeCenterWorld: Array<FloatArray>? = null,
        /**
         * MPIIGaze 归一化眼部灰度 patch（AAR FaceResult.eyePatch），模型输入原样（含直方图均衡，
         * 不镜像、不放大）。每眼 36×60 = 2160 字节；[0]=左眼、[1]=右眼。
         * 有效性：flags&FACE_FLAG_GAZE 且 eyePatchValid 对应位为 1。
         */
        val eyePatch: Array<ByteArray>? = null,
        /**
         * 眼图有效性位标志（AAR FaceResult.eyePatchValid）：bit0=左眼有效，bit1=右眼有效。
         * 注意是位标志而非单一开关，判断单眼需按位与。
         */
        val eyePatchValid: Int = 0,
        /**
         * 标准 3D 人脸模型（MEANSHAPE_68）经 solvePnP 位姿投影回原图的像素坐标
         * （AAR FaceResult.facialPointsProj），形状 [68][2]。
         * 与 facialPoints（检测所得 68 点）同像素域，供叠加对比展示。
         * 有效性：flags&FACE_FLAG_LANDMARK 且相机内参已设置且 solvePnP 成功；否则全 0。
         */
        val facialPointsProj: Array<FloatArray>? = null,
        /**
         * 同上，但姿态仅保留 roll（yaw=pitch=0），平移/深度不变，
         * 即"纯 roll 摆正"的标准模型（AAR FaceResult.facialPointsProjRoll），形状 [68][2]。
         * 有效性同 facialPointsProj。
         */
        val facialPointsProjRoll: Array<FloatArray>? = null,
        // ===== face-sdk 1.0.3 新增字段结束 =====
        /** 头姿-头心旋转矩阵（AAR FaceResult.headHcRot）。 */
        val headHcRot: FloatArray? = null,
        /** 头姿-头心平移向量（AAR FaceResult.headHcT）。 */
        val headHcT: FloatArray? = null,
        /** 头姿-头旋旋转矩阵（AAR FaceResult.headHwRot）。 */
        val headHwRot: FloatArray? = null,
        /** 头姿-头旋平移向量（AAR FaceResult.headHwT）。 */
        val headHwT: FloatArray? = null,
        /** 车辆系头朝向单位向量 xyz（AAR FaceResult.headDir，需 flags&HEADFRAME 且 headDirValid==1）。 */
        val headDir: FloatArray? = null,
        /** 车辆系头朝向偏航角（AAR FaceResult.headDirYaw，度；0=正前，右转+）。 */
        val headDirYaw: Float = 0f,
        /** 车辆系头朝向俯仰角（AAR FaceResult.headDirPitch，度；0=水平，低头-）。 */
        val headDirPitch: Float = 0f,
        /** 头朝向有效性（AAR FaceResult.headDirValid，1=有效，需底层 cam_transform_enabled）。 */
        val headDirValid: Float = 0f,
        /** 行为类别（AAR FaceResult.behaviorClass=reserved[19]，需 flags&BEHAVIOR；算法定义：0=normal、1=smoking、2=phone）。 */
        val behaviorClass: Float = 0f,
        /** 行为类别概率分布（AAR FaceResult.behaviorProbs=reserved[20..22]：P(normal)/P(smoking)/P(phone)）。 */
        val behaviorProbs: FloatArray? = null,
        // ===== face-sdk 1.0.6 新增字段（行为目标检测 + 眼嘴开合度，仅透传）=====
        /**
         * 行为检测框（AAR FaceResult.behaviorDetBoxes），形状 [count][4]，
         * 每行 `[x1, y1, x2, y2]` 像素坐标。仅在 behaviorMode == BEHAVIOR_MODE_DET 时有效。
         */
        val behaviorDetBoxes: Array<FloatArray>? = null,
        /** 行为检测置信度（AAR FaceResult.behaviorDetScores），长度 = behaviorDetCount。 */
        val behaviorDetScores: FloatArray? = null,
        /**
         * 行为检测类别（AAR FaceResult.behaviorDetClasses），长度 = behaviorDetCount。
         * 取值见 [BehaviorDetClass]：0=睁眼、1=闭眼、2=抽烟、3=打电话。
         */
        val behaviorDetClasses: IntArray? = null,
        /** 本帧检测到的行为目标数量（AAR FaceResult.behaviorDetCount，0 表示无目标或非 DET 模式）。 */
        val behaviorDetCount: Int = 0,
        /**
         * 当前行为模式（AAR FaceResult.behaviorMode）：
         * 0 = ROI 分类（[BEHAVIOR_MODE_ROI_CLS]，输出 behaviorClass/behaviorProbs）；
         * 1 = 目标检测（[BEHAVIOR_MODE_DET]，输出 behaviorDet*）。
         */
        val behaviorMode: Int = 0,

        // ===== 双方案对比（临时，用于实测哪套眼嘴判定更准；确认后可移除）=====
        /**
         * **本地方案**（68 点 EAR/MAR + 动态校准）判定的睁眼状态。
         * 与 [eyeOpen]（算法方案）对照用；valid=false 时无意义。
         */
        val eyeOpenLocal: Boolean = true,
        /** **本地方案**判定的张嘴状态，与 [mouthOpen]（算法方案）对照用。 */
        val mouthOpenLocal: Boolean = false,
        /** 本地 EAR/MAR 是否有有效估计（眼睑/嘴部区域齐全）。false 时 [eyeOpenLocal]/[mouthOpenLocal] 为兜底值。 */
        val eyeMouthLocalValid: Boolean = false,
        /** 算法给出的闭眼置信度（behaviorDetClasses 中 CLOSED_EYE 的最高分），未检出为 -1。 */
        val eyeClosedScore: Float = -1f,
        /** 算法给出的睁眼置信度（OPEN_EYE 的最高分），未检出为 -1。 */
        val eyeOpenScore: Float = -1f,
        /** 算法给出的张嘴度量（AAR FaceResult.mouthOpenRatio，SDK 内部标定）。 */
        val mouthOpenRatioSdk: Float = 0f,
        /**
         * 人脸比对的余弦相似度（本帧与已录入库的最高相似度，0.0~1.0）。
         * -1 表示本帧无有效比对结果（库为空 / 人脸过小 / 无人脸）。
         */
        val matchSimilarity: Float = -1f,

        // ===== face-sdk 1.0.7：eye.dlc 17 点眼部 + 眼球转动中心几何视线 =====
        /**
         * 该帧视线是否走「头姿兜底 / 单眼插补」。
         * `false` = 双眼几何视线融合（或标定前的眼/头加权），`true` = 数据不足退化。
         */
        val gazeFallback: Boolean = false,
        /**
         * 每眼 17 点眼部关键点（原图像素），`[0]`=左眼、`[1]`=右眼、`[e][k]`= `[x, y]`。
         * 有效性看 [eyeLandmarksValid] 对应位（bit0 左眼、bit1 右眼）。
         */
        val eyeLandmarks: Array<Array<FloatArray>>? = null,
        /** 17 点眼部关键点有效性：bit0 = 左眼、bit1 = 右眼。 */
        val eyeLandmarksValid: Int = 0,
        /**
         * 每只眼的虹膜中心像素坐标（原图，含畸变），`[e]` = `[x, y]`。
         * 与几何视线 `normalize(I - R)` 中的 I 同源，用于绘制「转动中心 → 虹膜中心」连线。
         */
        val eyeIrisXY: Array<FloatArray>? = null,
        /** 眼部几何质量门控：bit0 = 左眼可信，bit1 = 右眼可信。 */
        val eyeIrisValid: Int = 0,
        /** 每眼虹膜中心相对眼角中点的水平偏移（无量纲）。 */
        val eyeIrisU: FloatArray? = null,
        /** 每眼虹膜中心相对眼角中点的竖直偏移（无量纲，正=图像下方）。 */
        val eyeIrisV: FloatArray? = null,
        /** 每眼相机系总俯仰（度，正=低头）。 */
        val eyeTotalPitch: FloatArray? = null,
        /** 每眼偏航（度）。标定转动中心后为相机系绝对视线角。 */
        val eyeAngleYaw: FloatArray? = null,
        /** 每眼眼动俯仰（度）= 总俯仰 − 头姿俯仰。 */
        val eyeAnglePitch: FloatArray? = null,
        /** 每眼滚转（度，调试用）。 */
        val eyeAngleRoll: FloatArray? = null,
        /**
         * 每眼**视线偏航角**（度，显示口径 **Y+ 左**），由几何视线单位向量换算。
         *
         * 外参标定后（`gazeWorldValid == 1`）为**车辆系**角度（由 `gazeWorldDir`
         * 换算，`-atan2(vx, vy)`）；否则回退相机系（由 `gazeCamDir` 换算，
         * `atan2(-gx, -gz)`）。无效眼（`eyeIrisValid` 位为 0 或向量退化）为
         * `NaN`——不要当成 0°（正前方）。
         */
        val eyeGazeYaw: FloatArray? = null,
        /**
         * 每眼**视线俯仰角**（度，显示口径 **P+ 抬头**）。
         * 数据源与符号约定同 [eyeGazeYaw]；无效眼为 `NaN`。
         */
        val eyeGazePitch: FloatArray? = null
    ) {
        /**
         * 车辆系**融合视线**方向角（度，显示口径 **Y+ 左**）。
         *
         * 由两眼 `gazeWorldDir`（车辆系，外参标定后有效）平均后换算；
         * 外参无效或两眼向量均退化（如 -50° 哨兵兜底帧）时为 `NaN`。
         */
        val gazeVehicleYaw: Float
            get() = vehicleGazeAngles().first

        /** 车辆系融合视线俯仰（度，P+ 抬头）；不可用为 `NaN`。 */
        val gazeVehiclePitch: Float
            get() = vehicleGazeAngles().second

        /** 两眼车辆系视线向量平均 → (yaw, pitch)；不可用返回 NaN。 */
        private fun vehicleGazeAngles(): Pair<Float, Float> {
            val dirs = gazeWorldDir ?: return Pair(Float.NaN, Float.NaN)
            if (gazeWorldValid != 1) return Pair(Float.NaN, Float.NaN)
            var sumX = 0f
            var sumY = 0f
            var sumZ = 0f
            var count = 0
            for (eye in 0 until 2) {
                val v = dirs.getOrNull(eye) ?: continue
                if (v.size < 3) continue
                val norm = Math.sqrt(
                    (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).toDouble()
                )
                if (norm < 0.5) continue
                sumX += (v[0] / norm).toFloat()
                sumY += (v[1] / norm).toFloat()
                sumZ += (v[2] / norm).toFloat()
                count++
            }
            if (count == 0) return Pair(Float.NaN, Float.NaN)
            val norm = Math.sqrt(
                (sumX * sumX + sumY * sumY + sumZ * sumZ).toDouble()
            )
            if (norm < 0.5) return Pair(Float.NaN, Float.NaN)
            val yaw = -Math.toDegrees(
                Math.atan2((sumX / norm).toDouble(), (sumY / norm).toDouble())
            ).toFloat()
            val pitch = Math.toDegrees(
                Math.asin((sumZ / norm).toDouble().coerceIn(-1.0, 1.0))
            ).toFloat()
            return Pair(yaw, pitch)
        }
        /** 头部姿态 6D 旋转（防御性拷贝，null 保持 null）。 */
        val headPose6dSafe: FloatArray? = headPose6d?.copyOf()
        // ===== face-sdk 1.0.3 新增字段的防御性拷贝（null 保持 null）=====
        /** 视线方向-相机系（防御性拷贝）。 */
        val gazeCamDirSafe: Array<FloatArray>? = gazeCamDir?.map { it.copyOf() }?.toTypedArray()
        /** 视线方向-世界系（防御性拷贝）。 */
        val gazeWorldDirSafe: Array<FloatArray>? = gazeWorldDir?.map { it.copyOf() }?.toTypedArray()
        /** 眼球中心-相机系（防御性拷贝）。 */
        val eyeCenterCamSafe: Array<FloatArray>? = eyeCenterCam?.map { it.copyOf() }?.toTypedArray()
        /** 眼球中心-世界系（防御性拷贝）。 */
        val eyeCenterWorldSafe: Array<FloatArray>? = eyeCenterWorld?.map { it.copyOf() }?.toTypedArray()
        /** 眼部图像 patch（防御性拷贝）。 */
        val eyePatchSafe: Array<ByteArray>? = eyePatch?.map { it.copyOf() }?.toTypedArray()
        /** 面部点-投影结果（防御性拷贝）。 */
        val facialPointsProjSafe: Array<FloatArray>? = facialPointsProj?.map { it.copyOf() }?.toTypedArray()
        /** 面部点-投影结果去 roll（防御性拷贝）。 */
        val facialPointsProjRollSafe: Array<FloatArray>? = facialPointsProjRoll?.map { it.copyOf() }?.toTypedArray()
        // ===== face-sdk 1.0.3 新增字段的防御性拷贝结束 =====

        // ===== 以下为依据 SDK 有效性规则计算的便捷判断（避免上层误用全 0 数据）=====
        /** 左眼有效（eyePatchValid bit0）。眼图/视线/眼中心三者共用此位。 */
        val leftEyeValid: Boolean = (eyePatchValid and 0x1) != 0
        /** 右眼有效（eyePatchValid bit1）。眼图/视线/眼中心三者共用此位。 */
        val rightEyeValid: Boolean = (eyePatchValid and 0x2) != 0
        /** 世界系视线可用：外参已设置且有任一眼有效（gazeWorldDir/eyeCenterWorld 才有意义）。 */
        val gazeWorldUsable: Boolean = gazeWorldValid == 1 && (leftEyeValid || rightEyeValid)
        /** 面部投影点可用：需相机内参且 solvePnP 成功（facialPointsProj 非空且为 68 点）。 */
        val facialPointsProjUsable: Boolean = (facialPointsProj?.size ?: 0) >= 68
        /** 头姿-头心旋转矩阵（防御性拷贝）。 */
        val headHcRotSafe: FloatArray? = headHcRot?.copyOf()
        /** 头姿-头心平移向量（防御性拷贝）。 */
        val headHcTSafe: FloatArray? = headHcT?.copyOf()
        /** 头姿-头旋旋转矩阵（防御性拷贝）。 */
        val headHwRotSafe: FloatArray? = headHwRot?.copyOf()
        /** 头姿-头旋平移向量（防御性拷贝）。 */
        val headHwTSafe: FloatArray? = headHwT?.copyOf()
        /** 车辆系头朝向单位向量（防御性拷贝）。 */
        val headDirSafe: FloatArray? = headDir?.copyOf()
        /** 行为类别概率分布（防御性拷贝）。 */
        val behaviorProbsSafe: FloatArray? = behaviorProbs?.copyOf()

        // ===== face-sdk 1.0.7：眼部几何可用性便捷判断（避免误用全 0 数据）=====
        /** 左眼虹膜几何可信（eyeIrisValid bit0）。 */
        val leftEyeIrisValid: Boolean = (eyeIrisValid and 0x1) != 0
        /** 右眼虹膜几何可信（eyeIrisValid bit1）。 */
        val rightEyeIrisValid: Boolean = (eyeIrisValid and 0x2) != 0
        /** 两眼虹膜几何均可信（基准标定优先选这类帧）。 */
        val bothEyesIrisValid: Boolean = (eyeIrisValid and 0x3) == 0x3
        /** 左眼 17 点眼部关键点可用（eyeLandmarksValid bit0）。 */
        val leftEyeLandmarksValid: Boolean = (eyeLandmarksValid and 0x1) != 0
        /** 右眼 17 点眼部关键点可用（eyeLandmarksValid bit1）。 */
        val rightEyeLandmarksValid: Boolean = (eyeLandmarksValid and 0x2) != 0

        /** Face ID 唯一标识，不为 null。 */
        val faceId: String = faceId ?: ""

        /** 置信度，范围 0.0 ~ 1.0。 */
        val confidence: Float = confidence.coerceIn(0f, 1f)

        /** 处理后的帧数据（防御性拷贝）。 */
        val processedData: ByteArray = processedData?.clone() ?: ByteArray(0)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FaceIDResult) return false
            return faceId == other.faceId &&
                    confidence == other.confidence &&
                    faceRect == other.faceRect &&
                    processedData.contentEquals(other.processedData) &&
                    landmarks == other.landmarks
        }

        override fun hashCode(): Int {
            var result = faceId.hashCode()
            result = 31 * result + confidence.hashCode()
            result = 31 * result + (faceRect?.hashCode() ?: 0)
            result = 31 * result + processedData.contentHashCode()
            result = 31 * result + (landmarks?.hashCode() ?: 0)
            return result
        }
    }

    /**
     * 初始化算法。
     *
     * 加载模型文件、初始化人脸检测器和特征提取器等资源。
     *
     * @param context Android 上下文
     * @param config  算法配置参数（模型路径、阈值等），不可为 null
     * @return 初始化成功返回 true，失败返回 false
     */
    fun initialize(context: Context?, config: MutableMap<String, Any>): Boolean

    /**
     * 处理单帧数据。
     *
     * @param frameData 原始帧数据 (YUV / NV21 / RGBA)
     * @param width     图像宽度（像素）
     * @param height    图像高度（像素）
     * @param format    图像格式标识（预留，暂传 0）
     * @return 算法处理结果，不会返回 null
     */
    fun processFrame(frameData: ByteArray?, width: Int, height: Int, format: Int): FaceIDResult

    /**
     * 设置裁剪偏移（ROI 左上角在原图坐标中的偏移）。
     *
     * 帧处理器在调用 [processFrame] 前设置，算法实现需在返回结果时
     * 将裁剪空间内的人脸框/关键点/地标坐标修正回原图空间。
     *
     * 默认实现为空操作；算法实现若需坐标修正应重写此方法。
     */
    fun setCropOffset(x: Int, y: Int) {
        // 默认无操作，由具体算法实现处理坐标修正
    }

    /**
     * 设置当前车速（km/h），供算法侧按法规分档设置分心判定时长阈值。
     *
     * 对齐 face-sdk `setDistractThresholdMs` 的法规口径：
     * ADDW（车速 ≥50 → 3500ms，≥20 → 6000ms）、GB/T 41797（头姿异常持续 3000ms）。
     * 负值表示车速未知。
     *
     * 默认实现为空操作；算法实现若需转发给 SDK 应重写此方法。
     */
    fun setVehicleSpeed(speedKmh: Float) {
        // 默认无操作
    }

    /**
     * 头姿 solvePnP 使用的固定对应点数（face-sdk `headposeCorrPairNum`，当前为 12）。
     *
     * 默认返回 0；算法实现应转发 SDK 的静态接口。供展示层凸显参与头姿解算的关键点。
     */
    fun headposeCorrPairNum(): Int = 0

    /**
     * 第 k 对头姿对应点的 2D landmark 索引（iBUG 68 点序，face-sdk
     * `headposeCorr2dIndex`）。k 取值 `0..headposeCorrPairNum()-1`。
     *
     * 默认返回 -1；算法实现应转发 SDK 的静态接口。
     */
    fun headposeCorr2dIndex(k: Int): Int = -1

    /**
     * 缓存一帧原始 RGB888 数据（供手动 dump 调试用）。
     *
     * 帧处理器在收到完整原始帧时调用。默认实现为空操作；
     * 支持 dump 调试的算法实现应重写此方法缓存最近一帧。
     */
    fun dumpOriginalFrame(rgbData: ByteArray, width: Int, height: Int) {
        // 默认无操作
    }

    /**
     * 释放算法资源。
     */
    fun release()

    /**
     * 已导入（录入）的人脸数量，供识别模块 UI 展示。
     * 默认返回 0；支持人脸录入管理的实现应重写返回实际数量。
     */
    fun getEnrolledCount(): Int = 0

    // ============================================================
    // FACEP-012：手动录入 / 人脸管理（透传至 FaceEnrollmentManager）
    // 以下方法默认空实现；支持人脸录入管理的实现应重写。
    // ============================================================

    /** 是否处于手动录入模式。 */
    fun isEnrolling(): Boolean = false

    /** 开始手动录入模式。 */
    fun startManualEnrollment() {}

    /** 结束手动录入模式。 */
    fun stopManualEnrollment() {}

    /**
     * 录入模式下采集稳定人脸帧。
     * @return true 表示已采集足够稳定帧，可弹框命名
     */
    fun onEnrollmentFrame(emb: FloatArray, score: Float): Boolean = false

    /** 采集到待命名的特征向量（onEnrollmentFrame 返回 true 后有效）。 */
    fun pendingEmbedding(): FloatArray? = null

    /**
     * 保存一个已命名的录入人脸。
     * @return 成功返回 true；空名/重名返回 false
     */
    fun addEnrolledFace(name: String, emb: FloatArray): Boolean = false

    // ------------------------------------------------------------
    // FACEP-012：多角度录入（前 / 左 / 右，各存一个模板）
    // ------------------------------------------------------------

    /**
     * 开始采集指定角度的多帧模板。
     *
     * @param slot 角度槽位（0=前 / 1=左 / 2=右）
     * @return 成功进入采集返回 true；非录入态、槽位非法或该角度已采集返回 false
     */
    fun startSlotCapture(slot: Int): Boolean = false

    /** 取消当前角度的采集。 */
    fun cancelSlotCapture() {}

    /** 指定角度是否已采集完成。 */
    fun isSlotCaptured(slot: Int): Boolean = false

    /** 已采集完成的角度数量（0~3）。 */
    fun capturedSlotCount(): Int = 0

    /** 前 / 左 / 右三个角度是否全部采集完成（可弹框命名）。 */
    fun isAllSlotsCaptured(): Boolean = false

    /** 最近一次完成采集的角度；-1 表示本轮尚无完成。 */
    fun lastFinishedSlot(): Int = -1

    /** 采集完成事件计数，每完成一个角度 +1（重复采集同一角度也会递增）。 */
    fun finishedCounter(): Int = 0

    /** 单个角度采集的目标帧数（供 UI 展示进度）。 */
    fun slotCaptureFrames(): Int = 0

    /**
     * 保存当前已采集的多角度模板。
     * @return 成功返回 true；空名/重名、或尚无角度采集完成返回 false
     */
    fun addEnrolledFace(name: String): Boolean = false

    /** 删除一个已录入的人脸。返回是否成功删除。 */
    fun deleteFace(name: String): Boolean = false

    /** 已录入人脸名称列表。 */
    fun getEnrolledNames(): Set<String> = emptySet()

    /**
     * 录入已满可用的默认命名集合（供命名对话框兜底建议）。
     * 默认返回空集；实现可返回异兽名等候选。
     */
    fun defaultNameCandidates(): List<String> = emptyList()

    /**
     * 切换眼睛/嘴巴判定来源（方案对比用）。
     *
     * @param useLocal `true` = 本地 68 点几何（EAR/MAR + 动态校准）；
     *                 `false` = 算法输出（face-sdk 1.0.6 YOLO11 四类检测 + SDK mouthOpen）。
     *
     * 默认空实现，供不支持该开关的实现忽略。
     */
    fun setLocalEyeMouthEnabled(useLocal: Boolean) {
        // 默认忽略
    }

    /**
     * 导出眼嘴动态校准状态（FACEP-020：录制起始快照写入 meta，回放恢复基准）。
     *
     * 默认返回 null，表示实现不支持状态复现。
     */
    fun exportEyeMouthCalibration(): FloatArray? = null

    /**
     * 恢复眼嘴动态校准状态（回放重跑前调用，使开合度与录制时同基准）。
     *
     * 默认空实现。
     */
    fun restoreEyeMouthCalibration(state: FloatArray?) {
        // 默认忽略
    }

    // ============================================================
    // 视线基准（base）标定 —— face-sdk 1.0.7 眼球转动中心模型
    // 默认空实现；支持 eye.dlc 几何视线的实现应重写（见 FaceIDAlgorithmImpl）。
    // 基准是**进程级共享**：在分心监测页标定一次，融合监测页直接复用。
    // ============================================================

    /** 当前生效的视线基准；未标定为 null。 */
    fun currentGazeBase(): GazeBaseCalibration? = null

    /** 是否正在采集基准帧。 */
    fun isGazeBaseCapturing(): Boolean = false

    /**
     * 开始采集视线基准。
     *
     * 实现约定：调用后由算法线程在后续帧里挑一帧质量最好的正视帧，
     * 采满/超时后自动完成标定并回调（[onGazeBaseChanged] 或 UI 轮询）。
     */
    fun beginGazeBaseCapture() {}

    /** 取消采集（不生成基准）。 */
    fun cancelGazeBaseCapture() {}

    /** 采集进度 0.0 ~ 1.0（UI 进度提示用）。 */
    fun gazeBaseProgress(): Float = 0f

    /** 采集窗口内已收集的候选帧数。 */
    fun gazeBaseCandidateFrames(): Int = 0

    /** 最近一次采集被放弃的原因（UI 提示用）；无异常时为 null。 */
    fun gazeBaseRejectReason(): String? = null

    /** 基准变化回调（标定成功时触发，可能在算法线程）。 */
    var onGazeBaseChanged: ((GazeBaseCalibration) -> Unit)?

    /**
     * 当前生效的相机内参 `[fx, fy, cx, cy, width, height]`（来自标定文件）。
     *
     * 供展示层把 `eyeCenterCam`（3D，mm）投影回原图绘制视线箭头。
     * 默认返回 null；支持投影的实现应重写。
     */
    fun cameraIntrinsic(): FloatArray? = null

    /**
     * 当前生效的相机畸变 `[k1, k2, p1, p2]`。
     *
     * 3D 点由去畸变射线反投影得到，投影回原图需再施加该畸变模型。
     * 默认返回 null（按零畸变处理）；支持投影的实现应重写。
     */
    fun cameraDistortion(): FloatArray? = null

    companion object {
        /** 行为模式：ROI 分类（输出 behaviorClass / behaviorProbs）。对应 AAR BEHAVIOR_MODE_ROI_CLS=0。 */
        const val BEHAVIOR_MODE_ROI_CLS = 0

        /** 行为模式：目标检测（输出 behaviorDet*，可同时给出多个目标的框与类别）。对应 AAR BEHAVIOR_MODE_DET=1。 */
        const val BEHAVIOR_MODE_DET = 1

        /** 行为检测类别：睁眼。对应 AAR BEHAVIOR_DET_OPEN_EYE=0。 */
        const val BEHAVIOR_DET_OPEN_EYE = 0

        /** 行为检测类别：闭眼。对应 AAR BEHAVIOR_DET_CLOSED_EYE=1。 */
        const val BEHAVIOR_DET_CLOSED_EYE = 1

        /** 行为检测类别：抽烟。对应 AAR BEHAVIOR_DET_SMOKING=2。 */
        const val BEHAVIOR_DET_SMOKING = 2

        /** 行为检测类别：打电话。对应 AAR BEHAVIOR_DET_PHONE=3。 */
        const val BEHAVIOR_DET_PHONE = 3
    }
}
