package com.projectrend.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.GZIPInputStream

class TimelineTest {
    private fun parse(s: String) = Json.parse(s)
    private fun write(v: JV) = Json.write(v).toString()

    @Test
    fun numbersKeepTheirDigits() {
        val src = """{"a":1E+16,"b":3.7000000000000001e16,"c":-0.0,"d":12345678901234567890,"e":1.50}"""
        assertEquals(src, write(parse(src)))
    }

    @Test
    fun stringsRoundTrip() {
        val v = parse("""{"s":"quote \" tab \t nl \n uni \u00e9 ctrl \u0001","k\"ey":[]}""")
        assertEquals(v, parse(write(v)))
    }

    @Test
    fun diffThenApplyReproducesTheNextFrame() {
        val a = parse("""{"Wave":10,"Gone":1,"List":[1,2,3,4],"Nested":{"x":[{"y":1}],"z":"keep"},"Grow":[1]}""")
        val b = parse("""{"Wave":11,"List":[1,9],"Nested":{"x":[{"y":2,"n":true}],"z":"keep"},"Grow":[1,2,3],"New":{"q":null}}""")
        val ops = TimelineDiff.diff(a, b)
        assertTrue(ops.any { it is Op.Delete })
        assertTrue(ops.any { it is Op.Truncate })
        val applied = TimelineDiff.apply(a.deepCopy(), ops)
        assertEquals(write(b), write(applied))
    }

    @Test
    fun identicalFramesHaveNoOps() {
        val a = parse("""{"a":[1,{"b":2}]}""")
        assertTrue(TimelineDiff.diff(a, a.deepCopy()).isEmpty())
    }

    @Test
    fun opsSerializeAsTheSpecSays() {
        val ops = listOf(
            Op.Set(listOf("A", 0, "B"), JV.Num("5")),
            Op.Delete(listOf("C")),
            Op.Truncate(listOf("D"), 2),
        )
        val sb = StringBuilder()
        TimelineDiff.writeOps(ops, sb)
        assertEquals("""[["s",["A",0,"B"],5],["d",["C"]],["t",["D"],2]]""", sb.toString())
    }

    @Test
    fun segmentNamesRoundTrip() {
        val name = Segment.nameFor(1796072796000L)
        assertEquals("rend_timeline_20261230-213636.json.gz".length, name.length)
        assertEquals(1796072796000L, Segment.startOf(name))
        assertNull(Segment.startOf("tool_export.json"))
    }

    private class MemoryFolder(override val label: String = "memory") : GameFolder {
        val files = LinkedHashMap<String, ByteArray>()
        var modified = 1L
        override fun modifiedAt(name: String) = if (files.containsKey(name)) modified else null
        override fun read(name: String) = files[name]
        override fun entries() = files.map { FileEntry(it.key, it.value.size.toLong()) }
        override fun writeReplacing(name: String, bytes: ByteArray) { files[name] = bytes }
        override fun delete(name: String) { files.remove(name) }
    }

    private fun gunzip(b: ByteArray) = GZIPInputStream(ByteArrayInputStream(b)).use { String(it.readBytes(), Charsets.UTF_8) }

    private fun export(at: String, wave: Int, id: String = "AB12") =
        parse("""{"ExportedAt":"$at","PlayerID":"$id","CurrentWave":$wave,"BattleHistory":[]}""")

    private fun framesOf(out: MemoryFolder) =
        ((parse(gunzip(out.files[Segment.FILE_NAME]!!)) as JV.Obj).map["frames"] as JV.Arr).list.map { it as JV.Obj }

    private val hour = Recorder.HOUR_MS

    @Test
    fun recorderKeepsOneFile() {
        var clock = 1_796_000_000_000L
        val rec = Recorder("test") { clock }
        val out = MemoryFolder()
        assertTrue(rec.record(export("t1", 1), out))
        clock += 60_000
        assertFalse(rec.record(export("t1", 1), out))
        for (i in 2..200) {
            clock += 30_000
            assertTrue(rec.record(export("t$i", i), out))
        }
        // Another account: same file, but a full frame so its frames never diff across accounts.
        clock += 1_000
        assertTrue(rec.record(export("o1", 1, id = "OTHER"), out))
        assertEquals(setOf(Segment.FILE_NAME), out.files.keys)
        val frames = framesOf(out)
        assertEquals(201, frames.size)
        assertTrue(frames[0].map.containsKey("full"))
        assertTrue(frames[1].map.containsKey("ops"))
        assertTrue(frames[200].map.containsKey("full"))
    }

