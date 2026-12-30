package com.navagent.aura.core

import org.junit.Assert.assertEquals
import org.junit.Test

class BlindStepTest {
    private fun step(action: String = "turn_and_walk", turn: Float = 0f, dist: Float = 0f, target: String = "", path: String = "", hazard: String = "", arrival: String = "") =
        BlindStep(action, turn, dist, target, path, hazard, arrival)

    @Test fun clockDirections() {
        assertEquals(12, BlindStep.clock(0f))
        assertEquals(1, BlindStep.clock(30f))
        assertEquals(3, BlindStep.clock(90f))
        assertEquals(9, BlindStep.clock(-90f))
        assertEquals(11, BlindStep.clock(-30f))
        assertEquals(6, BlindStep.clock(180f))
    }

    @Test fun turnThenWalkIsSpecific() {
        val s = step(turn = 43f, dist = 4.2f, target = "open door", path = "door threshold underfoot", hazard = "chair on your left at 2 m")
        assertEquals(
            "Turn right to 1 o'clock, about 45 degrees. Then walk 4 meters to the open door. Door threshold underfoot. Caution: chair on your left at 2 m.",
            s.spoken(),
        )
    }

    @Test fun straightWalk() {
        assertEquals("Walk straight 2.5 meters to the end of corridor. Wall on your right to trail.",
            step(action = "walk", turn = 3f, dist = 2.6f, target = "end of corridor", path = "wall on your right to trail").spoken())
    }

    @Test fun leftAndAround() {
        assertEquals("Turn left to 9 o'clock, about 90 degrees. Then walk 1 meter.", step(turn = -88f, dist = 1.1f).spoken())
        assertEquals("Turn around. Then walk 3 meters.", step(turn = 175f, dist = 3f).spoken())
    }

    @Test fun arrival() {
        assertEquals("Stop. You have arrived at the elevator. Call button on the right side at waist height.",
            step(action = "stop_arrived", target = "elevator", arrival = "call button on the right side at waist height").spoken())
    }

    @Test fun shortCueIsAllThatIsSpoken() {
        val s = BlindStep("walk", 0f, 4f, "long target text", "long path text", "long hazard", "", direction = "walk 4m ahead", clue = "door on left")
        assertEquals("walk 4 meters ahead. door on left", s.spoken())
        val t = BlindStep("turn", -90f, 1f, "", "", "", "", direction = "turn left 1m.", clue = "")
        assertEquals("turn left 1 meter", t.spoken())
        assertEquals("go right 2.5 meters", BlindStep.speakable("go right 2.5m"))
        assertEquals("stop, turn around", BlindStep.speakable("stop, turn around"))
    }
}
