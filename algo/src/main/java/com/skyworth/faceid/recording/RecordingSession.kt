package com.skyworth.faceid.recording

import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.IOException
import java.io.RandomAccessFile

/**
 * 录像会话（FACEP-020）：一次录制产生的目录及其四类文件。
 *
 * ```
 * <sessionDir>/
 *   ├── frames.bin     压缩帧序列（流式追加）
 *   ├── index.bin      帧索引（定长 16B/帧，流式追加）
 *   ├── results.jsonl  逐帧算法结果（每行一条 JSON，流式追加）
 *   └── meta.json      会话元信息（停止时写入）
 * ```
 *
 * **写入语义**（R7 边采边压）：每帧到达立即追加，不在内存缓存整段。
 * 三个数据文件严格按帧序号一一对应（`frames.bin` 第 i 帧 ⟷ `index.bin` 第 i 条
 * ⟷ `results.jsonl` 第 i 行）。
 *
 * 线程安全：写方法 `@Synchronized`；读写不同实例（写用 [RecordingSession]，
 * 读用同一实例的 `openForRead`，回放侧单独 new 一份）。
 */
class RecordingSession(val dir: File) {

    companion object {
        const val FORMAT_VERSION = 8

        /** 像素格式：算法输入是 RGB888（FrameProcessor 收到的是 native 转换后的 RGB）。 */
        const val PIXEL_FORMAT = "rgb888"

        /**
         * 帧编码：**raw = 不压缩直存**。
         *
         * 放弃 `delta+deflate` 的原因：单线程 zlib 对 6.24MB/帧只能跑到约 4.5fps，
         * 追不上算法 8fps，队列持续溢出丢帧，导致回放时眼嘴校准器的逐帧演化次数
         * 与录制时不同、开合度无法复现。直存后写盘约 50MB/s（实测顺序写 86MB/s），
         * 可保证算法处理的每一帧都落盘。
         *
         * 旧格式 `delta+deflate` 的录像（v6）不再兼容。
         */
        const val CODEC_NAME = "raw"

        /**
         * 索引项定长：`t(4) + off(8) + len(4) + type(4)` = **20 字节**。
         *
         * `off` 必须是 8 字节：raw 直存每帧 6.24MB，第 345 帧偏移就超过 2GB，
         * 用 4 字节 Int 会溢出成负数，导致该帧之后全部读不出来
         * （`raf.seek(负数)` 抛异常 → 预解码跳过 → 播放到末尾卡住）。
         */
        const val INDEX_ENTRY_BYTES = 20

        /** frames.bin 每帧帧头长度（type 1 + rawLen 4 + compLen 4）。 */
        const val FRAME_HEADER_BYTES = 9

        /**
         * 逐帧基准定长：`eyeHigh(4) + eyeLow(4) + mouthHigh(4) + mouthLow(4)` = **16 字节**。
         *
         * 回放 seek 到中间帧时，校准器的滑动窗口演化状态无法回退，
         * 直接用该帧录制时的基准归一化，保证开合度与录制逐位一致。
         * 11fps 下约 176 字节/s，可忽略。
         */
        const val BASELINE_ENTRY_BYTES = 16

        /**
         * 索引全量载入内存的帧数上限（200 万帧 ≈ 40MB）。
         *
         * 正常单段录像最大 6GB（约 960 帧），200 万帧相当于约 69 小时，远超实际需要；
         * 设上限只为拦住损坏/误拷的 index.bin 导致的 OOM。
         */
        const val MAX_INDEX_FRAMES = 2_000_000L
    }

    private val framesFile = File(dir, "frames.bin")
    private val indexFile = File(dir, "index.bin")
    private val resultsFile = File(dir, "results.jsonl")
    private val metaFile = File(dir, "meta.json")
    private val baselineFile = File(dir, "baseline.bin")

    private var framesOut: BufferedOutputStream? = null
    private var indexOut: BufferedOutputStream? = null
    private var resultsOut: BufferedWriter? = null
    private var baselineOut: BufferedOutputStream? = null

