package com.navagent.aura.feedback

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.navagent.aura.BuildConfig
import com.navagent.aura.DeviceProfile
import com.navagent.aura.core.NetTrace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

private const val TAG = "NavAgentAura"

/** Cloud TTS audio shared by every screen (the file cache also survives screen changes). */
private object Cache { val files = ConcurrentHashMap<String, File>() }

/**
 * TTS that can be awaited (NavAgent `speakAndWait`): the next photo isn't sent until speech ends.
 * Uses the on-device engine when there is one. The RayNeo X3 ships without any TTS engine, so
 * there it falls back to OpenAI text-to-speech (mp3, cached per phrase) played with MediaPlayer.
 */
class Speaker(context: Context, private val apiKey: String = BuildConfig.OPENAI_API_KEY) : TextToSpeech.OnInitListener {
    private val app = context.applicationContext
    /** true = on-device engine works; false = cloud voice. */
    private val ready = CompletableDeferred<Boolean>()
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val tones = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    // Last: with no engine installed (RayNeo X3) onInit runs inside this constructor call.
    private val tts = TextToSpeech(app, this)

    override fun onInit(status: Int) {
        var ok = status == TextToSpeech.SUCCESS && tts.engines.isNotEmpty()
        if (ok) {
            ok = tts.setLanguage(Locale.US) >= TextToSpeech.LANG_AVAILABLE
            tts.setSpeechRate(SPEECH_RATE)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String) = Unit
                override fun onDone(id: String) { waiting.remove(id)?.complete(Unit) }
                @Deprecated("deprecated in API") override fun onError(id: String) { waiting.remove(id)?.complete(Unit) }
                override fun onStop(id: String, interrupted: Boolean) { waiting.remove(id)?.complete(Unit) }
            })
        }
        Log.i(TAG, "TTS: " + if (ok) "on-device engine" else "no on-device engine (status=$status) -> OpenAI voice")
        ready.complete(ok)
    }

    /**
     * Speaks [text] and returns when it has finished (or was cut off).
     * Newest speech wins: anything still playing or waiting to play, from any screen, is dropped,
     * so phrases never overlap or pile up.
     */
    suspend fun speakAndWait(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val g = Voice.interrupt(this)
        Log.i(TAG, "SPEAK: $t")
        if (ready.await()) {
            val id = UUID.randomUUID().toString()
            val done = CompletableDeferred<Unit>()
            waiting[id] = done
            tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, id)
            withTimeoutOrNull(20_000) { done.await() }
        } else {
            val file = try { synth(t) } catch (e: Exception) {
                Log.e(TAG, "cloud TTS failed: ${e.message}"); return
            }
            Voice.play(g, file)
        }
    }

    /** Stops whatever is speaking now. */
    fun stop() {
        Voice.interrupt(this)
        tts.stop(); waiting.values.forEach { it.complete(Unit) }; waiting.clear()
    }

    /** NavAgent plays a system sound when a frame goes out ("beep = hold still"). */
    fun beep() { tones.startTone(ToneGenerator.TONE_PROP_BEEP, 120) }

    /** "You're facing the right way" confirmation. */
    fun chime() { tones.startTone(ToneGenerator.TONE_PROP_ACK, 200) }

    /** "Talk now" cue before the microphone opens. */
    fun listenCue() { tones.startTone(ToneGenerator.TONE_PROP_BEEP2, 150) }

    /** Fire-and-forget phrase; replaces anything currently speaking. */
    fun say(text: String) {
        scope.launch { speakAndWait(text) }
    }

    /** Fetch cloud audio ahead of time for phrases that must play instantly ("Stop."). */
    fun prefetch(vararg phrases: String) {
        scope.launch { if (!ready.await()) phrases.forEach { runCatching { synth(it) } } }
    }

    /** Only silences the shared voice if this screen was the last one to use it. */
    fun release() {
        if (Voice.owner === this) Voice.interrupt(null)
        tts.stop(); scope.cancel(); tts.shutdown(); tones.release()
    }

    // ------------------------------------------------------------------ cloud voice

    /** One audio channel for the whole app. Each new phrase bumps [gen]; stale phrases never play. */
    private object Voice {
        private val gen = AtomicLong()
        private val lock = Mutex()
        private var player: MediaPlayer? = null
        private var playing: CompletableDeferred<Unit>? = null
        @Volatile var owner: Speaker? = null

        fun interrupt(by: Speaker?): Long {
            owner = by
            val g = gen.incrementAndGet()
            val mp = player
            player = null
            runCatching { mp?.stop() }
            runCatching { mp?.release() }
            playing?.complete(Unit)
            playing = null
            return g
        }

        suspend fun play(g: Long, file: File) = lock.withLock {
            if (gen.get() != g) return@withLock
            val done = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) {
                if (gen.get() != g) { done.complete(Unit); return@withContext }
                try {
                    val mp = MediaPlayer().apply {
                        setAudioAttributes(AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        setDataSource(file.path)
                        setOnCompletionListener { done.complete(Unit) }
                        setOnErrorListener { _, _, _ -> done.complete(Unit); true }
                        prepare()
                        // 1.5x, pitch kept natural
                        runCatching { playbackParams = playbackParams.setSpeed(SPEECH_RATE).setPitch(1f) }
                        start()
                    }
                    player = mp; playing = done
                } catch (e: Exception) {
                    Log.e(TAG, "playback failed", e); done.complete(Unit)
                }
            }
            withTimeoutOrNull(45_000) { done.await() }
            withContext(Dispatchers.Main) {
                if (playing === done) { player?.release(); player = null; playing = null }
            }
        }
    }

    private suspend fun synth(text: String): File = withContext(Dispatchers.IO) {
        Cache.files[text]?.takeIf { it.exists() }?.let { return@withContext it }
        if (apiKey.isEmpty()) error("Missing OpenAI API key")
        var last: Exception? = null
        val trace = NetTrace.begin("voice")
        NetTrace.stage(trace, "making speech audio")
        for (model in TTS_MODELS) {
            try {
                val body = JSONObject().put("model", model).put("voice", TTS_VOICE).put("input", text).put("response_format", "mp3")
                if (model != "tts-1") body.put("instructions", "Calm, clear, unhurried navigation guidance for a blind walker.")
                val bytes = post("https://api.openai.com/v1/audio/speech", "application/json", body.toString().toByteArray())
                val f = File(app.cacheDir, "tts_${text.hashCode().toUInt()}_${text.length}.mp3")
                f.writeBytes(bytes)
                Cache.files[text] = f
                NetTrace.end(trace, true, "audio ${bytes.size / 1024} KB")
                return@withContext f
            } catch (e: Exception) {
                last = e
                Log.w(TAG, "TTS model $model failed: ${e.message}")
            }
        }
        NetTrace.end(trace, false, last?.let { it.message ?: it.javaClass.simpleName }?.take(60) ?: "failed")
        throw last ?: IllegalStateException("TTS failed")
    }

    private fun post(url: String, contentType: String, payload: ByteArray): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"; conn.connectTimeout = 20_000; conn.readTimeout = 30_000; conn.doOutput = true
            conn.setRequestProperty("Content-Type", contentType)
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code ${conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(300)}")
            return conn.inputStream.use { it.readBytes() }
        } finally { conn.disconnect() }
    }

    companion object {
        // tts-1 first: it returns audio sooner than gpt-4o-mini-tts.
        val TTS_MODELS = listOf("tts-1", "gpt-4o-mini-tts")
        /** 1.5x the earlier speed. */
        const val SPEECH_RATE = 1.5f
        const val TTS_VOICE = "alloy"
    }
}

