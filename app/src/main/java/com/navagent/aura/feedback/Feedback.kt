package com.navagent.aura.feedback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * Replaces Clew's AnnouncementManager (VoiceOver) and SoundEffectManager / haptics.
 * The glasses have no vibration motor, so Clew's "on track" haptic tick becomes a short beep.
 */
class Feedback(context: Context) : TextToSpeech.OnInitListener {
    private val tts = TextToSpeech(context.applicationContext, this)
    private var ttsReady = false
    private val pending = ArrayList<String>()
    private val tones = ToneGenerator(AudioManager.STREAM_MUSIC, 60)

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts.language = Locale.US
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            pending.forEach { speak(it) }
        } else {
            Log.e("AuraClew", "TextToSpeech init failed: $status")
        }
        pending.clear()
    }

    /** Like Clew, a new announcement interrupts the previous one. */
    fun speak(text: String) {
        Log.i("AuraClew", "SPEAK: $text")
        if (!ttsReady) { pending += text; return }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, text.hashCode().toString())
    }

    fun onTrackTick() { tones.startTone(ToneGenerator.TONE_PROP_BEEP, 40) }
    fun keypointReached() { tones.startTone(ToneGenerator.TONE_PROP_ACK, 150) }
    fun arrived() { tones.startTone(ToneGenerator.TONE_CDMA_CONFIRM, 400) }

    fun release() {
        tts.shutdown()
        tones.release()
    }
}
