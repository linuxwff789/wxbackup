package com.nous.wxhook.backup

import android.util.Base64
import android.util.Log
import com.nous.wxhook.root.RootGateways
import com.nous.wxhook.storage.WxHookPaths
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

/**
 * Handles archive creation, compression, and database decryption.
 * All su commands go through RootGateways.
 */
object ArchiveService {

    private var cachedPassword: String? = null

    // ── Password ──

    fun getDbPassword(): String {
        if (cachedPassword != null) return cachedPassword!!
        cachedPassword = try {
            // Key written by Xposed hook to WeChat's files dir
            val mmFiles = runCatching {
                val pid = com.nous.wxhook.backup.TargetAppController.findWeChatPid()
                if (pid != null) "/proc/$pid/root/data/data/com.tencent.mm/files"
                else "/data/data/com.tencent.mm/files"
            }.getOrDefault("/data/data/com.tencent.mm/files")
            val raw = BackupEnv.suOut("cat $mmFiles/.wechat_key 2>/dev/null")
            // Parse key=hex format: key=65396364326165 → e9cd2ae
            val keyLine = raw.lines().firstOrNull { it.startsWith("key=") }
            if (keyLine != null) {
                val hex = keyLine.removePrefix("key=").trim()
                var pwd = ""
                for (i in hex.indices step 2) {
                    if (i + 1 < hex.length) {
                        val byte = hex.substring(i, i + 2).toIntOrNull(16) ?: continue
                        if (byte > 0) pwd += byte.toChar()
                    }
                }
                if (pwd.isNotEmpty()) pwd else hex
            } else {
                val cfg = File(BackupEnv.backupDir, "db_config.json")
                if (cfg.exists()) JSONObject(cfg.readText()).optString("password", "") else ""
            }
        } catch (_: Exception) { "" }
        return cachedPassword ?: ""
    }

    // ── Compression ──

