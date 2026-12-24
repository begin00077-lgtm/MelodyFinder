package com.example.melodyfinder

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

/**
 * SAF（存储访问框架）文档树操作。
 * 直接用系统 DocumentsContract，不引入 AndroidX DocumentFile，便于控制体积。
 */
object DocumentHelper {

    private fun docId(u: Uri): String = DocumentsContract.getDocumentId(u) as String

    /** 由任意 documentUri 反推它的 treeUri。 */
    private fun treeOf(doc: Uri): Uri {
        val id = docId(doc)
        val rootId = id.split("/")[0]
        return DocumentsContract.buildTreeDocumentUri(doc.authority as String, rootId)
    }

    /** 列出某个目录下的 (文件名 -> documentUri)。 */
    private fun children(context: Context, dir: Uri): MutableMap<String, Uri> {
        val out = LinkedHashMap<String, Uri>()
        try {
            val tree = treeOf(dir)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId(dir))
            val cursor = context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                ),
                null, null, null
            )
            if (cursor != null) {
                cursor.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1)
                        val id = c.getString(0)
                        if (name != null && id != null) {
                            out[name] = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** 在用户选定的根目录下找到或创建子目录。 */
    fun childDir(context: Context, treeUri: Uri, name: String): Uri? {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri) as String
        val root = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val existing = children(context, root)[name]
        if (existing != null) return existing
        return try {
            DocumentsContract.createDocument(
                context.contentResolver, root,
                DocumentsContract.Document.MIME_TYPE_DIR, name
            )
        } catch (_: Exception) {
            null
        }
    }

    fun findFile(context: Context, dir: Uri, name: String): Uri? = children(context, dir)[name]

    /** 列出目录下所有文件名 */
    fun listFileNames(context: Context, dir: Uri): List<String> =
        children(context, dir).keys.toList()

    /** 列出 (文件名 -> uri) */
    fun listFiles(context: Context, dir: Uri): Map<String, Uri> = children(context, dir)

    fun existsName(context: Context, dir: Uri, name: String): Boolean =
        children(context, dir).containsKey(name)

    fun createFile(context: Context, dir: Uri, name: String): Uri? =
        try {
            DocumentsContract.createDocument(context.contentResolver, dir, mimeFor(name), name)
        } catch (_: Exception) {
            null
        }

    private fun mimeFor(name: String): String = when (name.substringAfterLast('.', "")) {
        "mp3" -> "audio/mpeg"
        "m4a", "mp4" -> "audio/mp4"
        "webm" -> "audio/webm"
        "ogg", "opus" -> "audio/ogg"
        "flac" -> "audio/flac"
        "aac" -> "audio/aac"
        else -> "application/octet-stream"
    }
}
