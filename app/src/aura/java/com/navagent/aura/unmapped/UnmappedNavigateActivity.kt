package com.navagent.aura.unmapped

import android.Manifest
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.navagent.aura.BuildConfig
import com.navagent.aura.feedback.Listener
import com.navagent.aura.feedback.Speaker
import com.navagent.aura.map.CameraCapture
import com.navagent.aura.map.ImuRecorder
import com.navagent.aura.map.toCameraPose
import com.navagent.aura.navagent.CameraPose
import com.navagent.aura.navagent.NavigationLog
import com.navagent.aura.navagent.NavigationLogEntry
import com.navagent.aura.navagent.OpenAIMappingClient
import com.navagent.aura.navagent.Prompts
import com.navagent.aura.xr.HeadTracker
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * Port of NavAgentTester "Navigate without map" (UnmappedNavigateModeViewModel):
 *  - user says/types where to go, presses Start
 *  - every 7 s: beep (= stop and hold still), snap, Terra gives a <5-word step from the photo,
 *    spoken; the next photo waits for speech to finish
 *  - the same photo is described with the mapping prompt in parallel and logged into a new map
 *    (CSV + photos + pose + IMU), so this walk becomes a saved map
 *  - Aura addition: this walk's log and matching rows from earlier maps are given to Terra, so it
 *    can steer toward a place that has been seen before.
 */
class UnmappedNavigateActivity : ComponentActivity() {
    private lateinit var tracker: HeadTracker
    private lateinit var camera: CameraCapture
    private lateinit var imu: ImuRecorder
    private lateinit var speaker: Speaker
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
    private var map: LiveMapLog? = null
    private var navLog: NavigationLog? = null
    private var pastLogs = ""

