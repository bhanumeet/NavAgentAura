package com.navagent.aura.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class TargetState { NOT_AT_TARGET, CLOSE_TO_TARGET, AT_TARGET }

/** Clew's 6-way "haptic" directions. */
enum class CoarseDirection(val spoken: String) {
    STRAIGHT("Continue straight"),
    SLIGHT_RIGHT("Slight right"),
    RIGHT("Turn right"),
    U_TURN("Turn around"),
    LEFT("Turn left"),
    SLIGHT_LEFT("Slight left"),
}

data class DirectionInfo(
    /** Distance to the keypoint in the floor plane, metres. */
    val distance: Float,
    /** Signed angle between heading and the keypoint, radians. Positive = keypoint is to the right. */
    val angleDiff: Float,
    /** 1..12, 12 = straight ahead, 3 = right. */
    val clockDirection: Int,
    val coarseDirection: CoarseDirection,
    /**
     * If the user keeps walking along their current heading, how far (relative to the keypoint's
     * target width) they will be from the keypoint when they cross it. < 1 means "will hit it".
     */
    val lateralDistanceRatioWhenCrossingTarget: Float,
    val targetState: TargetState,
)

/**
 * Port of Clew's `Navigation` (Clew/Misc/Navigation.swift).
 *
 * Arrival is judged with a box around the keypoint, aligned with the direction the user
 * approaches from ([keypointOrientation], a unit vector pointing from the keypoint back toward the
 * previous keypoint).
 */
class Navigation(
    var targetWidth: Float = 2f,
    var targetDepth: Float = 0.5f,
    var targetHeight: Float = 3f,
    var lastKeypointTargetWidth: Float = 1f,
    var lastKeypointTargetDepth: Float = 1f,
    var lastKeypointTargetHeight: Float = 3f,
) {
    /**
     * @param position current head position
     * @param yaw heading in Clew's convention, see [yawFromForward]
     * @param keypoint the next keypoint
     * @param keypointOrientation unit floor-plane vector from the keypoint toward the previous one
     */
    fun getDirections(
        position: Vec3,
        yaw: Float,
        keypoint: Vec3,
        keypointOrientation: Vec3,
        isLastKeypoint: Boolean,
    ): DirectionInfo {
        val depth = if (isLastKeypoint) lastKeypointTargetDepth else targetDepth
        val height = if (isLastKeypoint) lastKeypointTargetHeight else targetHeight
        val width = if (isLastKeypoint) lastKeypointTargetWidth else targetWidth

        // Clew's "planarHeading" is the backward vector of the device.
        val planarHeading = Vec3(sin(yaw), 0f, cos(yaw))
        val delta = position - keypoint
        val planarDelta = delta.planar

        val headingProjected = keypointOrientation dot planarHeading

        val angle = atan2(position.x - keypoint.x, position.z - keypoint.z)
        val angleDiff = angleDiff(yaw, angle)

        // Offsets in the keypoint's frame.
        val xDiff = planarDelta dot keypointOrientation
        val yDiff = delta dot Vec3.Y
        val zDiff = planarDelta dot (keypointOrientation cross Vec3.Y)

        val lateralRatio = if (headingProjected <= 0f) {
            Float.POSITIVE_INFINITY
        } else {
            (planarDelta - planarHeading * (xDiff / headingProjected)).length / width
        }

        // Clew compares yDiff and zDiff without abs(), so being anywhere on one side of the box
        // counts as arrival. Using abs() keeps the box symmetric.
        val state = when {
            xDiff <= depth && abs(yDiff) <= height && abs(zDiff) <= width -> TargetState.AT_TARGET
            sqrt(xDiff * xDiff + zDiff * zDiff) <= 4f -> TargetState.CLOSE_TO_TARGET
            else -> TargetState.NOT_AT_TARGET
        }

        return DirectionInfo(
            distance = planarDelta.length,
            angleDiff = angleDiff,
            clockDirection = clockDirection(angleDiff),
            coarseDirection = coarseDirection(angleDiff),
            lateralDistanceRatioWhenCrossingTarget = lateralRatio,
            targetState = state,
        )
    }

    companion object {
        private const val PI_F = PI.toFloat()

        fun normalizeAngle(a: Float): Float = atan2(sin(a), cos(a))

        /** Shortest signed difference a1 - a2, in (-pi, pi]. */
        fun angleDiff(a1: Float, a2: Float): Float {
            val a = normalizeAngle(a1)
            val b = normalizeAngle(a2)
            val d1 = a - b
            var d2 = 2 * PI_F - abs(d1)
            if (d1 > 0) d2 = -d2
            return if (abs(d1) < abs(d2)) d1 else d2
        }

        fun clockDirection(angle: Float): Int {
            val a = angle * (6f / PI_F) + 12.5f
            val dir = a.toInt() % 12
            return if (dir == 0) 12 else dir
        }

        fun coarseDirection(angle: Float): CoarseDirection = when {
            angle >= -PI_F / 6 && angle <= PI_F / 6 -> CoarseDirection.STRAIGHT
            angle > PI_F / 6 && angle <= PI_F / 3 -> CoarseDirection.SLIGHT_RIGHT
            angle > PI_F / 3 && angle <= 2 * PI_F / 3 -> CoarseDirection.RIGHT
            angle < -PI_F / 6 && angle >= -PI_F / 3 -> CoarseDirection.SLIGHT_LEFT
            angle < -PI_F / 3 && angle >= -2 * PI_F / 3 -> CoarseDirection.LEFT
            else -> CoarseDirection.U_TURN
        }

        fun clockPhrase(clock: Int): String = when (clock) {
            12 -> "Continue straight"
            3 -> "Turn right"
            9 -> "Turn left"
            6 -> "Turn around"
            else -> "Turn to $clock o'clock"
        }
    }
}
