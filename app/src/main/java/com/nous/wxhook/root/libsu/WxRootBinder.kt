package com.nous.wxhook.root.libsu

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.util.Log
import com.nous.wxhook.backup.NativeArchive
import com.topjohnwu.superuser.Shell
import java.io.File

class WxRootBinder : android.os.Binder(), IInterface {

    override fun asBinder(): android.os.IBinder = this

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code in TRANSACTION_EXEC..TRANSACTION_READ_TAR_MEMBER_TO_PATH) {
            data.enforceInterface(DESCRIPTOR)
        }
        return when (code) {
            TRANSACTION_EXEC -> {
                val cmd = data.readString() ?: ""
                val timeoutMs = try { data.readLong() } catch (_: Throwable) { 60_000L }
                val result = Shell.cmd(withTimeout(cmd, timeoutMs)).exec()
                reply?.writeNoException()
                reply?.writeInt(result.code)
                reply?.writeString(result.out.joinToString("\n"))
                reply?.writeString(result.err.joinToString("\n"))
                true
            }
            TRANSACTION_CHECK_ROOT -> {
                val isRoot = Shell.getShell().isRoot
                reply?.writeNoException()
                reply?.writeInt(if (isRoot) 1 else 0)
                true
            }
            TRANSACTION_WRITE_FILE -> {
                val path = data.readString()
                val content = data.readString()
                val result = try {
                    val file = File(path)
                    file.parentFile?.mkdirs()
                    file.writeText(content ?: "")
                    0 // success
                } catch (e: Exception) {
                    -1 // failure
                }
                reply?.writeNoException()
                reply?.writeInt(result)
                true
            }
            TRANSACTION_READ_FILE -> {
                val path = data.readString()
                val content = try {
                    File(path).readText()
                } catch (e: Exception) {
                    ""
                }
                reply?.writeNoException()
                reply?.writeString(content)
                true
            }
            TRANSACTION_MKDIRS -> {
                val path = data.readString()
                val result = try {
                    File(path).mkdirs()
                    0
                } catch (e: Exception) {
                    -1
                }
                reply?.writeNoException()
                reply?.writeInt(result)
                true
            }
            TRANSACTION_FILE_EXISTS -> {
                val path = data.readString()
                val exists = File(path).exists()
                reply?.writeNoException()
                reply?.writeInt(if (exists) 1 else 0)
                true
            }
            TRANSACTION_FILE_SIZE -> {
                val path = data.readString()
                val size = try {
                    File(path).length()
                } catch (e: Exception) {
                    0L
                }
                reply?.writeNoException()
                reply?.writeLong(size)
                true
            }
            TRANSACTION_COPY -> {
                val src = data.readString()
                val dst = data.readString()
                val result = try {
                    File(src).copyTo(File(dst!!), overwrite = true)
                    0
                } catch (e: Exception) {
                    -1
                }
                reply?.writeNoException()
                reply?.writeInt(result)
                true
            }
            TRANSACTION_DELETE -> {
                val path = data.readString()
                val result = try {
                    File(path).delete()
                    0
                } catch (e: Exception) {
                    -1
                }
                reply?.writeNoException()
                reply?.writeInt(result)
                true
            }
            TRANSACTION_WRITE_TAR_ZSTD -> {
                val outputPath = data.readString()
                val pairsPath = data.readString()
                val useZstd = data.readInt() != 0
                val result = try {
                    NativeArchive.writeTar(outputPath ?: "", pairsPath ?: "", useZstd)
                } catch (e: Throwable) {
                    Log.e("wxhook:archive", "write JNI failed", e)
                    -1
                }
                reply?.writeNoException()
                reply?.writeInt(result)
                true
            }
            TRANSACTION_VERIFY_TAR_ZSTD -> {
                val archivePath = data.readString()
                val result = try {
                    NativeArchive.verifyTar(archivePath ?: "")
                } catch (e: Throwable) {
                    Log.e("wxhook:archive", "verify JNI failed", e)
                    -1
                }
                reply?.writeNoException()
                reply?.writeInt(result)
                true
            }
            TRANSACTION_READ_FILE_FROM_TAR -> {
                val archivePath = data.readString()
                val filePath = data.readString()
                val result = try {
                    NativeArchive.readFileFromTar(archivePath ?: "", filePath ?: "")
                } catch (e: Throwable) {
                    Log.e("wxhook:archive", "readFileFromTar JNI failed", e)
                    ""
                }
                reply?.writeNoException()
                reply?.writeString(result)
                true
            }
            TRANSACTION_READ_TAR_MEMBER_TO_PATH -> {
                // 大成员（file_manifest.json 已 1.66MB）不能经 Binder 回复返回：
                // 在 root 进程内用 JNI 读出后写到 outPath，只回传字节数。
                val archivePath = data.readString()
                val memberPath = data.readString()
                val outPath = data.readString()
                val written = try {
                    val content = NativeArchive.readFileFromTar(archivePath ?: "", memberPath ?: "")
                    if (content.isEmpty()) {
                        0
                    } else {
                        val f = File(outPath!!)
                        f.parentFile?.mkdirs()
                        f.writeText(content)
                        f.setReadable(true, false)
                        content.length.toLong()
                    }
                } catch (e: Throwable) {
                    Log.e("wxhook:archive", "readTarMemberToPath failed", e)
                    -1L
                }
                reply?.writeNoException()
                reply?.writeLong(written)
                true
            }
            TRANSACTION_LIST_TAR -> {
                val archivePath = data.readString()
                val result = try {
                    NativeArchive.listTar(archivePath ?: "")
                } catch (e: Throwable) {
                    Log.e("wxhook:archive", "listTar JNI failed", e)
                    ""
                }
                reply?.writeNoException()
                reply?.writeString(result)
                true
            }
            TRANSACTION_GET_TAR_SQL_MAX_ROWID -> {
                val archivePath = data.readString()
                val filePath = data.readString()
                val result = try {
                    NativeArchive.getTarSqlMaxRowId(archivePath ?: "", filePath ?: "")
                } catch (e: Throwable) {
                    Log.e("wxhook:archive", "getTarSqlMaxRowId JNI failed", e)
                    0L
                }
                reply?.writeNoException()
                reply?.writeLong(result)
                true
            }
            TRANSACTION_GET_FULL_ARCHIVE_ROWID -> {
                val archivePath = data.readString() ?: return false
                val hash = data.readString() ?: return false
                // Fast path: try db_state only
                val fastResult = NativeArchive.getFullArchiveRowId(archivePath, hash)
                if (fastResult > 0) {
                    reply?.writeNoException()
                    reply?.writeLong(fastResult)
                } else {
                    // Slow path: start async SQL scan in background thread
                    val resultFile = "/data/local/tmp/wxhook_full_rowid_${hash}.txt"
                    File(resultFile).delete() // clear stale result
                    Log.i("wxhook:archive", "Starting async SQL tail scan for $hash → $resultFile")
                    Thread {
                        try {
                            val sqlPath = "$hash/EnMicroMsg_baseline.sql"
                            val rowId = NativeArchive.getTarSqlMaxRowId(archivePath, sqlPath)
                            File(resultFile).writeText(rowId.toString())
                            Log.i("wxhook:archive", "Async SQL tail scan done: $rowId")
                        } catch (e: Throwable) {
                            Log.e("wxhook:archive", "Async SQL tail scan failed", e)
                            File(resultFile).writeText("0")
                        }
                    }.start()
                    reply?.writeNoException()
                    reply?.writeLong(-1) // -1 = pending
                }
                true
            }
            TRANSACTION_POLL_FULL_ARCHIVE_ROWID -> {
                val hash = data.readString() ?: return false
                val resultFile = "/data/local/tmp/wxhook_full_rowid_${hash}.txt"
                val result = if (File(resultFile).exists())
                    runCatching { File(resultFile).readText().trim().toLongOrNull() ?: -2L }.getOrDefault(-2L)
                else -2L // -2 = still running
                reply?.writeNoException()
                reply?.writeLong(result)
                true
            }
            TRANSACTION_COUNT_FILES -> {
                // 纯 Java 遍历目录统计文件数（root 进程内，不依赖 shell find）
                val dirs = mutableListOf<String>()
                val n = data.readInt()
                for (i in 0 until n) dirs.add(data.readString() ?: "")
                val counts = mutableMapOf<String, Int>()
                for (d in dirs) {
                    counts[d] = try {
                        val f = File(d)
                        if (f.isDirectory) f.walkTopDown().count { it.isFile } else 0
                    } catch (e: Exception) {
                        Log.w("wxhook:Root", "countFiles failed for $d: ${e.message}")
                        0
                    }
                }
                reply?.writeNoException()
                reply?.writeInt(counts.size)
                for ((d, c) in counts) {
                    reply?.writeString(d)
                    reply?.writeInt(c)
                }
                true
            }
            TRANSACTION_SCAN_ATTACHMENTS -> {
                // 纯 Java 在 root 进程内遍历附件目录，清单写入文件、只回传每目录文件数。
                // 清单绝不能走 Binder 回复（writeString）：>1MB 事务上限会抛
                // TransactionTooLargeException，调用方只拿到异常文本 → 解析全丢 → 静默 "0 条"
                // （image2 七千多个附件就是这么丢的）。mtime 用秒，与 stat -c %Y 对齐。
                val basePath = data.readString() ?: ""
                val outPath = data.readString() ?: ""
                val dirs = mutableListOf<String>()
                val n = data.readInt()
                for (i in 0 until n) dirs.add(data.readString() ?: "")
                val counts = mutableMapOf<String, Int>()
                try {
                    val out = File(outPath)
                    // 中转目录需让应用进程（非 root）能按名读取并删除：root 建目录 + 放开 other 位
                    out.parentFile?.let { p ->
                        p.mkdirs()
                        p.setWritable(true, false)
                        p.setExecutable(true, false)
                    }
                    java.io.BufferedWriter(
                        java.io.OutputStreamWriter(java.io.FileOutputStream(out), Charsets.UTF_8),
                    ).use { w ->
                        for (d in dirs) {
                            var c = 0
                            val root = File("$basePath/$d")
                            if (root.isDirectory) {
                                root.walkTopDown().forEach { f ->
                                    if (f.isFile) {
                                        w.write("${f.length()} ${f.lastModified() / 1000} ${f.absolutePath}")
                                        w.newLine()
                                        c++
                                    }
                                }
                            }
                            counts[d] = c
                        }
                    }
                } catch (e: Throwable) {
                    Log.e("wxhook:scan", "scanAttachments failed base=$basePath out=$outPath", e)
                }
                reply?.writeNoException()
                reply?.writeInt(counts.size)
                for ((d, c) in counts) {
                    reply?.writeString(d)
                    reply?.writeInt(c)
                }
                true
            }
            TRANSACTION_WEBDAV_UPLOAD -> {
                val url = data.readString()
                val user = data.readString()
                val pass = data.readString()
                val filePath = data.readString()
                val result = try {
                    val f = File(filePath)
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.requestMethod = "PUT"
                    conn.doOutput = true
                    conn.setRequestProperty("Authorization", "Basic " +
                        android.util.Base64.encodeToString("$user:$pass".toByteArray(), android.util.Base64.NO_WRAP))
                    conn.setRequestProperty("Content-Type", "application/octet-stream")
                    conn.setRequestProperty("Content-Length", f.length().toString())
                    conn.connectTimeout = 30_000
                    conn.readTimeout = 300_000
                    f.inputStream().use { input ->
                        conn.outputStream.use { output -> input.copyTo(output) }
                    }
                    val responseCode = conn.responseCode
                    if (responseCode in 200..299) 0 else responseCode
                } catch (e: Exception) {
                    Log.e("wxhook:Root", "webdav upload error", e)
                    -1
                }
                reply?.writeNoException()
                reply?.writeInt(result)
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    companion object {
        const val TRANSACTION_EXEC = android.os.IBinder.FIRST_CALL_TRANSACTION + 1
        const val TRANSACTION_CHECK_ROOT = android.os.IBinder.FIRST_CALL_TRANSACTION + 2
        const val TRANSACTION_WRITE_FILE = android.os.IBinder.FIRST_CALL_TRANSACTION + 3
        const val TRANSACTION_READ_FILE = android.os.IBinder.FIRST_CALL_TRANSACTION + 4
        const val TRANSACTION_MKDIRS = android.os.IBinder.FIRST_CALL_TRANSACTION + 5
        const val TRANSACTION_FILE_EXISTS = android.os.IBinder.FIRST_CALL_TRANSACTION + 6
        const val TRANSACTION_FILE_SIZE = android.os.IBinder.FIRST_CALL_TRANSACTION + 7
        const val TRANSACTION_COPY = android.os.IBinder.FIRST_CALL_TRANSACTION + 8
        const val TRANSACTION_DELETE = android.os.IBinder.FIRST_CALL_TRANSACTION + 9
        const val TRANSACTION_WRITE_TAR_ZSTD = android.os.IBinder.FIRST_CALL_TRANSACTION + 10
        const val TRANSACTION_VERIFY_TAR_ZSTD = android.os.IBinder.FIRST_CALL_TRANSACTION + 11
        const val TRANSACTION_WEBDAV_UPLOAD = android.os.IBinder.FIRST_CALL_TRANSACTION + 12
        const val TRANSACTION_READ_FILE_FROM_TAR = android.os.IBinder.FIRST_CALL_TRANSACTION + 13
        const val TRANSACTION_LIST_TAR = android.os.IBinder.FIRST_CALL_TRANSACTION + 14
        const val TRANSACTION_GET_TAR_SQL_MAX_ROWID = android.os.IBinder.FIRST_CALL_TRANSACTION + 15
        const val TRANSACTION_GET_FULL_ARCHIVE_ROWID = android.os.IBinder.FIRST_CALL_TRANSACTION + 16
        const val TRANSACTION_POLL_FULL_ARCHIVE_ROWID = android.os.IBinder.FIRST_CALL_TRANSACTION + 17
        const val TRANSACTION_COUNT_FILES = android.os.IBinder.FIRST_CALL_TRANSACTION + 18
        const val TRANSACTION_SCAN_ATTACHMENTS = android.os.IBinder.FIRST_CALL_TRANSACTION + 19
        const val TRANSACTION_READ_TAR_MEMBER_TO_PATH = android.os.IBinder.FIRST_CALL_TRANSACTION + 20
        private const val DESCRIPTOR = "com.nous.wxhook.root.libsu.WxRootBinder"

        private val TIMEOUT_BIN: String? = listOf("/system/bin/timeout", "/system/xbin/timeout")
            .firstOrNull { File(it).canExecute() }

        /** 用 toybox timeout 包一层，让挂死的 tar/sqlcipher 在超时后真正被杀掉并返回 124。 */
        private fun withTimeout(cmd: String, timeoutMs: Long): String {
            val bin = TIMEOUT_BIN ?: return cmd
            if (timeoutMs <= 0) return cmd
            val secs = ((timeoutMs + 999) / 1000).coerceAtLeast(1)
            val quoted = cmd.replace("'", "'\\''")
            return "$bin -k 5s ${secs}s sh -c '$quoted'"
        }

        fun exec(shell: android.os.IBinder, command: String, timeoutMs: Long = 60_000L): ExecResult {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(command)
                data.writeLong(timeoutMs)
                shell.transact(TRANSACTION_EXEC, data, reply, 0)
                reply.readException()
                val code = reply.readInt()
                val out = reply.readString()?.lineSequence()?.filter { it.isNotEmpty() }?.toList() ?: emptyList()
                val err = reply.readString()?.lineSequence()?.filter { it.isNotEmpty() }?.toList() ?: emptyList()
                return ExecResult(code, out, err)
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        fun writeFile(shell: android.os.IBinder, path: String, content: String): Int {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(path)
                data.writeString(content)
                shell.transact(TRANSACTION_WRITE_FILE, data, reply, 0)
                reply.readException()
                return reply.readInt()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        fun readFile(shell: android.os.IBinder, path: String): String {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(path)
                shell.transact(TRANSACTION_READ_FILE, data, reply, 0)
                reply.readException()
                return reply.readString() ?: ""
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        fun mkdirs(shell: android.os.IBinder, path: String): Int {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(path)
                shell.transact(TRANSACTION_MKDIRS, data, reply, 0)
                reply.readException()
                return reply.readInt()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        fun fileExists(shell: android.os.IBinder, path: String): Boolean {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(path)
                shell.transact(TRANSACTION_FILE_EXISTS, data, reply, 0)
                reply.readException()
                return reply.readInt() == 1
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        fun fileSize(shell: android.os.IBinder, path: String): Long {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(path)
                shell.transact(TRANSACTION_FILE_SIZE, data, reply, 0)
                reply.readException()
                return reply.readLong()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        fun copy(shell: android.os.IBinder, src: String, dst: String): Int {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(src)
                data.writeString(dst)
                shell.transact(TRANSACTION_COPY, data, reply, 0)
                reply.readException()
                return reply.readInt()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        fun delete(shell: android.os.IBinder, path: String): Int {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(path)
                shell.transact(TRANSACTION_DELETE, data, reply, 0)
                reply.readException()
                return reply.readInt()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        fun writeTarZstd(shell: android.os.IBinder, outputPath: String, pairsPath: String, useZstd: Boolean): Int = transactInt(
            shell,
            TRANSACTION_WRITE_TAR_ZSTD,
        ) { data ->
            data.writeString(outputPath)
            data.writeString(pairsPath)
            data.writeInt(if (useZstd) 1 else 0)
        }

        fun verifyTarZstd(shell: android.os.IBinder, archivePath: String): Int = transactInt(
            shell,
            TRANSACTION_VERIFY_TAR_ZSTD,
        ) { data -> data.writeString(archivePath) }

        fun webdavUpload(shell: android.os.IBinder, url: String, user: String, pass: String, filePath: String): Int = transactInt(
            shell,
            TRANSACTION_WEBDAV_UPLOAD,
        ) { data ->
            data.writeString(url)
            data.writeString(user)
            data.writeString(pass)
            data.writeString(filePath)
        }

        fun readFileFromTar(shell: android.os.IBinder, archivePath: String, filePath: String): String = transactString(
            shell,
            TRANSACTION_READ_FILE_FROM_TAR,
        ) { data -> data.writeString(archivePath); data.writeString(filePath) }

        /**
         * root 进程内把包内成员写到 outPath，返回写入的字符数（失败 -1）。
         * 用于大成员：`readFileFromTar` 走 `reply.writeString`，超 1MB 必抛 TransactionTooLargeException。
         */
        fun readTarMemberToPath(shell: android.os.IBinder, archivePath: String, memberPath: String, outPath: String): Long {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(archivePath)
                data.writeString(memberPath)
                data.writeString(outPath)
                shell.transact(TRANSACTION_READ_TAR_MEMBER_TO_PATH, data, reply, 0)
                reply.readException()
                return reply.readLong()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        fun listTar(shell: android.os.IBinder, archivePath: String): String = transactString(
            shell,
            TRANSACTION_LIST_TAR,
        ) { data -> data.writeString(archivePath) }

        fun getTarSqlMaxRowId(shell: android.os.IBinder, archivePath: String, filePath: String): Long = transactLong(
            shell,
            TRANSACTION_GET_TAR_SQL_MAX_ROWID,
        ) { data -> data.writeString(archivePath); data.writeString(filePath) }

        fun getFullArchiveRowId(shell: android.os.IBinder, archivePath: String, hash: String): Long = transactLong(
            shell,
            TRANSACTION_GET_FULL_ARCHIVE_ROWID,
        ) { data -> data.writeString(archivePath); data.writeString(hash) }

        fun pollFullArchiveRowId(shell: android.os.IBinder, hash: String): Long = transactLong(
            shell,
            TRANSACTION_POLL_FULL_ARCHIVE_ROWID,
        ) { data -> data.writeString(hash) }

        /** 纯 Java 统计目录文件数（root 进程内，替代 shell find）。 */
        fun countFiles(shell: android.os.IBinder, dirs: List<String>): Map<String, Int> {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeInt(dirs.size)
                for (d in dirs) data.writeString(d)
                shell.transact(TRANSACTION_COUNT_FILES, data, reply, 0)
                reply.readException()
                val n = reply.readInt()
                val result = mutableMapOf<String, Int>()
                for (i in 0 until n) {
                    val d = reply.readString() ?: continue
                    result[d] = reply.readInt()
                }
                return result
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        /**
         * 纯 Java 扫描附件目录（root 进程内，替代 shell find + stat）。
         * 清单写入 outPath（每行 "size mtime 完整路径"），只回传每目录文件数，
         * 避免 >1MB 的清单走 Binder 回复被 TransactionTooLargeException 吞掉。
         */
        fun scanAttachments(
            shell: android.os.IBinder,
            basePath: String,
            outPath: String,
            dirs: List<String>,
        ): Map<String, Int> {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(basePath)
                data.writeString(outPath)
                data.writeInt(dirs.size)
                for (d in dirs) data.writeString(d)
                shell.transact(TRANSACTION_SCAN_ATTACHMENTS, data, reply, 0)
                reply.readException()
                val n = reply.readInt()
                val result = mutableMapOf<String, Int>()
                for (i in 0 until n) {
                    val d = reply.readString() ?: continue
                    result[d] = reply.readInt()
                }
                return result
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        private fun transactInt(
            shell: android.os.IBinder,
            transaction: Int,
            write: (Parcel) -> Unit,
        ): Int {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                write(data)
                shell.transact(transaction, data, reply, 0)
                reply.readException()
                return reply.readInt()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        private fun transactString(
            shell: android.os.IBinder,
            transaction: Int,
            write: (Parcel) -> Unit,
        ): String {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                write(data)
                shell.transact(transaction, data, reply, 0)
                reply.readException()
                return reply.readString() ?: ""
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        private fun transactLong(
            shell: android.os.IBinder,
            transaction: Int,
            write: (Parcel) -> Unit,
        ): Long {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                write(data)
                shell.transact(transaction, data, reply, 0)
                reply.readException()
                return reply.readLong()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        fun checkRoot(shell: android.os.IBinder): Boolean {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                shell.transact(TRANSACTION_CHECK_ROOT, data, reply, 0)
                reply.readException()
                return reply.readInt() == 1
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    data class ExecResult(val code: Int, val out: List<String>, val err: List<String>)
}
