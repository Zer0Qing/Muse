package io.zer0.muse.channel

import io.zer0.common.Logger
import java.io.File

/**
 * 当前轮次与收件箱仍需读取原件。其余文件在同一容量预算内优先保留历史附件。
 */
object ChannelMediaCleaner {

    private const val TAG = "ChannelMediaCleaner"

    /** 无引用文件保留 30 天，给尚未持久化的入站轮次预留恢复时间。 */
    const val DEFAULT_TTL_MS: Long = 30L * 24 * 60 * 60 * 1000

    /** 可回收文件占用预算。仍供收件箱和当前轮次使用的文件暂免回收。 */
    const val DEFAULT_MAX_TOTAL_BYTES: Long = 512L * 1024 * 1024

    /** 单文件元信息(清理判定输入)。 */
    data class FileMeta(val path: String, val lastModified: Long, val size: Long)

    /**
     * 纯函数:按策略选出待删除文件路径(不触碰文件系统,便于单测)。
     *
     * 先淘汰超出保留期的无引用文件。仍超容量时，按最后修改时间先回收无引用文件，再回收归档原件。
     *
     * @param files 当前目录下的文件元信息
     * @param now 当前时间戳(毫秒)
     * @param ttlMs TTL 阈值(毫秒)
     * @param maxTotalBytes 剩余文件总字节上限
     * @return 待删除文件路径列表(去重)
     */
    fun selectForDeletion(
        files: List<FileMeta>,
        now: Long,
        ttlMs: Long = DEFAULT_TTL_MS,
        maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
        protectedPaths: Set<String> = emptySet(),
        archivedPaths: Set<String> = emptySet(),
    ): List<String> {
        if (files.isEmpty()) return emptyList()
        val toDelete = LinkedHashSet<String>()
        val remaining = ArrayList<FileMeta>(files.size)
        for (file in files) {
            if (file.path in protectedPaths) {
                continue
            }
            if (file.path !in archivedPaths && now - file.lastModified > ttlMs) {
                toDelete.add(file.path)
            } else {
                remaining.add(file)
            }
        }
        var total = 0L
        for (file in remaining) total += file.size
        if (total > maxTotalBytes) {
            val oldestFirst = compareBy<FileMeta> { it.path in archivedPaths }.thenBy { it.lastModified }.thenBy { it.path }
            for (file in remaining.sortedWith(oldestFirst)) {
                if (total <= maxTotalBytes) break
                toDelete.add(file.path)
                total -= file.size
            }
        }
        return toDelete.toList()
    }

    /**
     * 扫描 [dir] 下的文件,按 [selectForDeletion] 策略删除,返回删除数量。
     *
     * 目录不存在或读取失败时静默返回 0(不抛异常,避免影响启动流程)。
     */
    fun cleanup(
        dir: File,
        now: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS,
        maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
        protectedPaths: Set<String> = emptySet(),
        archivedPaths: Set<String> = emptySet(),
    ): Int {
        if (!dir.isDirectory) return 0
        val metas = dir.listFiles { f -> f.isFile }?.map {
            FileMeta(it.absolutePath, it.lastModified(), it.length())
        }.orEmpty()
        val victims = selectForDeletion(metas, now, ttlMs, maxTotalBytes, protectedPaths, archivedPaths)
        var deleted = 0
        for (path in victims) {
            runCatching { if (File(path).delete()) deleted++ }
        }
        if (deleted > 0) Logger.i(TAG, "channel_media 清理:删除 $deleted 个文件")
        return deleted
    }
}
