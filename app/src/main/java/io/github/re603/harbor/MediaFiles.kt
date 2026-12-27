package io.github.re603.harbor

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import io.github.re603.harbor.engine.FileGateway
import io.github.re603.harbor.engine.Paths
import io.github.re603.harbor.engine.Sink
import io.github.re603.harbor.engine.Source
import io.github.re603.harbor.engine.SourceItem
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Received files go straight into the Download folder, through MediaStore; no storage permission needed. */
const val RECEIVE_FOLDER = "Download"

class MediaFiles(private val context: Context) : FileGateway {
    override fun newSink(): Sink = MediaSink(context.contentResolver)
}

private class MediaSink(private val resolver: ContentResolver) : Sink {
    private val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    private val folders = HashMap<String, String>()
    private val used = HashSet<String>()
    private var current: Uri? = null
    private var stream: OutputStream? = null
    private var mtime = 0L
    private var first: Uri? = null
    private var count = 0

    private fun exists(name: String, folder: Boolean): Boolean {
        if (name in used) return true
        if (runCatching { File(root, name).exists() }.getOrDefault(false)) return true
        val selection: String
        val args: Array<String>
        if (folder) {
            selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            args = arrayOf("$RECEIVE_FOLDER/$name/%")
        } else {
            selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
            args = arrayOf("$RECEIVE_FOLDER/", name)
        }
        return runCatching {
            resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), selection, args, null)?.use { it.count > 0 }
        }.getOrNull() ?: false
    }

    /** Maps a path from the wire to (folder inside Download ending in '/', file name). */
    private fun place(path: String, isFile: Boolean): Pair<String, String> {
        val parts = Paths.clean(path)
        if (parts.size == 1 && isFile) {
            val name = Paths.unique(parts[0], false) { exists(it, false) }
            used.add(name)
            return "" to name
        }
        val top = folders.getOrPut(parts[0]) {
            Paths.unique(parts[0], true) { exists(it, true) }.also { used.add(it) }
        }
        val middle = parts.subList(1, parts.size - 1).joinToString("") { "$it/" }
        return if (parts.size == 1) "" to top else "$top/$middle" to parts.last()
    }

    override fun startFile(path: String, size: Long, mtime: Long): OutputStream {
        val (dir, name) = place(path, true)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$RECEIVE_FOLDER/$dir")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(collection, values)
        } catch (e: RuntimeException) {
            throw IOException("cannot create file", e)
        } ?: throw IOException("cannot create file")
        current = uri
        this.mtime = mtime
        val out = try {
            resolver.openOutputStream(uri, "w")
        } catch (e: RuntimeException) {
            null
        }
        if (out == null) {
            abort()
            throw IOException("cannot write file")
        }
        stream = out
        return out
    }

    override fun finishFile() {
        val uri = current ?: return
        stream?.close()
        stream = null
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        try {
            resolver.update(uri, values, null, null)
        } catch (e: RuntimeException) {
            throw IOException("cannot finish file", e)
        }
        current = null
        if (first == null) first = uri
        count++
        if (mtime > 0 && Build.VERSION.SDK_INT >= 30) runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { File(it).setLastModified(mtime) }
            }
        }
    }

    override fun makeDir(path: String) {
        val (dir, name) = place(path, false)
        // MediaStore has no way to make an empty folder; direct access works from Android 11.
        if (Build.VERSION.SDK_INT >= 30) runCatching { File(root, dir + name).mkdirs() }
    }

    override fun abort() {
        runCatching { stream?.close() }
        stream = null
        current?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
        current = null
    }

    override fun single(): Pair<String, String?>? {
        val uri = first ?: return null
        if (count != 1) return null
        return uri.toString() to runCatching { resolver.getType(uri) }.getOrNull()
    }
}

// ---------------------------------------------------------------------- sending

private class UriItem(
    private val resolver: ContentResolver,
    private val uri: Uri,
    override val path: String,
    override val size: Long,
    override val mtime: Long,
) : SourceItem {
    override val isDir = false
    override fun open(): InputStream =
        try {
            resolver.openInputStream(uri)
        } catch (e: RuntimeException) {
            throw IOException("cannot open", e)
        } ?: throw FileNotFoundException()
}

private class DirItem(override val path: String) : SourceItem {
    override val isDir = true
    override val size = 0L
    override val mtime = 0L
    override fun open(): InputStream = throw IOException("a folder")
}

private fun safeName(name: String) = name.replace('/', '_').ifBlank { "file" }

/** Files picked in the app or shared from another app, plus optional shared text. */
class UriSource(context: Context, private val uris: List<Uri>, private val text: String? = null) : Source {
    private val resolver = context.contentResolver

