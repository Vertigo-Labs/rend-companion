package com.projectrend.companion

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream

/**
 * The timeline format (docs/COMPANION_TIMELINE.md, version 1).
 *
 * A segment opens with one full export and then records each later export as the operations that
 * turn the previous one into it. The desktop applies them in order, so the diff here and the
 * applier there must agree exactly on these three operations.
 */
sealed class Op {
    /** Set [path] to [value]. The parent exists; an array index equal to its length appends. */
    data class Set(val path: List<Any>, val value: JV) : Op()
    /** Delete an object key. */
    data class Delete(val path: List<Any>) : Op()
    /** Truncate an array to [length]. */
    data class Truncate(val path: List<Any>, val length: Int) : Op()
}

object TimelineDiff {
    fun diff(prev: JV, next: JV): List<Op> {
        val ops = ArrayList<Op>()
        walk(prev, next, ArrayList(), ops)
        return ops
    }

    private fun walk(a: JV, b: JV, path: ArrayList<Any>, ops: MutableList<Op>) {
        if (a is JV.Obj && b is JV.Obj) {
            for (key in a.map.keys) {
                if (!b.map.containsKey(key)) ops.add(Op.Delete(path + key))
            }
            for ((key, bv) in b.map) {
                val av = a.map[key]
                if (av == null) {
                    ops.add(Op.Set(path + key, bv))
                } else {
                    path.add(key)
                    walk(av, bv, path, ops)
                    path.removeAt(path.size - 1)
                }
            }
            return
        }
        if (a is JV.Arr && b is JV.Arr) {
            val common = minOf(a.list.size, b.list.size)
            for (i in 0 until common) {
                path.add(i)
                walk(a.list[i], b.list[i], path, ops)
                path.removeAt(path.size - 1)
            }
            if (b.list.size < a.list.size) ops.add(Op.Truncate(ArrayList(path), b.list.size))
            for (i in a.list.size until b.list.size) ops.add(Op.Set(path + i, b.list[i]))
            return
        }
        if (a != b) ops.add(Op.Set(ArrayList(path), b))
    }

    /** Apply [ops] to [root] in place. The desktop's applier is the authority; this mirror exists
     *  so the app's tests can prove a diff reproduces the frame it was taken from. */
    fun apply(root: JV, ops: List<Op>): JV {
        var r = root
        for (op in ops) {
            val path = when (op) { is Op.Set -> op.path; is Op.Delete -> op.path; is Op.Truncate -> op.path }
            if (path.isEmpty()) {
                when (op) {
                    is Op.Set -> { r = op.value.deepCopy(); continue }
                    is Op.Truncate -> { (r as JV.Arr).list.subList(op.length, r.list.size).clear(); continue }
                    is Op.Delete -> throw IllegalArgumentException("Cannot delete the root")
                }
            }
            var parent = r
            for (i in 0 until path.size - 1) parent = child(parent, path[i])
            val last = path.last()
            when (op) {
                is Op.Set -> when (parent) {
                    is JV.Obj -> parent.map[last as String] = op.value.deepCopy()
                    is JV.Arr -> {
                        val idx = last as Int
                        if (idx == parent.list.size) parent.list.add(op.value.deepCopy()) else parent.list[idx] = op.value.deepCopy()
                    }
                    else -> throw IllegalArgumentException("Set into a non-container")
                }
                is Op.Delete -> (parent as JV.Obj).map.remove(last as String)
                is Op.Truncate -> {
                    val arr = child(parent, last) as JV.Arr
                    arr.list.subList(op.length, arr.list.size).clear()
                }
            }
        }
        return r
    }

    private fun child(container: JV, key: Any): JV = when (container) {
        is JV.Obj -> container.map[key as String] ?: throw IllegalArgumentException("Missing key $key")
        is JV.Arr -> container.list[key as Int]
        else -> throw IllegalArgumentException("Path through a non-container")
    }

    private operator fun List<Any>.plus(element: Any): List<Any> = ArrayList<Any>(size + 1).also { it.addAll(this); it.add(element) }

    fun writeOps(ops: List<Op>, out: StringBuilder) {
        out.append('[')
        ops.forEachIndexed { i, op ->
            if (i > 0) out.append(',')
            when (op) {
                is Op.Set -> { out.append("[\"s\","); writePath(op.path, out); out.append(','); Json.write(op.value, out); out.append(']') }
                is Op.Delete -> { out.append("[\"d\","); writePath(op.path, out); out.append(']') }
                is Op.Truncate -> { out.append("[\"t\","); writePath(op.path, out); out.append(',').append(op.length).append(']') }
            }
        }
        out.append(']')
    }

