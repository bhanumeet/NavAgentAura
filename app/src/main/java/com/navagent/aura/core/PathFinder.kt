package com.navagent.aura.core

/**
 * Port of Clew's `PathFinder` (Clew/Misc/PathFinder.swift).
 *
 * Turns a dense list of breadcrumbs into "keypoints": the first crumb, the last crumb, and every
 * point where the path deviates from a straight line by more than [pathWidth]. The deviation is
 * measured in 3D perpendicular to the segment, so climbing stairs also produces keypoints.
 *
 * This is a recursive split (Ramer-Douglas-Peucker style), exactly like Clew's
 * `calculateKeypoints`: find the crumb farthest from the line first->last; if it is farther than
 * [pathWidth], it becomes a keypoint and both halves are processed again.
 */
object PathFinder {
    /** Clew uses 0.3 m for both haptic and voice modes. */
    const val DEFAULT_PATH_WIDTH = 0.3f

    fun keypoints(crumbs: List<Vec3>, pathWidth: Float = DEFAULT_PATH_WIDTH): List<Vec3> {
        require(crumbs.isNotEmpty()) { "Need at least one crumb" }
        if (crumbs.size == 1) return listOf(crumbs[0])
        val out = ArrayList<Vec3>()
        out.add(crumbs.first())
        split(crumbs, 0, crumbs.lastIndex, pathWidth, out)
        out.add(crumbs.last())
        return out
    }

    private fun split(c: List<Vec3>, start: Int, end: Int, pathWidth: Float, out: MutableList<Vec3>) {
        if (end - start < 2) return
        val first = c[start]
        val u = (c[end] - first).normalized()

        var maxDist = -1f
        var maxIdx = start
        for (i in start + 1 until end) {
            val d = c[i] - first
            // Distance perpendicular to the segment. Clew computes the same quantity by projecting
            // onto two normals; this form also handles a route that returns to its start
            // (u == ZERO), which made Clew's normalisation produce NaN.
            val perp = d - u * (d dot u)
            val dist = perp.length
            if (dist > maxDist) {
                maxDist = dist
                maxIdx = i
            }
        }

        if (maxDist > pathWidth) {
            split(c, start, maxIdx, pathWidth, out)
            out.add(c[maxIdx])
            split(c, maxIdx, end, pathWidth, out)
        }
    }
}
