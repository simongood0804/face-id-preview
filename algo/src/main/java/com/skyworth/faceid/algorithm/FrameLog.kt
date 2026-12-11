package com.skyworth.faceid.algorithm

/**
 * 每帧诊断日志开关。
 *
 * 默认**关闭**：EYE-CAL / EYE-CMP、行为探测等逐帧日志会刷屏，把 [PERF] / [APP-PERF]
 * 这类汇总日志淹没。需要重新采集眼嘴阈值或双方案对比数据时，改为 true 重新出包。
 */
object FrameLog {
    const val VERBOSE = false
}
