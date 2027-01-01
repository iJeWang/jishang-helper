package com.jishang.helper.data

import android.content.Context
import android.content.SharedPreferences
import java.net.URLDecoder

/** 所有配置与日志都用 SharedPreferences 存在本机，不联网。 */
object Prefs {
    private const val NAME = "jishang_prefs"
    private const val K_CODES = "codes_raw"
    private const val K_CODE_URLS = "code_urls"
    /** 旧版本（v1.0.3）「从网络导入」记过的单个网址，仅用于迁移到 K_CODE_URLS */
    private const val K_LEGACY_IMPORT_URL = "import_url"
    private const val K_CODE_SYNC_ENABLED = "code_sync_enabled"
    private const val K_CODE_SYNC_TIME = "code_sync_time"
    private const val K_CODE_SYNC_NEXT = "code_sync_next"
    private const val K_CODE_SYNC_LAST_AT = "code_sync_last_at"
    private const val K_CODE_SYNC_LAST_STATUS = "code_sync_last_status"
    // ---------- 软件更新（手动 / 每天定时 / 启动助手时自动更新） ----------
    private const val K_UPDATE_TIMER_ENABLED = "update_timer_enabled"
    private const val K_UPDATE_TIME = "update_time"
    private const val K_UPDATE_NEXT = "update_next"
    private const val K_UPDATE_ON_LAUNCH = "update_on_launch"
    private const val K_UPDATE_LAST_AT = "update_last_at"
    private const val K_UPDATE_LAST_STATUS = "update_last_status"
    private const val K_UPDATE_PENDING_VERSION = "update_pending_version"
    private const val K_APP_ID = "mini_app_id"
    private const val K_TIME = "daily_time"
    private const val K_ENABLED = "daily_enabled"
    private const val K_LOGS = "logs"
    private const val K_LAST_RESULT = "last_result"
    private const val K_NEXT_TRIGGER = "next_trigger"
    private const val K_FLOAT_ENABLED = "floating_enabled"
    private const val K_FLOAT_X = "floating_x"
    private const val K_FLOAT_Y = "floating_y"
    private const val K_UI_DUMP = "ui_dump"
    private const val SEARCH_MODE = "__search__"
    private const val MAX_LOG_CHARS = 24_000

    /**
     * 「极赏星球」小程序的默认 AppID（从分享链接 alipays://platformapi/startapp?appId=... 解出）。
     * 首次安装自动生效；用户也可以清空输入框改用支付宝搜索方式。
     */
    const val DEFAULT_APP_ID = "2021005184680168"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    // ---------- 兑换码 ----------
    fun getCodesRaw(ctx: Context): String = sp(ctx).getString(K_CODES, "") ?: ""

    fun setCodesRaw(ctx: Context, value: String) =
        sp(ctx).edit().putString(K_CODES, value).apply()

    /**
     * 解析一行兑换码：
     *  - 空行、以 # 或 ＃ 开头的整行注释 → 返回 null
     *  - 写在兑换码后面的 # 也当作注释（方便加解释说明），如：steam666  # 666 专属码
     * 返回去掉注释后的兑换码。
     */
    fun parseCodeLine(line: String): String? {
        // 去掉 Windows 记事本常见的 UTF-8 BOM，避免第一个兑换码带上不可见字符
        val s = line.replace("\uFEFF", "").trim()
        if (s.isEmpty()) return null
        val cut = s.indexOfFirst { it == '#' || it == '＃' }
        val code = (if (cut >= 0) s.substring(0, cut) else s).trim()
        if (code.isEmpty()) return null
        return code
    }

    /** 把一段多行文本（可含注释）解析成去重后的兑换码列表（用于保存、批量编辑、网络导入） */
    fun parseCodes(raw: String): List<String> =
        raw.lineSequence().mapNotNull { parseCodeLine(it) }.distinct().toList()

    fun getCodes(ctx: Context): List<String> = parseCodes(getCodesRaw(ctx))

    // ---------- 兑换码链接 / 兑换码更新检测（定时 + 手动） ----------
    /** 源仓库里 codes.txt 的地址：只在「兑换码链接」编辑器里作为「填入仓库 codes.txt 地址」的快捷项，不内置为默认链接 */
    const val REPO_CODES_URL = "https://raw.githubusercontent.com/iJeWang/jishang-helper/main/codes.txt"