/**
 * One-shot speech-to-text for map names and destinations.
 * Aura: Android SpeechRecognizer. RayNeo X3: SpeechRecognizer is unreliable there, so record the
 * microphone (stops after a pause) and transcribe with OpenAI.
 */
class Listener(private val context: Context, private val apiKey: String = BuildConfig.OPENAI_API_KEY) {
    private var recognizer: SpeechRecognizer? = null
    private var cloudJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val isListening get() = cloudJob?.isActive == true

    /**
     * [hint]: words the speaker is likely to say (place names, "exit", "elevator"...). Passed to the
     * transcription model as context so short words aren't misheard ("exit", not "eggzit").
     */
    fun listen(onPartial: (String) -> Unit, hint: String = DEFAULT_HINT, onResult: (String?) -> Unit) {
        if (DeviceProfile.CLOUD_SPEECH_INPUT || !SpeechRecognizer.isRecognitionAvailable(context)) {
            listenCloud(hint, onResult); return
        }
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(b: Bundle) {
                onResult(b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            }
            override fun onPartialResults(b: Bundle) {
                b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(onPartial)
            }
            override fun onError(error: Int) { Log.w(TAG, "speech error $error"); onResult(null) }
            override fun onReadyForSpeech(p: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(v: Float) = Unit
            override fun onBufferReceived(b: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(t: Int, p: Bundle?) = Unit
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        })
    }

    /** Ends cloud recording early (the recording so far is still transcribed). */
    fun finish() { stopRequested = true }

    @Volatile private var stopRequested = false

    private fun listenCloud(hint: String, onResult: (String?) -> Unit) {
        cloudJob?.cancel()
        stopRequested = false
        cloudJob = scope.launch {
            val text = try {
                // "Talk now" tone, then wait for it to end so it isn't recorded.
                runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 70).apply { startTone(ToneGenerator.TONE_PROP_BEEP2, 150) } }
                    .getOrNull()?.let { tg -> kotlinx.coroutines.delay(350); tg.release() }
                val mic = NetTrace.begin("mic")
                NetTrace.stage(mic, "listening")
                val pcm = try { withContext(Dispatchers.IO) { record() } } catch (e: Exception) {
                    NetTrace.end(mic, false, e.message ?: "mic error"); throw e
                }
                NetTrace.end(mic, pcm != null, if (pcm == null) "heard no speech" else "recorded %.1fs".format(Locale.US, pcm.size / 32_000.0))
                if (pcm == null) null else withContext(Dispatchers.IO) { transcribe(pcm, hint) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "cloud speech failed", e); null
            }
            Log.i(TAG, "heard: ${text ?: "(nothing)"}")
            onResult(text?.trim()?.trimEnd('.')?.ifEmpty { null })
        }
    }

    /**
     * 16 kHz mono PCM. The X3 microphone is very quiet (speech peaks ~1000-3000 of 32767, silence ~0-30),
     * so "speech" is judged against the measured noise floor, not a fixed level. Ends 1.6 s after the
     * voice stops, 7 s if nobody speaks, 15 s at most. Null if nobody spoke.
     */
    @SuppressLint("MissingPermission")
    private suspend fun record(): ByteArray? {
        val rate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate))
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); error("Microphone unavailable") }
        val out = ByteArrayOutputStream()
        val buf = ShortArray(rate / 10) // 100 ms
        val floorPeaks = ArrayList<Int>()
        var heard = false
        var quietMs = 0
        var totalMs = 0
        var loudest = 0
        rec.startRecording()
        try {
            while (kotlin.coroutines.coroutineContext.isActive && !stopRequested) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                var peak = 0
                for (i in 0 until n) { bb.putShort(buf[i]); peak = maxOf(peak, abs(buf[i].toInt())) }
                out.write(bb.array())
                totalMs += 100
                loudest = maxOf(loudest, peak)
                if (totalMs <= 300) { floorPeaks += peak; continue } // room noise before you start talking
                val floor = floorPeaks.sorted().let { it[it.size / 2] }
                val threshold = maxOf(SPEECH_MIN_PEAK, floor * 5)
                if (peak > threshold) { heard = true; quietMs = 0 } else quietMs += 100
                if (heard && quietMs >= 1_600) break
                if (!heard && totalMs >= 7_000) break
                if (totalMs >= 15_000) break
            }
        } finally {
            runCatching { rec.stop() }; rec.release()
        }
        Log.i(TAG, "mic: ${totalMs} ms, loudest=$loudest, floor=${floorPeaks.sorted().getOrNull(floorPeaks.size / 2)}, heard=$heard")
        if (!heard && !stopRequested) return null
        return normalize(out.toByteArray(), loudest)
    }

    /** Boost quiet recordings to a normal level (up to 12x) so the transcriber hears them clearly. */
    private fun normalize(pcm: ByteArray, loudest: Int): ByteArray {
        if (loudest <= 0) return pcm
        val gain = minOf(12f, 24_000f / loudest)
        if (gain <= 1.05f) return pcm
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val outB = ByteBuffer.allocate(pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        while (bb.remaining() >= 2) {
            val v = (bb.short * gain).toInt().coerceIn(-32768, 32767)
            outB.putShort(v.toShort())
        }
        return outB.array()
    }

    private fun transcribe(pcm: ByteArray, hint: String): String? {
        val trace = NetTrace.begin("transcribe")
        try {
            val t = transcribeTraced(pcm, hint, trace)
            NetTrace.end(trace, true, "“${t?.take(30)}”")
            return t
        } catch (e: Exception) {
            NetTrace.end(trace, false, (e.message ?: e.javaClass.simpleName).take(60)); throw e
        }
    }

    private fun transcribeTraced(pcm: ByteArray, hint: String, trace: Int): String? {
        val wav = wavOf(pcm, 16_000)
        NetTrace.stage(trace, "sending audio ${wav.size / 1024} KB")
        runCatching { File(context.cacheDir, "last_speech.wav").writeBytes(wav) } // for debugging mishearings
        var last: Exception? = null
        for (model in STT_MODELS) {
            try {
                val boundary = "----navagent" + UUID.randomUUID()
                val body = ByteArrayOutputStream()
                fun field(name: String, value: String) {
                    body.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
                }
                field("model", model)
                field("language", "en")
                if (hint.isNotBlank()) field("prompt", hint)
                body.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
                body.write(wav)
                body.write("\r\n--$boundary--\r\n".toByteArray())
                val conn = URL("https://api.openai.com/v1/audio/transcriptions").openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "POST"; conn.connectTimeout = 20_000; conn.readTimeout = 30_000; conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    conn.setRequestProperty("Authorization", "Bearer $apiKey")
                    conn.outputStream.use { it.write(body.toByteArray()) }
                    NetTrace.stage(trace, "sent · waiting for text ($model)")
                    val code = conn.responseCode
                    if (code !in 200..299) error("HTTP $code ${conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(300)}")
                    val text = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optString("text")
                    Log.i(TAG, "STT [$model]: $text")
                    return text
                } finally { conn.disconnect() }
            } catch (e: Exception) {
                last = e; Log.w(TAG, "STT model $model failed: ${e.message}")
            }
        }
        throw last ?: IllegalStateException("transcription failed")
    }

    private fun wavOf(pcm: ByteArray, rate: Int): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1); h.putInt(rate); h.putInt(rate * 2)
        h.putShort(2); h.putShort(16); h.put("data".toByteArray()); h.putInt(pcm.size)
        return h.array() + pcm
    }

    fun release() { recognizer?.destroy(); recognizer = null; cloudJob?.cancel(); scope.cancel() }

    companion object {
        val STT_MODELS = listOf("gpt-4o-transcribe", "gpt-4o-mini-transcribe", "whisper-1")
        const val DEFAULT_HINT = "A blind person wearing navigation glasses says a short place to walk to inside a building, " +
            "for example: exit, the exit, main entrance, front door, elevator, stairs, restroom, bathroom, " +
            "kitchen, lobby, reception, office, conference room, room 210, my desk, water fountain, cafeteria."
        const val NAME_HINT = "A person says a short name for an indoor map, for example: office, lab, home, " +
            "second floor, library, kitchen, building entrance."
        /** Lowest peak that counts as voice, whatever the noise floor. */
        const val SPEECH_MIN_PEAK = 200
    }
}
