package com.skyworth.faceid.algorithm

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.max

/**
 * 人脸录入与识别管理器（FACEP-012 细化）。
 *
 * - **多角度录入**：前 / 左 / 右三个角度各采集一组稳定帧，融合为一个模板，每人最多 3 个模板
 * - **识别**：每人先取其模板中的最高相似度，再跨人比较；候选需连续多帧一致才确认身份
 * - **管理**：支持按名称删除已录入的人脸
 * - **存储**：JSON 文件持久化到应用内部存储（兼容旧的单模板格式）
 * - **并发安全**：人脸库与录入缓冲读写均加锁（录入/删除在 UI 线程、识别在算法线程）
 */
class FaceEnrollmentManager(
    context: Context,
    private val mAlgorithm: FaceIDAlgorithmImpl
) {

    companion object {
        /** 录入角度槽位：正前方。 */
        const val SLOT_FRONT = 0
        /** 录入角度槽位：向左转头。 */
        const val SLOT_LEFT = 1
        /** 录入角度槽位：向右转头。 */
        const val SLOT_RIGHT = 2
        /** 角度槽位总数（前 / 左 / 右）。 */
        const val SLOT_COUNT = 3

        /** 融合时剔除的最差样本比例（按与均值的余弦相似度排序）。 */
        private const val OUTLIER_DROP_RATIO = 0.2f
    }

    private val TAG = "FaceEnroll"

    private val mDbFile = File(context.filesDir, "face_enrollments.json")

    /** 已录入的人脸库：名称 → 各角度模板（每个模板 512 维），按录入顺序排列。 */
    private val mGallery = linkedMapOf<String, MutableList<FloatArray>>()

    /** 匹配阈值（余弦相似度）。 */
    private val MATCH_THRESHOLD = 0.55f

    /** 最佳匹配与次优匹配的最小间隔，防止身份来回跳。 */
    private val MATCH_MARGIN = 0.05f

    /** 录入时每帧所需的最低检测置信度。 */
    private val ENROLL_CONFIDENCE = 0.65f

    /** 单个角度采集的目标帧数（~20fps 下约 1 秒）。 */
    private val SLOT_CAPTURE_FRAMES = 20

    /** 身份确认所需的连续命中帧数（防单帧误识别，~20fps 下约 0.4s）。 */
    private val CONFIRM_FRAMES = 8

    /** 身份退出所需的连续未命中帧数。 */
    private val RELEASE_FRAMES = 3

    /** 默认命名建议池（山海经异兽名），供命名对话框兜底。 */
    private val SHENHAI_NAMES = listOf(
        "饕餮", "混沌", "穷奇", "梼杌", "夔牛", "獬豸",
        "白泽", "麒麟", "重明鸟", "毕方", "九尾狐", "应龙"
    )

    /** 是否处于手动录入模式。 */
    @Volatile
    var isEnrolling: Boolean = false
        private set

    /** 当前正在采集的角度槽位；-1 表示当前未在采集。 */
    @Volatile
    private var mActiveSlot = -1

    /** 最近一次完成采集的角度槽位（供 UI 感知完成事件）；-1 表示本轮尚无完成。 */
    @Volatile
    private var mLastFinishedSlot = -1

    /** 采集完成事件计数：每完成一个角度 +1，重复采集同一角度也会递增。 */
    @Volatile
    private var mFinishedCounter = 0

    /** 当前角度已采集的帧缓冲。 */
    private val mSlotBuffer = ArrayList<FloatArray>()

    /** 各角度已融合的模板；null 表示该角度尚未采集。 */
    private val mSlotTemplates = arrayOfNulls<FloatArray>(SLOT_COUNT)

    /** 已确认的对外身份；null 表示尚未确认（UI 显示"未录入"）。 */
    private var mConfirmedName: String? = null

    /** 正在累计的候选身份。 */
    private var mPendingName: String? = null

    /** 候选身份连续出现的帧数。 */
    private var mPendingFrames = 0

    /** 最近一次比对得到的最高余弦相似度（诊断用）；-1 表示无有效比对结果。 */
    @Volatile
    private var mLastMatchSimilarity = -1f

    /**
     * 当前**已确认身份**对应的相似度；-1 表示无确认身份。
     *
     * UI 展示必须用该值而非 [mLastMatchSimilarity]：后者是当帧最高分，
     * 可能与已确认身份不是同一个人（切换过渡期、侧脸时误配）。
     */
    @Volatile
    private var mConfirmedSimilarity = -1f

    init {
        load()
    }

    // ============================================================
    // 识别
    // ============================================================

    data class RecognitionResult(
        val name: String?,
        val isNewEnroll: Boolean
    )

    /** 单帧比对结果：最佳候选人名（null=未命中阈值）与其相似度。 */
    private data class MatchCandidate(
        val name: String?,
        val similarity: Float
    )

    /**
     * 识别（FACEP-012：**仅匹配，不再自动录入**）。
     *
     * - 候选身份连续 [CONFIRM_FRAMES] 帧一致 → 确认为该人；
     * - 未命中（库外人脸）连续 [RELEASE_FRAMES] 帧 → 判定为"未录入"；
     * - 录入模式下 → 返回 `(null, false)`，且冻结时序状态（不干扰录入采集）。
     */
    fun recognize(emb: FloatArray, @Suppress("UNUSED_PARAMETER") score: Float,
                  @Suppress("UNUSED_PARAMETER") liveness: Float): RecognitionResult {
        if (emb.size != 512) return RecognitionResult(null, false)
        // 录入模式下不识别，避免干扰采集（同时冻结身份状态机）
        if (isEnrolling) return RecognitionResult(null, false)

        val name = synchronized(this) { updateIdentity(matchBest(emb)) }
        return RecognitionResult(name, false)
    }

    /**
     * 身份确认状态机（时序冗余，抑制单帧误识别）。
     *
     * - 候选与当前确认身份一致 → 清零计数，沿用当前身份；
     * - 候选连续出现 [CONFIRM_FRAMES] 帧 → 确认（首次进入或切换身份）；
     * - 候选为 null（未命中）连续 [RELEASE_FRAMES] 帧 → 退出为"未录入"。
     *
     * 库外人偶发一帧被判为某人时，下一帧候选回到 null 即重置计数，永不确认。
     */
    private fun updateIdentity(match: MatchCandidate): String? {
        val candidate = match.name
        if (candidate == mConfirmedName) {
            mPendingName = null
            mPendingFrames = 0
            // 仅当帧候选就是已确认身份时才刷新相似度，保证展示分值与姓名同源
            if (candidate != null) mConfirmedSimilarity = match.similarity
            return mConfirmedName
        }
        if (candidate == mPendingName) {
            mPendingFrames++
        } else {
            mPendingName = candidate
            mPendingFrames = 1
        }
        if (candidate != null) {
            if (mPendingFrames >= CONFIRM_FRAMES) {
                Log.i(TAG, "confirm: $candidate ($mPendingFrames frames, " +
                        "sim=${"%.3f".format(match.similarity)})")
                mConfirmedName = candidate
                mConfirmedSimilarity = match.similarity
                mPendingName = null
                mPendingFrames = 0
            }
        } else if (mPendingFrames >= RELEASE_FRAMES) {
            if (mConfirmedName != null) {
                Log.i(TAG, "release: $mConfirmedName ($mPendingFrames frames)")
            }
            mConfirmedName = null
            mConfirmedSimilarity = -1f
            mPendingName = null
            mPendingFrames = 0
        }
        return mConfirmedName
    }

    /**
     * 在已录入库中找最佳匹配；命中返回名称，否则返回 null。
     *
     * 每人先在其多个角度模板中取最高相似度，再跨人比较，
     * 保证 [MATCH_MARGIN] 始终是"人 vs 人"的间隔，而非"模板 vs 模板"。
     */
    private fun matchBest(emb: FloatArray): MatchCandidate {
        if (mGallery.isEmpty()) {
            mLastMatchSimilarity = -1f
            return MatchCandidate(null, -1f)
        }
        var bestName: String? = null
        var bestSim = -1f
        var secondSim = -1f
        for ((name, templates) in mGallery) {
            var sim = -1f
            for (t in templates) {
                val s = mAlgorithm.compare(t, emb)
                if (s > sim) sim = s
            }
            if (sim > bestSim) {
                secondSim = bestSim
                bestSim = sim
                bestName = name
            } else if (sim > secondSim) {
                secondSim = sim
            }
        }
        // 无论是否命中阈值都记录最高相似度（诊断用）
        mLastMatchSimilarity = bestSim
        if (bestName != null && bestSim >= MATCH_THRESHOLD) {
            if (mGallery.size <= 1 || bestSim - secondSim >= MATCH_MARGIN) {
                return MatchCandidate(bestName, bestSim)
            }
            Log.d(TAG, "reject: best=$bestName sim=${String.format("%.3f", bestSim)} " +
                    "second=${String.format("%.3f", secondSim)} margin=${String.format("%.3f", bestSim - secondSim)}")
        }
        return MatchCandidate(null, bestSim)
    }

    // ============================================================
    // 手动录入（多角度采集）
    // ============================================================

    /** 进入手动录入模式：清空上次残留的角度模板，等待 UI 逐个触发角度采集。 */
    fun startManualEnrollment() {
        synchronized(this) {
            isEnrolling = true
            mActiveSlot = -1
            mSlotBuffer.clear()
            mLastFinishedSlot = -1
            mFinishedCounter = 0
            for (i in 0 until SLOT_COUNT) {
                mSlotTemplates[i] = null
            }
        }
        Log.i(TAG, "startManualEnrollment: enrolling")
    }

    /** 结束手动录入模式（成功保存或取消时调用）。 */
    fun stopManualEnrollment() {
        synchronized(this) {
            isEnrolling = false
            mActiveSlot = -1
            mSlotBuffer.clear()
        }
        Log.i(TAG, "stopManualEnrollment")
    }

    /**
     * 开始采集指定角度。
     *
     * 支持重复采集：已采集的角度再次调用会重新采集，完成时覆盖旧模板。
     *
     * @param slot [SLOT_FRONT] / [SLOT_LEFT] / [SLOT_RIGHT]
     * @return 成功进入采集返回 true；非录入态或槽位非法返回 false
     */
    fun startSlotCapture(slot: Int): Boolean {
        if (slot < 0 || slot >= SLOT_COUNT) return false
        synchronized(this) {
            if (!isEnrolling) return false
            mActiveSlot = slot
            mSlotBuffer.clear()
        }
        Log.i(TAG, "startSlotCapture: slot=$slot")
        return true
    }

    /** 取消当前角度的采集中（已采集的帧丢弃，不影响其他角度）。 */
    fun cancelSlotCapture() {
        synchronized(this) {
            if (mActiveSlot >= 0) {
                Log.i(TAG, "cancelSlotCapture: slot=$mActiveSlot")
            }
            mActiveSlot = -1
            mSlotBuffer.clear()
        }
    }

    /**
     * 录入模式下采集稳定人脸帧（仅在 [startSlotCapture] 之后累积）。
     *
     * @return `true` 表示本帧完成了某个角度的采集（融合结果已就绪）
     */
    fun onEnrollmentFrame(emb: FloatArray, score: Float): Boolean {
        var finishedSlot = -1
        synchronized(this) {
            val slot = mActiveSlot
            if (!isEnrolling || slot < 0) return false
            if (emb.size != 512) return false
            if (score < ENROLL_CONFIDENCE) return false

            mSlotBuffer.add(emb.copyOf())
            if (mSlotBuffer.size >= SLOT_CAPTURE_FRAMES) {
                mSlotTemplates[slot] = fuseSamples(mSlotBuffer)
                mSlotBuffer.clear()
                mActiveSlot = -1
                mLastFinishedSlot = slot
                mFinishedCounter++
                finishedSlot = slot
            }
        }
        if (finishedSlot >= 0) {
            Log.i(TAG, "onEnrollmentFrame: slot $finishedSlot captured (frames=$SLOT_CAPTURE_FRAMES)")
        }
        return finishedSlot >= 0
    }

    /** 指定角度是否已采集完成。 */
    fun isSlotCaptured(slot: Int): Boolean = synchronized(this) {
        slot in 0 until SLOT_COUNT && mSlotTemplates[slot] != null
    }

    /** 已采集完成的角度数量。 */
    fun capturedSlotCount(): Int = synchronized(this) {
        mSlotTemplates.count { it != null }
    }

    /** 前 / 左 / 右三个角度是否全部采集完成。 */
    fun isAllSlotsCaptured(): Boolean = synchronized(this) {
        mSlotTemplates.all { it != null }
    }

    /** 待命名的特征向量（取第一个已采集角度，仅兼容旧调用方）。 */
    fun pendingEmbedding(): FloatArray? = synchronized(this) {
        mSlotTemplates.firstOrNull { it != null }
    }

    /** 最近一次比对得到的最高余弦相似度（诊断用）；-1 表示无有效比对结果。 */
    fun lastMatchSimilarity(): Float = mLastMatchSimilarity

    /** 当前已确认身份对应的相似度；-1 表示无确认身份（UI 展示应使用该值）。 */
    fun confirmedSimilarity(): Float = mConfirmedSimilarity

    /** 最近一次完成采集的角度；-1 表示本轮尚无完成。 */
    fun lastFinishedSlot(): Int = mLastFinishedSlot

    /** 采集完成事件计数，每完成一个角度 +1（重复采集同一角度也会递增）。 */
    fun finishedCounter(): Int = mFinishedCounter

    /** 单个角度采集的目标帧数，供 UI 展示进度。 */
    fun slotCaptureFrames(): Int = SLOT_CAPTURE_FRAMES

    // ============================================================
    // 录入保存 / 删除
    // ============================================================

    /**
     * 保存当前已采集的多角度模板。
     *
     * @return 成功返回 true；名称为空/重名、或尚无任何角度采集完成返回 false
     */
    fun addEnrolledFace(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            Log.w(TAG, "addEnrolledFace: empty name")
            return false
        }
        val templateCount = synchronized(this) {
            if (mGallery.containsKey(trimmed)) {
                Log.w(TAG, "addEnrolledFace: name exists: $trimmed")
                -1
            } else {
                val templates = mSlotTemplates.filterNotNull().map { it.copyOf() }
                if (templates.isEmpty()) {
                    Log.w(TAG, "addEnrolledFace: no captured template")
                    -1
                } else {
                    mGallery[trimmed] = templates.toMutableList()
                    templates.size
                }
            }
        }
        if (templateCount < 0) return false
        save()
        Log.i(TAG, "addEnrolledFace: $trimmed (templates=$templateCount, total=${getCount()})")
        return true
    }

    /**
     * 保存单模板人脸（兼容旧调用方，如外部测试或导入）。
     *
     * @return 成功返回 true；名称空白/重名、特征维度非 512 返回 false
     */
    fun addEnrolledFace(name: String, emb: FloatArray): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || emb.size != 512) {
            Log.w(TAG, "addEnrolledFace: invalid name or embedding")
            return false
        }
        synchronized(this) {
            if (mGallery.containsKey(trimmed)) {
                Log.w(TAG, "addEnrolledFace: name exists: $trimmed")
                return false
            }
            mGallery[trimmed] = mutableListOf(emb.copyOf())
        }
        save()
        Log.i(TAG, "addEnrolledFace: $trimmed (total=${getCount()})")
        return true
    }

    /** 删除一个已录入的人脸。返回是否成功删除。 */
    fun deleteFace(name: String): Boolean {
        val removed = synchronized(this) { mGallery.remove(name) != null }
        if (removed) {
            save()
            Log.i(TAG, "deleteFace: $name (total=${getCount()})")
        } else {
            Log.w(TAG, "deleteFace: not found: $name")
        }
        return removed
    }

    fun getEnrolledNames(): Set<String> = synchronized(this) { mGallery.keys.toSet() }

    fun getCount(): Int = synchronized(this) { mGallery.size }

    /** 默认命名建议（未使用的异兽名），供命名对话框兜底。 */
    fun defaultNameCandidates(): List<String> = synchronized(this) {
        SHENHAI_NAMES.filter { it !in mGallery.keys }
    }

    // ============================================================
    // 样本融合
    // ============================================================

    /**
     * 多帧融合：先求均值，再剔除与均值最不相似的 [OUTLIER_DROP_RATIO] 样本后重算均值。
     *
     * 样本数少于 5 时不做剔除（信息不足，强行剔除反而放大噪声）。
     */
    private fun fuseSamples(samples: List<FloatArray>): FloatArray {
        val valid = samples.filter { it.size == 512 }
        if (valid.isEmpty()) return FloatArray(512)
        val mean = meanOf(valid)
        if (valid.size < 5) return mean
        val sorted = valid.sortedBy { mAlgorithm.compare(it, mean) }
        val drop = max(1, (sorted.size * OUTLIER_DROP_RATIO).toInt())
        val kept = sorted.drop(drop)
        return if (kept.isEmpty()) mean else meanOf(kept)
    }

    /** 逐维算术平均。 */
    private fun meanOf(samples: List<FloatArray>): FloatArray {
        val out = FloatArray(512)
        for (s in samples) {
            for (i in 0 until 512) out[i] += s[i]
        }
        val n = samples.size.toFloat()
        for (i in 0 until 512) out[i] /= n
        return out
    }

    // ============================================================
    // 存储
    // ============================================================

    private fun load() {
        if (!mDbFile.exists()) return
        try {
            val text = mDbFile.readText()
            val arr = JSONArray(text)
            synchronized(this) {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val name = obj.getString("name")
                    val templates = ArrayList<FloatArray>()
                    if (obj.has("templates")) {
                        val tArr = obj.getJSONArray("templates")
                        for (j in 0 until tArr.length()) {
                            templates.add(toFloatArray(tArr.getJSONArray(j)))
                        }
                    } else if (obj.has("emb")) {
                        // 兼容旧格式：单模板 {"name": ..., "emb": [...]}
                        templates.add(toFloatArray(obj.getJSONArray("emb")))
                    }
                    if (templates.isNotEmpty()) {
                        mGallery[name] = templates
                    }
                }
            }
            Log.i(TAG, "loaded ${getCount()} enrollments")
        } catch (e: Exception) {
            Log.e(TAG, "load failed", e)
        }
    }

    private fun save() {
        try {
            val arr = JSONArray()
            synchronized(this) {
                for ((name, templates) in mGallery) {
                    val obj = JSONObject()
                    obj.put("name", name)
                    val tArr = JSONArray()
                    for (t in templates) {
                        val embArr = JSONArray()
                        for (v in t) embArr.put(v.toDouble())
                        tArr.put(embArr)
                    }
                    obj.put("templates", tArr)
                    arr.put(obj)
                }
            }
            mDbFile.writeText(arr.toString(2))
        } catch (e: Exception) {
            Log.e(TAG, "save failed", e)
        }
    }

    private fun toFloatArray(arr: JSONArray): FloatArray =
        FloatArray(arr.length()) { arr.getDouble(it).toFloat() }
}
