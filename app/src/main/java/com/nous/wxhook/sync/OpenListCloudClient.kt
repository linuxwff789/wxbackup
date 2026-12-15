package com.nous.wxhook.sync

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import openlistbridge.Openlistbridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * CloudClient adapter backed by gomobile-compiled Go JNI library.
 *
 * Uses the full openlistbridge.aar (go.Seq + Openlistbridge class)
 * for correct Go runtime bootstrap on Android.
 */
class OpenListCloudClient(
    private val driverType: String,
    private val configJson: String,
) : CloudClient {

    @Volatile
    private var handle: String? = null
    private val handleLock = kotlinx.coroutines.sync.Mutex()
    private val TAG = "wxhook:OpenListCC"
    private val httpClient: okhttp3.OkHttpClient get() = SharedHttp.client

    private suspend fun ensureHandle(): String {
        handle?.let { return it }
        return handleLock.withLock {
            handle?.let { return@withLock it }
            val result = withContext(Dispatchers.IO) {
                Log.d(TAG, "creating driver: $driverType")
                Openlistbridge.create(driverType, configJson)
            }
            val parsed = JSONObject(result)
            if (!parsed.optBoolean("success", false)) {
                val err = parsed.optString("error", "create failed")
                Log.e(TAG, "driver create failed: $err")
                throw Exception(err)
            }
            val created = parsed.getJSONObject("data").getString("handle")
            handle = created
            Log.i(TAG, "driver created, handle=${created.take(8)}...")
            created
        }
    }

    private fun destroyHandle(h: String?) {
        if (h.isNullOrBlank()) return
        runCatching { Openlistbridge.destroy(h) }
    }

    private suspend fun call(method: String, vararg args: String): String {
        val h = ensureHandle()
        return withContext(Dispatchers.IO) {
            when (method) {
                "list" -> Openlistbridge.list(h, args[0])
                // TODO: uncomment after openlistbridge.aar v0.3.5+ is published
                // "get" -> Openlistbridge.get(h, args[0])
                "url" -> Openlistbridge.getDownloadURL(h, args[0])
                "upload" -> Openlistbridge.upload(h, args[0], args[1], args[2], args.getOrElse(3) { "application/octet-stream" })
                "mkdir" -> Openlistbridge.mkdir(h, args[0], args[1])
                "delete" -> Openlistbridge.delete(h, args[0])
                "rename" -> Openlistbridge.rename(h, args[0], args[1])
                "move" -> Openlistbridge.move(h, args[0], args[1])
                "copy" -> Openlistbridge.copy(h, args[0], args[1])
                // TODO: uncomment after openlistbridge.aar v0.3.5+ is published
                // "storage" -> Openlistbridge.getStorageDetails(h)
                // "destroy" -> Openlistbridge.destroy(h)
                else -> throw Exception("unknown method: $method")
            }
        }
    }

    private fun checkSuccess(json: String): JSONObject {
        val parsed = JSONObject(json)
        if (!parsed.optBoolean("success", false)) {
            throw Exception(parsed.optString("error", "operation failed"))
        }
        return parsed
    }

    override suspend fun testConnection(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val r = Openlistbridge.create(driverType, configJson)
            val parsed = JSONObject(r)
            if (!parsed.optBoolean("success", false))
                throw Exception(parsed.optString("error", "create failed"))
            val created = parsed.getJSONObject("data").getString("handle")
            val old = handle
            handle = created
            destroyHandle(old)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun ensureDirectory(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val h = ensureHandle()
            var current = "/"
            for (part in path.trim('/').split("/").filter { it.isNotBlank() }) {
                val child = current.trimEnd('/') + "/" + part
                val listR = Openlistbridge.list(h, child)
                if (!JSONObject(listR).optBoolean("success", false)) {
                    val mkR = Openlistbridge.mkdir(h, current, part)
                    checkSuccess(mkR)
                }
                current = child
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun upload(local: File, remotePath: String, onProgress: ((uploaded: Long, total: Long) -> Unit)?): Result<RemoteObject> {
        return withContext(Dispatchers.IO) {
            try {
                val h = ensureHandle()
                val parentPath = remotePath.substringBeforeLast("/", "").ifBlank { "/" }
                val fileName = remotePath.substringAfterLast("/", remotePath)
                val r = Openlistbridge.upload(h, parentPath, fileName, local.absolutePath, "application/octet-stream")
                checkSuccess(r)
                Result.success(RemoteObject(remotePath, local.length(), System.currentTimeMillis()))
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun download(remotePath: String, local: File, onProgress: ((downloaded: Long, total: Long) -> Unit)?): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                val h = ensureHandle()
                val r = Openlistbridge.getDownloadURL(h, remotePath)
                val parsed = checkSuccess(r)
                val url = parsed.getJSONObject("data").getString("url")
                val request = okhttp3.Request.Builder().url(url).get().build()
                httpClient.newCall(request).execute().use { response ->
                    if (response.code in 200..299) {
                        response.body?.let { body ->
                            val total = body.contentLength()
                            body.byteStream().use { input ->
                                DownloadStreamWriter.copy(input, local, total, onProgress)
                            }
                        }
                        Result.success(Unit)
                    } else {
                        Result.failure(Exception("download failed: ${response.code}"))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun list(remotePath: String): Result<List<RemoteObject>> {
        return withContext(Dispatchers.IO) {
            try {
                val r = call("list", remotePath)
                val parsed = checkSuccess(r)
                val arr = parsed.optJSONArray("data") ?: JSONArray()
                val items = (0 until arr.length()).map { i ->
                    val obj = arr.getJSONObject(i)
                    RemoteObject(
                        path = obj.optString("path", ""),
                        size = obj.optLong("size", 0),
                        modTime = obj.optLong("modified_at", 0),
                    )
                }
                Result.success(items)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun get(remotePath: String): Result<RemoteObject> {
        // 当前 openlistbridge AAR (v0.3.4) 没有 get()/storage 方法，退化为列父目录再按路径匹配
        return withContext(Dispatchers.IO) {
            try {
                val normalized = remotePath.trimEnd('/')
                val parent = normalized.substringBeforeLast('/', "").ifBlank { "/" }
                val targetName = normalized.substringAfterLast('/')
                val listed = list(parent).getOrThrow()
                val found = listed.firstOrNull {
                    val n = it.path.trimEnd('/').substringAfterLast('/')
                    (targetName.isNotBlank() && n == targetName) ||
                        it.path.trimEnd('/') == normalized ||
                        it.path.trimEnd('/').endsWith("/$targetName")
                } ?: return@withContext Result.failure(Exception("not found: $remotePath"))
                Result.success(found)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun rename(remotePath: String, newName: String): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                checkSuccess(call("rename", remotePath, newName))
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun move(srcPath: String, dstDirPath: String): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                checkSuccess(call("move", srcPath, dstDirPath))
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun copy(srcPath: String, dstDirPath: String): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                checkSuccess(call("copy", srcPath, dstDirPath))
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun getStorageDetails(): Result<Pair<Long, Long>> {
        return withContext(Dispatchers.IO) {
            try {
                val r = call("storage")
                val parsed = checkSuccess(r)
                val data = parsed.getJSONObject("data")
                Result.success(Pair(
                    data.optLong("total_space", 0),
                    data.optLong("used_space", 0),
                ))
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun delete(remotePath: String): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                checkSuccess(call("delete", remotePath))
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    companion object {
        fun aliyunConfig(
            refreshToken: String,
            apiUrl: String = "https://api.oplist.org/alicloud/renewapi",
            rootFolderId: String = "root",
        ): String = JSONObject().apply {
            put("refresh_token", refreshToken)
            put("use_online_api", true)
            put("api_url_address", apiUrl)
            put("drive_type", "default")
            put("root_folder_id", rootFolderId)
            put("remove_way", "trash")
        }.toString()
    }
}