    private var mOffset = 0L
    private var mFrameCount = 0
    private var mResultCount = 0
    /** 写入侧累计字节数（frames + index + results，不含 meta），用于单段 6GB 上限判断。 */
    private var mTotalBytes = 0L
    private var mWidth = 0
    private var mHeight = 0
    private var mFrameBytes = 0
    private var mKeyInterval = 20
    private var mStartTimeMs = 0L
    private var mClosed = false

    /** 首帧处理前的眼嘴校准状态（回放恢复基准、复现开合度用）。 */
    private var mCalibState: FloatArray? = null

    // ============================================================
    // 写入侧
    // ============================================================

    /** 打开会话目录准备写入。已存在的同名文件会被覆盖。 */
    @Throws(IOException::class)
    fun openForWrite(width: Int, height: Int, frameBytes: Int, keyInterval: Int, startTimeMs: Long) {
        if (!dir.exists() && !dir.mkdirs()) throw IOException("mkdirs failed: $dir")

        mWidth = width
        mHeight = height
        mFrameBytes = frameBytes
        mKeyInterval = keyInterval
        mStartTimeMs = startTimeMs
        mOffset = 0L
        mFrameCount = 0
        mResultCount = 0
        mTotalBytes = 0L
        mClosed = false
        mCalibState = null

        // raw 直存每帧 6.24MB：缓冲放到 1MB，一次 appendFrame 只需 ~7 次系统调用
        framesOut = BufferedOutputStream(FileOutputStream(framesFile, false), 1024 * 1024)
        indexOut = BufferedOutputStream(FileOutputStream(indexFile, false), 8 * 1024)
        resultsOut = BufferedWriter(FileWriter(resultsFile, false), 8 * 1024)
        baselineOut = BufferedOutputStream(FileOutputStream(baselineFile, false), 8 * 1024)
    }

    /**
     * 追加一帧压缩数据。
     *
     * @return 该帧在 frames.bin 中的起始偏移
     */
    @Synchronized
    @Throws(IOException::class)
    fun appendFrame(compressed: ByteArray, isKey: Boolean, rawLen: Int): Long {
        val out = framesOut ?: throw IOException("session not open")
        val off = mOffset
        val header = ByteArray(FRAME_HEADER_BYTES)
        header[0] = if (isKey) 1 else 0
        writeIntBE(header, 1, rawLen)
        writeIntBE(header, 5, compressed.size)
        out.write(header)
        out.write(compressed)
        mOffset += (FRAME_HEADER_BYTES + compressed.size).toLong()
        mTotalBytes += (FRAME_HEADER_BYTES + compressed.size).toLong()
        return off
    }

    /** 追加一条索引（20 字节）。 */
    @Synchronized
    @Throws(IOException::class)
    fun appendIndex(tMs: Int, off: Long, totalLen: Int, type: Int) {
        val out = indexOut ?: throw IOException("session not open")
        val buf = ByteArray(INDEX_ENTRY_BYTES)
        writeIntBE(buf, 0, tMs)
        writeLongBE(buf, 4, off)
        writeIntBE(buf, 12, totalLen)
        writeIntBE(buf, 16, type)
        out.write(buf)
        mFrameCount++
        mTotalBytes += INDEX_ENTRY_BYTES.toLong()
        lastAppendedTMs = tMs
    }

    /** 追加一行算法结果（JSON 文本，不含换行）。 */
    @Synchronized
    @Throws(IOException::class)
    fun appendResult(line: String) {
        val out = resultsOut ?: throw IOException("session not open")
        out.write(line)
        out.newLine()
        mResultCount++
        // 近似字节数（JSON 以 ASCII 为主，误差 < 1MB，对 6GB 上限判断无影响）
        mTotalBytes += line.length.toLong() + 1
    }

    /**
     * 追加一帧的眼嘴基准（16 字节）。`null` 时写全 0，回放侧视为该帧无基准。
     */
    @Synchronized
    @Throws(IOException::class)
    fun appendBaseline(baseline: FloatArray?) {
        val out = baselineOut ?: return
        val buf = ByteArray(BASELINE_ENTRY_BYTES)
        if (baseline != null && baseline.size >= 4) {
            for (i in 0 until 4) writeFloatBE(buf, i * 4, baseline[i])
        }
        out.write(buf)
        mTotalBytes += BASELINE_ENTRY_BYTES.toLong()
    }

