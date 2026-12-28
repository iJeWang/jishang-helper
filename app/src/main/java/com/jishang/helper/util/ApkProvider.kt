package com.jishang.helper.util

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * 极简的 APK 文件 ContentProvider：只读、不导出，仅用于把应用私有目录里下载好的更新包
 * 以 content:// 形式交给系统安装器（Android 7+ 禁止用 file:// 跨进程传文件）。
 */
class ApkProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.jishang.helper.apk"
        const val APK_MIME = "application/vnd.android.package-archive"

        fun uriFor(file: File): Uri = Uri.parse("content://$AUTHORITY/${Uri.encode(file.name)}")
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = APK_MIME

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = resolve(uri) ?: throw FileNotFoundException("APK not found: $uri")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    /** 只允许访问应用私有 update 目录下的直接子文件，防止路径穿越 */
    private fun resolve(uri: Uri): File? {
        val name = uri.lastPathSegment ?: return null
        val ctx = context ?: return null
        val dir = File(ctx.filesDir, AppUpdater.UPDATE_DIR).canonicalFile
        val f = File(dir, name).canonicalFile
        return if (f.parentFile == dir && f.isFile) f else null
    }
}