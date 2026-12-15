package com.nous.wxhook.db

import android.util.Log
import com.nous.wxhook.core.command.ShellEscaper
import com.nous.wxhook.backup.ArchiveService
import com.nous.wxhook.root.RootGateways
import java.io.File

/**
 * Merge decrypted WeChat databases via sqlcipher CLI.
 * Uses .mode insert + INSERT OR IGNORE for dedup.
 */
object MergeEngine {

    private const val TAG = "wxhook:Merge"
    private const val SQLCIPHER = "LD_PRELOAD=/data/local/libz.so.1:/data/local/libcrypto.so.3:/data/local/libedit.so:/data/local/libncursesw.so.6 /data/local/sqlcipher"

    enum class MergeStrategy {
        UNION,          // INSERT OR IGNORE
        NEWEST_WINS,    // Overlay overwrites base
        BASE_WINS,      // Keep base, skip overlay dupes
        INTERSECTION    // Only messages in both
    }

    data class MergeConfig(
        val strategy: MergeStrategy = MergeStrategy.UNION,
        val key: String? = null
    )

    data class MergeResult(
        val totalMessages: Long,
        val mergedMessages: Long,
        val duplicatesRemoved: Long,
        val conflicts: List<String>,
        val outputPath: String
    )

    private fun prg(key: String): String {
        val k = key.replace("'", "''")
        return """
PRAGMA key='$k';
PRAGMA cipher_compatibility=3;
PRAGMA cipher_page_size=1024;
PRAGMA kdf_iter=4000;
PRAGMA cipher_use_hmac=OFF;
""".trimIndent()
    }

    /** Write SQL to temp file, execute via su, return last output line. */
    private fun execSql(dbPath: String, sql: String, key: String): String {
        val tag = "${System.currentTimeMillis()}_${(1..9999).random()}"
        val sqlFile = File("/data/local/tmp/_mg_sql_$tag.sql")
        sqlFile.writeText(prg(key) + sql)
        sqlFile.restrictPermissions()
        try {
            val out = RootGateways.runQuiet(
                "$SQLCIPHER ${ShellEscaper.quote(dbPath)} < ${ShellEscaper.quote(sqlFile.absolutePath)} 2>/dev/null | tail -1"
            ).trim()
            return out
        } finally { sqlFile.delete() }
    }

    /** Count messages via CLI. */
    fun cliCount(dbPath: String, key: String): Long {
        return try { execSql(dbPath, "SELECT count(*) FROM message;", key).toLongOrNull() ?: -1L }
        catch (e: Exception) { -1L }
    }

    fun mergeDatabases(
        baseDbPath: String,
        overlayDbPath: String,
        outputPath: String,
        config: MergeConfig = MergeConfig()
    ): MergeResult {
        Log.i(TAG, "Merge: $baseDbPath + $overlayDbPath -> $outputPath (${config.strategy})")
        val key = config.key?.takeIf { it.isNotBlank() }
            ?: DbKeyStore.get()
            ?: ArchiveService.getDbPassword().takeIf { it.isNotBlank() }
        if (key.isNullOrBlank()) {
            return MergeResult(0, 0, 0, listOf("未捕获微信数据库密钥"), outputPath)
        }

        val baseCount = cliCount(baseDbPath, key)
        val overlayCount = cliCount(overlayDbPath, key)
        if (baseCount < 0 || overlayCount < 0) {
            return MergeResult(0, 0, 0, listOf("DB not accessible"), outputPath)
        }
        Log.i(TAG, "Base: $baseCount msgs, Overlay: $overlayCount msgs")

        // Copy base to output
        if (baseDbPath != outputPath) {
            RootGateways.run("cp ${ShellEscaper.quote(baseDbPath)} ${ShellEscaper.quote(outputPath)}")
        }

        // Phase 1: dump overlay as INSERT statements
        val tag = "${System.currentTimeMillis()}"
        val dumpFile = File("/data/local/tmp/_mg_dump_$tag.sql")
        val dumpSqlFile = File("/data/local/tmp/_mg_dump_script_$tag.sql")
        val iorFile = File("/data/local/tmp/_mg_ior_$tag.sql")
        val runSqlFile = File("/data/local/tmp/_mg_run_$tag.sql")
        try {
            dumpSqlFile.writeText(
                prg(key) + """
.mode insert message
.output '${dumpFile.absolutePath}'
SELECT * FROM message;
""".trimIndent()
            )
            dumpSqlFile.restrictPermissions()
            RootGateways.run(
                "$SQLCIPHER ${ShellEscaper.quote(overlayDbPath)} < ${ShellEscaper.quote(dumpSqlFile.absolutePath)} 2>/dev/null"
            )
            dumpSqlFile.delete()

            if (!dumpFile.exists() || dumpFile.length() < 10L) {
                return MergeResult(overlayCount, 0, 0, listOf("Dump failed"), outputPath)
            }

            // Phase 2: 流式把 INSERT INTO → INSERT OR IGNORE INTO（旧实现逐行 appendText 是 O(n²) I/O）
            var insertCount = 0L
            dumpFile.bufferedReader(Charsets.UTF_8, 64 * 1024).use { reader ->
                iorFile.bufferedWriter(Charsets.UTF_8, 64 * 1024).use { writer ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.startsWith("INSERT INTO message")) {
                            writer.write(line.replaceFirst("INSERT INTO message", "INSERT OR IGNORE INTO message"))
                            writer.newLine()
                            insertCount++
                        }
                    }
                }
            }
            dumpFile.delete()
            Log.i(TAG, "Dumped $insertCount INSERT OR IGNORE statements")
            if (insertCount == 0L) {
                return MergeResult(overlayCount, 0, overlayCount, emptyList(), outputPath)
            }

            // Phase 3: 整体事务内执行，避免每条 INSERT 单独提交（慢且留下半合并状态）
            iorFile.restrictPermissions()
            runSqlFile.writeText(
                prg(key) + "\nBEGIN;\n.read '${iorFile.absolutePath}'\nCOMMIT;\nSELECT changes();\n"
            )
            runSqlFile.restrictPermissions()
            val changes = try {
                val out = RootGateways.runQuiet(
                    "$SQLCIPHER ${ShellEscaper.quote(outputPath)} < ${ShellEscaper.quote(runSqlFile.absolutePath)} 2>/dev/null | tail -1"
                ).trim()
                out.toLongOrNull() ?: 0L
            } catch (e: Exception) { 0L }

            val duplicates = (overlayCount - changes).coerceAtLeast(0)
            Log.i(TAG, "Merge done: $changes inserted, $duplicates dupes")

            return MergeResult(
                totalMessages = overlayCount,
                mergedMessages = changes,
                duplicatesRemoved = duplicates,
                conflicts = emptyList(),
                outputPath = outputPath
            )
        } catch (e: Exception) {
            Log.e(TAG, "Merge failed: ${e.message}")
            return MergeResult(0, 0, 0, listOf("Error: ${e.message}"), outputPath)
        } finally {
            dumpFile.delete(); dumpSqlFile.delete(); iorFile.delete(); runSqlFile.delete()
        }
    }

    private fun File.restrictPermissions() {
        runCatching {
            setReadable(false, false)
            setReadable(true, true)
            setWritable(false, false)
            setWritable(true, true)
        }
    }

    fun contentHash(talker: String, content: String?, createTime: Long): String {
        val digest = java.security.MessageDigest.getInstance("MD5")
        return digest.digest("$talker|$content|$createTime".toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
