package com.navagent.aura.navagent

import java.util.Locale

/** Port of NavAgentTester `EnvironmentKind.swift`. */
enum class EnvironmentKind(val raw: String, val displayName: String, val promptAsset: String) {
    OFFICE("OFFICE", "Office", "mappingOffice"),
    HOME("HOME", "Home", "mappingHome"),
    STORE("STORE", "Store", "mappingStore"),
    CONVENTION_CENTER("CONVENTION_CENTER", "Convention Center", "mappingConventionCenter"),
    TRAIN_STATION("TRAIN_STATION", "Train Station", "mappingTrainStation"),
    AIRPORT("AIRPORT", "Airport", "mappingAirport"),
    LIBRARY("LIBRARY", "Library", "mappingLibrary"),
    UNKNOWN("UNKNOWN", "Unknown", "mappingUnknown");

    companion object {
        fun fromClassification(value: String): EnvironmentKind =
            entries.firstOrNull { it.raw == value.uppercase(Locale.US) } ?: UNKNOWN
    }
}

/**
 * Port of NavAgentTester `CameraPose`. Same AR-session axes as NavAgent:
 * east_m = AR x, north_m = -AR z, up_m = AR y, heading_deg = atan2(forward.x, forward.z)
 * (turning right decreases heading). Not a compass heading.
 */
data class CameraPose(
    val eastM: Double,
    val northM: Double,
    val upM: Double,
    val headingDeg: Double,
    val pitchDeg: Double,
    val rollDeg: Double,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val horizontalAccuracyM: Double? = null,
    val isTracking: Boolean,
) {
    private companion object {
        /** NavAgent/Aura poses are in the AR session frame; RayNeo poses are compass + step counting. */
        val FRAME_NOTE = if (com.navagent.aura.DeviceProfile.POSE_FRAME == "compass")
            "(compass frame: heading from magnetometer, position from step counting)" else "(session frame, not compass)"
    }

    /** Exact NavAgent `OpenAIMappingClient.poseCaption` (frame note differs on RayNeo). */
    fun caption(): String {
        val parts = mutableListOf(
            "AR pose x=%.2f z=%.2f up=%.2f yaw=%.0f pitch=%.0f %s".format(
                Locale.US, eastM, -northM, upM, headingDeg, pitchDeg, FRAME_NOTE
            )
        )
        if (latitude != null && longitude != null) {
            parts += "gps lat=%.6f lon=%.6f".format(Locale.US, latitude, longitude)
        }
        return parts.joinToString(" ")
    }
}

data class EnvironmentClassification(
    val environment: String,
    val confidence: Double,
    val evidence: List<String>,
    val alternativeEnvironment: String?,
)

data class MappingFeatures(
    val place: String,
    val texts: String,
    val objects: String,
    val decision: String,
    val hazard: String,
    val sceneNote: String,
)

data class MappedObject(val name: String, val meters: Double, val side: String)

