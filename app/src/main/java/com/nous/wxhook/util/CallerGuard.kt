package com.nous.wxhook.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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

    // Intent.FLAG_RECEIVER_FROM_SHELL（@hide，0x00400000）。AMS 只对调用方为
    // root(0)/shell(2000) 的广播保留该 flag，普通 App 自己 setFlags 会被 AMS 剥掉，
    // 因此可用来识别 adb/su 下 `am broadcast` 发出的调试/维护广播。
    private const val FLAG_RECEIVER_FROM_SHELL = 0x00400000

    /**
     * BroadcastReceiver 入口。
     *
     * 注意 Android 14(U) 起 BroadcastReceiver.getSentFromUid() 默认返回 -1，
     * 只有发送方通过 BroadcastOptions.setShareIdentityEnabled(true) 明确共享身份时
     * 才会拿到真实 uid；该 API 在更早版本也不存在。因此：
     * - Xposed/App 之间自有的广播一律用 TrustedBroadcast 共享身份（见 xposed 模块）；
     * - root/shell 的 am broadcast 通过 AMS 保留的 FLAG_RECEIVER_FROM_SHELL 识别；
     * - 系统受保护广播（BOOT_COMPLETED/MY_PACKAGE_REPLACED 等）由接收方单独信任，
     *   不交给这个函数按 uid 判断；
     * - AlarmManager PendingIntent 通过私有随机 token 校验（见 ScheduleManager）。
     */
    fun isTrustedBroadcast(
        context: Context,
        receiver: BroadcastReceiver,
        intent: Intent?,
        allowShellOrRoot: Boolean = false,
        allowSystem: Boolean = false,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        // 仅 AMS 允许 root/shell 保留该 flag；见 ActivityManagerService.checkBroadcastOptions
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