    /** 刷新所有缓冲（每 2 秒调用一次，降低异常退出丢数据量）。 */
    @Synchronized
    fun flush() {
        try { framesOut?.flush() } catch (_: IOException) {}
        try { indexOut?.flush() } catch (_: IOException) {}
        try { resultsOut?.flush() } catch (_: IOException) {}
    }

    /** 正常结束：flush 并写 `status=closed` 的 meta.json。 */
    @Synchronized
    fun close(droppedFrames: Int, durationMs: Long) {
        if (mClosed) return
        flush()
        closeStreams()
        writeMeta(mFrameCount, droppedFrames, durationMs, "closed")
        mClosed = true
    }

    /** 异常结束：尽力 flush，meta 标记 `recording` 以便回放侧按索引恢复。 */
    @Synchronized
    fun closeAbnormal() {
        if (mClosed) return
        flush()
        closeStreams()
        val actual = (indexFile.length() / INDEX_ENTRY_BYTES).toInt()
        writeMeta(actual, 0, 0L, "recording")
        mClosed = true
    }

    /** 当前已写入帧数（写入侧计数，未打开读取时为 0）。 */
    @Synchronized
    fun writtenFrameCount(): Int = mFrameCount

    /**
     * 当前已写入结果行数（写入侧计数）。
     *
     * 正常情况下应与 [writtenFrameCount] 相等（第 i 帧 ⟷ 第 i 行）。
     * 停止录制时用它做一致性校验，不相等说明 `results.jsonl` 与帧已错位。
     */
    @Synchronized
    fun writtenResultCount(): Int = mResultCount

    /**
     * 当前已写入字节数（frames + index + results，写入侧累加，零 IO）。
     *
     * 用于单段 6GB 上限判断：raw 直存每帧 6.24MB，只靠时长限制无法保证不超限
     * （算法 10fps 时 120 秒就有 7.5GB）。
     */
    @Synchronized
    fun writtenBytes(): Long = mTotalBytes

    /**
     * 记录首帧处理前的眼嘴校准状态（由写入线程在第一帧调用）。
     *
     * 回放侧读取 [Meta.eyeMouthCalib] 并在重跑算法前恢复，使开合度与录制时同基准。
     */
    @Synchronized
    fun setCalibState(state: FloatArray?) {
        if (mCalibState == null) mCalibState = state
    }

    /** 最近追加帧的相对时间戳（ms），用于停止时估算时长。 */
    @Volatile
    var lastAppendedTMs: Int = 0
        private set

    /** 会话占用总字节数（五个文件之和）。 */
    fun totalBytes(): Long {
        var sum = 0L
        for (f in arrayOf(framesFile, indexFile, resultsFile, metaFile, baselineFile)) {
            if (f.exists()) sum += f.length()
        }
        return sum
    }

    private fun closeStreams() {
        try { framesOut?.close() } catch (_: IOException) {}
        try { indexOut?.close() } catch (_: IOException) {}
        try { resultsOut?.close() } catch (_: IOException) {}
        try { baselineOut?.close() } catch (_: IOException) {}
        framesOut = null
        indexOut = null
        resultsOut = null
        baselineOut = null
    }