    /** Appending compresses each reading onto one open stream: a reader sees one ordinary gzip
     *  (GZIPInputStream checks the CRC and length), about as small as compressing it all at once. */
    @Test
    fun appendedFileIsOneOrdinaryCompactGzip() {
        var clock = 1_796_000_000_000L
        val rec = Recorder("test") { clock }
        val out = MemoryFolder()
        val big = (0 until 400).joinToString(",") { """{"Id":$it,"Level":${it * 3},"Name":"Card $it"}""" }
        for (i in 1..120) {
            clock += 300_000
            rec.record(parse("""{"ExportedAt":"t$i","PlayerID":"AB12","CurrentWave":$i,"Coins":${i * 1000},"Cards":[$big]}"""), out)
        }
        val gz = out.files[Segment.FILE_NAME]!!
        val text = gunzip(gz)
        val doc = parse(text) as JV.Obj
        assertEquals(120, (doc.map["frames"] as JV.Arr).list.size)
        val once = java.io.ByteArrayOutputStream().also { b -> java.util.zip.GZIPOutputStream(b).use { it.write(text.toByteArray()) } }.size()
        assertTrue("appended ${gz.size} vs whole $once", gz.size <= once * 1.15 + 512)
        val rebuilt = Segment.load(Segment.FILE_NAME, gz)!!
        assertEquals(120, rebuilt.frameCount)
        assertEquals("t120", rebuilt.lastExportedAt)
    }

    /** The file holds the window: readings older than it are trimmed, in batches, and the first one
     *  kept becomes a full export equal to what the ops had built. */
    @Test
    fun recorderTrimsToTheWindow() {
        var clock = 1_796_000_000_000L
        val rec = Recorder("test") { clock }
        val out = MemoryFolder()
        // 30 hours of readings every 5 minutes into a 24-hour window.
        for (i in 1..360) {
            clock += 5 * 60_000
            rec.record(export("t$i", i), out, windowHours = 24)
        }
        val frames = framesOf(out)
        val seens = frames.map { (it.map["seen"] as JV.Num).token.toLong() }
        assertTrue(seens.first() >= clock - 24 * hour - 3 * hour)
        assertTrue(seens.first() < clock - 23 * hour)
        assertEquals(clock, seens.last())
        assertTrue(frames[0].map.containsKey("full"))
        val first = frames[0].map["full"] as JV.Obj
        val n = seens.size
        assertEquals(write(export("t${361 - n}", 361 - n)), write(first))
        assertTrue(frames.drop(1).all { it.map.containsKey("ops") })
        assertEquals(write(export("t360", 360)), write(Segment.load(Segment.FILE_NAME, out.files[Segment.FILE_NAME]!!)!!.last!!))
    }

    private fun framesIn(gz: ByteArray) = ((parse(gunzip(gz)) as JV.Obj).map["frames"] as JV.Arr).list.map { it as JV.Obj }
    private fun seensOf(frames: List<JV.Obj>) = frames.map { (it.map["seen"] as JV.Num).token.toLong() }

    /** Rend reads each account's newest reading as its export: a second account played on the
     *  phone keeps that reading, as a full export ahead of the window, through trims and restarts. */
    @Test
    fun trimKeepsAnotherAccountsNewestReading() {
        var clock = 1_796_000_000_000L
        val out = MemoryFolder()
        val rec = Recorder("test") { clock }
        for (i in 1..3) {
            clock += 5 * 60_000
            rec.record(export("o$i", i, id = "OTHER"), out, windowHours = 24)
        }
        for (i in 1..360) {
            clock += 5 * 60_000
            rec.record(export("t$i", i), out, windowHours = 24)
        }
        val frames = framesOf(out)
        val seens = seensOf(frames)
        assertEquals(write(export("o3", 3, id = "OTHER")), write(frames[0].map["full"]!!))
        assertTrue(frames[1].map.containsKey("full"))
        assertTrue(seens[1] >= clock - 27 * hour)
        assertTrue(frames.drop(2).all { it.map.containsKey("ops") })
        assertEquals(seens.sorted(), seens)

        // A restart finds the held reading and trims the window around it.
        val second = Recorder("test") { clock }
        for (i in 361..720) {
            clock += 5 * 60_000
            second.record(export("t$i", i), out, windowHours = 24)
        }
        val after = framesOf(out)
        assertEquals(write(export("o3", 3, id = "OTHER")), write(after[0].map["full"]!!))
        assertTrue(seensOf(after)[1] >= clock - 27 * hour)
        assertEquals(write(export("t720", 720)), write(Segment.load(Segment.FILE_NAME, out.files[Segment.FILE_NAME]!!)!!.last!!))
    }

