package com.projectrend.companion

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * The phone's private archive: the last 90 days of readings, kept in the app's own storage where
 * no sync tool sees it. The synced timeline file only covers the days the computer may be off;
 * this is the copy that outlasts a longer gap, sent to the sync folder on request ([send]).
 *
 * One file per UTC day, `rend_timeline_<yyyyMMdd-HHmmss>.json.gz` like the earlier builds' files,
 * and a new one after a restart. Writing is a true append: each reading compresses only its own
 * JSON onto the day's open deflate stream (sync flush) and adds those bytes to the end of the file,
 * so nothing already written is read, compressed or written again. A file is left without its gzip
 * tail while it grows; [finished] adds the closing `]}` and the trailer to a copy.
 */
class Archive(private val dir: File, private val appVersion: String) {
    private var file: File? = null
    private var day = Long.MIN_VALUE
    private var deflater: Deflater? = null
    private var last: JV? = null
    private var towerId: String? = null
    private var frames = 0
    private val chunk = ByteArray(16 * 1024)

    fun add(seen: Long, export: JV) {
        val d = Math.floorDiv(seen, Recorder.DAY_MS)
        if (file == null || d != day) start(seen, d)
        val target = file!!
        val id = ExportFields.towerId(export)
        val text = Segment.frameText(seen, export, if (last == null || id != towerId) null else last)
        val raw = if (frames == 0) Segment.headerBytes(appVersion, target.name) + text else Segment.COMMA + text
        val out = ByteArrayOutputStream(if (frames == 0) 96 * 1024 else 4 * 1024)
        if (frames == 0) out.write(Segment.GZIP_HEADER)
        Segment.deflateSync(deflater!!, raw, out, chunk)
        try {
            FileOutputStream(target, true).use { out.writeTo(it) }
        } catch (e: Exception) {
            // A failed append leaves the stream broken: the next reading starts a new file.
            file = null
            throw e
        }
        frames++
        last = export
        towerId = id
    }

    fun close() {
        deflater?.end()
        deflater = null
    }

    /** Delete days older than [cutoff]; the file being written is never touched. */
    fun prune(cutoff: Long) {
        for (f in files(dir)) {
            val start = Segment.startOf(f.name) ?: continue
            if (start < cutoff && f != file) f.delete()
        }
    }

    private fun start(seen: Long, d: Long) {
        close()
        dir.mkdirs()
        file = File(dir, Segment.nameFor(seen))
        day = d
        deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        last = null
        towerId = null
        frames = 0
    }

    data class Summary(val files: Int, val bytes: Long, val oldest: Long)

    companion object {
        const val KEEP_DAYS = 90

        fun files(dir: File): List<File> =
            dir.listFiles()?.filter { it.isFile && Segment.startOf(it.name) != null }?.sortedBy { it.name } ?: emptyList()

        fun summary(dir: File): Summary {
            val all = files(dir)
            return Summary(all.size, all.sumOf { it.length() }, all.firstOrNull()?.let { Segment.startOf(it.name) } ?: 0L)
        }

        /**
         * An archive file as an ordinary timeline segment: its bytes, the closing `]}` as a stored
         * final block, and the gzip trailer (CRC and length of everything it decompresses to).
         * Null when the file is damaged.
         */
        fun finished(bytes: ByteArray): ByteArray? {
            if (bytes.size < 10 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return null
            val inflater = Inflater(true)
            var crc = 0
            var size = 0L
            try {
                inflater.setInput(bytes, 10, bytes.size - 10)
                val buf = ByteArray(64 * 1024)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buf)
                    // No output: the input is used up (the open end of the stream) or unusable.
                    if (n == 0) break
                    crc = Segment.crc32(crc, buf, 0, n)
                    size += n
                }
                if (inflater.finished() || size == 0L) return null
            } catch (_: Exception) {
                return null
            } finally {
                inflater.end()
            }
            crc = Segment.crc32(crc, Segment.CLOSE, 0, Segment.CLOSE.size)
            size += Segment.CLOSE.size
            val out = ByteArrayOutputStream(bytes.size + 16)
            out.write(bytes)
            out.write(Segment.CLOSE_BLOCK)
            Segment.writeIntLe(out, crc)
            Segment.writeIntLe(out, size.toInt())
            return out.toByteArray()
        }

        /** Copy each archived day into [output] as a finished segment. Returns how many were sent. */
        fun send(dir: File, output: GameFolder): Int {
            var sent = 0
            for (f in files(dir)) {
                val done = finished(f.readBytes()) ?: continue
                output.writeReplacing(f.name, done)
                sent++
            }
            return sent
        }
    }
}
