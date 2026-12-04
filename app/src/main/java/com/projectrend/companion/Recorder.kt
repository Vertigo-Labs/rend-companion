package com.projectrend.companion

/** The figures the screen shows from the newest export, so a player can see it is the game's own. */
data class LastReading(
    val userName: String?,
    val towerId: String?,
    val runActive: Boolean,
    val tournament: Boolean,
    val tier: Int?,
    val wave: Int?,
    /** RealTimeThisRound, seconds: the run time a battle report shows. */
    val runSeconds: Double?,
    val coins: Double?,
    val cells: Double?,
    val dice: Double?,
    val coinBalance: Double?,
) {
    companion object {
        fun from(root: JV): LastReading {
            val m = (root as? JV.Obj)?.map ?: return LastReading(null, null, false, false, null, null, null, null, null, null, null)
            fun num(key: String): Double? = (m[key] as? JV.Num)?.token?.toDoubleOrNull()
            fun bool(key: String): Boolean = (m[key] as? JV.Bool)?.value == true
            return LastReading(
                userName = (m["UserName"] as? JV.Str)?.value,
                towerId = ExportFields.towerId(root),
                runActive = bool("RoundActiveBool"),
                tournament = bool("Playing"),
                tier = num("CurrentTier")?.toInt(),
                wave = num("CurrentWave")?.toInt(),
                runSeconds = num("RealTimeThisRound"),
                coins = num("CoinsEarnedThisRound"),
                cells = num("CellsEarnedThisRound"),
                // The game renamed it with a _v2 suffix at the same scale (build 1286).
                dice = num("RerollCurrencyEarnedThisRound_v2") ?: num("RerollCurrencyEarnedThisRound"),
                coinBalance = num("Coins"),
            )
        }
    }
}

/** What the screen and the notification show. Written by the recorder thread, read by the UI. */
object Status {
    @Volatile var source: String? = null
    @Volatile var output: String? = null
    @Volatile var lastReadAt: Long = 0
    @Volatile var lastExportedAt: String? = null
    @Volatile var lastWriteAt: Long = 0
    @Volatile var segmentName: String? = null
    @Volatile var framesThisSession: Int = 0
    @Volatile var problem: String? = null
    @Volatile var sessionStartedAt: Long = 0
    @Volatile var lastReading: LastReading? = null
    /** The timeline file's size, its oldest reading, and how many readings it holds. */
    @Volatile var fileBytes: Long = 0
    @Volatile var coversSince: Long = 0
    @Volatile var readingsHeld: Int = 0

    /** Read times of recent frames, oldest first, for the readings runway. */
    private val recent = ArrayDeque<Long>()

    @Synchronized fun noteReading(at: Long) {
        recent.addLast(at)
        while (recent.size > 64) recent.removeFirst()
    }

    @Synchronized fun readingsSince(since: Long): List<Long> = recent.filter { it >= since }
}

/**
 * Turns successive readings of tool_export.json into the timeline file.
 *
 * One [tick] checks the export's modified time and does nothing more when it has not moved, so a
 * short poll costs one file stat. A changed file is read and parsed; a reading whose ExportedAt
 * matches the last frame is an identical rewrite and is skipped. Each new frame is appended and the
 * file rewritten, so whatever the sync tool uploads is never more than one export behind.
 *
 * There is one synced file, `rend_timeline.json.gz`. It holds the last [windowHours] of readings;
 * older ones are trimmed a few times a day. A restart reopens it and keeps appending. Each reading
 * also goes to the private 90-day [Archive] when an archive folder is given.
 *
 * When the output is not the game's own folder, the export itself is copied there too, so a sync
 * tool that watches only the output folder (Download/RendCompanion by default) uploads both and
 * never needs access to the game's folder.
 */