    /** A held reading goes once its account is read again in the window, or once it is older than
     *  the hold; while it is all that is before the window, a trim changes nothing. */
    @Test
    fun aHeldReadingGoesWhenItsAccountReturnsOrAges() {
        fun started(): Segment = Segment().apply {
            add(1_000, export("o1", 1, id = "OTHER"), "o1")
            add(2_000, export("t1", 1), "t1")
            add(3_000, export("t2", 2), "t2")
        }
        val seg = started()
        assertTrue(seg.trimBefore(2_500, holdSince = 0))
        val frames = framesIn(seg.bytes())
        assertEquals(listOf(1_000L, 3_000L), seensOf(frames))
        assertEquals(write(export("o1", 1, id = "OTHER")), write(frames[0].map["full"]!!))
        assertEquals(write(export("t2", 2)), write(frames[1].map["full"]!!))
        assertEquals(3_000L, seg.oldestSeen)
        assertEquals(3_000L, Segment.load(Segment.FILE_NAME, seg.bytes())!!.oldestSeen)
        assertFalse(seg.trimBefore(2_500, holdSince = 0))
        assertTrue(seg.trimBefore(2_500, holdSince = 1_500))
        assertEquals(listOf(3_000L), seensOf(framesIn(seg.bytes())))

        val back = started()
        back.trimBefore(2_500, holdSince = 0)
        back.add(4_000, export("o2", 2, id = "OTHER"), "o2")
        back.add(5_000, export("t3", 3), "t3")
        assertTrue(back.trimBefore(3_500, holdSince = 0))
        assertEquals(listOf(4_000L, 5_000L), seensOf(framesIn(back.bytes())))
        assertEquals(write(export("t3", 3)), write(back.last!!))
    }

    @Test
    fun restartReopensTheFile() {
        var clock = 1_796_000_000_000L
        val out = MemoryFolder()
        val first = Recorder("test") { clock }
        first.record(export("t1", 1), out)
        clock += 300_000
        first.record(export("t2", 2), out)
        val before = out.files[Segment.FILE_NAME]!!.copyOf()
        // A new process: same file, earlier frames byte for byte, then a delta from the rebuilt export.
        clock += 300_000
        val second = Recorder("test") { clock }
        assertFalse(second.record(export("t2", 2), out))
        assertTrue(second.record(export("t3", 3), out))
        val frames = framesOf(out)
        assertEquals(3, frames.size)
        assertTrue(frames[2].map.containsKey("ops"))
        val old = ((parse(gunzip(before)) as JV.Obj).map["frames"] as JV.Arr).list
        assertEquals(write(old[0]), write(frames[0]))
        assertEquals(write(old[1]), write(frames[1]))
        val rebuilt = Segment.load(Segment.FILE_NAME, out.files[Segment.FILE_NAME]!!)!!
        assertEquals(write(export("t3", 3)), write(rebuilt.last!!))
    }

    @Test
    fun aDamagedFileIsReplaced() {
        val out = MemoryFolder()
        out.files[Segment.FILE_NAME] = "not gzip".toByteArray()
        assertTrue(Recorder("test") { 1_796_000_000_000L }.record(export("t1", 1), out))
        assertEquals(1, framesOf(out).size)
    }

    @Test
    fun earlierBuildsFilesAreDeletedOnceADayOld() {
        val clock = 1_796_000_000_000L
        val game = MemoryFolder("game")
        val out = MemoryFolder("downloads")
        game.files[EXPORT_NAME] = """{"ExportedAt":"t1","PlayerID":"AB12"}""".toByteArray()
        val oldName = Segment.nameFor(clock - 30 * hour)
        val recentName = Segment.nameFor(clock - 2 * hour)
        game.files[oldName] = ByteArray(1)
        out.files[oldName] = ByteArray(1)
        out.files[recentName] = ByteArray(1)
        Recorder("test") { clock }.tick(game, out, 24, copyExport = true)
        assertNull(game.files[oldName])
        assertNull(out.files[oldName])
        assertTrue(out.files.containsKey(recentName))
    }

    private fun tempDir(): File = java.nio.file.Files.createTempDirectory("rtl-archive").toFile().also { it.deleteOnExit() }

