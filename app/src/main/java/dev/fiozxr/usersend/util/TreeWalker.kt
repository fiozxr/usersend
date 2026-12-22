package dev.fiozxr.usersend.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

/** Recursively lists document URIs inside a user-picked SAF folder tree. */
object TreeWalker {

    fun collectFiles(context: Context, treeUri: Uri): List<Uri> {
        val out = ArrayList<Uri>()
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return out
        val rootDoc = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        }.getOrNull() ?: return out
        walk(context, treeUri, rootDoc, out, depth = 0)
        return out
    }

    private fun walk(context: Context, treeUri: Uri, docUri: Uri, out: MutableList<Uri>, depth: Int) {
        if (depth > MAX_DEPTH) return
        val childrenUri = runCatching {
            val docId = DocumentsContract.getDocumentId(docUri)
            DocumentsContract.buildChildDocumentsUriUsingTree(docUri, docId)
        }.getOrNull() ?: return
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val docs = ArrayList<Pair<String, String>>()
        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val mime = c.getString(1) ?: ""
                    docs += id to mime
                }
            }
        }
        for ((id, mime) in docs) {
            val child = runCatching { DocumentsContract.buildDocumentUriUsingTree(treeUri, id) }.getOrNull()
                ?: continue
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                walk(context, treeUri, child, out, depth + 1)
            } else {
                out += child
            }
        }
    }

    private const val MAX_DEPTH = 8
}
