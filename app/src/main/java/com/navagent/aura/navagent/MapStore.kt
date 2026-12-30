package com.navagent.aura.navagent

import android.content.Context
import com.navagent.aura.core.Vec3
import com.navagent.aura.core.YawPose
import com.navagent.aura.xr.SavedAnchor
import org.json.JSONObject
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * Saved maps (port of NavAgentTester `MapLogStore`). Files per map, all under MapLogs/:
 *   <name>.csv           NavAgent map log (16 columns)
 *   <name>.trail.json    AR trail [{"x","z"}]
 *   <name>.anchors.json  persisted anchors + start pose (replaces NavAgent's .armap world map)
 *   <name>/              photos (CSV filenames) + snaps.json
 */
data class SavedMap(val csv: File) {
    val name: String get() = csv.nameWithoutExtension
    val trailFile get() = File(csv.parentFile, "$name.trail.json")
    val anchorsFile get() = File(csv.parentFile, "$name.anchors.json")
    val folder get() = File(csv.parentFile, name)
    val hasAnchors get() = anchorsFile.exists()

    fun subtitle(): String {
        val when_ = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(csv.lastModified()))
        val rows = (csv.readLines().size - 1).coerceAtLeast(0)
        val a = readAnchors()
        val anchorTag = if (a == null) "no AR anchors" else "${a.second.size} AR anchors"
        return "$when_ · $rows rows · $anchorTag"
    }

    /** "compass" = map coordinates are north-aligned (RayNeo); "session" = AR session frame (Aura). */
    val poseFrame: String get() = runCatching { JSONObject(anchorsFile.readText()).optString("frame", "session") }.getOrDefault("session")

    /** (start pose, anchors) */
    fun readAnchors(): Pair<YawPose?, List<SavedAnchor>>? {
        if (!anchorsFile.exists()) return null
        return try {
            val o = JSONObject(anchorsFile.readText())
            val start = o.optJSONObject("start")?.let {
                YawPose(Vec3(it.getDouble("x").toFloat(), it.getDouble("y").toFloat(), it.getDouble("z").toFloat()), it.getDouble("yaw_rad").toFloat())
            }
            start to SavedAnchor.listFromJson(o.getJSONArray("anchors"))
        } catch (e: Exception) {
            null
        }
    }
}

object MapStore {
    fun root(context: Context) = File(context.getExternalFilesDir(null), "MapLogs").apply { mkdirs() }

    fun list(context: Context): List<SavedMap> =
        (root(context).listFiles { f -> f.isFile && f.extension.equals("csv", true) } ?: emptyArray())
            .map { SavedMap(it) }
            .sortedByDescending { it.csv.lastModified() }

    /** NavAgent rename rules ("/" and ":" -> "-"), plus a numeric suffix if the name is taken. */
    fun uniqueName(context: Context, raw: String): String {
        var base = raw.trim().removeSuffix(".csv").replace("/", "-").replace(":", "-").trim()
        if (base.isEmpty()) base = "map"
        val dir = root(context)
        var name = base
        var n = 2
        while (File(dir, "$name.csv").exists() || File(dir, name).exists()) name = "$base ($n)".also { n++ }
        return name
    }

    fun writeAnchors(file: File, start: YawPose?, anchors: List<SavedAnchor>) {
        val o = JSONObject().put("anchors", SavedAnchor.listToJson(anchors))
            .put("frame", com.navagent.aura.DeviceProfile.POSE_FRAME)
            .put("device", com.navagent.aura.DeviceProfile.NAME)
        if (start != null) o.put("start", JSONObject()
            .put("x", start.position.x.toDouble()).put("y", start.position.y.toDouble()).put("z", start.position.z.toDouble())
            .put("yaw_rad", start.yaw.toDouble()))
        file.writeText(o.toString(2))
    }
}