    fun compressGzip(data: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(data) }
        return bos.toByteArray()
    }

    // ── Full DB decrypt + SQL dump（供打包进 tar，增量依赖此格式） ──

    /** 每个微信用户 hash 用独立的临时 SQL 文件名，避免多账号循环时后一个覆盖前一个。 */
    fun dumpFilePath(userHash: String): String {
        val safe = userHash.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "default" }
        val base = FullBackupLayout.databaseDumpName().removeSuffix(".sql")
        return "/data/local/tmp/wxhook_backup/${base}_${safe}.sql"
    }

    fun decryptAndDump(dbPath: String, userHash: String = "default"): String {
        val tmpDir = "/data/local/tmp/wxhook_backup"
        val shPath = "$tmpDir/decrypt_full.sh"
        val outputFile = dumpFilePath(userHash)
        return try {
            val pwd = getDbPassword()
            val sqlScript = "/data/local/tmp/decrypt_full.sql"
            val escapedPwd = pwd.replace("'", "''")
            val scriptContent = ".output /dev/null\n" +
                "PRAGMA key = '$escapedPwd';\n" +
                "PRAGMA cipher_compatibility = 3;\n" +
                "PRAGMA cipher_page_size = 1024;\n" +
                "PRAGMA kdf_iter = 4000;\n" +
                "PRAGMA cipher_use_hmac = OFF;\n" +
                ".output stdout\n" +
                ".dump\n"
            val script = "#!/system/bin/sh\n" +
                "mkdir -p $tmpDir\n" +
                "cp \"$dbPath\" $tmpDir/wxhook_dec.db 2>/dev/null\n" +
                "printf '%s' '${scriptContent.replace("'", "'\\''")}' > $sqlScript\n" +
                "LD_PRELOAD='${BackupEnv.binDir}/libz.so.1:${BackupEnv.binDir}/libcrypto.so.3:${BackupEnv.binDir}/libedit.so:${BackupEnv.binDir}/libncursesw.so.6' " +
                "${BackupEnv.binDir}/sqlcipher \"$tmpDir/wxhook_dec.db\" < $sqlScript > \"$outputFile\" 2>/dev/null\n" +
                "chmod 600 \"$outputFile\" 2>/dev/null\n" +
                "rm -f \"$tmpDir/wxhook_dec.db\" \"$tmpDir/wxhook_dec.db-shm\" \"$tmpDir/wxhook_dec.db-wal\" 2>/dev/null\n"
            val b64 = Base64.encodeToString(
                script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
            )
            RootGateways.run(
                "mkdir -p \"$tmpDir\" && printf '%s' $b64 | base64 -d > \"$shPath\" && chmod 700 \"$shPath\" && sh \"$shPath\" > /data/local/tmp/decrypt_exec.log 2>&1",
                600_000,
            )
            if (BackupEnv.suOut("test -s \"$outputFile\" && echo 1").trim() == "1") return "OK:$outputFile"
            ""
        } catch (e: Exception) {
            Log.e("wxhook:Backup", "decryptAndDump: $e")
            ""
        }
    }

    // ── 生成未加密的 .db 文件（供浏览历史备份使用） ──

    fun decryptToDb(dbPath: String, outPath: String): Boolean {
        return try {
            val pwd = getDbPassword()
            val tmpDb = "/data/local/tmp/wxhook_backup/wxhook_decrypt.db"
            RootGateways.run("rm -f $tmpDb $tmpDb-shm $tmpDb-wal '$outPath' 2>/dev/null")
            RootGateways.run("cp '$dbPath' $tmpDb 2>/dev/null")
            val escapedPwd = pwd.replace("'", "''")
            val sql = "PRAGMA key='$escapedPwd';PRAGMA cipher_compatibility=3;PRAGMA cipher_page_size=1024;" +
                "PRAGMA kdf_iter=4000;PRAGMA cipher_use_hmac=OFF;" +
                "ATTACH DATABASE '$outPath' AS plain KEY '';" +
                "SELECT sqlcipher_export('plain');" +
                "DETACH plain;"
            val sqlFile = "/data/local/tmp/wxhook_backup/decrypt_to_db.sql"
            RootGateways.runQuiet("printf '%s' '${sql.replace("'", "'\\''")}' > $sqlFile")
            RootGateways.run(
                "LD_PRELOAD='${BackupEnv.binDir}/libz.so.1:${BackupEnv.binDir}/libcrypto.so.3:${BackupEnv.binDir}/libedit.so:${BackupEnv.binDir}/libncursesw.so.6' " +
                "${BackupEnv.binDir}/sqlcipher $tmpDb < $sqlFile > /dev/null 2>&1")
            RootGateways.run("rm -f $tmpDb $tmpDb-shm $tmpDb-wal $sqlFile 2>/dev/null")
            BackupEnv.suOut("test -s '$outPath' && echo 1").trim() == "1"
        } catch (e: Exception) {
            Log.e("wxhook:Backup", "decryptToDb: $e")
            false
        }
    }

    // ── Incremental DB decrypt + dump ──

    fun decryptIncremental(dbPath: String, lastRowId: Long): String {
        val finalDir = "/sdcard/Download/wxhook_backup/tmp"
        val workDir = "/data/local/tmp/wxhook_backup"
        val workDb = "$workDir/wxhook_inc.db"
        val workSql = "$workDir/wxhook_inc_out.sql"
        val finalOut = "$finalDir/wxhook_inc_out.sql"
        val cleanupWork = "rm -f $workDb $workDb-shm $workDb-wal $workSql \"$workDir/incr_query.sql\" 2>/dev/null"
        val cleanupAll = "$cleanupWork; rm -f $finalOut 2>/dev/null"
        return try {
            val pwd = getDbPassword()
            if (pwd.isEmpty()) return ""

            // Kill existing sqlcipher, setup work dir, cleanup
            RootGateways.run(
                "killall sqlcipher 2>/dev/null; mkdir -p $workDir; $cleanupAll", 30_000
            )

            // /proc DB must be copied sequentially to ext4 before SQLCipher opens it.
            val copyResult = RootGateways.run(
                "dd if=\"$dbPath\" of=\"$workDb\" bs=4M status=none", 300_000
            )
            if (!copyResult.isSuccess) return ""
            val copiedSize = RootGateways.runQuiet(
                "stat -c %s \"$workDb\" 2>/dev/null"
            ).trim().toLongOrNull() ?: 0L
            if (copiedSize < 1_000_000L) return ""

            // Run SQLCipher to extract incremental SQL for ALL tables
            val sqlScript = "$workDir/incr_query.sql"
            // 小表：全量导出；大表（message）：按 rowid 增量
            val tables = listOf(
                "rcontact" to null,
                "rconversation" to null,
                "ImgInfo2" to null,
                "VoiceInfo" to null,
                "appattach" to null,
                "message" to "> $lastRowId"   // 放最后，tail -1 取最后一条消息的 rowid
            )
            val tableQueries = tables.joinToString("\n") { (t, where) ->
                ".mode insert $t\n" +
                "SELECT * FROM $t${if (where != null) " WHERE rowid $where" else ""};\n"
            }
            val escapedPwd = pwd.replace("'", "''")
            val scriptContent = ".output /dev/null\n" +
                "PRAGMA key = '$escapedPwd';\n" +
                "PRAGMA cipher_compatibility = 3;\n" +
                "PRAGMA cipher_page_size = 1024;\n" +
                "PRAGMA kdf_iter = 4000;\n" +
                "PRAGMA cipher_use_hmac = OFF;\n" +
                ".output stdout\n" +
                tableQueries
            RootGateways.runQuiet("printf '%s' '${scriptContent.replace("'", "'\\''")}' > $sqlScript")
            val sqlCmd = "LD_PRELOAD='${BackupEnv.binDir}/libz.so.1:${BackupEnv.binDir}/libcrypto.so.3:${BackupEnv.binDir}/libedit.so:${BackupEnv.binDir}/libncursesw.so.6' " +
                "${BackupEnv.binDir}/sqlcipher \"$workDb\" < $sqlScript > \"$workSql\" 2>/dev/null"
            val queryResult = RootGateways.run(sqlCmd, 300_000)
            if (!queryResult.isSuccess) {
                RootGateways.run(cleanupWork, 10_000)
                return ""
            }
            val sqlSize = RootGateways.runQuiet(
                "stat -c %s \"$workSql\" 2>/dev/null"
            ).trim().toLongOrNull() ?: 0L
            if (sqlSize <= 0L) {
                RootGateways.run(cleanupWork, 10_000)
                return ""
            }

            // Output raw SQL (no extra compression — tar zstd handles it)
            RootGateways.run("mkdir -p $finalDir", 5_000)
            RootGateways.run("cp \"$workSql\" \"$finalOut\" && chmod 664 \"$finalOut\"", 60_000)
            val outputSize = RootGateways.runQuiet(
                "stat -c %s \"$finalOut\" 2>/dev/null"
            ).trim().toLongOrNull() ?: 0L
            RootGateways.run(cleanupWork, 10_000)
            if (outputSize > 0L) "OK:$finalOut" else ""
        } catch (e: Exception) {
            RootGateways.run(
                "killall sqlcipher 2>/dev/null; rm -f $workDb $workDb-shm $workDb-wal $finalOut 2>/dev/null",
                10_000
            )
            ""
        }
    }
}
