package com.projectrend.companion

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import java.io.File

/** Player settings, and the folders they resolve to. */
class Settings(context: Context) {
    private val app = context.applicationContext
    private val prefs: SharedPreferences = app.getSharedPreferences("companion", Context.MODE_PRIVATE)

    var recording: Boolean
        get() = prefs.getBoolean("recording", false)
        set(v) = prefs.edit().putBoolean("recording", v).apply()

    /** How often the export's modified time is checked. Reading only happens when it changed. */
    var pollSeconds: Int
        get() = prefs.getInt("pollSeconds", 20).coerceIn(5, 600)
        set(v) = prefs.edit().putInt("pollSeconds", v.coerceIn(5, 600)).apply()

    /**
     * Hours of readings the timeline file holds: how long the computer can be off without losing
     * any. The file is re-uploaded whole after each reading, so a longer window costs more upload.
     */
    var windowHours: Int
        get() = prefs.getInt("windowHours", Recorder.DEFAULT_WINDOW_HOURS).coerceIn(6, 168)
        set(v) = prefs.edit().putInt("windowHours", v.coerceIn(6, 168)).apply()

    /** When the archive was last sent to the sync folder (ms), or 0. */
    var archiveSentAt: Long
        get() = prefs.getLong("archiveSentAt", 0L)
        set(v) = prefs.edit().putLong("archiveSentAt", v).apply()

    fun archiveDir(): File = File(app.filesDir, "archive")

    var gameTree: Uri?
        get() = prefs.getString("gameTree", null)?.let(Uri::parse)
        set(v) = prefs.edit().putString("gameTree", v?.toString()).apply()

    var useRoot: Boolean
        get() = prefs.getBoolean("useRoot", false)
        set(v) = prefs.edit().putBoolean("useRoot", v).apply()

    /**
     * Where segments go. Download/RendCompanion by default: any app may write its own files in the
     * shared Download folder on every Android version, and a sync tool reads it with ordinary
     * storage access, so the sync never needs the game's protected folder.
     */
    var outputMode: OutputMode
        get() = OutputMode.entries.firstOrNull { it.key == prefs.getString("outputMode", null) } ?: OutputMode.DOWNLOADS
        set(v) = prefs.edit().putString("outputMode", v.key).apply()

    /** The folder the player picked for [OutputMode.CHOSEN]. */
    var outputTree: Uri?
        get() = prefs.getString("outputTree", null)?.let(Uri::parse)
        set(v) = prefs.edit().putString("outputTree", v?.toString()).apply()

    /** Copy tool_export.json beside the segments, so one sync pair carries both. */
    var copyExport: Boolean
        get() = prefs.getBoolean("copyExport", true)
        set(v) = prefs.edit().putBoolean("copyExport", v).apply()

    /** Called on any setting change, so a cached folder can be dropped. Hold the listener strongly. */
    fun listen(listener: SharedPreferences.OnSharedPreferenceChangeListener) = prefs.registerOnSharedPreferenceChangeListener(listener)

    fun unlisten(listener: SharedPreferences.OnSharedPreferenceChangeListener) = prefs.unregisterOnSharedPreferenceChangeListener(listener)

    fun gameDir(): File = File(Environment.getExternalStorageDirectory(), GAME_FILES_RELATIVE)

    fun downloadsDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DOWNLOADS_FOLDER)

    /** The game folder by the first route that can read the export: plain path, folder grant, root. */
    fun resolveGameFolder(): GameFolder? {
        val direct = DirectFolder(gameDir())
        if (direct.canReadExport()) return direct
        gameTree?.let { uri ->
            val tree = TreeFolder(app, uri)
            if (tree.canReadExport()) return tree
        }
        if (useRoot) return RootFolder(app, gameDir().absolutePath)
        return null
    }

    fun resolveOutputFolder(game: GameFolder): GameFolder = when (outputMode) {
        OutputMode.GAME -> game
        OutputMode.CHOSEN -> outputTree?.let { TreeFolder(app, it) } ?: downloads()
        OutputMode.DOWNLOADS -> downloads()
    }

    private fun downloads(): DirectFolder = DirectFolder(downloadsDir())

    companion object {
        const val DOWNLOADS_FOLDER = "RendCompanion"
    }
}

enum class OutputMode(val key: String) {
    DOWNLOADS("downloads"),
    GAME("game"),
    CHOSEN("chosen"),
}
