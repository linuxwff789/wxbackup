package com.nous.wxhook.xposed.forward

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import de.robv.android.xposed.XposedBridge
import java.io.File

/**
 * 统一 CLI 调试入口（不依赖 UI 点击）：
 *
 *   su -c 'am broadcast -a com.nous.wxhook.CMD -p com.tencent.mm \
 *       --es cmd download_image --es svrId 123 --es talker xxx@chatroom'
 *
 * 支持:
 *   download_image  svrId talker               触发微信 DownloadImageService 下载原图
 *   download_file   attachId fileName msgId    触发微信 AppAttach 下载
 *   save_msg        msgId talker [title]       把指定消息保存到笔记
 *   dump_msg        msgId talker               输出消息字段（调试）
 *   show_img2       svrId                      输出 ImgInfo2 行
 *   log                                         输出最近日志行数
 *
 * 结果追加写到 /data/data/com.tencent.mm/files/wxhook_cli.log
 */
class WxCliReceiver : BroadcastReceiver() {

    /** 只信任 root / shell / 微信进程自身（模块运行在微信进程内），拒绝其他普通 App。 */
    private fun isTrustedSender(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return true
        val uid = try { sentFromUid } catch (_: Throwable) { -1 }
        return uid == 0 || uid == 2000 || uid == android.os.Process.myUid()
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        if (!isTrustedSender()) {
            XposedBridge.log("$TAG rejected CLI broadcast from untrusted uid")
            return
        }
        val cmd = intent.getStringExtra("cmd").orEmpty()
        val t0 = System.currentTimeMillis()
        val result = try {
            dispatch(context, cmd, intent)
        } catch (e: Throwable) {
            "EXCEPTION: ${e.message}"
        }
        val sensitive = cmd == "dbkey" || cmd == "raw_sql" || cmd == "exec_sql"
        val logged = if (sensitive) "<redacted ${result.length} chars>" else result.take(500)
        WxDownloader.fileLog(
            context,
            "CLI cmd=$cmd ok=${!result.startsWith("EXCEPTION")} cost=${System.currentTimeMillis() - t0}ms result=$logged"
        )
    }

