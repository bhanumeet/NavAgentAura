package com.navagent.aura.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.navagent.aura.navagent.CameraPose
import com.navagent.aura.navagent.EnvironmentClassification
import com.navagent.aura.navagent.EnvironmentKind
import com.navagent.aura.navagent.MappingLogEntry
import com.navagent.aura.navagent.MappingLook
import com.navagent.aura.navagent.MapStore
import com.navagent.aura.core.YawPose
import com.navagent.aura.xr.SavedAnchor
import com.navagent.aura.navagent.OpenAIMappingClient
import com.navagent.aura.xr.HeadSample
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/** Converts an XR head pose into NavAgent's CameraPose (same axes as NavAgent's ARKit pose). */
fun HeadSample.toCameraPose(): CameraPose {
    val fx = forward.x.toDouble(); val fy = forward.y.toDouble(); val fz = forward.z.toDouble()
    val horizontal = maxOf(0.0001, hypot(fx, fz))
    return CameraPose(
        eastM = position.x.toDouble(),
        northM = -position.z.toDouble(),
        upM = position.y.toDouble(),
        headingDeg = Math.toDegrees(atan2(fx, fz)),
        pitchDeg = Math.toDegrees(atan2(fy, horizontal)),
        rollDeg = Math.toDegrees(atan2(right.y.toDouble(), hypot(right.x.toDouble(), right.z.toDouble()))),
        isTracking = tracking,
    )
}

/** One puck-tap capture, before it has been described. */
class Snap(
    val index: Int,
    var imageFile: File,
    val head: HeadSample,
    val pose: CameraPose,
    val imu: JSONObject,
    val wallTimeMs: Long,
) {
    var look: MappingLook? = null
    var raw: String? = null
    var error: String? = null
}

data class MapResult(
    val environment: EnvironmentKind,
    val classification: EnvironmentClassification?,
    val snaps: List<Snap>,
    val entries: List<MappingLogEntry>,
    val csvFile: File?,
    val folder: File,
)

/**
 * Holds one mapping run: the AR trail (NavAgent `SpatialMapStore` trail, 0.6 m spacing) and the
 * puck-tap snaps. On stop, [process] does what NavAgent's manual Map mode does per snap, in batch:
 * classify the environment once, describe each still with that environment's mapping prompt, and
 * write the same CSV (plus trail json).
 */
class MapSession(context: Context, val name: String) {
    private val root = MapStore.root(context)
    /** Photos + snaps.json live in MapLogs/<name>/; CSV, trail and anchors beside it. */
    val folder = File(root, name).apply { mkdirs() }

    /** Where mapping started, in this session's frame (for the manual-alignment fallback). */
    var start: YawPose? = null

    val snaps = ArrayList<Snap>()
    val trail = ArrayList<Pair<Float, Float>>() // (x, z) in AR session frame

    fun noteTrail(s: HeadSample) {
        if (!s.tracking) return
        if (start == null) {
            start = YawPose(s.position, YawPose.yawOfForward(s.forward.planar))
            runCatching { saveAnchors(emptyList()) }  // start pose on disk immediately
        }
        val last = trail.lastOrNull()
        if (last != null && hypot((s.position.x - last.first).toDouble(), (s.position.z - last.second).toDouble()) < TRAIL_MIN_SPACING_M) return
        trail += s.position.x to s.position.z
        if (trail.size > TRAIL_MAX_POINTS) trail.removeAt(0)
    }

    fun addSnap(bitmap: Bitmap, head: HeadSample, imu: JSONObject): Snap {
        val index = snaps.size + 1
        val file = File(folder, "snap_%03d.jpg".format(index))
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        val snap = Snap(index, file, head, head.toCameraPose(), imu, System.currentTimeMillis())
        snaps += snap
        Log.i(TAG, "snap $index ${snap.pose.caption()} -> $file")
        runCatching { saveSnapsJson(null, null) }   // crash-safe: pose/IMU on disk right away
        return snap
    }

    /** Anchors persisted during this run (written to <name>.anchors.json). */
    fun saveAnchors(anchors: List<SavedAnchor>) {
        MapStore.writeAnchors(File(root, "$name.anchors.json"), start, anchors)
        Log.i(TAG, "saved ${anchors.size} anchors for $name")
    }

    suspend fun process(
        client: OpenAIMappingClient,
        onProgress: (String, Int, Int) -> Unit,
    ): MapResult {
        if (snaps.isEmpty()) {
            saveTrail(File(root, "$name.csv"))
            return MapResult(EnvironmentKind.UNKNOWN, null, emptyList(), emptyList(), null, folder)
        }

        // 1) NavAgent classifies the environment once, from the first tracked frame.
        onProgress("Classifying environment…", 0, snaps.size)
        val classification = try {
            client.classifyEnvironment(load(snaps.first()))
        } catch (e: Exception) {
            Log.e(TAG, "classification failed", e)
            throw e
        }
        val env = EnvironmentKind.fromClassification(classification.environment)
        Log.i(TAG, "environment=$env conf=${classification.confidence} evidence=${classification.evidence}")

        // 2) Describe every snap with that environment's mapping prompt (a few in parallel).
        var done = 0
        val gate = Semaphore(PARALLEL_REQUESTS)
        coroutineScope {
            snaps.map { snap ->
                async {
                    gate.withPermit {
                        try {
                            val (look, raw) = retryOnce { client.describeMappingSnap(load(snap), env, snap.pose) }
                            snap.look = look; snap.raw = raw
                        } catch (e: Exception) {
                            Log.e(TAG, "describe snap ${snap.index} failed", e)
                            snap.error = e.message ?: e.toString()
                        }
                        synchronized(this@MapSession) { done++ }
                        onProgress("Describing snaps…", done, snaps.size)
                    }
                }
            }.forEach { it.await() }
        }

        // 3) Build the CSV exactly like NavAgent's MapModeViewModel.appendLog / recordVision:
        //    a look at nearly the same pose (<0.3 m, <20 deg) replaces the previous row.
        val rows = ArrayList<Pair<MappingLogEntry, Snap>>()
        for (snap in snaps) {
            val look = snap.look ?: continue
            val last = rows.lastOrNull()
            if (last != null && isNearDuplicate(snap.pose, last.first)) rows.removeAt(rows.lastIndex)
            rows += MappingLogEntry(
                filename = "%06d.jpg".format(rows.size + 1),
                pose = snap.pose,
                features = look.features,
                createdAtMs = snap.wallTimeMs,
            ) to snap
        }
        val entries = rows.map { it.first }
        val csv = File(root, "$name.csv")
        csv.writeText(buildString {
            append(MappingLogEntry.CSV_HEADER).append('\n')
            entries.forEach { append(it.csvRow).append('\n') }
        })
        // Copy each row's photo under the CSV filename so rows and photos line up.
        for ((entry, snap) in rows) snap.imageFile.copyTo(File(folder, entry.filename), overwrite = true)
        saveTrail(csv)
        saveSnapsJson(env, classification)
        Log.i(TAG, "wrote ${entries.size} rows to $csv")
        return MapResult(env, classification, snaps.toList(), entries, csv, folder)
    }