    /** The archive appends each reading to the day's file without rewriting it, and a finished
     *  copy is an ordinary gzip timeline that rebuilds every reading. */
    @Test
    fun archiveAppendsAndFinishesIntoATimeline() {
        val dir = tempDir()
        val day0 = 1_796_000_000_000L / Recorder.DAY_MS * Recorder.DAY_MS
        var clock = day0 + hour
        val out = MemoryFolder()
        val rec = Recorder("test", dir) { clock }
        var lastSize = 0L
        for (i in 1..30) {
            clock += 5 * 60_000
            rec.record(export("t$i", i), out)
            val f = Archive.files(dir).single()
            assertTrue(f.length() > lastSize)
            lastSize = f.length()
        }
        val file = Archive.files(dir).single()
        val done = Archive.finished(file.readBytes())!!
        val doc = parse(gunzip(done)) as JV.Obj
        val frames = (doc.map["frames"] as JV.Arr).list.map { it as JV.Obj }
        assertEquals(30, frames.size)
        assertTrue(frames[0].map.containsKey("full"))
        assertTrue(frames.drop(1).all { it.map.containsKey("ops") })
        assertEquals(write(export("t30", 30)), write(Segment.load(file.name, done)!!.last!!))
        // A new UTC day starts a new file; the archive keeps both.
        clock = day0 + Recorder.DAY_MS + hour
        rec.record(export("t31", 31), out)
        assertEquals(2, Archive.files(dir).size)
        // Sending writes each finished day into the sync folder under its own name.
        val sync = MemoryFolder("sync")
        assertEquals(2, Archive.send(dir, sync))
        assertEquals(Archive.files(dir).map { it.name }.toSet(), sync.files.keys)
        rec.close()
    }

    @Test
    fun archivePrunesPastNinetyDays() {
        val dir = tempDir()
        val now = 1_796_000_000_000L
        File(dir, Segment.nameFor(now - 91 * Recorder.DAY_MS)).writeBytes(ByteArray(1))
        File(dir, Segment.nameFor(now - 89 * Recorder.DAY_MS)).writeBytes(ByteArray(1))
        Archive(dir, "test").prune(now - Archive.KEEP_DAYS * Recorder.DAY_MS)
        assertEquals(listOf(Segment.nameFor(now - 89 * Recorder.DAY_MS)), Archive.files(dir).map { it.name })
        assertNull(Archive.finished(ByteArray(1)))
    }

    @Test
    fun aSentArchiveIsHeldInTheSyncFolder() {
        val clock = 1_796_000_000_000L
        val game = MemoryFolder("game")
        val out = MemoryFolder("downloads")
        game.files[EXPORT_NAME] = """{"ExportedAt":"t1","PlayerID":"AB12"}""".toByteArray()
        val sent = Segment.nameFor(clock - 40 * Recorder.DAY_MS)
        out.files[sent] = ByteArray(1)
        Recorder("test") { clock }.tick(game, out, 24, copyExport = true, holdDatedUntil = clock + hour)
        assertTrue(out.files.containsKey(sent))
    }

    @Test
    fun tickCopiesTheExportAndReportsTheFile() {
        var clock = 10_000L
        val rec = Recorder("test") { clock }
        val game = MemoryFolder("game")
        val out = MemoryFolder("downloads")
        val export = """{"ExportedAt":"t1","PlayerID":"AB12","CurrentWave":7,"CurrentTier":3,"RoundActiveBool":true,"CoinsEarnedThisRound":1.5E+3}"""
        game.files[EXPORT_NAME] = export.toByteArray()
        assertTrue(rec.tick(game, out, 24, copyExport = true))
        assertEquals(export, String(out.files[EXPORT_NAME]!!))
        assertEquals(out.files[Segment.FILE_NAME]!!.size.toLong(), Status.fileBytes)
        assertEquals(10_000L, Status.coversSince)
        val last = Status.lastReading!!
        assertEquals(7, last.wave)
        assertEquals(1500.0, last.coins!!, 0.0)
        // Unchanged file: nothing read, nothing written.
        clock += 20_000
        assertFalse(rec.tick(game, out, 24, copyExport = true))
        // Writing next to the export never copies it onto itself.
        val sameFolder = MemoryFolder("game")
        game.modified = 2L
        game.files[EXPORT_NAME] = export.replace("t1", "t2").toByteArray()
        assertTrue(Recorder("test") { clock }.tick(game, sameFolder, 24, copyExport = true))
        assertNull(sameFolder.files[EXPORT_NAME])
    }

    /** Replays real exports when RTL_FRAMES names a folder of them (never committed: they carry a
     *  Tower ID). Proves the diff reproduces every frame byte for byte as re-serialized. */
    @Test
    fun realExportsRoundTrip() {
        val dir = System.getenv("RTL_FRAMES")?.let(::File) ?: return
        val files = dir.listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.name } ?: return
        var prev: JV? = null
        for (f in files) {
            val text = f.readText()
            val next = Json.parse(text)
            if (prev != null) {
                val applied = TimelineDiff.apply(prev.deepCopy(), TimelineDiff.diff(prev, next))
                assertEquals(write(next), write(applied))
            }
            prev = next
        }
    }
}
