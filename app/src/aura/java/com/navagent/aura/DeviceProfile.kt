package com.navagent.aura

/** XREAL Project Aura: color camera 0 is 1920x1080 16:9 (nominal 2.4 mm lens, ~67° wide). */
object DeviceProfile {
    const val NAME = "Aura"
    const val CAMERA_16_9 = true
    /** Preferred still size; null = highest the camera offers. */
    val CAPTURE_SIZE: android.util.Size? = null
    const val HFOV_DEG = 67
    const val VFOV_DEG = 38
    /** Speech input via OpenAI transcription instead of Android SpeechRecognizer. */
    const val CLOUD_SPEECH_INPUT = false
    /** Frame of logged map coordinates: compass = east/north are true directions. */
    const val POSE_FRAME = "session"
}
