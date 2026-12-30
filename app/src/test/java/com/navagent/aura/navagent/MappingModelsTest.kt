package com.navagent.aura.navagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MappingModelsTest {
    private val reply = """
        transition: no
        place: Room 214
        texts: 214, EXIT, Kitchenette
        objects: elevator@8@ahead, meeting room door@4@left, water fountain@2.5m@right
        decision: junction
        hazard: none
        scene_note: An office corridor with carpet. An elevator (~8 m) stands ahead.
    """.trimIndent()

    @Test fun parsesNavAgentFieldLines() {
        val look = MappingLook.parse(reply)
        assertEquals("Room 214", look.place)
        assertEquals(listOf("214", "EXIT", "Kitchenette"), look.texts)
        assertEquals(3, look.objects.size)
        assertEquals(MappedObject("water fountain", 2.5, "right"), look.objects[2])
        assertEquals("junction", look.decision)
        assertEquals("none", look.hazard)
        assertTrue(look.sceneNote.startsWith("An office corridor"))
        assertEquals("elevator@8.0@ahead; meeting room door@4.0@left; water fountain@2.5@right", look.features.objects)
    }

    @Test fun parsesFieldsWithoutNewlines() {
        val look = MappingLook.parse("place: Lobby texts: none objects: desk@3@left decision: continue hazard: none scene_note: A lobby.")
        assertEquals("Lobby", look.place)
        assertEquals("desk", look.objects.single().name)
        assertEquals("A lobby.", look.sceneNote)
    }

    @Test fun freeformFallsBackToSceneNote() {
        val look = MappingLook.parse("Just a hallway\nwith   doors")
        assertEquals("Just a hallway with doors", look.sceneNote)
        assertEquals("continue", look.decision)
    }

    @Test fun csvRowMatchesNavAgentFormat() {
        val pose = CameraPose(1.23456, -2.5, 0.1, -90.0, -5.5, 1.0, isTracking = true)
        val row = MappingLogEntry("000001.jpg", pose, MappingLook.parse(reply).features, 0).csvRow
        assertTrue(row.startsWith("000001.jpg,1.2346,-2.5000,0.1000,-90.00,-5.50,1.00,,,,\"Room 214\",\"214, EXIT, Kitchenette\","))
        assertEquals(16, MappingLogEntry.CSV_HEADER.split(',').size)
    }

    @Test fun poseCaptionMatchesNavAgent() {
        val pose = CameraPose(1.0, 2.0, 0.5, 45.0, -10.0, 0.0, isTracking = true)
        val frame = if (com.navagent.aura.DeviceProfile.POSE_FRAME == "compass")
            "(compass frame: heading from magnetometer, position from step counting)" else "(session frame, not compass)"
        assertEquals("AR pose x=1.00 z=-2.00 up=0.50 yaw=45 pitch=-10 $frame", pose.caption())
    }

    @Test fun environmentFromClassification() {
        assertEquals(EnvironmentKind.TRAIN_STATION, EnvironmentKind.fromClassification("train_station"))
        assertEquals(EnvironmentKind.UNKNOWN, EnvironmentKind.fromClassification("castle"))
    }
}
