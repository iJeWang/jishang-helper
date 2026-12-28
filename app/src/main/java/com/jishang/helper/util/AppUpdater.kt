package com.jishang.helper.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 应用内更新下载：
 *  - 把 GitHub Release 的 APK 下载到应用私有目录 files/update/jishang-helper-update.apk（无需存储权限）
 *  - 边下边算 SHA-256，下完与 Release 资产自带的 digest 比对，不一致就丢弃
 *  - 下载完成后交给系统安装器（ApkProvider 提供 content:// 只读访问）
 */
object AppUpdater {

    const val UPDATE_DIR = "update"
    private const val UPDATE_FILE = "jishang-helper-update.apk"

    fun updateFile(ctx: Context): File {
        val dir = File(ctx.filesDir, UPDATE_DIR)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, UPDATE_FILE)
    }

    /** 一次下载任务的取消句柄：cancel() 会断开连接，让下载线程尽快退出 */
    class Handle {
        @Volatile
        var cancelled = false
        @Volatile
        private var conn: HttpURLConnection? = null

        fun attach(c: HttpURLConnection?) {
            conn = c
            if (cancelled) try {
                c?.disconnect()
            } catch (_: Throwable) {
            }
        }

        fun cancel() {
            cancelled = true
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 同步下载 APK（在调用方线程执行）。进度回调也在下载线程里触发，约每 100ms 一次：
     * onProgress(已下载字节, 总字节；服务器没给 Content-Length 时为 -1)。
     * 取消时抛出的 IOException 消息为 “已取消下载”。
     */
    @Throws(IOException::class)
    fun download(
        url: String,
        dest: File,
        expectedSha256: String,
        handle: Handle,
        onProgress: (Long, Long) -> Unit
    ) {
        val tmp = File(dest.parentFile, dest.name + ".part")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 20000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "JiShangHelper-Android")
                setRequestProperty("Accept", "*/*")
            }
            handle.attach(conn)
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("下载服务器返回 HTTP $code")
            val total = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastNotify = 0L
            tmp.outputStream().use { out ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (handle.cancelled) throw IOException("已取消下载")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        val now = SystemClock.uptimeMillis()
                        if (now - lastNotify >= 100) {
                            lastNotify = now
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
            onProgress(downloaded, total)
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            val expect = expectedSha256.trim().lowercase()
            if (expect.isNotEmpty() && sha != expect) {
                tmp.delete()
                throw IOException("安装包校验失败（SHA-256 不一致），已丢弃")
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } catch (e: IOException) {
            try {
                tmp.delete()
            } catch (_: Throwable) {
            }
            throw e
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /** Android 8+ 需要「安装未知应用」授权才能调起安装器 */
    fun canInstallPackages(ctx: Context): Boolean = try {
        ctx.packageManager.canRequestPackageInstalls()
    } catch (_: Throwable) {
        true
    }

    /** 调起系统安装器（更新包）的 Intent：content:// + 临时读权限 */
    fun installIntent(apk: File): Intent =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(ApkProvider.uriFor(apk), ApkProvider.APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    /** 「安装未知应用」授权页 */
    fun unknownSourcesSettingsIntent(ctx: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName))
}