    private fun writePath(path: List<Any>, out: StringBuilder) {
        out.append('[')
        path.forEachIndexed { i, p ->
            if (i > 0) out.append(',')
            if (p is Int) out.append(p) else Json.writeString(p as String, out)
        }
        out.append(']')
    }
}

/**
 * The timeline file: one file, `rend_timeline.json.gz`, rewritten after each reading. It holds a
 * window of recent readings (24 hours by default): a full export first, then each later reading
 * as the ops from the one before. The desktop is the long-term store; it remembers the newest
 * reading it replayed and takes only the ones after it, so the phone only has to hold enough to
 * cover the time the computer is off.
 *
 * Built for a phone that is also running the game. The file is one gzip stream kept open: each
 * reading compresses only its own JSON (a few KB) onto the stream with a sync flush, and a write
 * is that compressed body plus a fixed tail (the closing `]}` as a stored final block and the gzip
 * trailer). Earlier readings are not serialized or compressed again until the window is trimmed,
 * a few times a day. The result is an ordinary gzip file any reader decompresses.
 */
class Segment(val name: String = FILE_NAME, private val appVersion: String = "?") {
    /** Each frame's JSON object as written, when it was read, and its export's Tower ID. */
    private val texts = ArrayList<ByteArray>()
    private val seens = ArrayList<Long>()
    private val ids = ArrayList<String?>()
    /** How many frames at the front are other accounts' newest readings, kept past the window. */
    private var held = 0

    private val body = ByteArrayOutputStream(128 * 1024)
    private var deflater: Deflater? = null
    private var crc = 0
    private var rawLength = 0L
    private val chunk = ByteArray(16 * 1024)

    val frameCount: Int get() = texts.size
    /** When the window's oldest reading was read: other accounts' held readings do not count. */
    val oldestSeen: Long? get() = seens.getOrNull(held) ?: seens.firstOrNull()
    var last: JV? = null
        private set
    var lastExportedAt: String? = null
        private set
    /** The Tower ID of the last frame. Another account's export starts with a full frame. */
    var towerId: String? = null
        private set

    fun add(seen: Long, export: JV, exportedAt: String?) {
        val prev = last
        val id = ExportFields.towerId(export)
        val text = frameText(seen, export, if (id != towerId) null else prev)
        compress(if (texts.isEmpty()) headerBytes(appVersion, name) + text else COMMA + text)
        texts.add(text)
        seens.add(seen)
        ids.add(id)
        last = export
        lastExportedAt = exportedAt
        towerId = id
    }

    /**
     * Drop the readings before [cutoff], always keeping the newest. The first one kept becomes a
     * full export (rebuilt by applying the ops up to it), and the file is compressed afresh.
     *
     * Another account played on this phone keeps its newest reading, read since [holdSince], as a
     * full export ahead of the window: Rend reads each account's newest reading as its export, so
     * an account not played for a week does not drop out of the file. It goes once that account is
     * read again or the reading is older than [holdSince]. Returns whether anything changed.
     */
    fun trimBefore(cutoff: Long, holdSince: Long): Boolean {
        if (texts.size < 2) return false
        val keep = (held until texts.size).firstOrNull { seens[it] >= cutoff } ?: (texts.size - 1)
        val inWindow = ids.subList(keep, ids.size).filterNotNull().toHashSet()
        val newestBefore = HashMap<String, Int>()
        for (i in 0 until keep) ids[i]?.takeIf { it !in inWindow }?.let { newestBefore[it] = i }
        val hold = newestBefore.values.filter { seens[it] >= holdSince }.sorted()
        // Nothing before the window but the readings it keeps: the first window reading follows
        // another account's, so it is already a full export.
        if (hold.size == keep) return false
        val keptTexts = ArrayList<ByteArray>(hold.size + texts.size - keep)
        val keptSeens = ArrayList<Long>(keptTexts.size)
        val keptIds = ArrayList<String?>(keptTexts.size)
        val holding = hold.toHashSet()
        var state: JV? = null
        for (i in 0..keep) {
            state = step(state, Json.parse(String(texts[i], Charsets.UTF_8)) as JV.Obj)
            // Written now: the ops after it change the state in place.
            if (i == keep || i in holding) {
                keptTexts.add(frameText(seens[i], state, null))
                keptSeens.add(seens[i])
                keptIds.add(ids[i])
            }
        }
        keptTexts.addAll(texts.subList(keep + 1, texts.size))
        keptSeens.addAll(seens.subList(keep + 1, seens.size))
        keptIds.addAll(ids.subList(keep + 1, ids.size))
        texts.clear(); texts.addAll(keptTexts)
        seens.clear(); seens.addAll(keptSeens)
        ids.clear(); ids.addAll(keptIds)
        held = hold.size
        recompress()
        return true
    }

