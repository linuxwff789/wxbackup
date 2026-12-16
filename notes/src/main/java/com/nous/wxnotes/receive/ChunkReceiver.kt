package com.nous.wxnotes.receive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.nous.wxshared.ForwardProtocol
import com.nous.wxnotes.util.CallerGuard
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 大媒体分片接收：每片落到私有目录，最后一片到达后由 Worker 合并。
 * 这样任意大小的图片/视频都能保存，不受 Binder 1MB 限制。
 */
class ChunkReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ForwardProtocol.ACTION_RECEIVE_CHUNK) return
        if (!CallerGuard.isTrustedBroadcast(context, this, intent, allowShellOrRoot = true)) {
            android.util.Log.w(TAG, "rejected chunk broadcast from untrusted uid")
            return
        }
        // 大文件 Base64 解码 + 写盘不能占用广播主线程，否则会触发「Can't deliver broadcast」被杀
        val pending = goAsync()
        try {
            val transferId = handle(context, intent)
            if (transferId != null) enqueue(context, transferId)
        } catch (_: Throwable) {
        } finally {
            pending.finish()
        }
    }

    private fun enqueue(context: Context, transferId: String) {
        try {
            val request = OneTimeWorkRequestBuilder<AssembleChunkWorker>()
                .setInputData(workDataOf(AssembleChunkWorker.KEY_TRANSFER_ID to transferId))
                .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "assemble-$transferId",
                ExistingWorkPolicy.KEEP,
                request
            )
        } catch (_: Throwable) {
        }
    }

    private fun handle(context: Context, intent: Intent): String? {
        val json = intent.getStringExtra(ForwardProtocol.EXTRA_CHUNK_JSON) ?: return null
        if (json.length > MAX_CHUNK_JSON_CHARS) return null
        val chunk = ForwardProtocol.MediaChunk.decode(json) ?: return null
        if (!isSafeTransferId(chunk.transferId)) return null
        if (chunk.total !in 1..MAX_CHUNKS) return null
        if (chunk.index !in 0 until chunk.total) return null
        if (chunk.data.length > MAX_CHUNK_B64_CHARS) return null

        val chunksRoot = File(context.filesDir, "imports/chunks").apply { mkdirs() }
        val dir = File(chunksRoot, chunk.transferId)
        // 双保险：规范化路径必须仍在 chunks 目录下
        if (dir.canonicalPath != File(chunksRoot.canonicalPath, chunk.transferId).path) return null
        if (!dir.exists() && !dir.mkdirs()) return null
        try {
            val bytes = android.util.Base64.decode(chunk.data, android.util.Base64.DEFAULT)
            File(dir, "${chunk.index}.part").writeBytes(bytes)
            // 元数据每片都写一次（内容相同），用临时文件原子替换。
            // 注意不能写原始 json：里面含本片的 base64 data，曾把 meta.json 撑到 127KB。
            val meta = File(dir, "meta.json")
            val tmp = File(dir, "meta.json.tmp")
            tmp.writeText(chunk.copy(data = "").encode())
            if (!tmp.renameTo(meta)) {
                meta.writeText(json)
                tmp.delete()
            }
        } catch (_: Throwable) {
            return null
        }
        return chunk.transferId
    }

    companion object {
        private const val TAG = "wxnotes:Chunk"
        private const val MAX_CHUNKS = 10_000
        private const val MAX_CHUNK_JSON_CHARS = 8 * 1024 * 1024
        private const val MAX_CHUNK_B64_CHARS = 4 * 1024 * 1024
        private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

        fun isSafeTransferId(id: String): Boolean = SAFE_ID.matches(id)
    }
}
