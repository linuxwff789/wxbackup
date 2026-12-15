package com.nous.wxhook.db

import android.content.Context

/**
 * 微信数据库密钥的运行时存储。
 *
 * 仓库/源码中**不保存任何默认密钥**：密钥只能来自 Xposed 模块运行时捕获
 * （KeyCaptureHook -> .wechat_key / WxHookProvider / KeyReceiver）。
 * 捕获到的是 hex 编码的密钥字节，这里统一解码成 SQLCipher PRAGMA 使用的字符串。
 */
object DbKeyStore {
    private const val PREFS = "wxhook"
    private const val KEY_LAST = "last_key"

    @Volatile private var cached: String? = null
    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        val raw = readRaw(appContext)
        if (!raw.isNullOrBlank()) {
            decodeHexKey(raw)?.let { cached = it }
        }
    }

    private fun readRaw(ctx: Context?): String? = try {
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.getString(KEY_LAST, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
        null
    }

    /** 插件捕获的是 hex 编码的密钥字节（如 653963...），解码成 PRAGMA key 字符串。 */
    fun decodeHexKey(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val isHex = s.length % 2 == 0 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (!isHex) return s
        val sb = StringBuilder(s.length / 2)
        var i = 0
        while (i + 1 < s.length) {
            val b = s.substring(i, i + 2).toIntOrNull(16) ?: return s
            if (b > 0) sb.append(b.toChar())
            i += 2
        }
        return sb.toString().ifEmpty { null }
    }

    /** 插件刚推送到 Provider / KeyReceiver 的 key（hex 形态）。 */
    fun setFromHex(hex: String?) {
        decodeHexKey(hex ?: return)?.let { cached = it }
    }

    fun remember(decodedKey: String?) {
        val v = decodedKey?.trim().orEmpty()
        if (v.isNotEmpty()) cached = v
    }

    /** 已解码的 SQLCipher 密钥；未捕获时返回 null（调用方必须提示错误，不能拿默认值兜底）。 */
    fun get(context: Context? = null): String? {
        cached?.let { return it }
        val raw = readRaw(context ?: appContext) ?: return null
        return decodeHexKey(raw)?.also { cached = it }
    }

    fun clear() {
        cached = null
    }
}
