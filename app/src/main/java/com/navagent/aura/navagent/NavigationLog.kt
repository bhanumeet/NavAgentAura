package com.navagent.aura.navagent

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Port of NavAgentTester `NavigationLogEntry` — same 21 columns. */
data class NavigationLogEntry(
    val stepIndex: Int,
    val timestampMs: Long,
    val event: String,
    val backend: String,
    val pose: CameraPose,
    val question: String,
    val destinationLabel: String,
    val mapLogName: String,
    val previousStep: String,
    val promptToLLM: String,
    val responseFromLLM: String,
    val latencySeconds: Double?,
    val imageAttached: Boolean,
) {
    val csvRow: String
        get() = listOf(
            stepIndex.toString(),
            ISO.format(Date(timestampMs)),
            q(event), q(backend),
            "%.4f".format(Locale.US, pose.eastM), "%.4f".format(Locale.US, pose.northM), "%.4f".format(Locale.US, pose.upM),
            "%.2f".format(Locale.US, pose.headingDeg), "%.2f".format(Locale.US, pose.pitchDeg), "%.2f".format(Locale.US, pose.rollDeg),
            "", "", "",
            q(question), q(destinationLabel), q(mapLogName), q(previousStep), q(promptToLLM), q(responseFromLLM),
            latencySeconds?.let { "%.3f".format(Locale.US, it) } ?: "",
            if (imageAttached) "yes" else "no",
        ).joinToString(",")

    companion object {
        const val CSV_HEADER =
            "step_index,timestamp,event,backend,east_m,north_m,up_m,heading_deg,pitch_deg,roll_deg,lat,lon,gps_acc_m,question,destination_label,map_log_name,previous_step,prompt_to_llm,response_from_llm,latency_s,image_attached"
        private val ISO = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        private fun q(v: String) = "\"" + v.replace("\"", "\"\"").replace("\r\n", "\\n").replace("\n", "\\n").replace("\r", "\\n") + "\""
    }
}

class NavigationLog(context: Context, mapName: String) {
    private val file: File
    private val entries = ArrayList<NavigationLogEntry>()
    val count get() = entries.size
    val path get() = file.path

    init {
        val dir = File(context.getExternalFilesDir(null), "NavLogs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val safe = mapName.replace(Regex("[^A-Za-z0-9 _().-]"), "-")
        file = File(dir, "nav-$stamp-$safe.csv")
    }

    fun append(e: NavigationLogEntry) {
        entries += e.copy(stepIndex = entries.size + 1)
        file.writeText(buildString {
            append(NavigationLogEntry.CSV_HEADER).append('\n')
            entries.forEach { append(it.csvRow).append('\n') }
        })
    }
}
