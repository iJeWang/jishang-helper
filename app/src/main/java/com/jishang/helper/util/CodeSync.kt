package com.jishang.helper.util

import android.content.Context
import com.jishang.helper.data.Prefs

/**
 * 检测网络兑换码更新：
 *  - 只拉取用户在「兑换码链接」里配置的网址（一个或多个，见 Prefs.getCodeUrls），不内置默认链接
 *  - 逐个链接拉取兑换码文件（纯文本，每行一个兑换码，可带 # 注释），汇总远端所有兑换码
 *  - 与本地兑换码列表比对，只把远端**新增**的兑换码追加到本地列表末尾
 *  - 本地已有、本地自己填的、远端已删掉的码都不动（不删除任何本地兑换码），保留本地顺序
 *  - 某个链接失败不影响其它链接；全部失败时视为检测失败、不改动本地列表
 *  - 每次结果记到 Prefs（上次检测时间 + 一句话状态）并写运行日志
 *
 * sync() 是阻塞网络调用，必须在子线程执行（界面手动检测用 Thread，定时检测用 CodeSyncReceiver 的 goAsync）。
 */
object CodeSync {

    class Result(
        val ok: Boolean,
        /** 本次新增的兑换码（完整码，用于界面弹窗） */
        val added: List<String>,
        /** 合并后的本地兑换码总数 */
        val localCount: Int,
        /** 一句话结果：新增 N 个：… / 已是最新（本地 N 个） / 检测失败：…（部分链接失败会附在后面） */
        val status: String,
        val at: Long
    )

    fun sync(ctx: Context, urls: List<String>): Result {
        val app = ctx.applicationContext
        val at = System.currentTimeMillis()
        if (urls.isEmpty()) return fail(app, at, "还没有配置兑换码链接")

        val remoteAll = LinkedHashSet<String>()
        val errors = ArrayList<String>()
        var okCount = 0
        for (u in urls) {
            val (text, msg) = LinkResolver.fetchText(u)
            if (text == null) {
                errors.add("${linkLabel(u)}：$msg")
                continue
            }
            val codes = Prefs.parseCodes(text)
            if (codes.isEmpty()) {
                errors.add("${linkLabel(u)}：没有可识别的兑换码")
                continue
            }
            okCount++
            remoteAll.addAll(codes)
        }
        if (okCount == 0) return fail(app, at, errors.joinToString("；"))

        val local = Prefs.getCodes(app)
        val localSet = local.toHashSet()
        val added = remoteAll.filter { it !in localSet }
        if (added.isNotEmpty()) {
            Prefs.setCodesRaw(app, (local + added).joinToString("\n"))
        }
        val total = local.size + added.size
        val errText = if (errors.isEmpty()) "" else "；${errors.size} 个链接失败：${errors.joinToString("；")}"
        val status = describe(added, total) + errText
        Prefs.setCodeSyncLast(app, at, status)
        Logs.i(app, "🔄 兑换码更新检测（${urls.size} 个链接）：${describeMasked(added, total)}$errText")
        return Result(true, added, total, status, at)
    }

    private fun fail(app: Context, at: Long, reason: String): Result {
        val status = "检测失败：$reason"
        Prefs.setCodeSyncLast(app, at, status)
        Logs.i(app, "🔄 兑换码更新检测：$status")
        return Result(false, emptyList(), Prefs.getCodes(app).size, status, at)
    }

    /** 链接的简短名字（取路径最后一段，如 codes.txt），用在状态文字里 */
    private fun linkLabel(url: String): String {
        val name = url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
        return name.ifEmpty { url }
    }

    /** 界面/记录用：列出完整兑换码（最多 8 个，超出写「等」） */
    private fun describe(added: List<String>, total: Int): String {
        if (added.isEmpty()) return "已是最新（本地 $total 个）"
        val list = added.take(8).joinToString("、") + if (added.size > 8) " 等" else ""
        return "新增 ${added.size} 个：$list（共 $total 个）"
    }

    /** 日志用：兑换码脱敏 */
    private fun describeMasked(added: List<String>, total: Int): String {
        if (added.isEmpty()) return "已是最新（本地 $total 个）"
        val list = added.take(8).joinToString("、") { Prefs.maskCode(it) } + if (added.size > 8) " 等" else ""
        return "新增 ${added.size} 个：$list（共 $total 个）"
    }
}