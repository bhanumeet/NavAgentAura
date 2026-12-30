package com.navagent.aura.core

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * One instruction for a blind walker, as returned (structured) by the VLM.
 * turnDeg: negative = left, positive = right. The app speaks it in a fixed, specific format and
 * uses head tracking to confirm the turn and the distance walked.
 */
data class BlindStep(
    val action: String,
    val turnDeg: Float,
    val distanceM: Float,
    val target: String,
    val path: String,
    val hazard: String,
    val arrival: String,
    /** Short spoken cue from the wayfinding prompt ("walk 4m ahead"); when set, only it and [clue] are spoken. */
    val direction: String = "",
    val clue: String = "",
    /** The model's updated memory log, fed back into the next step. */
    val memoryLog: String = "",
) {
    val arrived get() = action.lowercase().contains("arrived")
    val needsTurn get() = abs(turnDeg) >= MIN_TURN_DEG

    fun spoken(): String {
        if (direction.isNotBlank()) {
            return listOf(direction, clue).map { speakable(it) }.filter { it.isNotEmpty() }.joinToString(". ")
        }
        val parts = ArrayList<String>()
        if (arrived) {
            parts += if (target.isNotBlank()) "Stop. You have arrived at the ${target.trim()}." else "Stop. You have arrived."
            if (arrival.isNotBlank()) parts += sentence(arrival)
            if (hazard.isNotBlank()) parts += "Caution: " + sentence(hazard, capitalize = false)
            return parts.joinToString(" ")
        }
        val a = abs(turnDeg)
        when {
            a >= 160 -> parts += "Turn around."
            needsTurn -> {
                val side = if (turnDeg > 0) "right" else "left"
                parts += "Turn $side to ${clock(turnDeg)} o'clock, about ${roundTo5(a)} degrees."
            }
        }
        if (distanceM > 0.2f) {
            val walk = if (needsTurn || a >= 160) "Then walk" else "Walk straight"
            val to = if (target.isNotBlank()) " to the ${target.trim()}" else ""
            parts += "$walk ${meters(distanceM)}$to."
        } else if (parts.isEmpty()) {
            parts += "Hold still."
        }
        if (path.isNotBlank()) parts += sentence(path)
        if (hazard.isNotBlank()) parts += "Caution: " + sentence(hazard, capitalize = false)
        return parts.joinToString(" ")
    }

    companion object {
        const val MIN_TURN_DEG = 10f

        /** 12 = straight ahead, 3 = right, 9 = left (same idea as Clew's clock directions). */
        fun clock(turnDeg: Float): Int {
            val n = (turnDeg / 30f).roundToInt()
            val c = ((n % 12) + 12) % 12
            return if (c == 0) 12 else c
        }

        /** "walk 4m ahead" -> "walk 4 meters ahead" so the voice doesn't read "4m" oddly. */
        fun speakable(s: String): String = s.trim().trimEnd('.')
            .replace(Regex("""\b1\s?m\b"""), "1 meter")
            .replace(Regex("""\b(\d+(?:\.\d+)?)\s?m\b"""), "$1 meters")

        fun roundTo5(deg: Float): Int = ((deg / 5f).roundToInt() * 5).coerceAtLeast(5)

        fun meters(m: Float): String {
            val half = (m * 2).roundToInt() / 2f
            val v = if (half < 0.5f) 0.5f else half
            val txt = if (v % 1f == 0f) v.toInt().toString() else v.toString()
            return if (v == 1f) "1 meter" else "$txt meters"
        }

        private fun sentence(s: String, capitalize: Boolean = true): String {
            val t = s.trim().let { if (capitalize) it.replaceFirstChar { c -> c.uppercase() } else it }
            return if (t.endsWith('.') || t.endsWith('!')) t else "$t."
        }
    }
}
