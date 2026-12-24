package com.example.melodyfinder

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 网络与 SAF 落盘工具。
 * 只保留：取流到本地文件、把本地文件写入用户选的目录、文件名清洗。
 */
object Downloader {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    fun safeFileName(name: String): String {
        var s = name.replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), "_").trim()
        s = s.trimEnd('.', ' ')
        if (s.length > 90) s = s.take(90).trimEnd('.', ' ')
        return s.ifBlank { "music" }
    }

    /** 把一条流下载到本地文件；onBytes 用于展示进度。 */
    fun fetchToFile(stream: MusicSource.Stream, file: File, onBytes: ((Long, Long) -> Unit)? = null) {
        val req = Request.Builder().url(stream.url)
            .apply { for ((k, v) in stream.headers) header(k, v) }
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("取流失败 HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("空响应")
            val total = body.contentLength()
            var got = 0L
            body.byteStream().use { ins ->
                file.outputStream().use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        os.write(buf, 0, n)
                        got += n
                        onBytes?.invoke(got, total)
                    }
                }
            }
        }
        if (file.length() < 1024) throw IOException("内容异常（${file.length()} 字节）")
    }

    /** 把本地文件写入用户选择的 SAF 目录，同名自动加序号。 */
    fun saveFile(context: Context, treeUri: Uri, src: File, name: String): String {
        // 关键：createDocument 需要「目录 documentUri」，不能直接给 treeUri
        val dirUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri, DocumentsContract.getTreeDocumentId(treeUri) as String
        )
        var finalName = name
        var n = 1
        while (DocumentHelper.existsName(context, dirUri, finalName) && n < 999) {
            n++
            val base = name.substringBeforeLast('.')
            val ext = name.substringAfterLast('.', "mp3")
            finalName = "$base ($n).$ext"
        }
        val target = DocumentHelper.createFile(context, dirUri, finalName)
            ?: throw IOException("无法创建文件（目录可能无写权限，请重新选择下载文件夹）")
        (context.contentResolver.openOutputStream(target, "w")
            ?: throw IOException("无法写入文件")).use { os ->
            src.inputStream().use { ins -> ins.copyTo(os) }
        }
        return finalName
    }
}
