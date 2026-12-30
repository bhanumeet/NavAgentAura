package com.navagent.aura.rayneo

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.navagent.aura.BuildConfig
import com.navagent.aura.core.BlindStep
import com.navagent.aura.core.Navigation
import com.navagent.aura.core.Vec3
import com.navagent.aura.core.yawFromForward
import com.navagent.aura.feedback.Listener
import com.navagent.aura.map.CameraCapture
import com.navagent.aura.map.ImuRecorder
import com.navagent.aura.map.toCameraPose
import com.navagent.aura.navagent.CameraPose
import com.navagent.aura.navagent.NavigationLog
import com.navagent.aura.navagent.NavigationLogEntry
import com.navagent.aura.navagent.OpenAIMappingClient
import com.navagent.aura.navagent.Prompts
import com.navagent.aura.unmapped.LiveMapLog
import com.navagent.aura.xr.HeadSample
import com.navagent.aura.xr.HeadTracker
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Navigate without map on the glasses (port of the Aura UnmappedNavigateActivity):
 * say where to go -> every 7 s: beep (stop, hold still), photo, Terra gives a specific blind-walker
 * step (turn degrees + metres + cues), spoken. Chime = facing the right way, "Stop" = walked far
 * enough (compass + step counting). Every photo is described and logged as a new map.
 *
 * Temple while guiding: tap = repeat the last instruction, double tap = stop.
 */
class UnmappedGlassActivity : GlassActivity() {
    private enum class Phase { ASK, GUIDING }
    private var phase = Phase.ASK

    private lateinit var tracker: HeadTracker
    private lateinit var camera: CameraCapture
    private lateinit var imu: ImuRecorder
    private lateinit var listener: Listener
    private lateinit var prompts: Prompts
    private lateinit var client: OpenAIMappingClient

    private var question = ""
    private var nextStep = ""
    private var isGuiding = false
    private var arrived = false
    /** The model's own running memory, carried between steps of one guidance session. */
    private var memoryLog = ""
    private var loopJob: Job? = null
    private var mapJob: Job? = null
    private var assistJob: Job? = null
    private var map: LiveMapLog? = null
    private var navLog: NavigationLog? = null
    private var pastLogs = ""
    private var lastResult = ""

