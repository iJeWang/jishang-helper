package com.jishang.helper.util

import android.content.Context
import com.jishang.helper.data.Prefs

/**
 * 检测网络兑换码更新：
 *  - 拉取兑换码文件（默认仓库根目录的 codes.txt，与「从网络导入」是同一个网址）
 *  - 与本地兑换码列表比对，只把远端**新增**的兑换码追加到本地列表末尾
 *  - 本地已有、本地自己填的、远端已删掉的码都不动（不删除任何本地兑换码），保留本地顺序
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
        /** 一句话结果：新增 N 个：… / 已是最新（本地 N 个） / 检测失败：… */
        val status: String,
        val at: Long
    )

    fun sync(ctx: Context, url: String): Result {
        val app = ctx.applicationContext
        val at = System.currentTimeMillis()
        val (text, msg) = LinkResolver.fetchText(url)
        if (text == null) return fail(app, at, msg)
        val remote = Prefs.parseCodes(text)
        if (remote.isEmpty()) return fail(app, at, "远端文件里没有可识别的兑换码")

        val local = Prefs.getCodes(app)
        val localSet = local.toHashSet()
        val added = remote.filter { it !in localSet }
        if (added.isNotEmpty()) {
            Prefs.setCodesRaw(app, (local + added).joinToString("\n"))
        }
        val total = local.size + added.size
        val status = describe(added, total)
        Prefs.setCodeSyncLast(app, at, status)
        Logs.i(app, "🔄 兑换码更新检测：${describeMasked(added, total)}")
        return Result(true, added, total, status, at)
    }

    private fun fail(app: Context, at: Long, reason: String): Result {
        val status = "检测失败：$reason"
        Prefs.setCodeSyncLast(app, at, status)
        Logs.i(app, "🔄 兑换码更新检测：$status")
        return Result(false, emptyList(), Prefs.getCodes(app).size, status, at)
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