    /** Leading frames that are their account's newest reading: what a trim held (see [trimBefore]). */
    private fun leadingHeld(): Int {
        val newest = HashMap<String, Int>()
        ids.forEachIndexed { i, id -> if (id != null) newest[id] = i }
        var n = 0
        while (n < ids.size - 1 && ids[n]?.let { newest[it] } == n) n++
        return n
    }

    /** The whole file as it stands: everything compressed so far, then the closing tail. */
    fun bytes(): ByteArray {
        val tailCrc = crc32(crc, CLOSE, 0, CLOSE.size)
        val size = rawLength + CLOSE.size
        val out = ByteArrayOutputStream(body.size() + 32)
        out.write(GZIP_HEADER)
        body.writeTo(out)
        out.write(CLOSE_BLOCK)
        writeIntLe(out, tailCrc)
        writeIntLe(out, size.toInt())
        return out.toByteArray()
    }

    /** Free the compressor's native memory. */
    fun close() {
        deflater?.end()
        deflater = null
    }


    private fun recompress() {
        close()
        body.reset()
        crc = 0
        rawLength = 0
        val all = ByteArrayOutputStream(texts.sumOf { it.size + 1 } + 256)
        all.write(headerBytes(appVersion, name))
        texts.forEachIndexed { i, t -> if (i > 0) all.write(COMMA); all.write(t) }
        compress(all.toByteArray())
    }

    private fun compress(raw: ByteArray) {
        val d = deflater ?: Deflater(Deflater.DEFAULT_COMPRESSION, true).also { deflater = it }
        deflateSync(d, raw, body, chunk)
        crc = crc32(crc, raw, 0, raw.size)
        rawLength += raw.size
    }

    companion object {
        const val FILE_NAME = "rend_timeline.json.gz"
        const val PREFIX = "rend_timeline_"
        const val SUFFIX = ".json.gz"

        val COMMA = byteArrayOf(','.code.toByte())
        val CLOSE = "]}".toByteArray(Charsets.UTF_8)
        /** gzip, deflate, no flags, no mtime, unknown OS. */
        val GZIP_HEADER = byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0, 0, 0xFF.toByte())
        /** A stored final block holding [CLOSE]: valid after a sync flush leaves the stream byte-aligned. */
        val CLOSE_BLOCK = byteArrayOf(1, 2, 0, 2.inv().toByte(), 0xFF.toByte()) + CLOSE

        /** One frame's JSON: the whole export when [prev] is null, else the ops from [prev]. */
        fun frameText(seen: Long, export: JV, prev: JV?): ByteArray {
            val sb = StringBuilder(if (prev == null) 700 * 1024 else 4 * 1024)
            sb.append("{\"seen\":").append(seen)
            if (prev == null) {
                sb.append(",\"full\":")
                Json.write(export, sb)
            } else {
                sb.append(",\"ops\":")
                TimelineDiff.writeOps(TimelineDiff.diff(prev, export), sb)
            }
            sb.append('}')
            return sb.toString().toByteArray(Charsets.UTF_8)
        }

        /** The file's opening up to the first frame. */
        fun headerBytes(appVersion: String, name: String): ByteArray {
            val sb = StringBuilder()
            sb.append("{\"format\":\"rend-timeline\",\"v\":1,\"app\":")
            Json.writeString(appVersion, sb)
            sb.append(",\"segment\":")
            Json.writeString(name.removeSuffix(SUFFIX), sb)
            sb.append(",\"frames\":[")
            return sb.toString().toByteArray(Charsets.UTF_8)
        }

