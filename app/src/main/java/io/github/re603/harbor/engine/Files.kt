package io.github.re603.harbor.engine

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** One item of an outgoing transfer. */
interface SourceItem {
    /** Relative path with '/' separators. */
    val path: String
    val isDir: Boolean
    /** Size in bytes, -1 when unknown. */
    val size: Long
    /** Unix milliseconds, 0 when unknown. */
    val mtime: Long
    fun open(): InputStream
}

/** Something the user chose to send. */
interface Source {
    /** Shown until [items] has finished, e.g. "3 files". */
    val hint: String
    /** Lists everything to send. May be slow; called once on a worker thread. */
    fun items(): List<SourceItem>
    /** Called once when the transfer is over, whatever the outcome. */
    fun release() {}
}

/** Where one incoming transfer is written. */
interface Sink {
    /** Starts a new file; the previous one must have been finished. */
    fun startFile(path: String, size: Long, mtime: Long): OutputStream
    /** Closes and keeps the file started last. */
    fun finishFile()
    fun makeDir(path: String)
    /** Closes and deletes the unfinished file, if any. */
    fun abort()
    /** Uri and type of the received file when exactly one file was received. */
    fun single(): Pair<String, String?>? = null
}

interface FileGateway {
    fun newSink(): Sink
}

interface Persistence {
    fun read(): String?
    fun write(json: String)
}

object Paths {
    private const val ILLEGAL = "\"*:<>?\\|"

    /**
     * Splits a path from the wire into safe name parts. Throws for paths the receiver
     * must refuse ("..", absolute paths, drive letters).
     */
    fun clean(path: String): List<String> {
        if (path.isEmpty() || path.startsWith("/") || path.startsWith("\\")) throw IOException("bad path")
        val parts = path.split('/')
        if (parts[0].length == 2 && parts[0][1] == ':' && parts[0][0].isLetter()) throw IOException("bad path")
        return parts.map { part ->
            if (part.isEmpty() || part == "." || part == "..") throw IOException("bad path")
            cleanName(part)
        }
    }

    fun cleanName(name: String): String {
        val sb = StringBuilder(name.length)
        for (c in name) sb.append(if (c < ' ' || c == '\u007f' || c in ILLEGAL) '_' else c)
        var s = sb.toString().trim()
        if (s.isEmpty() || s == "." || s == "..") s = "_"
        // Keep names within the usual 255-byte limit, preserving the extension.
        while (s.toByteArray(Charsets.UTF_8).size > 240) {
            val dot = s.lastIndexOf('.')
            s = if (dot > 0 && s.length - dot <= 16) s.substring(0, dot - 1) + s.substring(dot) else s.dropLast(1)
        }
        return s
    }

    /** "a.jpg", 2 -> "a (2).jpg";  "Trip", 1, folder -> "Trip (1)". */
    fun numbered(name: String, n: Int, folder: Boolean): String {
        if (folder) return "$name ($n)"
        val dot = name.lastIndexOf('.')
        return if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
    }

    /** First name based on [name] for which [exists] is false. */
    fun unique(name: String, folder: Boolean, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        var n = 1
        while (true) {
            val candidate = numbered(name, n, folder)
            if (!exists(candidate)) return candidate
            n++
        }
    }
}
