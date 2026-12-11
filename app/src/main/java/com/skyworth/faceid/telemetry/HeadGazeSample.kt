package com.skyworth.faceid.telemetry

import com.skyworth.faceid.algorithm.IFaceIDAlgorithm
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.sin

/**
 * 一帧头姿 / 视线的局域网快照（车辆系，单位 mm / 度）。
 *
 * 数据来源全部是 [IFaceIDAlgorithm.FaceIDResult] 的**只读拷贝**：算法回调线程里
 * 完成转换后就不再引用算法对象，避免跨线程持有底层缓冲。
 *
 * 坐标系与 [IFaceIDAlgorithm.FaceIDResult.headDeviation] 一致：
 * X 右 / Y 前 / Z 上；pitch 抬头为正、yaw 右转为正、roll 右倾为正。
 * [quat] 为 Rerun 需要的 `xyzw` 四元数，按 `Rz(-yaw)·Ry(roll)·Rx(pitch)` 构造。
 */
class HeadGazeSample(
    /** 采样时刻（wall clock，ms），PC 侧用 `frame` 时间线对齐。 */
    val timestampMs: Long,
    val headValid: Boolean,
    val pitch: Float,
    val yaw: Float,
    val roll: Float,
    /** 头心位置（车辆系，mm）；null 表示该帧无头姿。 */
    val pos: FloatArray?,
    /** 头姿四元数 xyzw。 */
    val quat: FloatArray,
    /** 世界系视线（外参已设置且至少一眼有效）。 */
    val gazeValid: Boolean,
    /** 左右眼中心（车辆系，mm），不可用为 null。 */
    val eyeL: FloatArray?,
    val eyeR: FloatArray?,
    /** 左右眼视线单位向量（车辆系），不可用为 null。 */
    val gazeL: FloatArray?,
    val gazeR: FloatArray?,
) {

    /** 序列化为单个 UDP datagram 的 JSON 文本。 */
    fun toJson(): String {
        val o = JSONObject()
        o.put("v", VERSION)
        o.put("t", timestampMs)
        o.put("headValid", if (headValid) 1 else 0)
        o.put("pitch", pitch.toDouble())
        o.put("yaw", yaw.toDouble())
        o.put("roll", roll.toDouble())
        pos?.let { o.put("pos", it.toJsonArray()) }
        o.put("quat", quat.toJsonArray())
        o.put("gazeValid", if (gazeValid) 1 else 0)
        eyeL?.let { o.put("eyeL", it.toJsonArray()) }
        eyeR?.let { o.put("eyeR", it.toJsonArray()) }
        gazeL?.let { o.put("gazeL", it.toJsonArray()) }
        gazeR?.let { o.put("gazeR", it.toJsonArray()) }
        return o.toString()
    }

    companion object {
        const val VERSION = 1

        /**
         * 从算法结果抽取一帧；既无头姿也无世界系视线时返回 null（无需发送）。
         *
         * 头姿优先用 [IFaceIDAlgorithm.FaceIDResult.headDeviation]（语义明确），
         * 不用 `headHwRot`（其矩阵/欧拉语义不可靠，见 FaceOverlayBridge 注释）。
         */
        fun from(result: IFaceIDAlgorithm.FaceIDResult): HeadGazeSample? {
            val dev = result.headDeviation
            val gazeValid = result.gazeWorldValid == 1 && result.gazeWorldDir != null
            val pos = result.headHwT?.takeIf { it.size >= 3 }?.copyOf(3)
            if (dev == null && !gazeValid) return null

            val pitch = dev?.getOrNull(0) ?: 0f
            val yaw = dev?.getOrNull(1) ?: 0f
            val roll = dev?.getOrNull(2) ?: 0f
            val quat = quatFromDeviation(pitch, yaw, roll)

            fun vec3(a: Array<FloatArray>?, i: Int): FloatArray? =
                a?.getOrNull(i)?.takeIf { it.size >= 3 }?.copyOf(3)

            return HeadGazeSample(
                timestampMs = System.currentTimeMillis(),
                headValid = dev != null,
                pitch = pitch,
                yaw = yaw,
                roll = roll,
                pos = pos,
                quat = quat,
                gazeValid = gazeValid,
                eyeL = if (gazeValid) vec3(result.eyeCenterWorld, 0) else null,
                eyeR = if (gazeValid) vec3(result.eyeCenterWorld, 1) else null,
                gazeL = if (gazeValid) vec3(result.gazeWorldDir, 0) else null,
                gazeR = if (gazeValid) vec3(result.gazeWorldDir, 1) else null,
            )
        }

        /**
         * 欧拉角（度）→ 四元数 xyzw，旋转顺序 `Rz(-yaw)·Ry(roll)·Rx(pitch)`。
         *
         * 车辆系 X 右 / Y 前 / Z 上：右转为负向绕 Z，抬头为正向绕 X，右倾为正向绕 Y。
         */
        private fun quatFromDeviation(pitchDeg: Float, yawDeg: Float, rollDeg: Float): FloatArray {
            val p = Math.toRadians(pitchDeg.toDouble()) / 2.0
            val r = Math.toRadians(rollDeg.toDouble()) / 2.0
            val y = Math.toRadians(-yawDeg.toDouble()) / 2.0

            val qx = floatArrayOf(sin(p).toFloat(), 0f, 0f, cos(p).toFloat())
            val qy = floatArrayOf(0f, sin(r).toFloat(), 0f, cos(r).toFloat())
            val qz = floatArrayOf(0f, 0f, sin(y).toFloat(), cos(y).toFloat())
            return mul(qz, mul(qy, qx))
        }

        /** 四元数乘法（xyzw）。 */
        private fun mul(a: FloatArray, b: FloatArray): FloatArray {
            val ax = a[0]; val ay = a[1]; val az = a[2]; val aw = a[3]
            val bx = b[0]; val by = b[1]; val bz = b[2]; val bw = b[3]
            return floatArrayOf(
                aw * bx + ax * bw + ay * bz - az * by,
                aw * by - ax * bz + ay * bw + az * bx,
                aw * bz + ax * by - ay * bx + az * bw,
                aw * bw - ax * bx - ay * by - az * bz,
            )
        }

    }
}

private fun FloatArray.toJsonArray(): JSONArray {
    val arr = JSONArray()
    for (v in this) arr.put(v.toDouble())
    return arr
}
