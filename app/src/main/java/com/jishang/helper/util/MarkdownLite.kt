package com.jishang.helper.util

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan

/**
 * 把 Release 更新说明里的轻量 Markdown 排成可读文本（零第三方依赖，纯 Android Framework）：
 *  - 行首 `#` / `##` / `###` 标题 → 去掉井号，加粗放大、深色
 *  - 行首 `- ` / `* ` 列表 → “• ”；`1. ` 编号保留
 *  - 行内 `**加粗**`、`` `代码` ``、[文字](链接)、裸链接
 * 其余原样保留；连续空行只留一个。
 */
object MarkdownLite {

    private val RE_HEADING = Regex("^(#{1,6})\\s+(.*)$")
    private val RE_BULLET = Regex("^(\\s*)[-*•]\\s+(.*)$")
    private val RE_ORDERED = Regex("^(\\s*)(\\d+[.)、])\\s+(.*)$")
    private val RE_INLINE = Regex("\\*\\*(.+?)\\*\\*|`([^`]+)`|\\[([^\\]]+)]\\(([^)\\s]+)\\)|(https?://[^\\s)）]+)")

    private const val C_HEADING = 0xFF1E3A8A.toInt()
    private const val C_BODY = 0xFF111827.toInt()
    private const val C_CODE_BG = 0xFFEDF1F7.toInt()
    private const val C_CODE_FG = 0xFF334155.toInt()

    fun render(markdown: String): CharSequence {
        val out = SpannableStringBuilder()
        val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var pendingBlank = false
        for (raw in lines) {
            val line = raw.trimEnd()
            if (line.isBlank()) {
                if (out.isNotEmpty()) pendingBlank = true
                continue
            }
            if (pendingBlank) {
                out.append("\n\n")
                pendingBlank = false
            } else if (out.isNotEmpty()) {
                out.append('\n')
            }
            val h = RE_HEADING.matchEntire(line)
            if (h != null) {
                val level = h.groupValues[1].length
                val start = out.length
                appendInline(out, h.groupValues[2].trim())
                val end = out.length
                val scale = when (level) {
                    1 -> 1.30f
                    2 -> 1.22f
                    3 -> 1.12f
                    else -> 1.05f
                }
                out.setSpan(RelativeSizeSpan(scale), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(ForegroundColorSpan(if (level <= 2) C_HEADING else C_BODY), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                continue
            }
            val b = RE_BULLET.matchEntire(line)
            if (b != null) {
                out.append(b.groupValues[1].replace("\t", "    ")).append("• ")
                appendInline(out, b.groupValues[2])
                continue
            }
            val o = RE_ORDERED.matchEntire(line)
            if (o != null) {
                out.append(o.groupValues[1]).append(o.groupValues[2]).append(' ')
                appendInline(out, o.groupValues[3])
                continue
            }
            appendInline(out, line)
        }
        return out
    }

    private fun appendInline(out: SpannableStringBuilder, text: String) {
        var last = 0
        for (m in RE_INLINE.findAll(text)) {
            if (m.range.first > last) out.append(text, last, m.range.first)
            val start = out.length
            when {
                m.groupValues[1].isNotEmpty() -> {
                    out.append(m.groupValues[1])
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                m.groupValues[2].isNotEmpty() -> {
                    out.append(m.groupValues[2])
                    out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BackgroundColorSpan(C_CODE_BG), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(C_CODE_FG), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(0.92f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                m.groupValues[3].isNotEmpty() -> {
                    out.append(m.groupValues[3])
                    out.setSpan(URLSpan(m.groupValues[4]), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(C_HEADING), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                m.groupValues[5].isNotEmpty() -> {
                    val url = m.groupValues[5]
                    out.append(url)
                    out.setSpan(URLSpan(url), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(C_HEADING), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            last = m.range.last + 1
        }
        if (last < text.length) out.append(text, last, text.length)
    }
}