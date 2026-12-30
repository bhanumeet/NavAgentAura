package com.navagent.aura.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt

/** Things the follower wants the app to do. The app maps these to speech / sounds. */
sealed class NavEvent {
    data class Speak(val text: String) : NavEvent()
    /** Clew's light "on track" haptic tick. On Aura we play a short sound. */
    data object OnTrackTick : NavEvent()
    data class KeypointReached(val index: Int, val remaining: Int) : NavEvent()
    data object Arrived : NavEvent()
}

enum class DirectionStyle { CLOCK, COARSE }

/**
 * Port of the navigation half of Clew's ViewController: `handleStateTransitionToNavigatingRoute`,
 * `followCrumb`, `getHapticFeedback` and `setDirectionText`.
 *
 * Clew runs those on two timers (0.3 s and 0.01 s). Here a single [update] is called with the
 * latest head pose and a timestamp; it can run at any rate (the app uses ~20 Hz). Time is passed
 * in so this class can be unit-tested deterministically.
 *
 * @param crumbs the recorded crumbs, in recording order. Like Clew, the route is retraced
 *   backwards, from the last crumb to the first.
 */
class RouteFollower(
    crumbs: List<Vec3>,
    startPosition: Vec3,
    private val nav: Navigation = Navigation(),
    var style: DirectionStyle = DirectionStyle.CLOCK,
    pathWidth: Float = PathFinder.DEFAULT_PATH_WIDTH,
) {
    val keypoints: List<Vec3>
    private val orientations: List<Vec3>

    var index = 0
        private set
    val isComplete get() = index >= keypoints.size
    val nextKeypoint: Vec3? get() = keypoints.getOrNull(index)
    val isLast get() = index == keypoints.lastIndex

    private var lastTickMs = Long.MIN_VALUE / 2
    private var lastDirectionAnnouncementMs = Long.MIN_VALUE / 2
    private var timeOffTrackMs: Long? = null
    private var lastOffCourseAnnouncementMs: Long? = null
    private var started = false

    init {
        require(crumbs.isNotEmpty())
        var kps = PathFinder.keypoints(crumbs.reversed(), pathWidth)
        // The first keypoint is the end of the recording, i.e. where the user is standing now.
        // Clew keeps it and the user "arrives" immediately; skip it when it is right here.
        if (kps.size > 1 && (kps[0] - startPosition).planar.length < 1f) kps = kps.drop(1)
        keypoints = kps

        orientations = keypoints.indices.map { i ->
            val prev = if (i == 0) startPosition else keypoints[i - 1]
            val o = (prev - keypoints[i]).planar.normalized()
            if (o == Vec3.ZERO) Vec3.X else o // Clew's fallback when there is no previous keypoint
        }
    }

    fun directions(position: Vec3, yaw: Float): DirectionInfo? {
        val kp = nextKeypoint ?: return null
        return nav.getDirections(position, yaw, kp, orientations[index], isLast)
    }

    fun update(position: Vec3, yaw: Float, nowMs: Long): List<NavEvent> {
        if (isComplete) return emptyList()
        val events = ArrayList<NavEvent>(2)

        if (!started) {
            started = true
            directions(position, yaw)?.let { events += speakDirections(position, it, true, nowMs) }
        }

        // --- followCrumb(): keypoint arrival ---
        var dir = directions(position, yaw) ?: return events
        if (dir.targetState == TargetState.AT_TARGET) {
            if (!isLast) {
                index++
                events += NavEvent.KeypointReached(index - 1, keypoints.size - index)
                dir = directions(position, yaw) ?: return events
                events += speakDirections(position, dir, true, nowMs)
            } else {
                index++
                events += NavEvent.Arrived
                events += NavEvent.Speak("You have arrived")
                return events
            }
        }

        // --- getHapticFeedback(): on-track ticks and off-track corrections ---
        val onTrack = dir.lateralDistanceRatioWhenCrossingTarget < LATERAL_TOLERANCE_RATIO ||
            abs(dir.angleDiff) < CONE_WIDTH
        if (onTrack) {
            timeOffTrackMs = null
            lastOffCourseAnnouncementMs = null
            if (nowMs - lastTickMs > FEEDBACK_DELAY_MS) {
                events += NavEvent.OnTrackTick
                lastTickMs = nowMs
            }
        } else {
            val offSince = timeOffTrackMs ?: nowMs.also { timeOffTrackMs = it }
            if (nowMs - lastDirectionAnnouncementMs > DIRECTION_TEXT_GRACE_MS &&
                nowMs - offSince > OFF_TRACK_GRACE_MS
            ) {
                val interval = OFF_TRACK_ANNOUNCE_INTERVAL_MS * (if (index == 0) 2 else 1)
                val last = lastOffCourseAnnouncementMs
                if (last == null || nowMs - last > interval) {
                    lastOffCourseAnnouncementMs = nowMs
                    val side = if (dir.angleDiff > 0) "right" else "left"
                    events += NavEvent.Speak(
                        if (index == 0) "Bear $side to face the route" else "Bear $side to get on track"
                    )
                }
            }
        }
        return events
    }

    /** Clew's "repeat directions" button (`announceDirectionHelp`). */
    fun repeatDirections(position: Vec3, yaw: Float, nowMs: Long): NavEvent.Speak? =
        directions(position, yaw)?.let { speakDirections(position, it, true, nowMs) }

    /** Port of `setDirectionText` + `updateDirectionText`, including the stairs heuristic. */
    private fun speakDirections(position: Vec3, dir: DirectionInfo, withDistance: Boolean, nowMs: Long): NavEvent.Speak {
        lastDirectionAnnouncementMs = nowMs
        val kp = keypoints[index]
        val prev = if (index == 0) position else keypoints[index - 1]
        val turn = when (style) {
            DirectionStyle.CLOCK -> Navigation.clockPhrase(dir.clockDirection)
            DirectionStyle.COARSE -> dir.coarseDirection.spoken
        }
        val xzNorm = (position - kp).planar.length.coerceAtLeast(Vec3.EPS)
        val rise = kp.y - prev.y
        val slope = rise / xzNorm
        val text = when {
            abs(rise) > 1f && slope > 0.3f -> "$turn and proceed upstairs"
            abs(rise) > 1f && slope < -0.3f -> "$turn and proceed downstairs"
            withDistance -> "$turn and walk ${formatMeters(dir.distance)}"
            else -> turn
        }
        return NavEvent.Speak(text)
    }

    companion object {
        // Values from Clew's ViewController (non-"strict haptic" mode).
        const val FEEDBACK_DELAY_MS = 400L
        const val DIRECTION_TEXT_GRACE_MS = 3500L
        const val OFF_TRACK_GRACE_MS = 2000L
        const val OFF_TRACK_ANNOUNCE_INTERVAL_MS = 5000L
        val CONE_WIDTH = (PI / 6).toFloat()
        const val LATERAL_TOLERANCE_RATIO = 1f

        fun formatMeters(m: Float): String {
            if (m >= 10f) return "${m.roundToInt()} meters"
            val tenths = (m * 10).roundToInt() / 10f
            return if (tenths == 1f) "1 meter" else "$tenths meters"
        }
    }
}