        /** Compress [raw] onto [d]'s stream with a sync flush, so the output ends byte-aligned. */
        fun deflateSync(d: Deflater, raw: ByteArray, out: ByteArrayOutputStream, chunk: ByteArray) {
            d.setInput(raw)
            while (true) {
                val n = d.deflate(chunk, 0, chunk.size, Deflater.SYNC_FLUSH)
                out.write(chunk, 0, n)
                if (n < chunk.size) break
            }
        }

        private val CRC_TABLE = IntArray(256) { n ->
            var c = n
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1 }
            c
        }

        /** CRC-32 continued from [crc], so the running value never has to be copied or reset. */
        fun crc32(crc: Int, b: ByteArray, off: Int, len: Int): Int {
            var c = crc.inv()
            for (i in off until off + len) c = CRC_TABLE[(c xor b[i].toInt()) and 0xFF] xor (c ushr 8)
            return c.inv()
        }

        fun writeIntLe(out: ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }

        /** The name the earlier builds gave a file of readings: `rend_timeline_<yyyyMMdd-HHmmss>`. */
        fun nameFor(atMs: Long): String {
            val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return PREFIX + fmt.format(Date(atMs)) + SUFFIX
        }

        /** When an earlier build's file started (UTC, from its name), or null for any other file. */
        fun startOf(name: String): Long? {
            if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) return null
            val stamp = name.removePrefix(PREFIX).removeSuffix(SUFFIX)
            val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            fmt.isLenient = false
            return try { fmt.parse(stamp)?.time } catch (_: Exception) { null }
        }

        private fun step(state: JV?, frame: JV.Obj): JV {
            val full = frame.map["full"]
            return when {
                full is JV.Obj -> full
                state != null -> TimelineDiff.apply(state, readOps(frame.map["ops"] as JV.Arr))
                else -> throw IllegalArgumentException("No full frame first")
            }
        }

        /**
         * Reopen the timeline file after a restart, so readings keep appending to it. Each frame is
         * kept as written and the last export is rebuilt by applying the ops. Null when the file is
         * not one this version can extend.
         */
        fun load(name: String, gz: ByteArray, appVersion: String = "?"): Segment? = try {
            val text = GZIPInputStream(ByteArrayInputStream(gz)).use { String(it.readBytes(), Charsets.UTF_8) }
            val doc = Json.parse(text) as JV.Obj
            val ok = (doc.map["format"] as? JV.Str)?.value == "rend-timeline" && (doc.map["v"] as? JV.Num)?.token == "1"
            val list = (doc.map["frames"] as? JV.Arr)?.list
            if (!ok || list.isNullOrEmpty()) {
                null
            } else {
                val seg = Segment(name, appVersion)
                var state: JV? = null
                for (raw in list) {
                    val f = raw as JV.Obj
                    val seen = (f.map["seen"] as JV.Num).token.toLong()
                    // Written before the state is rebuilt: applying ops later must not change it.
                    seg.texts.add(Json.write(f).toString().toByteArray(Charsets.UTF_8))
                    seg.seens.add(seen)
                    state = step(state, f)
                    seg.ids.add(ExportFields.towerId(state))
                }
                seg.last = state
                seg.lastExportedAt = state?.let { ExportFields.string(it, "ExportedAt") }
                seg.towerId = state?.let { ExportFields.towerId(it) }
                seg.held = seg.leadingHeld()
                seg.recompress()
                seg
            }
        } catch (_: Exception) {
            null
        }

        private fun readOps(arr: JV.Arr): List<Op> = arr.list.map { item ->
            val parts = (item as JV.Arr).list
            val path = (parts[1] as JV.Arr).list.map { p ->
                when (p) {
                    is JV.Str -> p.value
                    is JV.Num -> p.token.toInt()
                    else -> throw IllegalArgumentException("Bad path")
                }
            }
            when ((parts[0] as JV.Str).value) {
                "s" -> Op.Set(path, parts[2])
                "d" -> Op.Delete(path)
                "t" -> Op.Truncate(path, (parts[2] as JV.Num).token.toInt())
                else -> throw IllegalArgumentException("Unknown op")
            }
        }
    }
}

/** Fields read from a parsed export without converting it. */
object ExportFields {
    fun string(root: JV, key: String): String? = ((root as? JV.Obj)?.map?.get(key) as? JV.Str)?.value

    fun towerId(root: JV): String? = string(root, "PlayerID")?.uppercase(Locale.US)?.filter { it.isLetterOrDigit() }?.ifEmpty { null }
}
