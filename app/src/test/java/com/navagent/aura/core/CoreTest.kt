package com.navagent.aura.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class CoreTest {
    /** Crumbs every 0.15 m along straight segments between corners (like 0.3 s at walking pace). */
    private fun walk(vararg corners: Vec3, step: Float = 0.15f): List<Vec3> {
        val out = ArrayList<Vec3>()
        for (i in 0 until corners.size - 1) {
            val a = corners[i]; val b = corners[i + 1]
            val n = maxOf(1, ((b - a).length / step).toInt())
            for (k in 0 until n) out += a + (b - a) * (k.toFloat() / n)
        }
        out += corners.last()
        return out
    }

    private fun near(a: Vec3, b: Vec3, tol: Float = 0.2f) = (a - b).length < tol

    @Test fun straightLineHasOnlyEndpoints() {
        val kps = PathFinder.keypoints(walk(Vec3(0f, 0f, 0f), Vec3(0f, 0f, -10f)))
        assertEquals(2, kps.size)
    }

    @Test fun lShapeHasCornerKeypoint() {
        val corner = Vec3(0f, 0f, -5f)
        val kps = PathFinder.keypoints(walk(Vec3.ZERO, corner, Vec3(5f, 0f, -5f)))
        assertEquals(3, kps.size)
        assertTrue(near(kps[1], corner))
    }

    @Test fun routeThatReturnsToStartDoesNotProduceNaN() {
        val kps = PathFinder.keypoints(walk(Vec3.ZERO, Vec3(0f, 0f, -4f), Vec3(3f, 0f, -4f), Vec3.ZERO))
        assertTrue(kps.size >= 3)
        assertTrue(kps.none { it.x.isNaN() || it.z.isNaN() })
    }

    @Test fun stairsProduceKeypoint() {
        // walk 3 m flat, climb 3 m up over 4 m, walk 3 m flat
        val kps = PathFinder.keypoints(
            walk(Vec3.ZERO, Vec3(0f, 0f, -3f), Vec3(0f, 3f, -7f), Vec3(0f, 3f, -10f))
        )
        assertEquals(4, kps.size)
    }

    @Test fun angleSignPositiveMeansRight() {
        val yaw = yawFromForward(Vec3(0f, 0f, -1f)) // facing -Z
        val nav = Navigation()
        val right = nav.getDirections(Vec3.ZERO, yaw, Vec3(3f, 0f, -3f), Vec3(-1f, 0f, 1f).normalized(), false)
        assertTrue(right.angleDiff > 0)
        assertEquals(2, right.clockDirection)
        assertEquals(CoarseDirection.SLIGHT_RIGHT, right.coarseDirection)

        val left = nav.getDirections(Vec3.ZERO, yaw, Vec3(-3f, 0f, 0f), Vec3.X, false)
        assertEquals(9, left.clockDirection)
        assertEquals(CoarseDirection.LEFT, left.coarseDirection)

        val behind = nav.getDirections(Vec3.ZERO, yaw, Vec3(0f, 0f, 5f), Vec3(0f, 0f, -1f), false)
        assertEquals(6, behind.clockDirection)
    }

    @Test fun angleDiffWrapsAround() {
        val d = Navigation.angleDiff((PI - 0.1).toFloat(), (-PI + 0.1).toFloat())
        assertEquals(-0.2f, d, 1e-4f)
    }

    /**
     * Record an L route, then simulate a user retracing it by walking toward each keypoint.
     * They should hear directions, reach every keypoint and arrive at the start.
     */
    @Test fun simulatedRetraceArrivesAtStart() {
        val start = Vec3.ZERO
        val crumbs = walk(start, Vec3(0f, 0f, -6f), Vec3(4f, 0f, -6f), Vec3(4f, 0f, -10f))
        val end = crumbs.last()
        val follower = RouteFollower(crumbs, end)
        // the reverse route: (4,-10) -> (4,-6) -> (0,-6) -> (0,0); standing keypoint dropped
        assertEquals(3, follower.keypoints.size)

        var pos = end
        var t = 0L
        val events = ArrayList<NavEvent>()
        var guard = 0
        while (!follower.isComplete && guard++ < 10_000) {
            val target = follower.nextKeypoint!!
            val toTarget = (target - pos).planar
            val fwd = toTarget.normalized()
            val yaw = yawFromForward(fwd)
            events += follower.update(pos, yaw, t)
            if (toTarget.length > 0.05f) pos += fwd * minOf(0.06f, toTarget.length) // 1.2 m/s at 20 Hz
            t += 50
        }
        assertTrue("should finish", follower.isComplete)
        assertTrue(near(pos, start, 1.1f))
        assertEquals(2, events.count { it is NavEvent.KeypointReached })
        assertEquals(1, events.count { it is NavEvent.Arrived })
        assertTrue(events.any { it is NavEvent.OnTrackTick })
        val speech = events.filterIsInstance<NavEvent.Speak>().map { it.text }
        assertEquals("Continue straight and walk 4.0 meters", speech.first())
        assertTrue(speech.contains("You have arrived"))
        // walking straight at each keypoint should never trigger a correction
        assertTrue(speech.none { it.startsWith("Bear") })
    }

    @Test fun offTrackTriggersBearAnnouncementAfterGracePeriods() {
        val crumbs = walk(Vec3.ZERO, Vec3(0f, 0f, -8f))
        val follower = RouteFollower(crumbs, crumbs.last())
        val pos = crumbs.last()
        val yaw = yawFromForward(Vec3(1f, 0f, 0f))
        val all = ArrayList<NavEvent>()
        for (t in 0L..10_000L step 50) all += follower.update(pos, yaw, t)
        val bear = all.filterIsInstance<NavEvent.Speak>().filter { it.text.startsWith("Bear") }
        assertTrue("expected a correction", bear.isNotEmpty())
        // facing +X with the target at +Z means the target is to the right
        assertEquals("Bear right to face the route", bear.first().text)
    }

    @Test fun formatsDistance() {
        assertEquals("1 meter", RouteFollower.formatMeters(1.02f))
        assertEquals("3.4 meters", RouteFollower.formatMeters(3.44f))
        assertEquals("12 meters", RouteFollower.formatMeters(11.6f))
    }
}