    private fun load(snap: Snap): Bitmap =
        BitmapFactory.decodeFile(snap.imageFile.path) ?: error("Could not read ${snap.imageFile}")

    private suspend fun <T> retryOnce(block: suspend () -> T): T =
        try { block() } catch (e: Exception) { Log.w(TAG, "retrying after: ${e.message}"); block() }

    /** `<map>.trail.json` — same shape as NavAgent's SpatialMapStore trail: [{"x":..,"z":..}]. */
    private fun saveTrail(csv: File?) {
        val arr = JSONArray()
        trail.forEach { (x, z) -> arr.put(JSONObject().put("x", x.toDouble()).put("z", z.toDouble())) }
        val f = File(root, (csv?.nameWithoutExtension ?: name) + ".trail.json")
        f.writeText(arr.toString())
    }

    /** Extra Aura data NavAgent's CSV has no columns for: raw XR pose, IMU, model replies. */
    private fun saveSnapsJson(env: EnvironmentKind?, c: EnvironmentClassification?) {
        val arr = JSONArray()
        for (s in snaps) {
            val h = s.head
            arr.put(JSONObject()
                .put("index", s.index)
                .put("image", s.imageFile.name)
                .put("wall_time_ms", s.wallTimeMs)
                .put("pose", JSONObject()
                    .put("east_m", s.pose.eastM).put("north_m", s.pose.northM).put("up_m", s.pose.upM)
                    .put("heading_deg", s.pose.headingDeg).put("pitch_deg", s.pose.pitchDeg).put("roll_deg", s.pose.rollDeg))
                .put("xr_pose", JSONObject()
                    .put("position", JSONArray(listOf(h.position.x, h.position.y, h.position.z).map { it.toDouble() }))
                    .put("rotation_xyzw", JSONArray(h.rotation.map { it.toDouble() }))
                    .put("tracking", h.tracking))
                .put("imu", s.imu)
                .put("model_reply", s.raw ?: JSONObject.NULL)
                .put("error", s.error ?: JSONObject.NULL))
        }
        val first = snaps.firstOrNull()?.let { BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { o -> BitmapFactory.decodeFile(it.imageFile.path, o) } }
        val meta = JSONObject()
            .put("camera", JSONObject()
                .put("camera2_id", CameraCapture.COLOR_CAMERA_ID)
                .put("width", first?.outWidth ?: JSONObject.NULL)
                .put("height", first?.outHeight ?: JSONObject.NULL)
                .put("nominal_focal_mm", CameraCapture.NOMINAL_FOCAL_MM)
                .put("nominal_hfov_deg", CameraCapture.NOMINAL_HFOV_DEG)
                .put("note", "HAL optics are nominal (no lens calibration); FOV not yet measured"))
            .put("environment", env?.raw ?: JSONObject.NULL)
            .put("confidence", c?.confidence ?: JSONObject.NULL)
            .put("evidence", JSONArray(c?.evidence ?: emptyList<String>()))
            .put("alternative_environment", c?.alternativeEnvironment ?: JSONObject.NULL)
            .put("snaps", arr)
        File(folder, "snaps.json").writeText(meta.toString(2))
    }

    private fun isNearDuplicate(pose: CameraPose, entry: MappingLogEntry): Boolean {
        val moved = hypot(pose.eastM - entry.pose.eastM, pose.northM - entry.pose.northM)
        val turn = abs(shortestAngleDegrees(pose.headingDeg - entry.pose.headingDeg))
        return moved < POSE_DEDUP_DISTANCE_M && turn < POSE_DEDUP_HEADING_DEG
    }

    companion object {
        const val TAG = "NavAgentAura"
        const val TRAIL_MIN_SPACING_M = 0.6      // SpatialMapStore.trailMinSpacingMeters
        const val TRAIL_MAX_POINTS = 20_000      // SpatialMapStore.trailMaxPoints
        const val POSE_DEDUP_DISTANCE_M = 0.3    // MapModeViewModel.poseDedupDistanceM
        const val POSE_DEDUP_HEADING_DEG = 20.0  // MapModeViewModel.poseDedupHeadingDeg
        const val PARALLEL_REQUESTS = 3

        fun shortestAngleDegrees(delta: Double): Double {
            var v = delta % 360
            if (v > 180) v -= 360
            if (v < -180) v += 360
            return v
        }
    }
}