    private var statusView: TextView? = null
    private var stepView: TextView? = null
    private var hudView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tracker = HeadTracker(this).also { it.start() }
        camera = CameraCapture(this).also { it.start(this, null) }
        imu = ImuRecorder(this).also { it.start() }
        listener = Listener(this)
        prompts = Prompts(this)
        client = OpenAIMappingClient(BuildConfig.OPENAI_API_KEY, prompts)
        speaker.prefetch("Stop.")
        showAsk()
        lifecycleScope.launch {
            speaker.speakAndWait("Navigate without map. Tap, then say where you want to go.")
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val s = tracker.latest.value
                    if (isGuiding && s != null) map?.noteHead(s)
                    if (phase == Phase.GUIDING && s != null) {
                        val p = s.toCameraPose()
                        hudView?.text = "heading %.0f° · steps %d · x %.1f z %.1f\nmap rows %d · described %d".format(
                            Locale.US, p.headingDeg, tracker.steps, p.eastM, -p.northM, map?.frameCount ?: 0, map?.described ?: 0)
                    }
                    delay(150)
                }
            }
        }
    }

    override fun onDestroy() {
        stopGuidance("Stopped")
        camera.stop(); imu.stop(); listener.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ input

    override fun onGesture(g: Gesture) {
        if (phase == Phase.GUIDING) {
            when (g) {
                Gesture.TAP -> if (nextStep.isNotEmpty()) speaker.say(nextStep)
                Gesture.DOUBLE_TAP -> { stopGuidance("Stopped"); speaker.say("Stopped."); showAsk() }
                else -> Unit
            }
            return
        }
        super.onGesture(g)
    }

    // ------------------------------------------------------------------ screens

    private fun showAsk() {
        phase = Phase.ASK
        show({
            title("Navigate without map")
            body(if (question.isEmpty()) "Where to? (not set)" else "Going to: “$question”", 20f, YELLOW).also { statusView = it }
            if (lastResult.isNotEmpty()) body(lastResult, 15f, GREEN)
            item("Say where to go") { askDestination() }
            item(if (question.isEmpty()) "Start" else "Start guidance", speech = "Start guidance") { startGuidance() }
                .enabled = question.isNotEmpty()
            item("Back") { finish() }
            spacer()
            hint("Every 7 s: beep = stop and hold still · tap = repeat · double-tap = stop")
        }, initialFocus = if (question.isEmpty()) 0 else 1)
    }

    private fun askDestination() {
        statusView?.text = "Listening… say where to go"
        lifecycleScope.launch {
            speaker.speakAndWait("Where do you want to go?")
            listener.listen({}) { text ->
                if (text.isNullOrBlank()) {
                    statusView?.text = "Didn't catch that — tap to try again"
                    speaker.say("I didn't catch that. Tap to try again.")
                } else {
                    question = text
                    showAsk()
                    speaker.say("Going to $text. Tap to start.")
                }
            }
        }
    }

    private fun showGuiding() {
        phase = Phase.GUIDING
        show({
            title("To: $question")
            stepView = body("", 22f, YELLOW).apply { maxLines = 6 }
            statusView = body("Starting…", 16f)
            hudView = mono()
            spacer()
            hint("tap = repeat · double-tap = stop")
        })
    }

    // ------------------------------------------------------------------ guidance

    private fun startGuidance() {
        if (tracker.latest.value == null) { statusView?.text = "Waiting for head tracking…"; return }
        val m = LiveMapLog(this)
        map = m
        navLog = NavigationLog(this, m.name)
        pastLogs = LiveMapLog.pastObservations(this, question, exclude = m.name)
        nextStep = ""; memoryLog = ""; arrived = false; lastResult = ""
        tracker.resetPosition()
        isGuiding = true
        showGuiding()
        statusView?.text = "Beep every ${INTERVAL_MS / 1000}s = stop and hold still" + if (pastLogs.isNotEmpty()) " · using earlier maps" else ""
        Log.i(TAG, "unmapped start '$question' -> map ${m.name}; earlier rows: ${pastLogs.lines().size}")
        loopJob?.cancel()
        loopJob = lifecycleScope.launch { runLoop() }
    }

    private fun stopGuidance(status: String) {
        assistJob?.cancel(); assistJob = null
        loopJob?.cancel(); loopJob = null
        speaker.stop()
        val wasGuiding = isGuiding
        isGuiding = false
        map?.flush()
        if (wasGuiding) {
            val m = map
            lastResult = if (m != null && m.frameCount > 0) "$status · saved as “${m.name}” (${m.frameCount} rows)" else status
        }
    }

    private suspend fun runLoop() {
        while (isGuiding && !arrived) {
            val cycleStart = SystemClock.elapsedRealtime()
            when (val outcome = ask()) {
                "ok" -> {
                    val remaining = INTERVAL_MS - (SystemClock.elapsedRealtime() - cycleStart)
                    if (remaining > 50) { statusView?.text = "Next photo in ${(remaining + 500) / 1000}s"; delay(remaining) }
                }
                "arrived" -> return
                "tracking" -> { statusView?.text = "Waiting for head tracking…"; delay(350) }
                else -> { statusView?.text = outcome; delay(1000) }
            }
        }
    }

    private suspend fun ask(): String {
        if (!isGuiding || arrived) return "Stopped"
        val head = tracker.latest.value ?: return "tracking"
        val pose = head.toCameraPose()
        val imuNow = imu.snapshot()
        assistJob?.cancel()
        speaker.beep()
        statusView?.text = "Beep · looking… hold still"
        val previous = nextStep
        val started = SystemClock.elapsedRealtime()
        return try {
            val image = camera.takePicture()
            val photo = map!!.savePhoto(image, head, imuNow)
            // Speak the cue the moment it streams in; the analysis/memory part arrives afterwards.
            var earlyText = ""
            var earlySpeech: Job? = null
            val (r, step) = client.nextUnmappedNavigationStep(
                question, prompts.locationBlockAR(pose), image, previous,
                sessionLog = map?.sessionCsv(), pastLogs = pastLogs, memoryLog = memoryLog,
                onCue = { cue ->
                    earlyText = cue
                    earlySpeech = lifecycleScope.launch {
                        if (!isGuiding) return@launch
                        stepView?.text = cue
                        Log.i(TAG, "early cue after %.1fs".format(Locale.US, (SystemClock.elapsedRealtime() - started) / 1000.0))
                        speaker.speakAndWait(cue)
                    }
                },
            )
            beginMapSnap(image, pose, photo) // after the step, so it doesn't share the uplink with it
            if (!isGuiding) return "Stopped"
            if (step.memoryLog.isNotEmpty()) memoryLog = step.memoryLog
            val spoken = step.spoken()
            val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
            nextStep = spoken
            stepView?.text = spoken
            map?.attachReply(photo, "step_reply", r.reply.trim())
            log("unmapped_step", pose, previous, r.prompt, r.reply.trim(), seconds)
            if (step.arrived) {
                arrived = true
                if (earlyText == spoken) earlySpeech?.join() else speaker.speakAndWait(spoken)
                stopGuidance("Arrived")
                showAsk()
                "arrived"
            } else {
                statusView?.text = "Terra %.1fs · speaking…".format(Locale.US, seconds)
                if (earlyText == spoken) earlySpeech?.join() else speaker.speakAndWait(spoken)
                startAssist(step, head)
                "ok"
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "unmapped step failed", e)
            log("unmapped_step_error", pose, previous, "", e.message ?: e.toString(), null)
            e.message ?: "Step failed"
        }
    }

    /** Chime when facing the commanded direction (±15°), then "Stop" after the commanded steps. */
    private fun startAssist(step: BlindStep, atPhoto: HeadSample) {
        assistJob?.cancel()
        val startYaw = yawFromForward(atPhoto.forward)
        val targetYaw = startYaw - Math.toRadians(step.turnDeg.toDouble()).toFloat() // right turn lowers yaw
        assistJob = lifecycleScope.launch {
            var turned = !step.needsTurn
            var walkFrom: Vec3? = if (turned) tracker.latest.value?.position else null
            while (isGuiding) {
                val s = tracker.latest.value
                if (s != null) {
                    if (!turned) {
                        val off = Navigation.angleDiff(yawFromForward(s.forward), targetYaw)
                        if (abs(Math.toDegrees(off.toDouble())) <= TURN_TOLERANCE_DEG) {
                            turned = true; walkFrom = s.position
                            speaker.chime()
                        }
                    } else if (step.distanceM > 0.2f && walkFrom != null) {
                        if ((s.position - walkFrom).planar.length >= step.distanceM) {
                            speaker.say("Stop.")
                            return@launch
                        }
                    } else return@launch
                }
                delay(100)
            }
        }
    }

    private fun beginMapSnap(image: android.graphics.Bitmap, pose: CameraPose, photo: File) {
        if (mapJob?.isActive == true) return
        mapJob = lifecycleScope.launch {
            try {
                val (look, prompt, raw) = client.describeUnmappedMappingSnap(image, pose)
                map?.appendVision(look, pose, photo)
                map?.attachReply(photo, "map_reply", raw)
                log("map_frame", pose, "", prompt, raw, null)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "map frame failed", e)
                log("map_frame_error", pose, "", "", e.message ?: e.toString(), null)
            }
        }
    }

    private fun log(event: String, pose: CameraPose, previous: String, prompt: String, response: String, latency: Double?) {
        navLog?.append(NavigationLogEntry(0, System.currentTimeMillis(), event, "gpt-6.1-terra", pose, question, question,
            map?.name ?: "", previous, prompt, response, latency, true))
    }

    companion object {
        const val INTERVAL_MS = 7_000L
        /** Compass heading is noisier than SLAM, so allow a little more than the Aura's 10°. */
        const val TURN_TOLERANCE_DEG = 15.0
    }
}