/** One CSV row (port of NavAgentTester `MapLogSample`). */
data class MapLogSample(
    val eastM: Double,
    val northM: Double,
    val headingDeg: Double,
    var place: String,
    val texts: String,
    val objects: String,
    val decision: String,
    val hazard: String,
    val sceneNote: String,
) {
    val hasFeatures get() = place.isNotEmpty() || texts.isNotEmpty() || objects.isNotEmpty()
    val searchableBlob get() = listOf(place, texts, objects, decision, sceneNote).joinToString(" ").lowercase()
}

/** Port of NavAgentTester `MapLogCSV`. */
object MapLogCSV {
    fun parse(csv: String): List<MapLogSample> {
        val lines = csv.lines().filter { it.isNotBlank() }
        if (lines.size <= 1) return emptyList()
        val header = splitCSV(lines[0]).map { it.lowercase() }
        fun idx(name: String) = header.indexOf(name).takeIf { it >= 0 }
        val eastIdx = idx("east_m") ?: 1
        val northIdx = idx("north_m") ?: 2
        val headingIdx = idx("heading_deg") ?: 4
        val noteIdx = idx("scene_note") ?: idx("scene_description")
        return lines.drop(1).mapNotNull { raw ->
            val c = splitCSV(raw)
            if (c.size <= maxOf(eastIdx, northIdx)) return@mapNotNull null
            val east = c[eastIdx].toDoubleOrNull() ?: return@mapNotNull null
            val north = c[northIdx].toDoubleOrNull() ?: return@mapNotNull null
            fun f(i: Int?) = if (i == null || i !in c.indices) "" else c[i].trim()
            MapLogSample(
                east, north, c.getOrNull(headingIdx)?.toDoubleOrNull() ?: 0.0,
                f(idx("place")), f(idx("texts")), f(idx("objects")), f(idx("decision")), f(idx("hazard")), f(noteIdx),
            )
        }
    }

    /** Best matching feature row for a free-text destination query (arrival rows over signs). */
    fun bestMatch(query: String, samples: List<MapLogSample>): MapLogSample? {
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return null
        var best: Pair<MapLogSample, Int>? = null
        for (s in samples) {
            if (!s.hasFeatures && s.sceneNote.isEmpty()) continue
            val blob = s.searchableBlob
            var score = 0
            for (t in tokens) if (blob.contains(t)) score += if (t.length >= 4) 3 else 2
            val place = s.place.lowercase()
            for (t in tokens) if (place.contains(t)) score += 4
            if (score <= 0) continue
            if (isWayfindingSign(s)) score -= 12
            if (looksLikeArrival(s)) score += 8
            if (score <= 0) continue
            if (best == null || score > best.second) best = s to score
        }
        return best?.first
    }

    private fun isWayfindingSign(s: MapLogSample): Boolean {
        val blob = s.searchableBlob
        val markers = listOf("directional sign", "wayfinding", "points left", "points right", "points toward", "arrow", "sign@0", "sign (~0", "sign(~0")
        if (markers.any { blob.contains(it) }) return true
        val objects = s.objects.lowercase()
        if (objects.contains("directional")) return true
        if (objects.contains("sign") && !looksLikeArrival(s)) return true
        return false
    }

    private fun looksLikeArrival(s: MapLogSample): Boolean {
        val blob = s.searchableBlob
        return listOf("office door", "door@", "nameplate", "entrance", "room", "desk", "reception", "interior", "inside").any { blob.contains(it) }
    }

    private val STOP = setOf("a", "an", "the", "to", "for", "find", "go", "get", "buy", "want", "i", "me", "please", "where", "is", "are", "of", "and", "my")

    private fun tokenize(q: String) = q.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 && it !in STOP }

    /** Same naive splitter as NavAgent (quotes toggle; no escaped-quote handling). */
    fun splitCSV(line: String): List<String> {
        val cols = ArrayList<String>()
        val cur = StringBuilder()
        var inQuotes = false
        for (ch in line) {
            if (ch == '"') { inQuotes = !inQuotes; continue }
            if (ch == ',' && !inQuotes) { cols += cur.toString(); cur.setLength(0); continue }
            cur.append(ch)
        }
        cols += cur.toString()
        return cols
    }
}
