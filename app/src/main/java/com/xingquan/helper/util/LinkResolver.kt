package com.xingquan.helper.util

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/**
 * 分享链接解析：
 *  极赏星球的分享文案形如
 *  "# https://www.wmslz.com/s/xxxx#💡复值💡此消息，打开👉 zh.i怤寳👈搜，体验极赏星球小程序  R:/w ..."
 *  链接是短链，页面里藏着 hex 编码的支付宝 scheme：
 *  scheme=%61%6C%69%70%61%79%73%3A... → URL 解码后是
 *  alipays://platformapi/startapp?appId=2021005184680168&page=...
 *
 * resolveAppId 是阻塞网络调用，必须在子线程里调用。
 */
object LinkResolver {
    private val URL_REGEX = Regex("https?://[A-Za-z0-9\\-._~:/?@!$&'()*+,;=%]+")
    private val APPID_REGEX = Regex("appid\\s*[\"'%]*\\s*[:=]\\s*[\"'%]*\\s*(\\d{8,})", RegexOption.IGNORE_CASE)
    private val SCHEME_PARAM_REGEX = Regex("scheme=([^\"'&<>\\s]+)", RegexOption.IGNORE_CASE)
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    fun extractUrl(text: String): String? = URL_REGEX.find(text)?.value

    /**
     * 拉取一份网络文本（如仓库里的兑换码文件 codes.txt）。
     * 返回 (文本, 说明)；失败时文本为 null，说明里是原因。阻塞网络调用，必须在子线程里调用。
     */
    fun fetchText(input: String): Pair<String?, String> {
        val raw = input.trim()
        if (raw.isEmpty()) return null to "网址为空"
        val url = extractUrl(raw) ?: return null to "不是有效的网址（需以 http:// 或 https:// 开头）"
        return try {
            val (body, _) = httpGet(url)
            if (body.isBlank()) null to "内容为空" else body to "成功"
        } catch (e: Exception) {
            null to "请求失败（${e.message ?: e.javaClass.simpleName}）"
        }
    }

    /** 返回 (appId, 说明)；失败时 appId 为 null */
    fun resolveAppId(input: String): Pair<String?, String> {
        val raw = input.trim()
        if (raw.isEmpty()) return null to "内容为空"

        // 1) 本地文本里若已经带了 appId（明文/URL 编码都可以）直接返回
        localExtract(raw)?.let { return it to "已从文本中识别" }

        // 2) 找到链接后联网解析短链页面
        val url = extractUrl(raw) ?: return null to "没有找到链接"
        val (html, finalUrl) = try {
            httpGet(url)
        } catch (e: Exception) {
            return null to "链接请求失败（${e.message ?: e.javaClass.simpleName}）"
        }
        // 有些短链会 302 到 https://render.alipay.com/p/s/i/?scheme=...，地址本身就带 AppID
        val id = parseHtml(html) ?: parseHtml(finalUrl)
        return if (id != null) id to "已解析短链" else null to "链接页面里没有找到 AppID"
    }

    private fun localExtract(text: String): String? {
        val decoded = urlDecodeSafe(text)
        for (src in listOf(decoded, text)) {
            APPID_REGEX.find(src)?.let { return it.groupValues[1] }
        }
        return null
    }

    /** 从短链返回的 HTML 里提取 appId（兼容 hex/URL 编码的 scheme、明文 scheme、JSON 字段） */
    fun parseHtml(html: String): String? {
        // 1) scheme=xxxx 参数（wmslz.com 这类短链页的写法）
        SCHEME_PARAM_REGEX.findAll(html).forEach { m ->
            val decoded = urlDecodeSafe(m.groupValues[1])
            APPID_REGEX.find(decoded)?.let { return it.groupValues[1] }
        }
        // 2) 整页 URL 解码后再找
        val whole = urlDecodeSafe(html)
        APPID_REGEX.find(whole)?.let { return it.groupValues[1] }
        // 3) 原文直接找
        APPID_REGEX.find(html)?.let { return it.groupValues[1] }
        // 4) 明文 alipays:// 链接
        Regex("alipays://[^\"'<>\\s]+", RegexOption.IGNORE_CASE).find(whole)?.let { m ->
            APPID_REGEX.find(m.value)?.let { return it.groupValues[1] }
        }
        return null
    }

    private fun urlDecodeSafe(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (e: Exception) {
        s
    }

    /** 返回 (页面内容, 最终地址) */
    private fun httpGet(url: String): Pair<String, String> {
        var current = url
        var redirects = 0
        while (redirects <= 5) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 8000
                readTimeout = 8000
                requestMethod = "GET"
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            }
            val code = try {
                conn.responseCode
            } catch (e: Exception) {
                conn.disconnect()
                throw e
            }
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("重定向缺少地址")
                current = if (loc.startsWith("http://") || loc.startsWith("https://")) loc
                else URL(URL(current), loc).toString()
                redirects++
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("HTTP $code")
            }
            val body = conn.inputStream.use { readLimited(it, 256 * 1024) }
            conn.disconnect()
            return body to current
        }
        throw IllegalStateException("重定向次数过多")
    }

    private fun readLimited(input: InputStream, max: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            val keep = minOf(n, max - total)
            if (keep <= 0) break
            out.write(buf, 0, keep)
            total += keep
        }
        return out.toString("UTF-8")
    }
}