    private lateinit var preview: PreviewView
    private lateinit var questionField: EditText
    private lateinit var startButton: Button
    private lateinit var stepView: TextView
    private lateinit var statusView: TextView
    private lateinit var hudView: TextView

    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            tracker.start()
            camera.start(this, preview)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tracker = HeadTracker(this)
        camera = CameraCapture(this)
        imu = ImuRecorder(this).also { it.start() }
        speaker = Speaker(this)
        listener = Listener(this)
        prompts = Prompts(this)
        client = OpenAIMappingClient(BuildConfig.OPENAI_API_KEY, prompts)
        buildUi()
        permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, "android.permission.HEAD_TRACKING"))

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val s = tracker.latest.value
                    if (isGuiding && s != null) map?.noteHead(s)
                    hudView.text = if (s == null) tracker.status.value else {
                        val p = s.toCameraPose()
                        "%s  x %.2f  z %.2f  yaw %.0f°\nmap rows %d · described %d".format(
                            Locale.US, if (s.tracking) "TRACKING" else "NOT TRACKING", p.eastM, -p.northM, p.headingDeg,
                            map?.frameCount ?: 0, map?.described ?: 0)
                    }
                    delay(100)
                }
            }
        }
    }

    override fun onDestroy() {
        stopGuidance("Stopped")
        camera.stop(); imu.stop(); speaker.release(); listener.release()
        super.onDestroy()
    }

    private fun livePose(): Pair<CameraPose, com.navagent.aura.xr.HeadSample>? {
        val s = tracker.latest.value ?: return null
        if (!s.tracking) return null
        return s.toCameraPose() to s
    }

    // ------------------------------------------------------------------ guidance

    private fun startGuidance() {
        question = questionField.text.toString().trim()
        if (question.isEmpty()) { questionField.error = "Where do you want to go?"; return }
        if (livePose() == null) { statusView.text = "Waiting for AR tracking…"; return }
        val m = LiveMapLog(this)
        map = m
        navLog = NavigationLog(this, m.name)
        pastLogs = LiveMapLog.pastObservations(this, question, exclude = m.name)
        nextStep = ""; memoryLog = ""; arrived = false
        isGuiding = true
        startButton.text = "Stop"
        stepView.text = ""
        statusView.text = "Auto snap every ${INTERVAL_MS / 1000}s — beep = hold still" +
            if (pastLogs.isNotEmpty()) " · using earlier maps" else ""
        Log.i(TAG, "unmapped start '$question' -> map ${m.name}; earlier rows: ${pastLogs.lines().size}")
        loopJob?.cancel()
        loopJob = lifecycleScope.launch { runLoop() }
    }

    /**
     * Turn + distance assist from head tracking: chime when facing the commanded direction (±10°),
     * then "Stop" once the commanded metres are walked. Cancelled at the next beep.
     */
    private var assistJob: Job? = null
    private fun startAssist(step: com.navagent.aura.core.BlindStep, atPhoto: com.navagent.aura.xr.HeadSample) {
        assistJob?.cancel()
        val startYaw = com.navagent.aura.core.yawFromForward(atPhoto.forward)
        // Clew yaw convention: turning right decreases yaw.
        val targetYaw = startYaw - Math.toRadians(step.turnDeg.toDouble()).toFloat()
        assistJob = lifecycleScope.launch {
            var turned = !step.needsTurn
            var walkFrom: com.navagent.aura.core.Vec3? = if (turned) tracker.latest.value?.position else null
            while (isGuiding) {
                val s = tracker.latest.value
                if (s != null && s.tracking) {
                    if (!turned) {
                        val off = com.navagent.aura.core.Navigation.angleDiff(com.navagent.aura.core.yawFromForward(s.forward), targetYaw)
                        if (kotlin.math.abs(Math.toDegrees(off.toDouble())) <= TURN_TOLERANCE_DEG) {
                            turned = true
                            walkFrom = s.position
                            speaker.chime()
                            Log.i(TAG, "assist: facing target (${step.turnDeg}°)")
                        }
                    } else if (step.distanceM > 0.2f && walkFrom != null) {
                        if ((s.position - walkFrom).planar.length >= step.distanceM) {
                            speaker.say("Stop.")
                            Log.i(TAG, "assist: walked ${step.distanceM} m")
                            return@launch
                        }
                    } else return@launch
                }
                delay(100)
            }
        }
    }

    private fun stopGuidance(status: String) {
        assistJob?.cancel(); assistJob = null
        loopJob?.cancel(); loopJob = null
        speaker.stop()
        val wasGuiding = isGuiding
        isGuiding = false
        if (::startButton.isInitialized) startButton.text = "Start"
        map?.flush()
        if (wasGuiding && ::statusView.isInitialized) {
            val m = map
            statusView.text = if (m != null && m.frameCount > 0) "$status · map saved as “${m.name}” · ${m.frameCount} rows" else status
        }
    }

    private suspend fun runLoop() {
        while (isGuiding && !arrived) {
            val cycleStart = SystemClock.elapsedRealtime()
            when (val outcome = ask()) {
                "ok" -> {
                    val remaining = INTERVAL_MS - (SystemClock.elapsedRealtime() - cycleStart)
                    if (remaining > 50) { statusView.text = "Next photo in ${(remaining + 500) / 1000}s · map ${map?.frameCount ?: 0}"; delay(remaining) }
                }
                "arrived" -> return
                "tracking" -> { statusView.text = "Waiting for AR tracking…"; delay(350) }
                else -> { statusView.text = outcome; delay(1000) }
            }
        }
    }

    private suspend fun ask(): String {
        if (!isGuiding || arrived) return "Stopped"
        val (pose, head) = livePose() ?: return "tracking"
        val imuNow = imu.snapshot()
        assistJob?.cancel()
        speaker.beep()                                   // beep = stop and hold still
        statusView.text = "Beep · 6.1 Terra looking… hold still"
        val previous = nextStep
        val started = SystemClock.elapsedRealtime()
        return try {
            val image = camera.takePicture()
            val photo = map!!.savePhoto(image, head, imuNow)
            beginMapSnap(image, pose, photo)              // describe for the log, in parallel

            val (r, step) = client.nextUnmappedNavigationStep(
                question, prompts.locationBlockAR(pose), image, previous,
                sessionLog = map?.sessionCsv(), pastLogs = pastLogs, memoryLog = memoryLog,
            )
            if (!isGuiding) return "Stopped"
            if (step.memoryLog.isNotEmpty()) memoryLog = step.memoryLog
            val spoken = step.spoken()
            val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
            nextStep = spoken
            stepView.text = spoken
            map?.attachReply(photo, "step_reply", r.reply.trim())
            log("unmapped_step", pose, previous, r.prompt, r.reply.trim(), seconds)

            if (step.arrived) {
                arrived = true
                speaker.speakAndWait(spoken)
                stopGuidance("Arrived · ${fmt(seconds)}")
                "arrived"
            } else {
                statusView.text = "6.1 Terra · ${fmt(seconds)} · speaking…"
                speaker.speakAndWait(spoken)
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

    /** NavAgent beginMapSnap: describe runs beside the step call and doesn't delay the next photo. */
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

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun styled(b: Button, bg: Int, fg: Int) = b.apply {
            textSize = 22f; isAllCaps = false; setTextColor(fg)
            background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(18).toFloat() }
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(16), dp(16), dp(16), dp(16)); setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
        row.addView(preview, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, 0, 0) }
        side.addView(TextView(this).apply { text = "Navigate without map"; textSize = 30f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
        side.addView(TextView(this).apply {
            text = "Say or type where to go. Every 7 s you'll hear a beep — stop, hold still, and wait for the next instruction. A chime means you're facing the right way; “Stop” means you've walked far enough."
            textSize = 17f; setTextColor(Color.rgb(200, 200, 200)); setPadding(0, dp(4), 0, dp(10))
        })
        val qRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        questionField = EditText(this).apply {
            hint = "Where to? (e.g. the elevator)"; textSize = 22f; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_DONE
            background = GradientDrawable().apply { setColor(Color.rgb(40, 40, 40)); cornerRadius = dp(14).toFloat() }
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        qRow.addView(questionField, LinearLayout.LayoutParams(0, dp(72), 1f))
        qRow.addView(styled(Button(this), Color.rgb(60, 60, 60), Color.WHITE).apply {
            text = "🎤"
            setOnClickListener {
                questionField.hint = "Listening…"
                listener.listen({ questionField.setText(it) }) { t -> questionField.hint = "Where to?"; if (t != null) questionField.setText(t) }
            }
        }, LinearLayout.LayoutParams(dp(96), dp(72)).apply { leftMargin = dp(10) })
        side.addView(qRow)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        startButton = styled(Button(this), YELLOW, Color.BLACK).apply {
            text = "Start"
            setOnClickListener { if (isGuiding) stopGuidance("Stopped") else startGuidance() }
        }
        buttons.addView(startButton, LinearLayout.LayoutParams(0, dp(80), 1f).apply { rightMargin = dp(10) })
        buttons.addView(styled(Button(this), Color.rgb(60, 60, 60), Color.WHITE).apply {
            text = "Home"; setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(0, dp(80), 1f))
        side.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

        stepView = TextView(this).apply { textSize = 26f; setTextColor(YELLOW); typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(16), 0, dp(8)) }
        side.addView(stepView)
        statusView = TextView(this).apply { textSize = 16f; setTextColor(Color.rgb(200, 200, 200)); text = "Point the camera, enter where to go, then start" }
        side.addView(statusView)
        hudView = TextView(this).apply { textSize = 14f; setTextColor(Color.rgb(150, 150, 150)); typeface = Typeface.MONOSPACE; setPadding(0, dp(8), 0, 0) }
        side.addView(hudView)

        row.addView(side, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        setContentView(FrameLayout(this).apply { setBackgroundColor(Color.BLACK); addView(row) })
    }

    private fun fmt(s: Double) = if (s < 10) "%.1fs".format(Locale.US, s) else "%.0fs".format(Locale.US, s)

    companion object {
        const val TAG = "NavAgentAura"
        const val INTERVAL_MS = 7_000L   // UnmappedNavigateModeViewModel.intervalSeconds
        const val TURN_TOLERANCE_DEG = 10.0
        val YELLOW = Color.rgb(255, 214, 0)
    }
}
