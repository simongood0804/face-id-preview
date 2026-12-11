package com.skyworth.faceid.recording

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录像仓库（FACEP-020）：会话目录的创建、枚举、删除与容量淘汰。
 *
 * 目录结构：`<rootDir>/<yyyyMMdd_HHmmss>/`，每个子目录是一个 [RecordingSession]。
 *
 * 容量策略：总量超过 [limitBytes] 时按 `meta.json` 的 `startTimeMs`（缺失时用目录名）
 * 从旧到新淘汰，直到低于上限。正在录制的会话不会被淘汰。
 */
class RecordingRepository(
    private val rootDir: File,
    private val limitBytes: Long = DEFAULT_LIMIT_BYTES
) {

    companion object {
        private const val TAG = "RecordingRepo"

        /**
         * 默认总容量上限 **20GB**。
         *
         * raw 直存后单段最大 6GB（`RecordingController.SEGMENT_MAX_BYTES`），
         * 原来的 8GB 上限只够存 1 段多一点、会频繁淘汰；`/data` 实测有 38GB 可用，
         * 20GB 约可保留 3 段满长度录像，同时给系统留出余量。
         */
        const val DEFAULT_LIMIT_BYTES = 20L * 1024 * 1024 * 1024

        /** 单会话最短有效时长（低于此值视为误触，可丢弃）。 */
        const val MIN_DURATION_MS = 2_000L

        private const val DIR_TIME_PATTERN = "yyyyMMdd_HHmmss"
    }

    private val dirFormatter = SimpleDateFormat(DIR_TIME_PATTERN, Locale.US)

    /** 确保根目录存在。 */
    fun ensureRoot(): Boolean = rootDir.exists() || rootDir.mkdirs()

    /** 新建一个会话目录（命名带时间戳，重名时追加序号）。 */
    fun createSessionDir(): File? {
        if (!ensureRoot()) return null
        val base = dirFormatter.format(Date())
        var dir = File(rootDir, base)
        var n = 1
        while (dir.exists()) {
            dir = File(rootDir, "$base-$n")
            n++
        }
        return if (dir.mkdirs()) dir else null
    }

    /** 列出所有会话目录（按时间倒序，最新在前）。 */
    fun listSessions(): List<File> {
        val all = rootDir.listFiles { f -> f.isDirectory } ?: return emptyList()
        return all.filter { File(it, "index.bin").exists() }
            .sortedByDescending { it.name }
    }

    /** 删除指定会话。 */
    fun delete(session: File): Boolean {
        val ok = session.deleteRecursively()
        Log.i(TAG, "delete ${session.name}: $ok")
        return ok
    }

    /** 全部会话占用字节数。 */
    fun totalBytes(): Long {
        val all = rootDir.listFiles { f -> f.isDirectory } ?: return 0L
        return all.sumOf { RecordingSession(it).totalBytes() }
    }

    /**
     * 容量淘汰：超过上限时删除最旧会话。
     *
     * @param keep 需要保留的会话目录（通常是正在录制的那个）
     * @return 被删除的会话数
     */
    fun evictIfNeeded(keep: File? = null): Int {
        var total = totalBytes()
        if (total <= limitBytes) return 0

        var removed = 0
        // listSessions 是时间倒序，从末尾（最旧）开始删
        val sessions = listSessions().reversed()
        for (s in sessions) {
            if (total <= limitBytes) break
            if (keep != null && s.absolutePath == keep.absolutePath) continue
            val size = RecordingSession(s).totalBytes()
            if (delete(s)) {
                total -= size
                removed++
            }
        }
        if (removed > 0) Log.i(TAG, "evicted $removed sessions, total=$total")
        return removed
    }

    /**
     * 清理超期会话（按目录名解析时间，早于 [days] 天的删除）。
     *
     * @return 被删除的会话数
     */
    fun evictExpired(days: Int, keep: File? = null): Int {
        if (days <= 0) return 0
        val cutoff = System.currentTimeMillis() - days * 24L * 3600_000L
        var removed = 0
        for (s in listSessions()) {
            if (keep != null && s.absolutePath == keep.absolutePath) continue
            val ts = parseDirTime(s.name)
            if (ts in 1 until cutoff) {
                if (delete(s)) removed++
            }
        }
        return removed
    }

    /** 从目录名解析时间戳；解析失败返回 0。 */
    private fun parseDirTime(name: String): Long {
        // 目录名可能是 "20261209_143052" 或 "20261209_143052-1"
        val base = name.substringBefore('-')
        return try {
            dirFormatter.parse(base)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * 校验一个外部目录是否可作为回放数据源。
     *
     * @return 校验通过返回 null；否则返回失败原因
     */
    fun validateExternalSession(dir: File): String? {
        if (!dir.isDirectory) return "目录不存在"
        val frames = File(dir, "frames.bin")
        val index = File(dir, "index.bin")
        val meta = File(dir, "meta.json")
        if (!frames.exists()) return "缺少 frames.bin"
        if (!index.exists()) return "缺少 index.bin"
        if (!meta.exists()) return "缺少 meta.json"

        val session = RecordingSession(dir)
        if (!session.openForRead()) {
            return "meta.json 无法解析或版本不符（需 v${RecordingSession.FORMAT_VERSION}）"
        }
        val m = session.meta()
        session.closeRead()
        if (m == null) return "meta.json 无法解析"
        // 录制存的是 RGB888（算法输入格式），每像素 3 字节
        if (m.frameBytes != m.width * m.height * 3) {
            return "frameBytes(${m.frameBytes}) 与 ${m.width}x${m.height}x3 不匹配"
        }
        if (index.length() % RecordingSession.INDEX_ENTRY_BYTES != 0L) {
            return "index.bin 长度不是 ${RecordingSession.INDEX_ENTRY_BYTES} 的整数倍"
        }
        return null
    }
}