    override val hint: String
        get() = when {
            uris.isEmpty() -> "Text"
            uris.size == 1 -> "1 file"
            else -> "${uris.size} files"
        }

    override fun items(): List<SourceItem> {
        val out = ArrayList<SourceItem>()
        // Two picked files may have the same name; the PC must still get both.
        val used = HashSet<String>()
        for (uri in uris) {
            val item = describe(uri)
            val name = Paths.unique(item.path, false) { !used.add(it.lowercase(Locale.ROOT)) }
            out.add(if (name == item.path) item else UriItem(resolver, uri, name, item.size, item.mtime))
        }
        if (out.isEmpty() && !text.isNullOrEmpty()) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val stamp = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date())
            out.add(object : SourceItem {
                override val path = "Text $stamp.txt"
                override val isDir = false
                override val size = bytes.size.toLong()
                override val mtime = System.currentTimeMillis()
                override fun open(): InputStream = ByteArrayInputStream(bytes)
            })
        }
        return out
    }

    private fun describe(uri: Uri): UriItem {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: throw IOException("bad file"))
            return UriItem(resolver, uri, safeName(f.name), f.length(), f.lastModified())
        }
        var name: String? = null
        var size = -1L
        var mtime = 0L
        var taken = 0L
        runCatching {
            resolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (n >= 0 && !c.isNull(n)) name = c.getString(n)
                    val s = c.getColumnIndex(OpenableColumns.SIZE)
                    if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                    val m = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (m >= 0 && !c.isNull(m)) mtime = c.getLong(m)
                    if (mtime == 0L) {
                        val d = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                        if (d >= 0 && !c.isNull(d)) mtime = c.getLong(d) * 1000
                    }
                    val t = c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                    if (t >= 0 && !c.isNull(t)) taken = c.getLong(t)
                }
            }
        }
        if (size < 0) runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { if (it.length >= 0) size = it.length }
        }
        var finalName = safeName(name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file")
        if (!finalName.contains('.')) {
            val ext = runCatching { MimeTypeMap.getSingleton().getExtensionFromMimeType(resolver.getType(uri)) }.getOrNull()
            if (!ext.isNullOrEmpty()) finalName += ".$ext"
        }
        // The system photo picker hides the real file name and gives a bare number
        // ("281.jpg"). Name such photos by when they were taken, like a camera does.
        val fromPicker = uri.authority == MediaStore.AUTHORITY && uri.pathSegments.any { it.startsWith("picker") }
        if (fromPicker && taken > 0 && finalName.substringBeforeLast('.').all { it.isDigit() }) {
            val video = runCatching { resolver.getType(uri) }.getOrNull()?.startsWith("video/") == true
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(taken))
            finalName = (if (video) "VID_" else "IMG_") + stamp + "." + finalName.substringAfterLast('.')
            if (mtime == 0L) mtime = taken
        }
        return UriItem(resolver, uri, finalName, size, mtime)
    }
}

/** A whole folder picked with the system folder picker. */
class TreeSource(context: Context, private val tree: Uri) : Source {
    private val resolver = context.contentResolver

    override val hint = "Folder"

    override fun items(): List<SourceItem> {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        var rootName: String? = null
        runCatching {
            resolver.query(rootUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) rootName = c.getString(0)
            }
        }
        val name = safeName(rootName ?: rootId.substringAfterLast(':').substringAfterLast('/').ifEmpty { "Folder" })
        val out = ArrayList<SourceItem>()
        walk(rootId, name, out, 0)
        return out
    }

    private fun walk(docId: String, path: String, out: MutableList<SourceItem>, depth: Int) {
        if (depth > 64) return
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        class Child(val id: String, val name: String, val dir: Boolean, val size: Long, val mtime: Long)
        val list = ArrayList<Child>()
        val cursor = try {
            resolver.query(children, projection, null, null, null)
        } catch (e: RuntimeException) {
            throw IOException("cannot read folder", e)
        } ?: throw IOException("cannot read folder")
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(
                    Child(
                        id = c.getString(0),
                        name = safeName(c.getString(1) ?: "file"),
                        dir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                        size = if (c.isNull(3)) -1 else c.getLong(3),
                        mtime = if (c.isNull(4)) 0 else c.getLong(4),
                    ),
                )
            }
        }
        if (list.isEmpty()) {
            out.add(DirItem(path))
            return
        }
        for (child in list.sortedBy { it.name.lowercase() }) {
            if (child.dir) {
                walk(child.id, "$path/${child.name}", out, depth + 1)
            } else {
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, child.id)
                out.add(UriItem(resolver, uri, "$path/${child.name}", child.size, child.mtime))
            }
        }
    }
}
