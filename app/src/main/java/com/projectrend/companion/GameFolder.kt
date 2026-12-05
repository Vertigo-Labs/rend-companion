package com.projectrend.companion

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException

/**
 * A folder the app reads the export from or writes segments to, however the phone lets us reach it.
 *
 * The Tower writes tool_export.json to Android/data/com.TechTreeGames.TheTower/files. Android 10
 * and older let any app with storage permission read that folder as a plain path. Android 11 to 14
 * hide it, but a file picker opened straight at the game's folder will grant it (the same grant
 * FolderSync asks for). Only the phone's own picker still does: Google's copy, updated through Play
 * system updates, has refused since late 2023 (see [pickerOrder]). Android 15 and later hide the
 * folder from every picker, so a rooted cloud phone is the only way in there.
 */
interface GameFolder {
    val label: String
    /** The file's last-modified time in ms, or null when it is missing or unreachable. */
    fun modifiedAt(name: String): Long?
    fun read(name: String): ByteArray?
    fun list(): List<String> = entries().map { it.name }
    fun entries(): List<FileEntry>
    /** Replace [name] with [bytes] so a sync tool never sees half a file. */
    fun writeReplacing(name: String, bytes: ByteArray)
    fun delete(name: String)
}

data class FileEntry(val name: String, val size: Long)

const val GAME_PACKAGE = "com.TechTreeGames.TheTower"
const val EXPORT_NAME = "tool_export.json"
const val TEMP_NAME = ".rtl-writing.tmp"
const val GAME_FILES_RELATIVE = "Android/data/$GAME_PACKAGE/files"

/** The phone's own file picker, as built into its Android image. */
const val BUILT_IN_PICKER = "com.android.documentsui"

/**
 * The file pickers to offer Grant Game Folder, in order: the phone's own first, then the rest as
 * Android listed them. Google's picker (com.google.android.documentsui) is updated through Play
 * system updates, and since late 2023 it refuses to open inside Android/data: it opens the last
 * folder used instead. The phone's own copy stays as its Android image built it, and through
 * Android 14 it still opens the game's folder and grants it. A phone can carry both, with Google's
 * as the default.
 */
fun pickerOrder(packages: List<String>): List<String> =
    packages.distinct().sortedBy { if (it == BUILT_IN_PICKER) 0 else 1 }

/**
 * Whether a granted folder's document id names the game's folder (its package folder or the files
 * folder inside it), so a grant is kept before the game has written its first export. The system
 * storage provider's ids look like "primary:Android/data/<package>/files".
 */
fun isGameFolderDocId(docId: String): Boolean {
    val path = docId.substringAfter(':').trim('/').lowercase(java.util.Locale.ROOT)
    val pkg = "android/data/" + GAME_PACKAGE.lowercase(java.util.Locale.ROOT)
    return path == pkg || path.endsWith("/$pkg") || path == "$pkg/files" || path.endsWith("/$pkg/files")
}

class DirectFolder(private val dir: File) : GameFolder {
    override val label: String get() = dir.absolutePath

    override fun modifiedAt(name: String): Long? = File(dir, name).let { if (it.isFile) it.lastModified() else null }

    override fun read(name: String): ByteArray? = File(dir, name).let { if (it.isFile && it.canRead()) it.readBytes() else null }

    override fun entries(): List<FileEntry> = dir.listFiles()?.filter { it.isFile }?.map { FileEntry(it.name, it.length()) } ?: emptyList()

    /** Creates the folder if needed and proves a file can be written there. */
    fun ensureWritable(): Boolean = try {
        dir.mkdirs()
        val probe = File(dir, TEMP_NAME)
        probe.writeBytes(ByteArray(0))
        probe.delete()
        true
    } catch (_: Exception) {
        false
    }

    override fun writeReplacing(name: String, bytes: ByteArray) {
        dir.mkdirs()
        val tmp = File(dir, TEMP_NAME)
        tmp.writeBytes(bytes)
        val target = File(dir, name)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw IOException("Could not write $name in ${dir.absolutePath}")
        }
    }

    override fun delete(name: String) {
        File(dir, name).delete()
    }

    fun canReadExport(): Boolean = File(dir, EXPORT_NAME).let { it.isFile && it.canRead() }
}