    private fun writeMeta(frameCount: Int, dropped: Int, durationMs: Long, status: String) {
        try {
            val obj = JSONObject()
            obj.put("version", FORMAT_VERSION)
            obj.put("width", mWidth)
            obj.put("height", mHeight)
            obj.put("format", PIXEL_FORMAT)
            // 实际存储帧率（不是算法帧率）：算法约 8fps，队列溢出后典型 4~5fps。
            // 原来写死的 10 会误导排查。
            val actualFps = if (durationMs > 0) frameCount * 1000.0 / durationMs else 0.0
            obj.put("fps", Math.round(actualFps * 100) / 100.0)
            obj.put("frameBytes", mFrameBytes)
            obj.put("frameCount", frameCount)
            // 结果行数：与 frameCount 不等说明 results.jsonl 与帧已错位（正常应相等）
            obj.put("resultCount", mResultCount)
            // 逐帧眼嘴基准（baseline.bin）：回放 seek 到中间帧时用它归一化
            obj.put("baselinePerFrame", baselineFile.exists() && baselineFile.length() > 0)
            obj.put("codec", CODEC_NAME)
            obj.put("keyInterval", mKeyInterval)
            obj.put("startTimeMs", mStartTimeMs)
            obj.put("durationMs", durationMs)
            obj.put("droppedFrames", dropped)
            obj.put("status", status)
            // 眼嘴校准状态（可选）：回放恢复基准后，开合度可与录制时逐帧一致
            mCalibState?.let { arr ->
                val ja = org.json.JSONArray()
                for (v in arr) ja.put(v.toDouble())
                obj.put("eyeMouthCalib", ja)
            }
            metaFile.writeText(obj.toString(2))
        } catch (_: Exception) {
            // meta 写失败不影响已录数据（回放侧按 index.bin 恢复）
        }
    }

    // ============================================================
    // 读取侧
    // ============================================================

    /** 帧索引项（`off` 为 8 字节，支持 >2GB 的 raw 直存录像）。 */
    data class IndexEntry(val t: Int, val off: Long, val len: Int, val type: Int) {
        val isKey: Boolean get() = type == 1
    }

    /** 会话元信息。 */
    data class Meta(
        val version: Int,
        val width: Int,
        val height: Int,
        val frameBytes: Int,
        val frameCount: Int,
        val keyInterval: Int,
        val startTimeMs: Long,
        val durationMs: Long,
        val droppedFrames: Int,
        val status: String,
        /** 帧编码：`raw`（不压缩直存）/ `delta+deflate`（旧格式）。 */
        val codec: String = "delta+deflate",
        /** 首帧处理前的眼嘴校准状态；旧录像无此字段为 null。 */
        val eyeMouthCalib: FloatArray? = null
    )

    private var framesRaf: RandomAccessFile? = null
    private var indexRaf: RandomAccessFile? = null
    private var resultsRaf: RandomAccessFile? = null
    private var baselineRaf: RandomAccessFile? = null

    /** results.jsonl 每行起始偏移（打开时扫描一次，支持 O(1) 定位）。 */
    private var resultLineOffsets: LongArray = LongArray(0)

    /**
     * index.bin 全量快照（打开时一次性载入）。
     *
     * 为什么不用 `RandomAccessFile.seek + readFully` 逐次读：
     * 1. `indexRaf` 被**预解码线程**（[FramePreDecoder]）与**主线程**（`PlaybackClock`
     *    的 `positionMs/durationMs/scheduleNext`）同时使用，而 `seek` 与 `readFully`
     *    不是原子的——另一方插一次 `seek` 就会读到别的帧的索引项，导致解码取错偏移
     *    （跳帧/黑帧）或进度时间码乱跳；
     * 2. 20B/帧 × 1200 帧仅 24KB，全量入内存后 `indexAt` 变成纯数组访问，
     *    顺带省掉每帧十几次系统调用。
     */
    @Volatile
    private var mIndex: Array<IndexEntry> = emptyArray()

    private var mMeta: Meta? = null

    /**
     * 打开会话用于回放读取。校验 meta 版本与文件完整性。
     *
     * @return 成功返回 true；文件缺失或版本不符返回 false
     */
    fun openForRead(): Boolean {
        if (!framesFile.exists() || !indexFile.exists()) return false
        val meta = parseMeta() ?: return false
        if (meta.version != FORMAT_VERSION) return false

        return try {
            framesRaf = RandomAccessFile(framesFile, "r")
            indexRaf = RandomAccessFile(indexFile, "r")
            loadIndex()
            if (resultsFile.exists()) {
                resultsRaf = RandomAccessFile(resultsFile, "r")
                buildResultOffsets()
            }
            if (baselineFile.exists() && baselineFile.length() > 0) {
                baselineRaf = RandomAccessFile(baselineFile, "r")
            }
            mMeta = meta
            true
        } catch (_: IOException) {
            closeRead()
            false
        }
    }