class Recorder(
    private val appVersion: String,
    archiveDir: java.io.File? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val archive = archiveDir?.let { Archive(it, appVersion) }
    private var segment: Segment? = null
    /** Whether the output folder was checked for the timeline file since this recorder started. */
    private var reopenTried = false
    private var lastModified: Long? = null
    private var lastCleanup = 0L

    /** Release the timeline's compressor. */
    fun close() {
        segment?.close()
        archive?.close()
    }

    /** Returns true when a frame was recorded. */
    /** [holdDatedUntil]: dated files in the output folder are left alone until then (a sent archive). */
    fun tick(game: GameFolder, output: GameFolder, windowHours: Int, copyExport: Boolean, holdDatedUntil: Long = 0): Boolean {
        val elsewhere = output.label != game.label
        Status.source = game.label
        Status.output = output.label
        val modified = game.modifiedAt(EXPORT_NAME)
        if (modified == null) {
            Status.problem = "No $EXPORT_NAME in ${game.label}. Turn on Auto Export in the game's settings."
            return false
        }
        if (modified == lastModified) {
            cleanupIfDue(output, if (elsewhere) game else null, holdDatedUntil)
            return false
        }
        val bytes = game.read(EXPORT_NAME) ?: run {
            Status.problem = "Could not read $EXPORT_NAME in ${game.label}."
            return false
        }
        val root = try {
            Json.parse(String(bytes, Charsets.UTF_8))
        } catch (e: JsonParseException) {
            // Caught mid-write by the game. The next tick reads the whole file.
            Status.problem = "The export was still being written; retrying."
            return false
        }
        val recorded = record(root, output, windowHours)
        // Copied only once it parsed, so the copy is never a half-written export. A failed copy
        // leaves lastModified unset, so the next tick tries again.
        if (copyExport && elsewhere) output.writeReplacing(EXPORT_NAME, bytes)
        lastModified = modified
        cleanupIfDue(output, if (elsewhere) game else null, holdDatedUntil)
        return recorded
    }

    /** Append one parsed export to the timeline, trimming readings older than the window. */
    fun record(root: JV, output: GameFolder, windowHours: Int = DEFAULT_WINDOW_HOURS): Boolean {
        if (root !is JV.Obj) {
            Status.problem = "The export is not a JSON object."
            return false
        }
        val exportedAt = ExportFields.string(root, "ExportedAt")
        val seen = now()
        if (segment == null && !reopenTried) {
            reopenTried = true
            segment = reopen(output)
        }
        val open = segment
        if (open != null && exportedAt != null && exportedAt == open.lastExportedAt) {
            Status.problem = null
            return false
        }
        val target = open ?: Segment(Segment.FILE_NAME, appVersion).also { segment = it }
        target.add(seen, root, exportedAt)
        // Trim in batches (an eighth of the window past due) so the file is compressed afresh a few
        // times a day, not on every reading. Another account's newest reading stays as long as the
        // archive keeps readings.
        val windowMs = windowHours * HOUR_MS
        val oldest = target.oldestSeen
        if (oldest != null && oldest < seen - windowMs - windowMs / 8) {
            target.trimBefore(seen - windowMs, seen - Archive.KEEP_DAYS * DAY_MS)
        }
        val file = target.bytes()
        output.writeReplacing(target.name, file)
        Status.lastReadAt = seen
        Status.lastExportedAt = exportedAt
        Status.lastWriteAt = now()
        Status.segmentName = target.name
        Status.framesThisSession++
        Status.noteReading(seen)
        Status.lastReading = LastReading.from(root)
        Status.fileBytes = file.size.toLong()
        Status.coversSince = target.oldestSeen ?: seen
        Status.readingsHeld = target.frameCount
        Status.problem = null
        // The archive is a second copy: its failure never costs the synced reading.
        archive?.let {
            try {
                it.add(seen, root)
            } catch (_: Exception) {
            }
        }
        return true
    }

    private fun reopen(output: GameFolder): Segment? {
        val bytes = try { output.read(Segment.FILE_NAME) } catch (_: Exception) { null } ?: return null
        return Segment.load(Segment.FILE_NAME, bytes, appVersion)
    }

    /**
     * Hourly: prune the archive past 90 days, and delete dated files (earlier builds' files, or a
     * sent archive once its hold ends) from the output folder and, when the output is elsewhere,
     * from beside the export, once a day old, so nothing is left behind.
     */
    private fun cleanupIfDue(output: GameFolder, stale: GameFolder?, holdDatedUntil: Long) {
        val t = now()
        if (t - lastCleanup < CLEANUP_EVERY_MS) return
        lastCleanup = t
        try {
            archive?.prune(t - Archive.KEEP_DAYS * DAY_MS)
        } catch (_: Exception) {
        }
        if (t < holdDatedUntil) return
        val cutoff = t - DAY_MS
        for (folder in listOfNotNull(output, stale)) {
            try {
                for (entry in folder.entries()) {
                    val start = Segment.startOf(entry.name) ?: continue
                    if (start < cutoff) folder.delete(entry.name)
                }
            } catch (_: Exception) {
                // Best effort; the next hour tries again.
            }
        }
    }

    companion object {
        const val HOUR_MS = 60L * 60 * 1000
        const val DAY_MS = 24 * HOUR_MS
        const val CLEANUP_EVERY_MS = HOUR_MS
        const val DEFAULT_WINDOW_HOURS = 7 * 24
    }
}
