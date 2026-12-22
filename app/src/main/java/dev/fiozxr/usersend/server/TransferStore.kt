package dev.fiozxr.usersend.server

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.InputStream
import java.util.UUID

/** A file the user chose to share via the local web server. */
data class SharedItem(
    val id: String,
    val name: String,
    val size: Long,
    val uri: String,
    val mime: String,
    val addedAt: Long,
)

/**
 * Holds the list of shared files (as content URIs — no storage permission
 * needed) and manages the directory where browser uploads are saved.
 */
class TransferStore(private val context: Context) {

    private val lock = Any()
    private val items = LinkedHashMap<String, SharedItem>()

    private val _uploadsTick = MutableStateFlow(0)

    /** Bumped after every browser upload so the UI can refresh its received-files list. */
    val uploadsTick: StateFlow<Int> = _uploadsTick.asStateFlow()

    fun notifyUploadsChanged() {
        _uploadsTick.value = _uploadsTick.value + 1
    }

    /** Directory where browser uploads are stored (app-external files dir). */
    val receivedDir: File
        get() = File(
            context.getExternalFilesDir(null) ?: context.filesDir,
            "uploads",
        ).apply { mkdirs() }

    fun addUri(uri: Uri): SharedItem {
        val name = queryDisplayName(uri) ?: uri.lastPathSegment ?: "file"
        val size = querySize(uri)
        val item = SharedItem(
            id = UUID.randomUUID().toString(),
            name = name,
            size = size,
            uri = uri.toString(),
            mime = guessMime(name),
            addedAt = System.currentTimeMillis(),
        )
        synchronized(lock) { items[item.id] = item }
        return item
    }

    /** Writes clipboard / typed text to a file and shares it as text/plain. */
    fun addText(text: String, name: String? = null): SharedItem {
        val dir = File(context.filesDir, "shared_text").apply { mkdirs() }
        var base = (name ?: "").trim().ifEmpty {
            "text-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date())
        }
        if (!base.contains('.')) base += ".txt"
        val safe = base.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").ifEmpty { "text.txt" }
        var target = File(dir, safe)
        var i = 1
        while (target.exists()) {
            val dot = safe.lastIndexOf('.')
            val next = if (dot > 0) safe.substring(0, dot) + "_$i" + safe.substring(dot) else safe + "_$i"
            target = File(dir, next)
            i++
        }
        target.writeText(text, Charsets.UTF_8)
        return addLocalFile(target, target.name, "text/plain")
    }

    /** Shares an existing local file (used by the App tile for the UserSend APK). */
    fun addLocalFile(file: File, displayName: String? = null, mime: String? = null): SharedItem {
        val name = displayName ?: file.name
        val item = SharedItem(
            id = UUID.randomUUID().toString(),
            name = name,
            size = file.length(),
            uri = Uri.fromFile(file).toString(),
            mime = mime ?: guessMime(name),
            addedAt = System.currentTimeMillis(),
        )
        synchronized(lock) { items[item.id] = item }
        return item
    }

    fun list(): List<SharedItem> = synchronized(lock) { items.values.toList() }

    fun get(id: String): SharedItem? = synchronized(lock) { items[id] }

    fun remove(id: String) = synchronized(lock) { items.remove(id) }

    fun openInputStream(item: SharedItem): InputStream? {
        val uri = Uri.parse(item.uri)
        if (uri.scheme == "file") {
            return runCatching { uri.path?.let { java.io.FileInputStream(it) } }.getOrNull()
        }
        return runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
    }

    /** Copies an item with unknown size to cache so it can be sent with a known Content-Length. */
    fun spoolForSending(item: SharedItem): File? {
        val input = openInputStream(item) ?: return null
        val tmp = File(context.cacheDir, "lan-send-${item.id}.tmp")
        return runCatching {
            input.use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
            tmp
        }.getOrElse {
            tmp.delete()
            null
        }
    }

    fun receivedFiles(): List<File> =
        receivedDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
    }

    private fun querySize(uri: Uri): Long {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L }
        }.getOrNull() ?: -1L
    }

    private fun guessMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
