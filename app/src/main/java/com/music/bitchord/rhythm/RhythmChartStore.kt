package com.music.bitchord.rhythm

import android.content.Context
import com.music.bitchord.rhythm.RhythmChart.Companion.SCHEMA_VERSION
import kotlinx.serialization.json.Json
import java.io.File

/** Versioned, one-file-per-chart cache, written atomically like Automix analysis. */
object RhythmChartStore {

    private val json = Json { ignoreUnknownKeys = true }

    private fun directory(context: Context): File =
        File(context.applicationContext.noBackupFilesDir, "rhythm/charts")

    private fun fileFor(context: Context, chartId: String): File {
        // A chart id can contain a content URI, so never use it as a filename.
        val safe = buildString {
            for (c in chartId) append(if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_')
        }.take(96)
        return File(directory(context), "$safe-${chartId.hashCode()}.json")
    }

    fun load(context: Context, chartId: String): RhythmChart? {
        val file = fileFor(context, chartId)
        if (!file.exists()) return null
        return runCatching {
            val chart = json.decodeFromString<RhythmChart>(file.readText())
            if (chart.schemaVersion != SCHEMA_VERSION) null else chart
        }.getOrNull()
    }

    fun save(context: Context, chart: RhythmChart) {
        val directory = directory(context)
        val file = fileFor(context, chart.chartId)
        runCatching {
            directory.mkdirs()
            val temporary = File(directory, file.name + ".tmp")
            temporary.writeText(json.encodeToString(chart))
            if (file.exists()) file.delete()
            temporary.renameTo(file)
        }
    }

    fun deleteAll(context: Context) {
        runCatching { directory(context).deleteRecursively() }
    }
}