    fun meta(): Meta? = mMeta

    /** 实际帧数（以 index.bin 长度为准，兼容异常退出）。 */
    fun frameCount(): Int {
        if (indexRaf == null) return 0
        return mIndex.size
    }

    /**
     * 读取第 i 帧索引；越界返回 null。
     *
     * 纯内存访问（见 [mIndex]），可从任意线程调用，**没有** seek 竞态。
     */
    fun indexAt(i: Int): IndexEntry? {
        val arr = mIndex
        if (i < 0 || i >= arr.size) return null
        return arr[i]
    }

    /** 一次性把 index.bin 载入 [mIndex]；长度非 20 整数倍时按整项截断（异常退出兼容）。 */
    private fun loadIndex() {
        val raf = indexRaf ?: run {
            mIndex = emptyArray()
            return
        }
        val rawCount = raf.length() / INDEX_ENTRY_BYTES
        if (rawCount <= 0L) {
            mIndex = emptyArray()
            return
        }
        // 上限保护：正常 6GB 录像约 960 帧（20KB）。损坏或被误拷的 index.bin
        // （如把 6GB 的 frames.bin 当成 index）会声称上亿帧，直接 Array(count) 会 OOM。
        // 超限按损坏处理，由 openForRead 的 catch 转为"打开失败"。
        if (rawCount > MAX_INDEX_FRAMES) {
            throw IOException("index.bin too large: $rawCount frames > $MAX_INDEX_FRAMES")
        }
        val count = rawCount.toInt()
        val buf = ByteArray(INDEX_ENTRY_BYTES)
        raf.seek(0)
        val arr = Array(count) {
            raf.readFully(buf)
            IndexEntry(
                readIntBE(buf, 0),
                readLongBE(buf, 4),
                readIntBE(buf, 12),
                readIntBE(buf, 16)
            )
        }
        mIndex = arr
    }

    /**
     * 读取第 i 帧的压缩数据（不含帧头）。
     *
     * @return 压缩数据；读取失败返回 null
     */
    fun readPayload(entry: IndexEntry): ByteArray? {
        val raf = framesRaf ?: return null
        return try {
            raf.seek(entry.off)
            val header = ByteArray(FRAME_HEADER_BYTES)
            raf.readFully(header)
            val compLen = readIntBE(header, 5)
            // 上界用 meta.frameBytes（raw 直存时 compLen 恰等于它）：
            // 原来固定 64MB 过宽，header 损坏成 60MB 时会先分配 60MB 再 EOF 失败，单次就可能 OOM。
            val limit = mMeta?.frameBytes?.takeIf { it > 0 } ?: (64 * 1024 * 1024)
            if (compLen <= 0 || compLen > limit) return null
            val payload = ByteArray(compLen)
            raf.readFully(payload)
            payload
        } catch (_: IOException) {
            null
        }
    }

    /** 读取第 i 帧的算法结果原始 JSON 行；无结果返回 null。 */
    fun resultLineAt(i: Int): String? {
        val raf = resultsRaf ?: return null
        if (i < 0 || i >= resultLineOffsets.size) return null
        val start = resultLineOffsets[i]
        val end = if (i + 1 < resultLineOffsets.size) resultLineOffsets[i + 1] else raf.length()
        val len = (end - start).toInt()
        if (len <= 0 || len > 64 * 1024) return null
        return try {
            raf.seek(start)
            val buf = ByteArray(len)
            raf.readFully(buf)
            String(buf, Charsets.UTF_8).trim()
        } catch (_: IOException) {
            null
        }
    }

    /**
     * 读取第 i 帧录制时的眼嘴基准 `[eyeHigh, eyeLow, mouthHigh, mouthLow]`。
     *
     * 无 baseline.bin（旧录像）或该帧无基准时返回 null，调用方回退到校准器自身演化。
     */
    @Synchronized
    fun baselineAt(i: Int): FloatArray? {
        val raf = baselineRaf ?: return null
        if (i < 0) return null
        val pos = i.toLong() * BASELINE_ENTRY_BYTES
        if (pos + BASELINE_ENTRY_BYTES > raf.length()) return null
        return try {
            raf.seek(pos)
            val buf = ByteArray(BASELINE_ENTRY_BYTES)
            raf.readFully(buf)
            val out = FloatArray(4) { readFloatBE(buf, it * 4) }
            // 全 0 表示该帧没有基准（录制首帧竞态等）
            if (out[0] == 0f && out[1] == 0f && out[2] == 0f && out[3] == 0f) null else out
        } catch (_: IOException) {
            null
        }
    }