/** Port of NavAgentTester `MappingLook` (RealtimeMappingSession.swift), including its parser. */
data class MappingLook(
    val exitedDoor: Boolean,
    val place: String,
    val texts: List<String>,
    val objects: List<MappedObject>,
    val decision: String,
    val hazard: String,
    val sceneNote: String,
) {
    val features: MappingFeatures
        get() {
            val objectText = objects.joinToString("; ") { o ->
                val parts = mutableListOf(o.name)
                if (o.meters > 0) parts += formatDistance(o.meters)
                val side = o.side.trim()
                if (side.isNotEmpty() && side.lowercase() != "none") parts += side.lowercase()
                parts.joinToString("@")
            }
            val h = hazard.trim()
            return MappingFeatures(
                place = place,
                texts = texts.joinToString(", "),
                objects = objectText,
                decision = decision,
                hazard = if (h.isEmpty()) "none" else h,
                sceneNote = sceneNote,
            )
        }

    companion object {
        private fun formatDistance(m: Double) =
            if (m < 10) "%.1f".format(Locale.US, m) else "%.0f".format(Locale.US, m)

        private val FIELD_REGEX = Regex(
            """(?i)\b(place|exited_door|transition|zone_change|nameplate|landmark_sign|place_sign|section_sign|gate_sign|objects|landmarks|texts|signs|decision|hazard|scene_note|note|layout)\s*:"""
        )

        fun parse(text: String): MappingLook {
            var exited = false
            var place = ""
            var decision = ""
            var hazard = ""
            var sceneNote = ""
            var objects: List<MappedObject> = emptyList()
            var texts: List<String> = emptyList()

            val trimmed = text.trim()
            if (trimmed.lowercase() == "same") {
                return MappingLook(false, "", emptyList(), emptyList(), "same", "none", "")
            }

            val fields = extractFields(trimmed)
            for ((key, rawValue) in fields) {
                val value = rawValue.trim('"', '\'').trim()
                val lower = value.lowercase()
                when {
                    key == "place" || "nameplate" in key || "landmark_sign" in key ||
                        "place_sign" in key || "section_sign" in key || "gate_sign" in key ->
                        place = if (lower == "none") "" else value
                    "object" in key || key == "landmarks" -> objects = splitObjects(value)
                    "text" in key || key == "signs" -> texts = splitList(value)
                    "decision" in key || "route" in key -> decision = if (lower == "none") "" else value
                    "hazard" in key -> hazard = if (lower == "none" || value.isEmpty()) "none" else value
                    "scene_note" in key || key == "note" || "layout" in key -> {
                        if (lower == "same") {
                            sceneNote = ""
                            if (decision.isEmpty()) decision = "same"
                        } else if (lower != "none") {
                            sceneNote = value
                        }
                    }
                    "exited" in key || "transition" in key || "zone_change" in key ||
                        ("door" in key && "name" !in key) ->
                        exited = lower.startsWith("y") || lower == "yes"
                }
            }

            if (place.isEmpty() && fields.isNotEmpty()) {
                place = fields.firstOrNull { "nameplate" in it.first }?.second ?: ""
                if (place.lowercase() == "none") place = ""
            }
            if (decision.isEmpty()) {
                if (exited) decision = "zone_change" else if (sceneNote.isNotEmpty()) decision = "continue"
            }
            if (!exited) {
                val d = decision.lowercase()
                exited = "doorway" in d || "zone" in d || "entered" in d || "aisle" in d || "department" in d
            }
            if (hazard.isEmpty()) hazard = "none"

            if (place.isEmpty() && objects.isEmpty() && texts.isEmpty() &&
                (decision.isEmpty() || decision == "continue") && sceneNote.isEmpty() && fields.isEmpty()
            ) {
                sceneNote = trimmed.replace("\n", " ").replace(Regex("""\s+"""), " ")
                decision = "continue"
            }
            return MappingLook(exited, place, texts, objects, decision, hazard, sceneNote)
        }

        /** Pulls `key: value` pairs even when the model omits newlines between fields. */
        private fun extractFields(text: String): List<Pair<String, String>> {
            val matches = FIELD_REGEX.findAll(text).toList()
            if (matches.isEmpty()) return lineFields(text)
            return matches.mapIndexed { i, m ->
                val key = m.groupValues[1].lowercase()
                val start = m.range.last + 1
                val end = if (i + 1 < matches.size) matches[i + 1].range.first else text.length
                key to if (end > start) text.substring(start, end).trim() else ""
            }
        }

        private fun lineFields(text: String): List<Pair<String, String>> =
            text.lines().mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx < 0) null else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
            }

        private fun splitList(value: String): List<String> {
            if (value.isEmpty() || value.lowercase() == "none") return emptyList()
            return value.split(',').map { it.trim() }.filter { it.isNotEmpty() && it.lowercase() != "none" }
        }

        /** Accepts `name@meters@side`, `name@meters`, comma- or semicolon-separated. */
        private fun splitObjects(value: String): List<MappedObject> {
            if (value.isEmpty() || value.lowercase() == "none") return emptyList()
            return value.split(';', ',').mapNotNull { piece ->
                val raw = piece.trim()
                if (raw.isEmpty() || raw.lowercase() == "none") return@mapNotNull null
                val parts = raw.split('@', limit = 3).map { it.trim() }
                val name = parts[0]
                if (name.isEmpty()) return@mapNotNull null
                var meters = 0.0
                var side = ""
                if (parts.size >= 2) {
                    val num = parts[1].replace("m", "", ignoreCase = true).trim().toDoubleOrNull()
                    if (num != null) {
                        meters = num
                        if (parts.size >= 3) side = parts[2]
                    } else {
                        side = parts[1]
                    }
                }
                MappedObject(name, meters, side)
            }
        }
    }
}

/** Port of NavAgentTester `MappingLogEntry` — identical CSV columns and formatting. */
data class MappingLogEntry(
    val filename: String,
    val pose: CameraPose,
    val features: MappingFeatures,
    val createdAtMs: Long,
) {
    val csvRow: String
        get() = listOf(
            filename,
            "%.4f".format(Locale.US, pose.eastM),
            "%.4f".format(Locale.US, pose.northM),
            "%.4f".format(Locale.US, pose.upM),
            "%.2f".format(Locale.US, pose.headingDeg),
            "%.2f".format(Locale.US, pose.pitchDeg),
            "%.2f".format(Locale.US, pose.rollDeg),
            number(pose.latitude, 6),
            number(pose.longitude, 6),
            number(pose.horizontalAccuracyM, 1),
            quoted(features.place),
            quoted(features.texts),
            quoted(features.objects),
            quoted(features.decision),
            quoted(features.hazard),
            quoted(features.sceneNote),
        ).joinToString(",")

    companion object {
        const val CSV_HEADER =
            "filename,east_m,north_m,up_m,heading_deg,pitch_deg,roll_deg,lat,lon,gps_acc_m,place,texts,objects,decision,hazard,scene_note"

        private fun number(v: Double?, decimals: Int) =
            if (v == null) "" else "%.${decimals}f".format(Locale.US, v)

        private fun quoted(v: String) = "\"" + v.replace("\"", "\"\"").replace("\n", " ") + "\""
    }
}
