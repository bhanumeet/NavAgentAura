package com.navagent.aura.core

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI

class MapAlignmentTest {
    private fun close(a: Vec3, b: Vec3) {
        assertEquals(a.x, b.x, 1e-4f); assertEquals(a.y, b.y, 1e-4f); assertEquals(a.z, b.z, 1e-4f)
    }

    @Test fun yawConventionMatchesForward() {
        assertEquals(0f, YawPose.yawOfForward(Vec3(0f, 0f, -1f)), 1e-6f)
        val yaw = YawPose.yawOfForward(Vec3(-1f, 0f, 0f)) // facing -X = turned left
        close(Vec3(0f, 0f, -1f).rotateY(yaw), Vec3(-1f, 0f, 0f))
    }

    @Test fun recoversRigidTransformBetweenSessions() {
        // Current session = map session rotated 70 deg and shifted.
        val theta = (70 * PI / 180).toFloat()
        val shift = Vec3(3f, 0.2f, -5f)
        fun toNow(p: Vec3) = p.rotateY(theta) + shift

        val anchorMap = YawPose(Vec3(1f, 0f, -2f), 0.3f)
        val anchorNow = YawPose(toNow(anchorMap.position), anchorMap.yaw + theta)
        val a = MapAlignment.fromAnchor(anchorMap, anchorNow)

        val headMap = Vec3(4f, 1.6f, -7f)
        close(a.nowToMap(toNow(headMap)), headMap)
        close(a.mapToNow(headMap), toNow(headMap))

        // A forward direction measured now maps back to the map-frame direction.
        val fwdMap = Vec3(0.6f, 0f, -0.8f)
        close(a.directionNowToMap(fwdMap.rotateY(theta)), fwdMap)
    }
}
