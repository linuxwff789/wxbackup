package com.nous.wxhook.sync

import com.nous.wxhook.backup.BackupEnv
import com.nous.wxhook.backup.BackupRetention
import com.nous.wxhook.backup.BackupManifest
import com.nous.wxhook.root.RootGateways
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Shared sync logic — used by BackupOrchestrator (backup-time sync)
 * and SyncService (manual/timed sync). Only syncs archive files
 * (.tar.zst), not loose metadata files.
 *
 * Supports multiple cloud providers:
 * - "webdav":       WebDAV (via WebDavClient or OpenListDriver)
 * - "aliyundrive":  阿里云盘 Open (via OpenListDriver)
 *
 * 增量同步策略：本地维护已上传文件列表（sync_state.json），
 * 每次只上传不在此列表中的新文件。
 */
object Syncer {

    data class Config(
        val provider: String = "webdav",
        // WebDAV fields
        val url: String = "",
        val user: String = "",
        val pass: String = "",
        // Common
        val remotePath: String = "wxhook-backup",
        // AliyunDrive fields
        val aliyunRefreshToken: String = "",
        val aliyunApiUrl: String = "https://api.oplist.org/alicloud/renewapi",
        val aliyunRootFolder: String = "root",
    ) {
        val isValid: Boolean get() = when (provider) {
            "webdav" -> url.isNotBlank() && user.isNotBlank()
            "aliyundrive" -> aliyunRefreshToken.isNotBlank()
            else -> false
        }
    }

    data class Progress(
        val message: String,
        val current: Int = 0,
        val total: Int = 0,
        /** 当前文件的字节进度；驱动拿不到字节回调时保持 0 */
        val bytesSent: Long = 0,
        val bytesTotal: Long = 0,
        /** 当前正在上传的文件名 */
        val fileName: String = "",
        /** true = 每秒刷新的计时进度；UI 只更新进度区，不写日志（否则每秒刷屏） */
        val tick: Boolean = false,
    )

    data class Result(
        val success: Boolean,
        val uploaded: Int = 0,
        val skipped: Int = 0,
        val totalBytes: Long = 0,
        val message: String = "",
    )

    /** Load config from settings_config.json + legacy remote_config.json. */
    fun loadConfig(): Config {
        val cfg = try {
            JSONObject(File(BackupEnv.filesDirPath, "settings_config.json").readText())
        } catch (_: Exception) { JSONObject() }

        // Detect provider type
        val provider = when {
            cfg.optString("aliyundrive_refresh_token", "").isNotBlank() -> "aliyundrive"
            cfg.optString("webdav_url", "").isNotBlank() -> "webdav"
            else -> "webdav"
        }

        // Legacy fallback: remote_config.json may have "remote" path
        val remoteCfg = try {
            val raw = RootGateways.runQuiet("cat \"${BackupEnv.backupDir}/remote_config.json\" 2>/dev/null")
            if (raw.isNotBlank()) JSONObject(raw) else JSONObject()
        } catch (_: Exception) { JSONObject() }
        val remotePath = cfg.optString("remote_path", "").takeIf { it.isNotBlank() }
            ?: remoteCfg.optString("remote", "wxhook-backup")

        return Config(
            provider = provider,
            url = cfg.optString("webdav_url", ""),
            user = cfg.optString("webdav_user", ""),
            pass = cfg.optString("webdav_pass", ""),
            remotePath = remotePath,
            aliyunRefreshToken = cfg.optString("aliyundrive_refresh_token", ""),
            aliyunApiUrl = cfg.optString("aliyundrive_api_url", "https://api.oplist.org/alicloud/renewapi"),
            aliyunRootFolder = cfg.optString("aliyundrive_root_folder", "root"),
        )
    }

    /** Create a CloudClient for the given config. */
    fun createClient(config: Config): CloudClient? {
        return when (config.provider) {
            "aliyundrive" -> {
                val configJson = OpenListCloudClient.aliyunConfig(
                    refreshToken = config.aliyunRefreshToken,
                    apiUrl = config.aliyunApiUrl,
                    rootFolderId = config.aliyunRootFolder,
                )
                try {
                    OpenListCloudClient("AliyundriveOpen", configJson)
                } catch (e: Exception) {
                    null
                }
            }
            else -> WebDavClient(config.url, config.user, config.pass)
        }
    }

