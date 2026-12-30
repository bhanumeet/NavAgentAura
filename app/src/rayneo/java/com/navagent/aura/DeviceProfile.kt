package com.navagent.aura

/**
 * RayNeo X3 Pro: camera 0 is the RGB camera, 4032x3024 4:3 sensor, 4.03 x 3.02 mm, 1.9 mm lens
 * (HAL values). The sensor is mounted rotated 90° (SENSOR_ORIENTATION 90), so upright stills are
 * PORTRAIT 1440x1920: about 77° wide x 93° tall. The whole frame is kept and sent to the model.
 */
object DeviceProfile {
    const val NAME = "RayNeo X3"
    const val CAMERA_16_9 = false
    val CAPTURE_SIZE: android.util.Size? = android.util.Size(1920, 1440)
    const val HFOV_DEG = 77
    const val VFOV_DEG = 93
    /** Speech input via OpenAI transcription instead of Android SpeechRecognizer. */
    const val CLOUD_SPEECH_INPUT = true
    /** Frame of logged map coordinates: compass = east/north are true directions. */
    const val POSE_FRAME = "compass"
}