    private fun dispatch(context: Context, cmd: String, intent: Intent): String {
        val loader = context.classLoader
        return when (cmd) {
            "download_image" -> {
                val svrId = intent.getStringExtra("svrId")?.toLongOrNull() ?: 0L
                val talker = intent.getStringExtra("talker").orEmpty()
                val ok = WxDownloader.downloadViaImageService(context, svrId, talker)
                val path = WxDownloader.findImgInfo2Original(context, svrId)
                "started=$ok path=$path"
            }

            "download_file" -> {
                val attachId = intent.getStringExtra("attachId").orEmpty()
                val name = intent.getStringExtra("fileName").orEmpty()
                val msgId = intent.getStringExtra("msgId")?.toLongOrNull() ?: 0L
                val talker = intent.getStringExtra("talker").orEmpty()
                val size = intent.getStringExtra("fileSize")?.toLongOrNull() ?: 0L
                val ok = WxDownloader.downloadFile(context, talker, attachId, name, size, msgId) { f ->
                    WxDownloader.fileLog(context, "CLI download_file result=${f?.absolutePath} (${f?.length()})")
                }
                "started=$ok"
            }

            "show_img2" -> {
                val svrId = intent.getStringExtra("svrId")?.toLongOrNull() ?: 0L
                WxDownloader.findImgInfo2Original(context, svrId) ?: "no row / not downloaded"
            }

            "dump_msg" -> {
                val msgId = intent.getStringExtra("msgId")?.toLongOrNull() ?: 0L
                val talker = intent.getStringExtra("talker").orEmpty()
                val mi = WxClasses.msgInfo(context, talker, msgId)
                if (mi == null) "msg not found" else MessageExtractor.dump(mi)
            }

            "sdcard_test" -> {
                // 测试微信能否通过 MediaStore 写公共 Download 目录（Android 10+ scoped storage）
                val name = "wxnotes_test_${System.currentTimeMillis()}.txt"
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/wxnotes")
                }
                try {
                    val uri = context.contentResolver.insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    )
                    if (uri == null) {
                        "insert failed"
                    } else {
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(ByteArray(200 * 1024) { i -> (i % 251).toByte() })
                        }
                        "wrote uri=$uri"
                    }
                } catch (e: Throwable) {
                    "error ${e.javaClass.simpleName} ${e.message}"
                }
            }

            "inbox_test" -> {
                val f = File(context.cacheDir, "inbox_test.bin")
                f.writeBytes(ByteArray(200 * 1024) { (it % 251).toByte() })
                val up = WxMediaBridge.upload(context, f)
                "uploaded=$up size=${f.length()}"
            }

            "codec_test" -> {
                val sb = StringBuilder()
                val names = listOf(
                    "video/hevc",
                    "c2.android.hevc.decoder",
                    "OMX.google.hevc.decoder",
                    "c2.qti.hevc.decoder"
                )
                for (name in names) {
                    sb.append("--- $name\n")
                    var c: android.media.MediaCodec? = null
                    try {
                        c = if (name.contains('/')) {
                            android.media.MediaCodec.createDecoderByType(name)
                        } else {
                            android.media.MediaCodec.createByCodecName(name)
                        }
                        sb.append("created=${c.name}\n")
                        val fmt = android.media.MediaFormat.createVideoFormat("video/hevc", 952, 576)
                        fmt.setInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE, 512 * 1024)
                        c.configure(fmt, null, null, 0)
                        sb.append("configure ok\n")
                        c.start()
                        sb.append("start ok\n")
                        val i = c.dequeueInputBuffer(1000)
                        sb.append("dequeueInput=$i\n")
                    } catch (e: Throwable) {
                        sb.append("ERR ${e.javaClass.simpleName} ${e.message}\n")
                    } finally {
                        try {
                            c?.stop()
                        } catch (_: Throwable) {
                        }
                        try {
                            c?.release()
                        } catch (_: Throwable) {
                        }
                    }
                }
                sb.toString()
            }

            "download_original" -> {
                val svrId = intent.getStringExtra("svrId")?.toLongOrNull() ?: 0L
                val talker = intent.getStringExtra("talker").orEmpty()
                if (svrId <= 0 || talker.isBlank()) {
                    "svrId/talker required"
                } else {
                    val started = WxDownloader.downloadOriginal(context, talker, svrId, 0L) { f ->
                        WxDownloader.fileLog(
                            context,
                            "download_original done svr=$svrId -> ${f?.absolutePath}(${f?.length()})"
                        )
                    }
                    "started=$started"
                }
            }

            "transcode" -> {
                val path = intent.getStringExtra("path").orEmpty()
                val src = File(path)
                if (path.isBlank() || !src.isFile) {
                    "path not found: $path"
                } else {
                    val probe = WxImageTranscoder.isWxContainer(src)
                    val out = WxImageTranscoder.transcode(context, src)
                    "wxContainer=$probe -> ${out?.absolutePath ?: "null"} (${out?.length() ?: 0}B)"
                }
            }

            "exec_sql" -> {
                val sql = intent.getStringExtra("sql").orEmpty()
                if (sql.isBlank()) "sql required" else "exec=${WeDb.execSql(context, sql)}"
            }

            "raw_sql" -> {
                val sql = intent.getStringExtra("sql").orEmpty()
                if (sql.isBlank()) {
                    "sql required"
                } else {
                    WeDb.query(context, sql).joinToString("\n") { it.toString() }
                }
            }

            "list_conv" -> {
                val limit = intent.getStringExtra("limit")?.toIntOrNull() ?: 30
                val rows = WeDb.query(
                    context,
                    "SELECT c.username, c.unReadCount, c.msgType, c.conversationTime, c.digest, " +
                        "r.nickname, r.conRemark FROM rconversation c " +
                        "LEFT JOIN rcontact r ON r.username = c.username " +
                        "ORDER BY c.conversationTime DESC LIMIT $limit"
                )
                rows.joinToString("\n") {
                    "${it["username"]} | ${it["nickname"]} | remark=${it["conRemark"]} | " +
                        "unread=${it["unReadCount"]} | ${it["digest"]}"
                }
            }

            "list_contacts" -> {
                val limit = intent.getStringExtra("limit")?.toIntOrNull() ?: 100
                val rows = WeDb.query(
                    context,
                    "SELECT username, nickname, conRemark, type FROM rcontact " +
                        "WHERE type != 4 ORDER BY nickname LIMIT $limit"
                )
                rows.joinToString("\n") { "${it["username"]} | ${it["nickname"]} | remark=${it["conRemark"]}" }
            }

            "get_messages" -> {
                val talker = intent.getStringExtra("talker").orEmpty()
                val limit = intent.getStringExtra("limit")?.toIntOrNull() ?: 20
                if (talker.isBlank()) {
                    "talker required"
                } else {
                    val rows = WeDb.query(
                        context,
                        "SELECT msgId, msgSvrId, type, createTime, isSend, substr(content,1,160) AS c " +
                            "FROM message WHERE talker=? ORDER BY createTime DESC LIMIT $limit",
                        arrayOf(talker)
                    )
                    rows.joinToString("\n") {
                        "id=${it["msgId"]} svr=${it["msgSvrId"]} type=${it["type"]} " +
                            "time=${it["createTime"]} send=${it["isSend"]} ${it["c"]}"
                    }
                }
            }

            "save_list" -> {
                val talker = intent.getStringExtra("talker").orEmpty()
                val title = intent.getStringExtra("title").orEmpty()
                val ids = intent.getStringExtra("msgIds").orEmpty()
                    .split(",").mapNotNull { it.trim().toLongOrNull() }
                if (talker.isBlank() || ids.isEmpty()) {
                    "talker/msgIds required"
                } else {
                    val list = ids.mapNotNull { id ->
                        WxClasses.msgInfo(context, talker, id)
                    }
                    val n = ForwardSender.forwardList(context, list, title)
                    "saved=$n requested=${ids.size} resolved=${list.size}"
                }
            }

            "save_msg" -> {
                val msgId = intent.getStringExtra("msgId")?.toLongOrNull() ?: 0L
                val svrId = intent.getStringExtra("svrId")?.toLongOrNull() ?: 0L
                val talker = intent.getStringExtra("talker").orEmpty()
                val title = intent.getStringExtra("title").orEmpty()
                val mi = WxClasses.msgInfo(context, talker, msgId)
                if (mi == null) {
                    "msg not found (msgId=$msgId talker=$talker)"
                } else {
                    val ok = ForwardSender.forward(context, mi, null, title)
                    "forwarded=$ok"
                }
            }

            "find_class" -> {
                val raw = intent.getStringExtra("strings").orEmpty()
                val keys = raw.split("|").map { it.trim() }.filter { it.isNotEmpty() }
                if (keys.isEmpty()) {
                    "strings required (a|b|c)"
                } else {
                    val list = WxClasses.findClasses(context, *keys.toTypedArray())
                    if (list.isEmpty()) "no class matched" else
                        list.take(15).joinToString("; ") { "${it.first}(${it.second}m)" }
                }
            }

            "dump_class" -> {
                val name = intent.getStringExtra("class").orEmpty()
                if (name.isBlank()) {
                    "class required"
                } else {
                    val cl = runCatching { Class.forName(name, false, loader) }.getOrNull()
                        ?: return "class not found: $name"
                    val sb = StringBuilder()
                    sb.append("class=").append(name).append("\n")
                    runCatching { cl.superclass?.name }.getOrNull()?.let { sb.append("extends ").append(it).append('\n') }
                    for (m in cl.declaredMethods.sortedBy { it.name }) {
                        sb.append(if (java.lang.reflect.Modifier.isStatic(m.modifiers)) "S " else "  ")
                            .append(m.name).append('(')
                            .append(m.parameterTypes.joinToString(",") { it.name })
                            .append(") -> ").append(m.returnType.name).append('\n')
                    }
                    for (f in cl.declaredFields) {
                        sb.append(if (java.lang.reflect.Modifier.isStatic(f.modifiers)) "S " else "  ")
                            .append("field ").append(f.name).append(": ").append(f.type.name).append('\n')
                    }
                    val text = sb.toString()
                    WxDownloader.fileLog(context, "DUMP $name\n$text")
                    "dumped ${text.length} chars to log"
                }
            }

            "invoke" -> {
                val name = intent.getStringExtra("class").orEmpty()
                val method = intent.getStringExtra("method").orEmpty()
                val argsRaw = intent.getStringExtra("args").orEmpty()
                if (name.isBlank() || method.isBlank()) {
                    "class/method required"
                } else {
                    val cl = runCatching { Class.forName(name, false, loader) }.getOrNull()
                        ?: return "class not found: $name"
                    val args = if (argsRaw.isEmpty()) emptyArray() else argsRaw.split("|").toTypedArray()
                    val cands = cl.declaredMethods.filter { it.name == method && it.parameterCount == args.size }
                    if (cands.isEmpty()) return "no method $method/${args.size}"
                    var lastErr = ""
                    for (m in cands) {
                        m.isAccessible = true
                        val conv = args.mapIndexed { i, a ->
                            val t = m.parameterTypes[i]
                            when {
                                t == java.lang.Long.TYPE || t == java.lang.Long::class.java -> a.toLong()
                                t == java.lang.Integer.TYPE || t == java.lang.Integer::class.java -> a.toInt()
                                t == java.lang.Boolean.TYPE -> a.toBoolean()
                                else -> a
                            }
                        }.toTypedArray()
                        val r = runCatching { m.invoke(null, *conv) }
                        if (r.isSuccess) return "ok -> ${r.getOrNull()}"
                        lastErr = r.exceptionOrNull()?.let { (it.cause ?: it).toString() }.orEmpty()
                    }
                    "failed: $lastErr"
                }
            }

            "dump_view" -> {
                // 从当前 Activity 的 decorView 递归打印 View 树，用于定位微信 UI 组件（uiautomator 在微信里被禁）
                val filter = intent.getStringExtra("filter").orEmpty()
                val roots = windowRoots()
                if (roots.isEmpty()) return "no window roots"
                val sb = StringBuilder()
                fun walk(v: android.view.View, depth: Int) {
                    if (depth > 25) return
                    val cn = v.javaClass.name
                    val hit = filter.isEmpty() || cn.contains(filter, true)
                    if (hit) {
                        sb.append("  ".repeat(depth)).append(cn)
                            .append(' ').append(v.width).append('x').append(v.height)
                            .append(" vis=").append(v.visibility)
                        if (v is android.widget.TextView && v.text.isNotEmpty()) {
                            sb.append(" text=").append(v.text.toString().take(24))
                        }
                        sb.append('\n')
                    }
                    if (v is android.view.ViewGroup) {
                        for (i in 0 until v.childCount) walk(v.getChildAt(i), if (hit) depth + 1 else depth)
                    }
                }
                roots.forEach { walk(it, 0) }
                WxDownloader.fileLog(context, "VIEWTREE roots=${roots.size} filter=$filter\n$sb")
                "dumped ${sb.length} chars (roots=${roots.size})"
            }

            "dump_activity" -> {
                val act = currentActivity()
                if (act == null) "no resumed activity" else {
                    val sb = StringBuilder("act=${act.javaClass.name}\n")
                    var k: Class<*>? = act.javaClass
                    while (k != null && k != Any::class.java) {
                        for (f in k.declaredFields) {
                            val v = runCatching { f.isAccessible = true; f.get(act) }.getOrNull() ?: continue
                            if (v is android.view.View) {
                                sb.append("  ").append(f.name).append(": ").append(v.javaClass.name).append('\n')
                            }
                        }
                        k = k.superclass
                    }
                    WxDownloader.fileLog(context, "ACT\n$sb")
                    "dumped ${sb.length} chars"
                }
            }

            "dump_adapter" -> {
                val roots = windowRoots()
                if (roots.isEmpty()) return "no window roots"
                // 优先聊天消息列表（8.0.80: ScrollControlRecyclerView），最后才退回任意 RecyclerView
                val rv = roots.firstNotNullOfOrNull { findViewByClass(it, "ScrollControlRecyclerView") }
                    ?: roots.firstNotNullOfOrNull { findViewByClass(it, "MMChattingListView") }
                        ?.let { findViewByClass(it, "RecyclerView") }
                    ?: roots.firstNotNullOfOrNull { findViewByClass(it, "RecyclerView") }
                    ?: return "no recycler view"
                val ad = runCatching {
                    rv.javaClass.getMethod("getAdapter").invoke(rv)
                }.getOrNull() ?: return "no adapter on ${rv.javaClass.name}"
                val sb = StringBuilder("rv=${rv.javaClass.name}\nadapter=${ad.javaClass.name}\n")
                var k: Class<*>? = ad.javaClass
                while (k != null && k != Any::class.java) {
                    for (f in k.declaredFields) {
                        val cur = runCatching { f.isAccessible = true; f.get(ad) }.getOrNull()
                        val desc = when (cur) {
                            is Collection<*> -> "size=${cur.size} first=${cur.firstOrNull()?.javaClass?.simpleName}"
                            null -> ""
                            else -> cur.toString().take(40)
                        }
                        sb.append("  ").append(f.name).append(": ").append(f.type.name)
                            .append(' ').append(desc).append('\n')
                    }
                    k = k.superclass
                }
                WxDownloader.fileLog(context, "ADAPTER\n$sb")
                "dumped ${sb.length} adapter=${ad.javaClass.name}"
            }

            "repair_media" -> {
                // 把「当时没拿到图」的消息用微信本地现有图片补回原笔记（ForwardBatch.update=true）
                val talker = intent.getStringExtra("talker").orEmpty()
                val title = intent.getStringExtra("title").orEmpty()
                val ids = intent.getStringExtra("msgIds").orEmpty()
                    .split(",").mapNotNull { it.trim().toLongOrNull() }
                if (talker.isBlank() || ids.isEmpty()) {
                    "talker/msgIds required"
                } else {
                    var ok = 0
                    val sb = StringBuilder()
                    for (id in ids) {
                        val row = WeDb.query(
                            context,
                            "SELECT msgSvrId,type,createTime,isSend,imgPath FROM message " +
                                "WHERE msgId=? AND talker=?",
                            arrayOf(id.toString(), talker)
                        ).firstOrNull()
                        if (row == null) { sb.append("$id:no-row "); continue }
                        val md5 = WxImageFiles.md5OfThumbPath(row["imgPath"]?.toString().orEmpty())
                        val f = md5?.let { WxImageFiles.find(it) }
                        if (f == null) { sb.append("$id:no-file "); continue }
                        WxDownloader.publishUpdate(
                            context, talker, title,
                            (row["isSend"] as? Number)?.toInt() == 1,
                            id,
                            (row["msgSvrId"] as? Number)?.toLong() ?: 0L,
                            (row["createTime"] as? Number)?.toLong() ?: 0L,
                            (row["type"] as? Number)?.toInt() ?: 3,
                            "", f
                        )
                        ok++
                    }
                    "repaired=$ok/${ids.size} ${sb.toString().trim()}"
                }
            }

            "dbkey" -> {
                // 从已打开的 SQLiteDatabase 实例反射挖 SQLCipher 密码（Java 层常见于 byte[]/String 字段）
                val db = WeDb.dbInstance(context) ?: return "db not open"
                val sb = StringBuilder("db=${db.javaClass.name} ")
                var k: Class<*>? = db.javaClass
                while (k != null && k != Any::class.java) {
                    for (f in k.declaredFields) {
                        val v = runCatching { f.isAccessible = true; f.get(db) }.getOrNull() ?: continue
                        when (v) {
                            is ByteArray -> if (v.isNotEmpty() && v.size <= 64) {
                                sb.append(k.simpleName).append('.').append(f.name)
                                    .append("=hex:").append(v.joinToString("") { b -> "%02x".format(b) })
                                    .append(" text:").append(String(v, Charsets.UTF_8)).append(' ')
                            }
                            is String -> if (v.length in 7..64) {
                                sb.append(k.simpleName).append('.').append(f.name).append("=str:").append(v).append(' ')
                            }
                        }
                    }
                    k = k.superclass
                }
                sb.toString()
            }

            "probe" -> WxProbe.run(context)

            else -> "unknown cmd=$cmd"
        }
    }

    private fun currentActivity(): android.app.Activity? = runCatching {
        var fallback: android.app.Activity? = null
        val at = Class.forName("android.app.ActivityThread")
        val inst = at.getMethod("currentActivityThread").invoke(null) ?: return null
        val f = at.getDeclaredField("mActivities").apply { isAccessible = true }
        val map = f.get(inst) as? Map<*, *> ?: return null
        for (v in map.values) {
            val rec = v ?: continue
            val af = rec.javaClass.getDeclaredField("activity").apply { isAccessible = true }
            val a = af.get(rec) as? android.app.Activity ?: continue
            val pf = rec.javaClass.getDeclaredField("paused").apply { isAccessible = true }
            if (!pf.getBoolean(rec)) return a
            fallback = a
        }
        fallback
    }.getOrNull()

    private fun findViewByClass(root: android.view.View, key: String): android.view.View? {
        if (root.javaClass.name.contains(key)) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findViewByClass(root.getChildAt(i), key)?.let { return it }
            }
        }
        return null
    }

    /** 当前进程所有窗口的 decorView（不依赖 Activity 状态，后台也能 dump）。 */
    private fun windowRoots(): List<android.view.View> = runCatching {
        val wmg = Class.forName("android.view.WindowManagerGlobal")
            .getMethod("getInstance").invoke(null) ?: return emptyList()
        val f = wmg.javaClass.getDeclaredField("mRoots").apply { isAccessible = true }
        val list = f.get(wmg) as? List<*> ?: return emptyList()
        list.mapNotNull { r ->
            runCatching {
                val mv = r!!.javaClass.getDeclaredField("mView").apply { isAccessible = true }
                mv.get(r) as? android.view.View
            }.getOrNull()
        }
    }.getOrElse { emptyList() }

    companion object {
        private const val TAG = "[wxhook:Cli]"
        const val ACTION = "com.nous.wxhook.CMD"
    }
}