    /**
     * Scan top-level backup packages. Per-user state files are already
     * embedded in archives; syncing them separately would flatten equal
     * file names. 只返回 .tar.zst/.tar.gz 归档文件，不传松散元数据文件。
     */
    fun scanArchives(): List<String> {
        val all = RootGateways.runQuiet(
            "find ${BackupEnv.backupDataDir} -maxdepth 1 -type f 2>/dev/null"
        ).lines().filter { it.isNotBlank() }
        return all.filter { BackupEnv.isArchiveFile(it) }
            .sortedByDescending { File(it).lastModified() }
    }

    /** 已同步记录文件路径（通过 su 读写，因为路径在 /sdcard/ 下） */
    private fun stateFileName(config: Config): String =
        "${BackupEnv.backupDir}/.sync_state_${config.provider}.json"

    /** 读取本地已同步记录 */
    private fun loadSynced(config: Config): Set<String> {
        val raw = RootGateways.runQuiet("cat '${stateFileName(config)}' 2>/dev/null")
        if (raw.isBlank()) return emptySet()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        } catch (_: Exception) { emptySet() }
    }

    /** 保存已同步记录（通过 su 写入，确保权限正确） */
    private fun saveSynced(config: Config, names: Set<String>) {
        try {
            val arr = JSONArray(names.toList())
            val json = arr.toString(2)
            RootGateways.run("mkdir -p ${BackupEnv.backupDir}")
            RootGateways.run("cat > '${stateFileName(config)}' << 'SYNC_EOF'\n$json\nSYNC_EOF")
            RootGateways.run("chmod 644 '${stateFileName(config)}'")
        } catch (_: Exception) {}
    }

    /**
     * 上传单个包，并在传输期间每秒回调一次进度（tick=true）。
     *
     * 字节进度有两个来源，取较大者：
     * - WebDAV：客户端通过 onBytes 回报**精确**的已写字节；
     * - 阿里云盘/AAR：`Openlistbridge.upload` 是阻塞调用、没有回调，改用本 UID 的
     *   网络发送计数（`TrafficStats.getUidTxBytes`）推算真实已传字节 —— 不依赖任何权限，
     *   所以进度条是确定态、每秒真的在动，而不是一直转圈。
     * 计数含协议开销，故按包大小封顶（完成时才置 100%）。
     */
    private fun uploadWithProgress(
        client: CloudClient,
        pkgPath: String,
        pkgName: String,
        pkgSize: Long,
        remoteDir: String,
        index: Int,
        count: Int,
        onProgress: ((Progress) -> Unit)?,
    ): kotlin.Result<RemoteObject> {
        val sent = java.util.concurrent.atomic.AtomicLong(0L)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val startAt = System.currentTimeMillis()
        val uid = android.os.Process.myUid()
        val netBase = runCatching { android.net.TrafficStats.getUidTxBytes(uid) }.getOrDefault(-1L)
        val ticker = Thread {
            while (!finished.get()) {
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
                if (finished.get()) break
                val exact = sent.get()
                val netDelta = if (netBase >= 0) {
                    runCatching { android.net.TrafficStats.getUidTxBytes(uid) - netBase }.getOrDefault(0L)
                } else 0L
                val moved = maxOf(exact, netDelta).coerceIn(0L, pkgSize)
                onProgress?.invoke(Progress(
                    message = tickMessage(pkgName, moved, pkgSize, System.currentTimeMillis() - startAt),
                    current = index,
                    total = count,
                    bytesSent = moved,
                    bytesTotal = pkgSize,
                    fileName = pkgName,
                    tick = true,
                ))
            }
        }.apply {
            isDaemon = true
            name = "wxhook-sync-tick"
            start()
        }
        return try {
            val r = kotlinx.coroutines.runBlocking {
                client.upload(File(pkgPath), "$remoteDir/$pkgName") { written, _ -> sent.set(written) }
            }
            if (r.isSuccess) {
                onProgress?.invoke(Progress(
                    "上传完成 $pkgName", index, count, pkgSize, pkgSize, pkgName, tick = true,
                ))
            }
            r
        } finally {
            finished.set(true)
            ticker.interrupt()
        }
    }

    private fun tickMessage(name: String, sent: Long, total: Long, elapsedMs: Long): String {
        val secs = elapsedMs / 1000
        val speed = if (secs > 0) sent / secs else 0L
        return if (sent > 0 && total > 0) {
            val pct = (sent * 100 / total).coerceIn(0, 100)
            "上传 $name $pct% (${BackupManifest.formatSize(sent)}/${BackupManifest.formatSize(total)}" +
                if (speed > 0) " · ${BackupManifest.formatSize(speed)}/s) · ${secs}s" else ") · ${secs}s"
        } else {
            "上传 $name · 已耗时 ${secs}s · 共 ${BackupManifest.formatSize(total)}"
        }
    }

    /**
     * Sync archives to cloud storage (增量同步).
     *
     * 只上传本地有但远端没有（或大小不同）的文件。
     * 已上传的文件名记录在 .sync_state_<provider>.json 中。
     *
     * @param config cloud connection config
     * @param force 强制重新上传所有文件
     * @param specificArchives 指定上传的文件列表（为空则自动扫描）
     * @param onProgress progress callback
     */
    fun sync(
        config: Config = loadConfig(),
        force: Boolean = false,
        specificArchives: List<String>? = null,
        onProgress: ((Progress) -> Unit)? = null,
    ): Result {
        if (!config.isValid) {
            val label = when (config.provider) {
                "aliyundrive" -> "阿里云盘"
                else -> "WebDAV"
            }
            onProgress?.invoke(Progress("$label 未配置"))
            return Result(false, message = "$label 未配置")
        }

        val client = createClient(config) ?: run {
            onProgress?.invoke(Progress("创建云存储客户端失败"))
            return Result(false, message = "创建云存储客户端失败")
        }

        val providerLabel = when (config.provider) {
            "aliyundrive" -> "阿里云盘"
            else -> "WebDAV"
        }

        // 1. Test connection
        onProgress?.invoke(Progress("连接 $providerLabel..."))
        val testResult = kotlinx.coroutines.runBlocking { client.testConnection() }
        if (testResult.isFailure) {
            val msg = "$providerLabel 连接失败: ${testResult.exceptionOrNull()?.message}"
            onProgress?.invoke(Progress(msg))
            return Result(false, message = msg)
        }

        // 2. Ensure remote directory
        onProgress?.invoke(Progress("确保远端目录..."))
        kotlinx.coroutines.runBlocking { client.ensureDirectory(config.remotePath) }

        // 2b. 本地整理：只留在最新全量+其后增量，旧链移入本地 过期存档/（避免继续上传过期包）
        val localMoved = runCatching { BackupRetention.organizeLocal() }.getOrDefault(emptyList())
        if (localMoved.isNotEmpty()) {
            onProgress?.invoke(Progress("本地旧存档已移入${BackupRetention.EXPIRED_DIR_NAME}/: ${localMoved.size} 个"))
        }

        // 3. 扫描本地备份文件（或用指定列表）
        val toUpload = specificArchives?.filter { BackupEnv.backupExists(it) && BackupEnv.backupSize(it) > 100L } ?: scanArchives()
        if (toUpload.isEmpty()) {
            val expiredMoved = organizeExpiredRemote(client, config, onProgress)
            val msg = if (expiredMoved > 0) {
                "无备份包可同步（云端 ${expiredMoved} 个过期存档已移入${BackupRetention.EXPIRED_DIR_NAME}/）"
            } else "无备份包可同步"
            onProgress?.invoke(Progress(msg))
            return Result(true, message = msg)
        }

        // 4. 加载已同步记录 + 扫描远端文件
        val synced = if (force) emptySet() else loadSynced(config)

        onProgress?.invoke(Progress("扫描远端文件（用于去重）..."))
        val remoteResult = kotlinx.coroutines.runBlocking { client.list(config.remotePath) }
        if (remoteResult.isFailure) {
            // 无法列出远端时不能盲目全传（历史 bug：list 失败 -> remoteByName 空 ->
            // 全部重新上传，云端堆积大量重复）。保守处理：中止同步并提示。
            val msg = "扫描远端失败，中止同步: ${remoteResult.exceptionOrNull()?.message}"
            onProgress?.invoke(Progress(msg))
            return Result(false, message = msg)
        }
        val remoteFiles = remoteResult.getOrNull() ?: emptyList()
        // 远端文件以 文件名→RemoteObject 索引，用于大小比对
        val remoteByName = remoteFiles.groupBy { File(it.path).name }.mapValues { it.value.first() }

        // 5. 筛选需要上传的文件
        var uploaded = 0
        var skipped = 0
        var totalBytes = 0L
        val newlySynced = synced.toMutableSet()

        for ((idx, pkgPath) in toUpload.withIndex()) {
            val pkgSize = BackupEnv.backupSize(pkgPath)
            val pkgName = File(pkgPath).name

            onProgress?.invoke(Progress("[${idx + 1}/${toUpload.size}] $pkgName", idx + 1, toUpload.size))

            // 增量判断：
            // - 远端已有同名文件（不管大小）→ 跳过，不传不删。云端文件是备份历史，
            //   保留现有；新 tag 的增量备份文件名不同（日期_时间），自然会上传。
            // - 仅 force 强制同步时才删旧传新。
            val remoteMatch = remoteByName[pkgName]
            if (remoteMatch != null && !force) {
                skipped++
                newlySynced.add(pkgName)
                continue
            }
            if (remoteMatch != null) {
                onProgress?.invoke(Progress("强制同步：删除旧版 $pkgName...", idx + 1, toUpload.size))
                kotlinx.coroutines.runBlocking { client.delete("${config.remotePath}/$pkgName") }
            }

            // 上传（传输期间每秒回调一次，见 uploadWithProgress）
            onProgress?.invoke(Progress(
                "上传 $pkgName (${BackupManifest.formatSize(pkgSize)})...",
                idx + 1, toUpload.size, 0L, pkgSize, pkgName,
            ))
            val uploadResult = uploadWithProgress(
                client, pkgPath, pkgName, pkgSize, config.remotePath, idx + 1, toUpload.size, onProgress,
            )

            if (uploadResult.isSuccess) {
                uploaded++
                totalBytes += pkgSize
                newlySynced.add(pkgName)
            } else {
                onProgress?.invoke(Progress("上传失败: $pkgName - ${uploadResult.exceptionOrNull()?.message}"))
            }
        }

        // 6. 保存同步记录
        saveSynced(config, newlySynced)

        // 7. 云端整理：只保留最新全量+其后增量在主目录，旧链移到 过期存档/
        val expiredMoved = organizeExpiredRemote(client, config, onProgress)

        val msg = (if (uploaded > 0) {
            "增量同步完成: 新上传 $uploaded 个, 跳过 $skipped 个, 共 ${BackupManifest.formatSize(totalBytes)}"
        } else {
            "无需上传: 已有 $skipped 个文件已同步"
        }) + if (expiredMoved > 0) "，云端 ${expiredMoved} 个过期存档已移入${BackupRetention.EXPIRED_DIR_NAME}/" else ""
        onProgress?.invoke(Progress(msg))
        return Result(true, uploaded, skipped, totalBytes, msg)
    }

    /**
     * 云端整理：保留最新全量包 + 其后的增量包在主目录，其余归档 MOVE 到 过期存档/。
     * 只处理成功列表和成功移动，任何失败只记录不中断同步。
     */
    private fun organizeExpiredRemote(
        client: CloudClient,
        config: Config,
        onProgress: ((Progress) -> Unit)?,
    ): Int {
        val base = config.remotePath.trimEnd('/')
        val listed = try {
            kotlinx.coroutines.runBlocking { client.list(config.remotePath) }.getOrNull()
        } catch (_: Throwable) { null } ?: return 0

        data class RemoteArchive(val name: String, val time: Long)

        val archives = listed.mapNotNull { obj ->
            val name = File(obj.path).name
            if (!BackupRetention.isArchiveName(name)) null
            else RemoteArchive(name, BackupRetention.archiveTimeMillis(name, obj.modTime))
        }
        val latestFull = archives.filter { BackupRetention.isFullArchiveName(it.name) }
            .maxWithOrNull(compareBy<RemoteArchive>({ it.time }, { it.name })) ?: return 0
        val expired = archives.filter { a ->
            if (a.name == latestFull.name) false
            else !(BackupRetention.isIncrArchiveName(a.name) && a.time > latestFull.time)
        }
        if (expired.isEmpty()) return 0

        val expiredDir = "$base/${BackupRetention.EXPIRED_DIR_NAME}"
        val ensure = try {
            kotlinx.coroutines.runBlocking { client.ensureDirectory(expiredDir) }
        } catch (e: Throwable) { kotlin.Result.failure(e) }
        if (ensure.isFailure) {
            android.util.Log.w("wxhook:Sync", "创建云端过期目录失败: ${ensure.exceptionOrNull()?.message}")
            return 0
        }
        onProgress?.invoke(Progress("整理云端旧存档（${expired.size} 个）→ ${BackupRetention.EXPIRED_DIR_NAME}/..."))
        var moved = 0
        for (a in expired) {
            val r = try {
                kotlinx.coroutines.runBlocking { client.move("$base/${a.name}", expiredDir) }
            } catch (e: Throwable) { kotlin.Result.failure(e) }
            if (r.isSuccess) {
                moved++
            } else {
                android.util.Log.w("wxhook:Sync", "云端移动过期存档失败 ${a.name}: ${r.exceptionOrNull()?.message}")
            }
        }
        if (moved > 0) android.util.Log.i("wxhook:Sync", "云端过期存档已移动 $moved/${expired.size} 个")
        return moved
    }
}