/** A folder reached through a Storage Access Framework tree grant. */
class TreeFolder(private val context: Context, private val treeUri: Uri) : GameFolder {
    private val resolver get() = context.contentResolver

    /** The document id of the folder we work in: the granted folder, or its "files" child when the
     *  player granted the game's package folder one level up. */
    private val dirDocId: String by lazy {
        val root = DocumentsContract.getTreeDocumentId(treeUri)
        val kids = children(root)
        if (kids.none { it.name == EXPORT_NAME }) kids.firstOrNull { it.name == "files" && it.isDir }?.id ?: root else root
    }

    override val label: String get() = Uri.decode(DocumentsContract.getTreeDocumentId(treeUri))

    private data class Child(val id: String, val name: String, val modified: Long, val isDir: Boolean, val size: Long)

    private fun children(parentId: String): List<Child> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val out = ArrayList<Child>()
        resolver.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                out.add(Child(c.getString(0), c.getString(1) ?: "", if (c.isNull(2)) 0L else c.getLong(2),
                    c.getString(3) == DocumentsContract.Document.MIME_TYPE_DIR, if (c.isNull(4)) 0L else c.getLong(4)))
            }
        }
        return out
    }

    private fun find(name: String): Child? = children(dirDocId).firstOrNull { it.name == name }

    private fun docUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)

    override fun modifiedAt(name: String): Long? = find(name)?.modified

    override fun read(name: String): ByteArray? {
        val child = find(name) ?: return null
        return resolver.openInputStream(docUri(child.id))?.use { it.readBytes() }
    }

    override fun entries(): List<FileEntry> = children(dirDocId).filter { !it.isDir }.map { FileEntry(it.name, it.size) }

    override fun writeReplacing(name: String, bytes: ByteArray) {
        find(TEMP_NAME)?.let { DocumentsContract.deleteDocument(resolver, docUri(it.id)) }
        val tmp = DocumentsContract.createDocument(resolver, docUri(dirDocId), "application/octet-stream", TEMP_NAME)
            ?: throw IOException("Could not create a file in $label")
        resolver.openOutputStream(tmp, "wt")?.use { it.write(bytes) } ?: throw IOException("Could not write in $label")
        find(name)?.let { DocumentsContract.deleteDocument(resolver, docUri(it.id)) }
        val renamed = try {
            DocumentsContract.renameDocument(resolver, tmp, name)
        } catch (_: Exception) {
            null
        }
        if (renamed == null) {
            // A provider without rename: write the target directly and drop the temp copy.
            DocumentsContract.deleteDocument(resolver, tmp)
            val target = DocumentsContract.createDocument(resolver, docUri(dirDocId), "application/octet-stream", name)
                ?: throw IOException("Could not create $name in $label")
            resolver.openOutputStream(target, "wt")?.use { it.write(bytes) }
        }
    }

    override fun delete(name: String) {
        find(name)?.let { DocumentsContract.deleteDocument(resolver, docUri(it.id)) }
    }

    fun canReadExport(): Boolean = try { find(EXPORT_NAME) != null } catch (_: Exception) { false }

    companion object {
        /** Where the picker should open: the game's files folder, which the phone's own picker
         *  allows through Android 14. */
        fun gameFolderHint(): Uri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", "primary:$GAME_FILES_RELATIVE",
        )
    }
}

/**
 * One `su` shell kept open for small text commands. Starting `su` for every check costs a process,
 * and on many root managers a log entry or a toast each time; one shell reused costs neither.
 * A command that does not answer within the timeout (a pending root prompt, a hung shell) closes
 * the shell, and the next command starts a fresh one.
 */
object RootShell {
    private var process: java.lang.Process? = null
    private var stdin: java.io.OutputStream? = null
    private var stdout: java.io.BufferedReader? = null
    private var counter = 0