    /** 关闭读取句柄。 */
    fun closeRead() {
        try { framesRaf?.close() } catch (_: IOException) {}
        try { indexRaf?.close() } catch (_: IOException) {}
        try { resultsRaf?.close() } catch (_: IOException) {}
        try { baselineRaf?.close() } catch (_: IOException) {}
        framesRaf = null
        indexRaf = null
        resultsRaf = null
        baselineRaf = null
        mIndex = emptyArray()
        mMeta = null
    }

    /** 扫描 results.jsonl 建立行偏移表（支持随机帧定位）。 */
    private fun buildResultOffsets() {
        val raf = resultsRaf ?: return
        val offsets = ArrayList<Long>(4096)
        raf.seek(0)
        offsets.add(0L)
        val buf = ByteArray(8 * 1024)
        var pos = 0L
        while (true) {
            val n = raf.read(buf)
            if (n <= 0) break
            for (k in 0 until n) {
                if (buf[k] == '\n'.code.toByte()) offsets.add(pos + k + 1)
            }
            pos += n
        }
        // 文件以换行结尾时会多一条指向 EOF 的偏移，去掉
        if (offsets.size > 1 && offsets.last() >= raf.length()) {
            offsets.removeAt(offsets.size - 1)
        }
        resultLineOffsets = offsets.toLongArray()
    }

    private fun parseMeta(): Meta? {
        if (!metaFile.exists()) return null
        return try {
            val obj = JSONObject(metaFile.readText())
            Meta(
                version = obj.optInt("version", 0),
                width = obj.optInt("width", 0),
                height = obj.optInt("height", 0),
                frameBytes = obj.optInt("frameBytes", 0),
                frameCount = obj.optInt("frameCount", 0),
                keyInterval = obj.optInt("keyInterval", 20),
                startTimeMs = obj.optLong("startTimeMs", 0),
                durationMs = obj.optLong("durationMs", 0),
                droppedFrames = obj.optInt("droppedFrames", 0),
                status = obj.optString("status", "recording"),
                codec = obj.optString("codec", "delta+deflate"),
                eyeMouthCalib = obj.optJSONArray("eyeMouthCalib")?.let { a ->
                    FloatArray(a.length()) { a.optDouble(it, 0.0).toFloat() }
                }
            )
        } catch (_: Exception) {
            null
        }
    }
}

// ============================================================
// 大端序读写工具
// ============================================================

internal fun writeIntBE(buf: ByteArray, off: Int, v: Int) {
    buf[off] = (v ushr 24).toByte()
    buf[off + 1] = (v ushr 16).toByte()
    buf[off + 2] = (v ushr 8).toByte()
    buf[off + 3] = v.toByte()
}

internal fun readIntBE(buf: ByteArray, off: Int): Int =
    ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)

/** 写 8 字节大端（帧数据偏移，支持 >2GB 的 raw 直存录像）。 */
internal fun writeLongBE(buf: ByteArray, off: Int, v: Long) {
    for (i in 0 until 8) {
        buf[off + i] = (v ushr (56 - i * 8)).toByte()
    }
}

internal fun readLongBE(buf: ByteArray, off: Int): Long {
    var v = 0L
    for (i in 0 until 8) {
        v = (v shl 8) or (buf[off + i].toLong() and 0xFF)
    }
    return v
}

/** 写 4 字节大端 Float（逐帧眼嘴基准）。 */
internal fun writeFloatBE(buf: ByteArray, off: Int, v: Float) {
    writeIntBE(buf, off, java.lang.Float.floatToIntBits(v))
}

internal fun readFloatBE(buf: ByteArray, off: Int): Float =
    java.lang.Float.intBitsToFloat(readIntBE(buf, off))
