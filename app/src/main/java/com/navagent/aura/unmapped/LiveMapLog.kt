package com.navagent.aura.unmapped

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.navagent.aura.core.YawPose
import com.navagent.aura.map.CameraCapture
import com.navagent.aura.map.MapSession
import com.navagent.aura.map.toCameraPose
import com.navagent.aura.navagent.CameraPose
import com.navagent.aura.navagent.MapLogCSV
import com.navagent.aura.navagent.MapStore
import com.navagent.aura.navagent.MappingFeatures
import com.navagent.aura.navagent.MappingLogEntry
import com.navagent.aura.navagent.MappingLook
import com.navagent.aura.xr.HeadSample
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The map that "Navigate without map" records while it guides (port of NavAgentTester
 * UnmappedNavigateModeViewModel's map side). Saved as a normal map, so it also shows up in Navigate:
 *   MapLogs/<name>.csv          NavAgent 16-column CSV: trail rows (>=0.8 m apart, empty features)
 *                               + one described row per 7 s photo (near-duplicate pose replaces)
 *   MapLogs/<name>.trail.json   AR trail (0.6 m spacing)
 *   MapLogs/<name>.anchors.json start pose
 *   MapLogs/<name>/             photos named like the CSV rows + snaps.json (IMU, raw XR pose, replies)
 */
class LiveMapLog(context: Context) {
    val name: String = MapStore.uniqueName(context, "live " + SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(Date()))
    private val root = MapStore.root(context)
    private val folder = File(root, name).apply { mkdirs() }
    private val csv = File(root, "$name.csv")

    private val entries = ArrayList<MappingLogEntry>()
    private val snaps = JSONArray()
    private val trail = ArrayList<Pair<Float, Float>>()
    private var lastTrailPose: CameraPose? = null
    private var start: YawPose? = null
    private var photoCount = 0
    val frameCount get() = entries.size
    val described get() = entries.count { it.features.sceneNote.isNotEmpty() || it.features.place.isNotEmpty() }

    @Synchronized
    fun noteHead(s: HeadSample) {
        if (!s.tracking) return
        if (start == null) {
            start = YawPose(s.position, YawPose.yawOfForward(s.forward.planar))
            MapStore.writeAnchors(File(root, "$name.anchors.json"), start, emptyList())
        }
        val last = trail.lastOrNull()
        if (last == null || hypot((s.position.x - last.first).toDouble(), (s.position.z - last.second).toDouble()) >= MapSession.TRAIL_MIN_SPACING_M) {
            trail += s.position.x to s.position.z
        }
        // NavAgent recordTrailIfMoved: pose-only CSV row every 0.8 m.
        val pose = s.toCameraPose()
        val lt = lastTrailPose
        if (lt == null || hypot(pose.eastM - lt.eastM, pose.northM - lt.northM) >= TRAIL_MIN_MOVE_M) {
            if (appendPose(pose, EMPTY)) { lastTrailPose = pose; flush() }
        }
    }

    /** Saves the photo + pose + IMU the moment it is taken (before Terra replies). Returns the photo file. */
    @Synchronized
    fun savePhoto(bitmap: Bitmap, head: HeadSample, imu: JSONObject): File {
        photoCount++
        val file = File(folder, "photo_%03d.jpg".format(photoCount))
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        val p = head.toCameraPose()
        snaps.put(JSONObject()
            .put("index", photoCount)
            .put("image", file.name)
            .put("wall_time_ms", System.currentTimeMillis())
            .put("pose", JSONObject().put("east_m", p.eastM).put("north_m", p.northM).put("up_m", p.upM)
                .put("heading_deg", p.headingDeg).put("pitch_deg", p.pitchDeg).put("roll_deg", p.rollDeg))
            .put("xr_pose", JSONObject()
                .put("position", JSONArray(listOf(head.position.x, head.position.y, head.position.z).map { it.toDouble() }))
                .put("rotation_xyzw", JSONArray(head.rotation.map { it.toDouble() })))
            .put("imu", imu))
        writeSnaps()
        return file
    }

    @Synchronized
    fun attachReply(photo: File, field: String, value: String) {
        for (i in 0 until snaps.length()) {
            val o = snaps.getJSONObject(i)
            if (o.getString("image") == photo.name) { o.put(field, value); break }
        }
        writeSnaps()
    }

    /** NavAgent appendVision: described row; replaces a near-duplicate last row. */
    @Synchronized
    fun appendVision(look: MappingLook, pose: CameraPose, photo: File) {
        val last = entries.lastOrNull()
        if (last != null && isNearDuplicate(pose, last)) entries.removeAt(entries.lastIndex)
        appendPose(pose, look.features)
        lastTrailPose = pose
        photo.copyTo(File(folder, entries.last().filename), overwrite = true)
        flush()
    }

    /** This walk's rows as CSV text (same AR frame as the live pose), for the step prompt. */
    @Synchronized
    fun sessionCsv(maxRows: Int = 80): String {
        val described = entries.filter { it.features.sceneNote.isNotEmpty() || it.features.place.isNotEmpty() || it.features.objects.isNotEmpty() }
        if (described.isEmpty()) return ""
        return (listOf(MappingLogEntry.CSV_HEADER) + described.takeLast(maxRows).map { it.csvRow }).joinToString("\n")
    }

    private fun appendPose(pose: CameraPose, f: MappingFeatures): Boolean {
        val last = entries.lastOrNull()
        if (last != null && isNearDuplicate(pose, last)) return false
        entries += MappingLogEntry("%06d.jpg".format(entries.size + 1), pose, f, System.currentTimeMillis())
        return true
    }

    private fun isNearDuplicate(pose: CameraPose, e: MappingLogEntry): Boolean {
        val moved = hypot(pose.eastM - e.pose.eastM, pose.northM - e.pose.northM)
        val turn = abs(MapSession.shortestAngleDegrees(pose.headingDeg - e.pose.headingDeg))
        return moved < MapSession.POSE_DEDUP_DISTANCE_M && turn < MapSession.POSE_DEDUP_HEADING_DEG
    }

    @Synchronized
    fun flush() {
        if (entries.isEmpty()) return
        csv.writeText(buildString {
            append(MappingLogEntry.CSV_HEADER).append('\n')
            entries.forEach { append(it.csvRow).append('\n') }
        })
        val arr = JSONArray()
        trail.forEach { (x, z) -> arr.put(JSONObject().put("x", x.toDouble()).put("z", z.toDouble())) }
        File(root, "$name.trail.json").writeText(arr.toString())
    }

    private fun writeSnaps() {
        File(folder, "snaps.json").writeText(JSONObject()
            .put("mode", "navigate_without_map")
            .put("camera", JSONObject().put("camera2_id", CameraCapture.COLOR_CAMERA_ID).put("nominal_hfov_deg", CameraCapture.NOMINAL_HFOV_DEG))
            .put("snaps", snaps).toString(2))
    }

    companion object {
        const val TAG = "NavAgentAura"
        const val TRAIL_MIN_MOVE_M = 0.8   // UnmappedNavigateModeViewModel.trailMinMoveM
        val EMPTY = MappingFeatures("", "", "", "", "", "")

        /**
         * Rows from earlier saved maps that mention the destination (descriptions only — their
         * coordinates are from other sessions). Ranked like NavAgent's MapLogCSV.bestMatch tokens.
         */
        fun pastObservations(context: Context, question: String, exclude: String, maxRows: Int = 24): String {
            val tokens = question.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
                .filter { it.length >= 3 && it !in setOf("the", "and", "where", "please", "take", "want", "find", "get", "with") }
            if (tokens.isEmpty()) return ""
            val scored = ArrayList<Triple<Int, String, String>>() // score, map name, row
            for (m in MapStore.list(context)) {
                if (m.name == exclude) continue
                val text = runCatching { m.csv.readText() }.getOrNull() ?: continue
                val lines = text.lines().filter { it.isNotBlank() }
                if (lines.size <= 1) continue
                val samples = MapLogCSV.parse(text)
                lines.drop(1).forEachIndexed { i, row ->
                    val s = samples.getOrNull(i) ?: return@forEachIndexed
                    if (!s.hasFeatures && s.sceneNote.isEmpty()) return@forEachIndexed
                    val blob = s.searchableBlob
                    val score = tokens.sumOf { t -> (if (blob.contains(t)) 3 else 0) + (if (s.place.lowercase().contains(t)) 4 else 0) }
                    if (score > 0) scored += Triple(score, m.name, row)
                }
            }
            if (scored.isEmpty()) return ""
            Log.i(TAG, "memory: ${scored.size} earlier rows mention '$question'")
            return scored.sortedByDescending { it.first }.take(maxRows).groupBy { it.second }.entries.joinToString("\n\n") { (map, rows) ->
                "[map: $map]\n${MappingLogEntry.CSV_HEADER}\n" + rows.joinToString("\n") { it.third }
            }
        }
    }
}
