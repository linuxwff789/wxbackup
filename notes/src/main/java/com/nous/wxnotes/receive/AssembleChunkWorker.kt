package com.nous.wxnotes.receive

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.nous.wxnotes.data.NotesDatabase
import com.nous.wxshared.ForwardProtocol
import java.io.File

class AssembleChunkWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val transferId = inputData.getString(KEY_TRANSFER_ID) ?: return Result.failure()
        if (!ChunkReceiver.isSafeTransferId(transferId)) return Result.failure()
        val chunksRoot = File(applicationContext.filesDir, "imports/chunks")
        val dir = File(chunksRoot, transferId)
        if (dir.canonicalPath != File(chunksRoot.canonicalPath, transferId).path) return Result.failure()
        val metaFile = File(dir, "meta.json")
        if (!metaFile.exists()) {
            return if (runAttemptCount < 20) Result.retry() else Result.failure()
        }
        if (metaFile.length() > 2L * 1024 * 1024) return Result.failure()
        val meta = ForwardProtocol.MediaChunk.decode(metaFile.readText()) ?: return Result.failure()
        if (meta.total !in 1..10_000) return Result.failure()

        val parts = (0 until meta.total).map { File(dir, "$it.part") }
        if (parts.any { !it.exists() }) {
            // 还没收齐，退避重试
            return if (runAttemptCount < 20) Result.retry() else {
                dir.deleteRecursively()
                Result.failure()
            }
        }

        val db = NotesDatabase.get(applicationContext)
        val msg = db.messageDao().getByKey(meta.dedupeKey)
            ?: db.messageDao().getByKeyPrefix(escapeLikePrefix(meta.dedupeKey))
        if (msg == null) {
            // 消息批次可能还没入库，等它
            return if (runAttemptCount < 10) Result.retry() else {
                dir.deleteRecursively()
                Result.failure()
            }
        }

                val mediaRoot = run {
            val ext = android.os.Environment.getExternalStorageDirectory()
            val d = if (ext != null) File(ext, "Download/wxnotes/media") else null
            if (d != null && (d.exists() || d.mkdirs())) d else File(applicationContext.filesDir, "media")
        }
        val mediaDir = File(mediaRoot, msg.noteId.toString())
        if (!mediaDir.exists() && !mediaDir.mkdirs()) return Result.failure()

        val name = meta.fileName.ifBlank {
            "media_${System.currentTimeMillis()}" + when (meta.mediaKind) {
                ForwardProtocol.MEDIA_IMAGE -> ".jpg"
                ForwardProtocol.MEDIA_VIDEO -> ".mp4"
                ForwardProtocol.MEDIA_VOICE -> ".amr"
                else -> ".bin"
            }
        }
        val dst = uniqueFile(mediaDir, name)
        return try {
            dst.outputStream().use { out ->
                parts.forEach { part ->
                    part.inputStream().use { it.copyTo(out, 64 * 1024) }
                }
            }
            db.messageDao().updateMedia(
                msg.id,
                dst.absolutePath,
                meta.mediaKind,
                dst.name,
                dst.length()
            )
            dir.deleteRecursively()
            Result.success()
        } catch (e: Throwable) {
            android.util.Log.e("wxnotes", "assemble chunks failed: $transferId", e)
            runCatching { dst.delete() }
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        }
    }

    private fun uniqueFile(dir: File, rawName: String): File {
        // 不信任协议里的文件名：去路径分隔符/控制字符/前导点，限制长度
        val cleaned = rawName.replace('\\', '/').substringAfterLast('/')
            .replace(Regex("[\\u0000-\\u001f]"), "_").trim().trim('.')
            .ifBlank { "media_${System.currentTimeMillis()}" }
            .takeLast(120)
        var f = File(dir, cleaned)
        if (!f.exists()) return f
        val dot = cleaned.lastIndexOf('.')
        val base = if (dot > 0) cleaned.substring(0, dot) else cleaned
        val ext = if (dot > 0) cleaned.substring(dot) else ""
        var i = 1
        while (f.exists()) {
            f = File(dir, "$base-$i$ext")
            i++
        }
        return f
    }

    private fun escapeLikePrefix(prefix: String): String = buildString(prefix.length + 4) {
        for (ch in prefix) {
            if (ch == '!' || ch == '%' || ch == '_') append('!')
            append(ch)
        }
    }

    companion object {
        const val KEY_TRANSFER_ID = "transfer_id"
    }
}
