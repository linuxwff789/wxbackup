package com.nous.wxhook.util

import android.content.BroadcastReceiver
import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.Process

/**
 * 跨进程入口的调用方校验。
 *
 * 本应用与运行在微信进程中的 Xposed 模块（uid = 微信 uid）需要通过导出的
 * Receiver / ContentProvider 通信，不能简单把 exported 关掉（会直接断掉核心功能），
 * 因此改为按调用方 uid 白名单校验：只允许本应用、微信（含分身/克隆包的包名或子进程）
 * 以及（按需）shell/root、系统。
 */
object CallerGuard {
    const val ROOT_UID = 0
    const val SYSTEM_UID = 1000
    const val SHELL_UID = 2000

    private val WECHAT_PACKAGES = listOf("com.tencent.mm", "com.tencent.mm.xwechat")

    private fun isWeChatPackage(name: String): Boolean =
        WECHAT_PACKAGES.any { name == it || name.startsWith("$it:") }

    fun isWeChatUid(context: Context, uid: Int): Boolean {
        if (uid <= 0) return false
        if (uid == Process.myUid()) return true
        val packages = try {
            context.packageManager.getPackagesForUid(uid)
        } catch (_: Throwable) {
            null
        } ?: return false
        return packages.any(::isWeChatPackage)
    }

    /** ContentProvider 等 Binder 入口：Binder.getCallingUid() 在调用期间可靠。 */
    fun isTrustedBinder(context: Context, allowShellOrRoot: Boolean = false): Boolean {
        val uid = Binder.getCallingUid()
        if (isWeChatUid(context, uid)) return true
        if (allowShellOrRoot && (uid == ROOT_UID || uid == SHELL_UID)) return true
        return false
    }

    /**
     * BroadcastReceiver 入口。API 29+ 才有 getSentFromUid()；
     * 更低版本系统无法可靠获取发送方 uid，为兼容旧机型放行（会在日志里留痕）。
     */
    fun isTrustedBroadcast(
        context: Context,
        receiver: BroadcastReceiver,
        allowShellOrRoot: Boolean = false,
        allowSystem: Boolean = false,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        val uid = try { receiver.sentFromUid } catch (_: Throwable) { -1 }
        if (isWeChatUid(context, uid)) return true
        if (allowShellOrRoot && (uid == ROOT_UID || uid == SHELL_UID)) return true
        if (allowSystem && uid == SYSTEM_UID) return true
        return false
    }
}
