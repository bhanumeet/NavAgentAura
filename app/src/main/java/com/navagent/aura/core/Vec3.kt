package com.navagent.aura.core

import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Minimal 3D vector used by the navigation core.
 *
 * Kept independent of androidx.xr so the core logic (ported from Clew) can be unit-tested on the
 * JVM. Coordinate convention matches both ARKit (Clew) and Android XR: +Y is up, -Z is forward.
 */
data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
    operator fun unaryMinus() = Vec3(-x, -y, -z)

    infix fun dot(o: Vec3): Float = x * o.x + y * o.y + z * o.z
    infix fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)

    val length: Float get() = sqrt(this dot this)

    /** Projection onto the floor (XZ) plane. */
    val planar: Vec3 get() = Vec3(x, 0f, z)

    fun normalized(): Vec3 {
        val l = length
        return if (l < EPS) ZERO else this * (1f / l)
    }

    companion object {
        const val EPS = 1e-6f
        val ZERO = Vec3(0f, 0f, 0f)
        val X = Vec3(1f, 0f, 0f)
        val Y = Vec3(0f, 1f, 0f)
    }
}

/**
 * Heading yaw in Clew's convention: the angle of the *backward* vector in the floor plane,
 * `atan2(back.x, back.z)`. Clew measures both the device heading and the direction to a keypoint
 * this way, so the angle differences come out with "positive = turn right".
 *
 * On glasses the forward vector is simply the head's -Z axis, so none of Clew's phone
 * orientation heuristics (`getPhoneHeadingYaw`) are needed.
 */
fun yawFromForward(forward: Vec3): Float = atan2(-forward.x, -forward.z)
