package com.nous.wxhook.backup

import android.util.Log
import com.nous.wxhook.core.command.ShellEscaper
import com.nous.wxhook.root.RootGateways
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 备份存档保留策略：
 * - 每 N 天（默认 10 天，设置页可调）在备份时自动重建一次全量基线；
 * - 只保留最新一条链（最新全量包 + 它之后的增量包），旧链移到「过期存档/」（本地和云端都同步整理）。
 */
object BackupRetention {
    private const val TAG = "wxhook:Retention"

    const val EXPIRED_DIR_NAME = "过期存档"
    const val KEY_REBUILD_INTERVAL_DAYS = "full_rebuild_interval_days"
    const val DEFAULT_REBUILD_INTERVAL_DAYS = 10

    private val FULL_PREFIX = "wxbackup_full_"
    private val INCR_PREFIX = "incr_attachments_"
    private val TAG_RE = Regex("^(\\d{8}_\\d{6})")

    private fun config(): JSONObject = try {
        JSONObject(File(BackupEnv.filesDirPath, "settings_config.json").readText())
    } catch (_: Exception) {
        JSONObject()
    }

    /** 自动全量重建间隔（天）；0 = 关闭自动重建。默认 10 天。 */
    fun rebuildIntervalDays(): Int {
        val cfg = config()
        if (!cfg.has(KEY_REBUILD_INTERVAL_DAYS)) return DEFAULT_REBUILD_INTERVAL_DAYS
        val raw = cfg.optString(KEY_REBUILD_INTERVAL_DAYS, "").trim()
        if (raw.isEmpty()) return DEFAULT_REBUILD_INTERVAL_DAYS
        val n = raw.toIntOrNull() ?: return DEFAULT_REBUILD_INTERVAL_DAYS
        if (n <= 0) return 0
        return n.coerceIn(1, 3650)
    }

    fun isFullArchiveName(name: String): Boolean =
        name.startsWith(FULL_PREFIX) && BackupEnv.isArchiveFile(name)

    fun isIncrArchiveName(name: String): Boolean =
        name.startsWith(INCR_PREFIX) && BackupEnv.isArchiveFile(name)

    fun isArchiveName(name: String): Boolean = isFullArchiveName(name) || isIncrArchiveName(name)

    private fun tagOf(name: String): String {
        val base = name.removeSuffix(".tar.zst").removeSuffix(".tar.gz")
        return when {
            base.startsWith(FULL_PREFIX) -> base.removePrefix(FULL_PREFIX)
            base.startsWith(INCR_PREFIX) -> base.removePrefix(INCR_PREFIX)
            else -> base
        }
    }

    /** 从文件名里的 yyyyMMdd_HHmmss tag 取时间；解析失败退回文件 mtime/给定值。 */
    fun archiveTimeMillis(name: String, fallback: Long = 0L): Long {
        val m = TAG_RE.find(tagOf(name)) ?: return fallback
        return try {
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(m.groupValues[1])?.time ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    private fun latestFull(files: List<File>): File? =
        files.filter { isFullArchiveName(it.name) }
            .maxWithOrNull(compareBy<File>({ archiveTimeMillis(it.name, it.lastModified()) }, { it.name }))

    /** 下一次备份是否应该强制做全量重建。 */
    fun shouldRebuildFull(now: Long = System.currentTimeMillis()): Boolean {
        val days = rebuildIntervalDays()
        if (days <= 0) return false
        val dir = File(BackupEnv.backupDataDir)
        val full = dir.listFiles { f -> f.isFile && isFullArchiveName(f.name) } ?: emptyArray()
        val latest = latestFull(full.toList()) ?: return true
        val last = archiveTimeMillis(latest.name, latest.lastModified())
        if (last <= 0L) return true
        return now - last >= TimeUnit.DAYS.toMillis(days.toLong())
    }

    /**
     * 整理本地：主目录只保留最新全量包 + 它之后的增量包，其余移入 过期存档/。
     * 返回被移动的文件名列表。
     */
    fun organizeLocal(): List<String> {
        val dir = File(BackupEnv.backupDataDir)
        val all = dir.listFiles { f -> f.isFile && isArchiveName(f.name) }?.toList() ?: return emptyList()
        val latestFull = latestFull(all) ?: return emptyList()
        val fullTime = archiveTimeMillis(latestFull.name, latestFull.lastModified())
        val expiredDir = File(dir, EXPIRED_DIR_NAME)
        val moved = mutableListOf<String>()

        for (f in all) {
            if (f.name == latestFull.name) continue
            val keep = isIncrArchiveName(f.name) &&
                archiveTimeMillis(f.name, f.lastModified()) > fullTime
            if (!keep && moveLocalFile(f, expiredDir)) moved.add(f.name)
        }
        if (moved.isNotEmpty()) {
            Log.i(TAG, "本地旧存档已移入$EXPIRED_DIR_NAME/: ${moved.size} 个 -> ${moved.take(10)}")
        }
        return moved
    }

    private fun moveLocalFile(src: File, destDir: File): Boolean {
        val dirPath = destDir.absolutePath
        return try {
            RootGateways.run("mkdir -p ${ShellEscaper.quote(dirPath)}", 10_000)
            var destName = src.name
            var i = 1
            while (RootGateways.exists("$dirPath/$destName")) {
                destName = "${src.name}.old$i"
                i++
            }
            val r = RootGateways.run(
                "mv -f ${ShellEscaper.quote(src.absolutePath)} ${ShellEscaper.quote("$dirPath/$destName")}",
                30_000
            )
            if (!r.isSuccess) {
                Log.e(TAG, "本地移动失败 ${src.name}: ${r.stderr.take(120)}")
                false
            } else true
        } catch (e: Exception) {
            Log.e(TAG, "本地移动异常 ${src.name}", e)
            false
        }
    }
}
