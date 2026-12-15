package com.nous.wxhook.backup

import android.util.Log

/**
 * 归档成员路径校验：防止恶意/损坏归档通过 ../、绝对路径或反斜杠把文件写到解压目录之外。
 */
object TarPathGuard {
    private const val TAG = "wxhook:TarGuard"

    fun isSafeMember(name: String): Boolean {
        if (name.isBlank()) return false
        if (name.startsWith("/") || name.contains('\u0000') || name.contains('\\')) return false
        val parts = name.split('/')
        return parts.none { it == ".." || it == "." }
    }

    /** 解包前用 native listTar 检查全部成员路径；读不出成员列表也按不安全处理。 */
    fun isArchiveSafe(archivePath: String): Boolean {
        return try {
            val members = NativeArchive.listTar(archivePath)
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(200_000)
                .toList()
            if (members.isEmpty()) return false
            val bad = members.firstOrNull { !isSafeMember(it) }
            if (bad != null) {
                Log.e(TAG, "unsafe tar member in $archivePath: $bad")
                return false
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "listTar failed for $archivePath", e)
            false
        }
    }

    /** 过滤出安全的成员名（用于把 listTar 结果拼到 root tar 参数前）。 */
    fun safeMembers(members: List<String>): List<String> = members.filter(::isSafeMember)
}
