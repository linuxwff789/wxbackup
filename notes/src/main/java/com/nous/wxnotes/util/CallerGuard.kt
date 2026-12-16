package com.nous.wxnotes.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.Process

/**
 * 跨进程入口调用方校验（笔记 App 侧）。
 * 只信任：本应用自身、微信进程（Xposed 插件运行其中）、以及 shell/root（adb/Termux 调试脚本）。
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

    fun isTrustedBinder(context: Context, allowShellOrRoot: Boolean = false): Boolean {
        val uid = Binder.getCallingUid()
        if (isWeChatUid(context, uid)) return true
        if (allowShellOrRoot && (uid == ROOT_UID || uid == SHELL_UID)) return true
        return false
    }

    // Intent.FLAG_RECEIVER_FROM_SHELL（@hide，0x00400000）：参考 app 模块 CallerGuard 的说明。
    private const val FLAG_RECEIVER_FROM_SHELL = 0x00400000

    fun isTrustedBroadcast(
        context: Context,
        receiver: BroadcastReceiver,
        intent: Intent?,
        allowShellOrRoot: Boolean = false,
        allowSystem: Boolean = false,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        if (allowShellOrRoot && intent != null &&
            (intent.flags and FLAG_RECEIVER_FROM_SHELL) != 0) return true
        val uid = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) receiver.sentFromUid else -1
        } catch (_: Throwable) {
            -1
        }
        if (isWeChatUid(context, uid)) return true
        if (allowShellOrRoot && (uid == ROOT_UID || uid == SHELL_UID)) return true
        if (allowSystem && uid == SYSTEM_UID) return true
        return false
    }
}
