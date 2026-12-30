package com.navagent.aura.core

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * A gravity-aligned pose: position plus yaw about +Y. Yaw uses the convention
 * forward = (-sin(yaw), 0, -cos(yaw)), so yaw 0 looks down -Z (Android XR / ARKit forward).
 */
data class YawPose(val position: Vec3, val yaw: Float) {
    companion object {
        fun yawOfForward(forward: Vec3): Float = atan2(-forward.x, -forward.z)
    }
}

/** Rotation about +Y by [a] radians, consistent with [YawPose]'s yaw convention. */
fun Vec3.rotateY(a: Float): Vec3 {
    val c = cos(a); val s = sin(a)
    return Vec3(x * c + z * s, y, -x * s + z * c)
}

/**
 * Replaces NavAgent's ARWorldMap relocalization on Android XR.
 *
 * While mapping we save anchors and their pose in that session's frame (the "map frame" — the
 * frame every CSV row is in). When navigating, a persisted anchor reloads with its pose in the
 * *current* session frame. The pair gives the rigid transform between the two frames, so live head
 * poses can be expressed in map coordinates and compared with the CSV.
 *
 * Gravity is shared by both sessions, so only yaw + translation are solved (tilt noise in an anchor's
 * rotation can't skew the map).
 */
class MapAlignment private constructor(
    /** map -> current rotation angle */
    val theta: Float,
    /** map -> current translation: p_now = R(theta) * p_map + t */
    val t: Vec3,
) {
    fun mapToNow(p: Vec3): Vec3 = p.rotateY(theta) + t
    fun nowToMap(p: Vec3): Vec3 = (p - t).rotateY(-theta)
    fun directionNowToMap(d: Vec3): Vec3 = d.rotateY(-theta)

    companion object {
        val IDENTITY = MapAlignment(0f, Vec3.ZERO)

        /** From one anchor seen in both frames. */
        fun fromAnchor(inMap: YawPose, inNow: YawPose): MapAlignment {
            val theta = Navigation.normalizeAngle(inNow.yaw - inMap.yaw)
            val t = inNow.position - inMap.position.rotateY(theta)
            return MapAlignment(theta, t)
        }
    }
}
