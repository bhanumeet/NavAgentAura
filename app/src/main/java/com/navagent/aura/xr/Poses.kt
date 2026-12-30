package com.navagent.aura.xr

import com.navagent.aura.core.MapAlignment
import com.navagent.aura.core.Vec3
import com.navagent.aura.core.YawPose
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

// Device-independent pose types shared by the Aura and RayNeo builds.

/** One head pose sample, converted to the navigation core's types. */
data class HeadSample(
    val position: Vec3,
    val forward: Vec3,
    val tracking: Boolean,
    val timeMs: Long,
    /** Head's local +X axis in world space (needed for roll). */
    val right: Vec3 = Vec3(1f, 0f, 0f),
    /** Raw rotation quaternion (x, y, z, w) from ARCore for Jetpack XR. */
    val rotation: FloatArray = floatArrayOf(0f, 0f, 0f, 1f),
)

/** One persisted anchor and where it was in the map (mapping session) frame. */
data class SavedAnchor(val uuid: UUID, val inMap: YawPose, val label: String) {
    fun toJson(): JSONObject = JSONObject()
        .put("uuid", uuid.toString())
        .put("x", inMap.position.x.toDouble()).put("y", inMap.position.y.toDouble()).put("z", inMap.position.z.toDouble())
        .put("yaw_rad", inMap.yaw.toDouble())
        .put("label", label)

    companion object {
        fun fromJson(o: JSONObject) = SavedAnchor(
            UUID.fromString(o.getString("uuid")),
            YawPose(Vec3(o.getDouble("x").toFloat(), o.getDouble("y").toFloat(), o.getDouble("z").toFloat()), o.getDouble("yaw_rad").toFloat()),
            o.optString("label"),
        )

        fun listToJson(list: List<SavedAnchor>) = JSONArray().also { a -> list.forEach { a.put(it.toJson()) } }
        fun listFromJson(a: JSONArray) = (0 until a.length()).map { fromJson(a.getJSONObject(it)) }
    }
}

/** Express a live head sample in map coordinates. */
fun HeadSample.inMap(a: MapAlignment): HeadSample = copy(
    position = a.nowToMap(position),
    forward = a.directionNowToMap(forward),
    right = a.directionNowToMap(right),
)
