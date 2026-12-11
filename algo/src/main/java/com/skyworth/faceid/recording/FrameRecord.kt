package com.skyworth.faceid.recording

import com.skyworth.faceid.algorithm.IFaceIDAlgorithm

/**
 * 逐帧算法结果记录（FACEP-020 §2.4）。
 *
 * 序列化为 `results.jsonl` 的一行，用于回放时**不重跑算法**即可复盘当时判定。
 * 同时保留原始分类（[behRaw]）与确认结果（[beh]），便于诊断时序延时。
 */
data class FrameRecord(
    /** 帧序号，与 frames.bin / index.bin 对齐。 */
    val i: Int,
    /** 相对会话起始的时间戳（ms）。 */
    val t: Int,
    /** 识别结果：姓名 / detected / unregistered / spoof / ""（无人脸）。 */
    val faceId: String,
    /** 人脸比对相似度；-1 表示无有效比对。 */
    val sim: Float,
    /** 人脸检测置信度。 */
    val conf: Float,
    /** 睁眼判定。 */
    val eyeOpen: Boolean,
    /** 张嘴判定。 */
    val mouthOpen: Boolean,
    /** 嘴部连续开合度（0~1，1=全张）。 */
    val mouthRatio: Float,
    /** 疲劳等级 0=正常 1=轻度 2=中度 3=重度。 */
    val fatigue: Int,
    /** 时序确认后的行为类别 0=正常 1=抽烟 2=打电话。 */
    val beh: Int,
    /** 本帧原始行为类别（未时序确认）。 */
    val behRaw: Int,
    /** 行为概率分布 [P正常, P抽烟, P电话]。 */
    val behProbs: FloatArray,
    /** 分心状态 0=专注 1=分心。 */
    val distract: Int,
    /** 视线落点编号；-1 表示未命中。 */
    val zone: Int
) {

    companion object {
        /**
         * 从算法结果构造记录。
         *
         * @param confirmedBehavior 时序确认后的行为类别（来自 AlgoSession，**本帧**）
         * @param rawBehavior 本帧原始行为类别（检测聚合后、未时序确认；-1=无效/无人脸）
         * @param fatigueLevel 疲劳等级（来自 AlgoSession，**本帧**）
         */
        fun from(
            i: Int,
            t: Int,
            result: IFaceIDAlgorithm.FaceIDResult,
            confirmedBehavior: Int,
            rawBehavior: Int,
            fatigueLevel: Int
        ): FrameRecord {
            val probs = result.behaviorProbsSafe ?: FloatArray(3)
            return FrameRecord(
                i = i,
                t = t,
                faceId = result.faceId,
                sim = result.matchSimilarity,
                conf = result.confidence,
                eyeOpen = result.eyeOpen,
                mouthOpen = result.mouthOpen,
                mouthRatio = result.mouthOpenRatio,
                fatigue = fatigueLevel,
                beh = confirmedBehavior,
                // 与 beh 同源：都来自本帧检测聚合，而不是恒为 0 的 behaviorClass
                behRaw = rawBehavior,
                behProbs = probs,
                distract = if (result.gazeDistracted >= 0.5f) 1 else 0,
                zone = result.zoneId.toInt()
            )
        }
    }

    /** 序列化为单行 JSON（手写拼接，避免反射开销）。 */
    fun toJsonLine(): String = buildString(256) {
        append("{\"i\":").append(i)
        append(",\"t\":").append(t)
        append(",\"faceId\":\"").append(escape(faceId)).append('"')
        append(",\"sim\":").append(fmt(sim))
        append(",\"conf\":").append(fmt(conf))
        append(",\"eyeOpen\":").append(if (eyeOpen) 1 else 0)
        append(",\"mouthOpen\":").append(if (mouthOpen) 1 else 0)
        append(",\"mouthRatio\":").append(fmt(mouthRatio))
        append(",\"fatigue\":").append(fatigue)
        append(",\"beh\":").append(beh)
        append(",\"behRaw\":").append(behRaw)
        append(",\"behProbs\":[")
        append(fmt(behProbs.getOrElse(0) { 0f })).append(',')
        append(fmt(behProbs.getOrElse(1) { 0f })).append(',')
        append(fmt(behProbs.getOrElse(2) { 0f })).append(']')
        append(",\"distract\":").append(distract)
        append(",\"zone\":").append(zone)
        append('}')
    }

    private fun fmt(v: Float): String = when {
        v.isNaN() || v.isInfinite() -> "-1"
        else -> String.format(java.util.Locale.US, "%.3f", v)
    }

    private fun escape(s: String): String =
        if (s.indexOf('"') < 0 && s.indexOf('\\') < 0) s
        else s.replace("\\", "\\\\").replace("\"", "\\\"")
}