    fun isHttpUrl(s: String): Boolean =
        s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)

    /**
     * 用户在「兑换码链接」里配置的兑换码文件网址列表（可多个，按配置顺序，已去重）。
     * 检测只拉取这里配置的链接，不再内置任何默认链接；全新安装时为空。
     */
    fun getCodeUrls(ctx: Context): List<String> {
        val sp = sp(ctx)
        val raw = sp.getString(K_CODE_URLS, null)
        if (raw != null) return parseUrlLines(raw)
        // 没有配置过：兼容把旧版「从网络导入」记下的单个网址迁移过来
        val legacy = sp.getString(K_LEGACY_IMPORT_URL, "")?.trim().orEmpty()
        return if (isHttpUrl(legacy)) listOf(legacy) else emptyList()
    }

    fun setCodeUrls(ctx: Context, urls: List<String>) {
        val text = urls.map { it.trim() }.filter { isHttpUrl(it) }.distinct().joinToString("\n")
        sp(ctx).edit().putString(K_CODE_URLS, text).remove(K_LEGACY_IMPORT_URL).apply()
    }

    private fun parseUrlLines(raw: String): List<String> =
        raw.lineSequence().map { it.trim() }.filter { isHttpUrl(it) }.distinct().toList()

    fun isCodeSyncEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(K_CODE_SYNC_ENABLED, false)

    fun setCodeSyncEnabled(ctx: Context, value: Boolean) =
        sp(ctx).edit().putBoolean(K_CODE_SYNC_ENABLED, value).apply()

    /** 每天定时检测的时间，默认 23:55:00（赶在次日 00:00:05 定时领取之前把新码补进列表） */
    fun getCodeSyncTimeText(ctx: Context): String = sp(ctx).getString(K_CODE_SYNC_TIME, "23:55:00") ?: "23:55:00"

    fun setCodeSyncTimeText(ctx: Context, value: String) =
        sp(ctx).edit().putString(K_CODE_SYNC_TIME, value).apply()

    fun getCodeSyncTime(ctx: Context): Triple<Int, Int, Int> = parseTime(getCodeSyncTimeText(ctx)) ?: Triple(23, 55, 0)

    fun getCodeSyncNext(ctx: Context): Long = sp(ctx).getLong(K_CODE_SYNC_NEXT, 0L)

    fun setCodeSyncNext(ctx: Context, value: Long) =
        sp(ctx).edit().putLong(K_CODE_SYNC_NEXT, value).apply()

    fun getCodeSyncLastAt(ctx: Context): Long = sp(ctx).getLong(K_CODE_SYNC_LAST_AT, 0L)

    fun getCodeSyncLastStatus(ctx: Context): String = sp(ctx).getString(K_CODE_SYNC_LAST_STATUS, "") ?: ""

    fun setCodeSyncLast(ctx: Context, at: Long, status: String) =
        sp(ctx).edit().putLong(K_CODE_SYNC_LAST_AT, at).putString(K_CODE_SYNC_LAST_STATUS, status).apply()

    // ---------- 软件更新（检查更新：手动 / 每天定时 / 启动助手时自动更新） ----------
    /** 每天定时检查软件更新 */
    fun isUpdateTimerEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(K_UPDATE_TIMER_ENABLED, false)

    fun setUpdateTimerEnabled(ctx: Context, value: Boolean) =
        sp(ctx).edit().putBoolean(K_UPDATE_TIMER_ENABLED, value).apply()

    /** 启动助手（打开主界面）时自动检查并下载更新 */
    fun isUpdateOnLaunch(ctx: Context): Boolean = sp(ctx).getBoolean(K_UPDATE_ON_LAUNCH, false)

    fun setUpdateOnLaunch(ctx: Context, value: Boolean) =
        sp(ctx).edit().putBoolean(K_UPDATE_ON_LAUNCH, value).apply()

    /** 每天定时检查更新的时间，默认 10:00:00 */
    fun getUpdateTimeText(ctx: Context): String = sp(ctx).getString(K_UPDATE_TIME, "10:00:00") ?: "10:00:00"

    fun setUpdateTimeText(ctx: Context, value: String) =
        sp(ctx).edit().putString(K_UPDATE_TIME, value).apply()

    fun getUpdateTime(ctx: Context): Triple<Int, Int, Int> = parseTime(getUpdateTimeText(ctx)) ?: Triple(10, 0, 0)

    fun getUpdateNext(ctx: Context): Long = sp(ctx).getLong(K_UPDATE_NEXT, 0L)

    fun setUpdateNext(ctx: Context, value: Long) =
        sp(ctx).edit().putLong(K_UPDATE_NEXT, value).apply()

    fun getUpdateLastAt(ctx: Context): Long = sp(ctx).getLong(K_UPDATE_LAST_AT, 0L)

    fun getUpdateLastStatus(ctx: Context): String = sp(ctx).getString(K_UPDATE_LAST_STATUS, "") ?: ""

    fun setUpdateLast(ctx: Context, at: Long, status: String) =
        sp(ctx).edit().putLong(K_UPDATE_LAST_AT, at).putString(K_UPDATE_LAST_STATUS, status).apply()

    /** 已自动下载并通过校验、等待安装的新版本号；空串表示没有 */
    fun getUpdatePendingVersion(ctx: Context): String =
        sp(ctx).getString(K_UPDATE_PENDING_VERSION, "") ?: ""

    fun setUpdatePendingVersion(ctx: Context, value: String) =
        sp(ctx).edit().putString(K_UPDATE_PENDING_VERSION, value).apply()

    // ---------- 小程序 AppID ----------
    /**
     * 返回要用于拉起小程序的 AppID：
     *  - 没存过（首次安装）→ 默认极赏星球 AppID
     *  - 存了 SEARCH_MODE（用户清空输入框）→ 返回 ""，表示走支付宝搜索方式
     *  - 存了空字符串 → 视为未设置，同样默认用 AppID
     */
    fun getAppId(ctx: Context): String {
        val sp = sp(ctx)
        val v = sp.getString(K_APP_ID, null)
        return when {
            v == null -> DEFAULT_APP_ID
            v == SEARCH_MODE -> ""
            v.isBlank() -> DEFAULT_APP_ID
            else -> v
        }
    }

    fun setAppId(ctx: Context, value: String) {
        val v = value.trim()
        val store = if (v.isEmpty()) SEARCH_MODE else v
        sp(ctx).edit().putString(K_APP_ID, store).apply()
    }

    // ---------- 悬浮控制按钮 ----------
    fun isFloatingEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(K_FLOAT_ENABLED, true)

    fun setFloatingEnabled(ctx: Context, value: Boolean) =
        sp(ctx).edit().putBoolean(K_FLOAT_ENABLED, value).apply()

    fun getFloatingX(ctx: Context): Int = sp(ctx).getInt(K_FLOAT_X, -1)

    fun getFloatingY(ctx: Context): Int = sp(ctx).getInt(K_FLOAT_Y, -1)

    fun setFloatingXY(ctx: Context, x: Int, y: Int) =
        sp(ctx).edit().putInt(K_FLOAT_X, x).putInt(K_FLOAT_Y, y).apply()

    // ---------- 每日时间 ----------
    fun getTimeText(ctx: Context): String = sp(ctx).getString(K_TIME, "00:00:05") ?: "00:00:05"

    fun setTimeText(ctx: Context, value: String) =
        sp(ctx).edit().putString(K_TIME, value).apply()

    private val TIME_RE = Regex("^(\\d{1,2}):(\\d{1,2})(?::(\\d{1,2}))?$")

    /** 解析 H:m、HH:mm 或 HH:mm:ss，返回 (时, 分, 秒)；格式非法返回 null */
    fun parseTime(text: String): Triple<Int, Int, Int>? {
        val m = TIME_RE.matchEntire(text.trim()) ?: return null
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        val s = m.groupValues[3].ifEmpty { "0" }.toInt()
        if (h !in 0..23 || min !in 0..59 || s !in 0..59) return null
        return Triple(h, min, s)
    }

    fun getTime(ctx: Context): Triple<Int, Int, Int> = parseTime(getTimeText(ctx)) ?: Triple(0, 0, 5)

    // ---------- 开关 / 结果 / 下次触发 ----------
    fun isEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(K_ENABLED, false)

    fun setEnabled(ctx: Context, value: Boolean) =
        sp(ctx).edit().putBoolean(K_ENABLED, value).apply()

    fun getLastResult(ctx: Context): String = sp(ctx).getString(K_LAST_RESULT, "") ?: ""

    fun setLastResult(ctx: Context, value: String) =
        sp(ctx).edit().putString(K_LAST_RESULT, value).apply()

    fun getNextTrigger(ctx: Context): Long = sp(ctx).getLong(K_NEXT_TRIGGER, 0L)

    fun setNextTrigger(ctx: Context, value: Long) =
        sp(ctx).edit().putLong(K_NEXT_TRIGGER, value).apply()

    // ---------- 日志 ----------
    @Synchronized
    fun appendLog(ctx: Context, line: String) {
        val old = sp(ctx).getString(K_LOGS, "") ?: ""
        var next = if (old.isEmpty()) line else "$old\n$line"
        if (next.length > MAX_LOG_CHARS) next = next.substring(next.length - MAX_LOG_CHARS)
        sp(ctx).edit().putString(K_LOGS, next).apply()
    }

    fun getLogs(ctx: Context): String = sp(ctx).getString(K_LOGS, "") ?: ""

    fun clearLogs(ctx: Context) = sp(ctx).edit().remove(K_LOGS).apply()

    // ---------- 最近一次抓取的页面结构（排查用） ----------
    fun getUiDump(ctx: Context): String = sp(ctx).getString(K_UI_DUMP, "") ?: ""

    fun setUiDump(ctx: Context, value: String) =
        sp(ctx).edit().putString(K_UI_DUMP, value.take(24_000)).apply()

    // ---------- 每个兑换码的最近一次结果 ----------
    private const val K_CODE_RESULTS = "code_results"
    private const val FS = '\u001F'

    fun getCodeResultsRaw(ctx: Context): String = sp(ctx).getString(K_CODE_RESULTS, "") ?: ""

    @Synchronized
    fun getCodeResults(ctx: Context): Map<String, CodeResult> = parseCodeResults(getCodeResultsRaw(ctx))

    /** 把持久化的“每个兑换码最近一次结果”文本解析成 Map（纯内存，不读磁盘） */
    fun parseCodeResults(raw: String): Map<String, CodeResult> {
        val out = LinkedHashMap<String, CodeResult>()
        if (raw.isBlank()) return out
        for (line in raw.split('\n')) {
            if (line.isBlank()) continue
            val p = line.split(FS)
            if (p.size < 4) continue
            val code = p[0]
            val st = try {
                Status.valueOf(p[1])
            } catch (_: Throwable) {
                // 历史数据里的细分分类：统一归到“未成功”，原文仍保留
                when (p[1]) {
                    "LIMIT", "ALREADY", "EMPTY" -> Status.FAIL
                    else -> Status.UNKNOWN
                }
            }
            val time = p[2].toLongOrNull() ?: 0L
            val detail = p.subList(3, p.size).joinToString(FS.toString())
            out[code] = CodeResult(code, st, detail, time)
        }
        return out
    }

    @Synchronized
    fun setCodeResult(ctx: Context, r: CodeResult) {
        val map = LinkedHashMap(getCodeResults(ctx))
        map[r.code] = r
        val sb = StringBuilder()
        for ((_, v) in map) {
            sb.append(v.code.replace('\n', ' ')).append(FS)
                .append(v.status.name).append(FS)
                .append(v.time).append(FS)
                .append(v.detail.replace('\n', ' ').replace(FS, ' ')).append('\n')
        }
        sp(ctx).edit().putString(K_CODE_RESULTS, sb.toString()).apply()
    }

    @Synchronized
    fun clearCodeResults(ctx: Context) {
        sp(ctx).edit().remove(K_CODE_RESULTS).apply()
    }

    // ---------- 工具 ----------
    /**
     * 从 AppID 或极赏星球分享链接（可能是 URL 编码后的 scheme 链接）中提取小程序 AppID。
     * 支持 "appId=202100xxxx"、"appId%3D202100xxxx" 以及纯数字 AppID。
     */
    private val APP_ID_ONLY_RE = Regex("^\\d{8,}$")
    private val APP_ID_IN_TEXT_RE = Regex("appid\\s*=\\s*(\\d{8,})", RegexOption.IGNORE_CASE)

    fun extractAppId(input: String): String? {
        val raw = input.trim()
        if (raw.isEmpty()) return null
        if (APP_ID_ONLY_RE.matches(raw)) return raw
        val decoded = try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (e: Exception) {
            raw
        }
        for (src in listOf(decoded, raw)) {
            val m = APP_ID_IN_TEXT_RE.find(src)
            if (m != null) return m.groupValues[1]
        }
        return null
    }

    fun maskCode(code: String): String {
        if (code.length <= 4) return "*".repeat(code.length)
        return code.take(2) + "***" + code.takeLast(2)
    }
}
