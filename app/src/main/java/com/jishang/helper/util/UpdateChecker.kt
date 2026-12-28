package com.jishang.helper.util

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 检测更新：读取源仓库（GitHub）最新 Release。
 * fetchLatest 是阻塞网络调用，必须在子线程里执行；其它功能不受影响。
 */
object UpdateChecker {
    const val REPO_PAGE = "https://github.com/iJeWang/jishang-helper"
    const val RELEASES_URL = "$REPO_PAGE/releases/latest"
    const val LATEST_API = "https://api.github.com/repos/iJeWang/jishang-helper/releases/latest"

    private const val UA = "JiShangHelper-Android"
    private const val MAX_BYTES = 256 * 1024

    data class ReleaseInfo(
        /** 规范化后的版本号（去掉前缀 v），如 1.0.0 */
        val version: String,
        /** 最新 Release 的 tag，如 v1.0.1 */
        val tagName: String,
        val title: String,
        val notes: String,
        val pageUrl: String,
        /** APK 资产下载地址；没有资产时回退到发布页 */
        val apkUrl: String,
        /** APK 资产的 SHA-256（来自 Release 资产的 digest 字段，小写；没有时为空串，不做校验） */
        val apkSha256: String = ""
    )

    /** 拉取源仓库最新 Release；失败抛 IOException / 解析异常 */
    fun fetchLatest(): ReleaseInfo {
        val conn = (URL(LATEST_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", UA)
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        val code = try {
            conn.responseCode
        } catch (e: IOException) {
            conn.disconnect()
            throw IOException("网络连接失败（${e.message ?: e.javaClass.simpleName}）")
        }
        if (code == 404) {
            conn.disconnect()
            throw IOException("源仓库还没有发布正式版本")
        }
        if (code == 403 || code == 429) {
            conn.disconnect()
            throw IOException("GitHub 接口访问受限（HTTP $code），请稍后再试")
        }
        if (code !in 200..299) {
            conn.disconnect()
            throw IOException("源仓库返回 HTTP $code")
        }
        val body = try {
            conn.inputStream.use { readLimited(it, MAX_BYTES) }
        } finally {
            conn.disconnect()
        }
        val obj = JSONObject(body)
        val tag = obj.optString("tag_name").trim()
        val title = obj.optString("name").trim()
        val notes = obj.optString("body").trim()
        val page = obj.optString("html_url").trim().ifEmpty { RELEASES_URL }
        val version = normalizeVersion(tag.ifEmpty { title })
        if (version.isEmpty()) throw IOException("未能识别最新版本号")

        var apkUrl = ""
        var apkSha256 = ""
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    val url = a.optString("browser_download_url").trim()
                    if (url.isNotEmpty()) {
                        apkUrl = url
                        val digest = a.optString("digest").trim()
                        if (digest.startsWith("sha256:", ignoreCase = true)) {
                            apkSha256 = digest.substring(7).trim().lowercase()
                        }
                        break
                    }
                }
            }
        }
        return ReleaseInfo(
            version = version,
            tagName = tag.ifEmpty { "v$version" },
            title = title.ifEmpty { tag.ifEmpty { "v$version" } },
            notes = notes,
            pageUrl = page,
            apkUrl = apkUrl.ifEmpty { page },
            apkSha256 = apkSha256
        )
    }

    /** 比较版本号：latest > current 返回正数，相等返回 0，低于返回负数 */
    fun compareVersions(latest: String, current: String): Int {
        val a = parseVersion(latest)
        val b = parseVersion(current)
        if (a.isEmpty() || b.isEmpty()) return normalizeVersion(latest).compareTo(normalizeVersion(current))
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    fun isNewer(latest: String, current: String): Boolean = compareVersions(latest, current) > 0

    private fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").trim()

    private fun parseVersion(v: String): List<Int> =
        normalizeVersion(v).split(Regex("[^0-9]+"))
            .filter { it.isNotEmpty() }
            .map { it.toIntOrNull() ?: 0 }

    private fun readLimited(input: InputStream, max: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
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
