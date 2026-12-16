package com.nous.wxhook.xposed.util

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 向 wxhook / wxnotes 发送需要 CallerGuard 校验发送方的广播。
 *
 * Android 14 起 BroadcastReceiver.getSentFromUid() 默认返回 -1，只有发送方用
 * BroadcastOptions.setShareIdentityEnabled(true) 显式共享身份时才会拿到真实 uid。
 * 旧版本（API < 34）没有该 opt-in 机制，退回普通 sendBroadcast。
 */
object TrustedBroadcast {
    fun send(ctx: Context, intent: Intent): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = BroadcastOptions.makeBasic()
                options.setShareIdentityEnabled(true)
                ctx.sendBroadcast(intent, null, options.toBundle())
            } else {
                ctx.sendBroadcast(intent)
            }
            true
        } catch (_: Throwable) {
            try {
                ctx.sendBroadcast(intent)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}