    /** Exit code and output of [cmd], or null when no root shell could answer. */
    @Synchronized
    fun run(cmd: String, timeoutMs: Long = 5_000): Pair<Int, String>? {
        if (process?.let(::alive) != true && !start()) return null
        val marker = "__rtl_done_${++counter}__"
        try {
            stdin!!.write("$cmd </dev/null 2>/dev/null; rc=\$?; echo; echo $marker \$rc\n".toByteArray())
            stdin!!.flush()
            val out = StringBuilder()
            val reader = stdout!!
            val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs
            while (true) {
                if (!reader.ready()) {
                    if (android.os.SystemClock.uptimeMillis() > deadline || process?.let(::alive) != true) {
                        close()
                        return null
                    }
                    Thread.sleep(5)
                    continue
                }
                val line = reader.readLine()
                if (line == null) {
                    close()
                    return null
                }
                if (line.startsWith(marker)) {
                    // Drop the newline `echo` added so output never runs into the marker.
                    if (out.endsWith("\n")) out.setLength(out.length - 1)
                    return line.substring(marker.length).trim().toIntOrNull()?.let { it to out.toString() }
                }
                out.append(line).append('\n')
            }
        } catch (_: Exception) {
            close()
            return null
        }
    }

    @Synchronized
    fun close() {
        try { stdin?.close() } catch (_: Exception) {}
        process?.destroy()
        process = null
        stdin = null
        stdout = null
    }

    private fun start(): Boolean = try {
        val p = ProcessBuilder("su").redirectErrorStream(true).start()
        process = p
        stdin = p.outputStream
        stdout = p.inputStream.bufferedReader()
        true
    } catch (_: Exception) {
        close()
        false
    }

    /** Process.isAlive needs API 26; this app runs on 24. */
    private fun alive(p: java.lang.Process): Boolean = try {
        p.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }
}

/** The game's folder read through `su`, for rooted cloud phones whose picker will not grant it. */
class RootFolder(private val context: Context, private val path: String) : GameFolder {
    override val label: String get() = "$path (root)"

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun su(cmd: String): Pair<Int, ByteArray> {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start()
        val out = p.inputStream.use { it.readBytes() }
        p.errorStream.use { it.readBytes() }
        return p.waitFor() to out
    }

    // The 20 s check and the file count go to the long-lived shell; only reading, writing and
    // deleting (once per export at most) start their own `su`, since they move file contents.
    override fun modifiedAt(name: String): Long? {
        val (code, out) = RootShell.run("stat -c %Y " + quote("$path/$name")) ?: return null
        if (code != 0) return null
        return out.trim().toLongOrNull()?.times(1000)
    }

    override fun read(name: String): ByteArray? {
        val (code, out) = su("cat " + quote("$path/$name"))
        return if (code == 0) out else null
    }

    override fun entries(): List<FileEntry> {
        val (code, out) = RootShell.run("(cd " + quote(path) + " && for f in *; do [ -f \"\$f\" ] && stat -c '%s %n' \"\$f\"; done; true)")
            ?: return emptyList()
        if (code != 0) return emptyList()
        return out.lines().mapNotNull { line ->
            val sp = line.indexOf(' ')
            if (sp <= 0) null else line.substring(0, sp).toLongOrNull()?.let { FileEntry(line.substring(sp + 1), it) }
        }
    }

    override fun writeReplacing(name: String, bytes: ByteArray) {
        val staged = File(context.cacheDir, "segment.tmp")
        staged.writeBytes(bytes)
        staged.setReadable(true, false)
        val tmp = quote("$path/$TEMP_NAME")
        val (code, _) = su("cat " + quote(staged.absolutePath) + " > " + tmp + " && mv -f " + tmp + " " + quote("$path/$name"))
        staged.delete()
        if (code != 0) throw IOException("Root write failed in $path")
    }

    override fun delete(name: String) {
        su("rm -f " + quote("$path/$name"))
    }

    companion object {
        fun available(): Boolean = try {
            val p = ProcessBuilder("su", "-c", "id").start()
            val out = p.inputStream.use { String(it.readBytes()) }
            p.waitFor() == 0 && out.contains("uid=0")
        } catch (_: Exception) {
            false
        }
    }
}
