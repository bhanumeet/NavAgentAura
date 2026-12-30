package com.navagent.aura.navigate

import android.Manifest
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.navagent.aura.BuildConfig
import com.navagent.aura.core.MapAlignment
import com.navagent.aura.core.YawPose
import com.navagent.aura.feedback.Listener
import com.navagent.aura.feedback.Speaker
import com.navagent.aura.map.CameraCapture
import com.navagent.aura.map.toCameraPose
import com.navagent.aura.navagent.CameraPose
import com.navagent.aura.navagent.MapLogCSV
import com.navagent.aura.navagent.MapLogSample
import com.navagent.aura.navagent.MapStore
import com.navagent.aura.navagent.NavigationLog
import com.navagent.aura.navagent.NavigationLogEntry
import com.navagent.aura.navagent.OpenAIMappingClient
import com.navagent.aura.navagent.Prompts
import com.navagent.aura.navagent.ResolvedDestination
import com.navagent.aura.navagent.SavedMap
import com.navagent.aura.xr.AnchorSupport
import com.navagent.aura.xr.HeadTracker
import com.navagent.aura.xr.MapLocalizer
import com.navagent.aura.xr.SavedAnchor
import com.navagent.aura.xr.inMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.hypot

/**
 * Port of NavAgentTester "Navigate with map":
 *  1. choose a saved map
 *  2. localize into it (NavAgent: ARWorldMap relocalization; Aura: persisted anchors, or a manual
 *     "I'm at the start" fallback)
 *  3. ask where to go -> Terra resolves the destination + plans the full route overview
 *  4. live photo-only steps: every 7 s beep, snap, Terra gives a <5-word step, speak it and wait
 *     (arrival = "stop arrived"; 3 "lost" replies -> replan), logged to the NavAgent nav CSV.
 */
class NavigateActivity : ComponentActivity() {

    private lateinit var tracker: HeadTracker
    private lateinit var camera: CameraCapture
    private lateinit var speaker: Speaker
    private lateinit var listener: Listener
    private lateinit var prompts: Prompts
    private lateinit var client: OpenAIMappingClient

    private var map: SavedMap? = null
    private var logCSV = ""
    private var samples: List<MapLogSample> = emptyList()
    private var mapStart: YawPose? = null
    private var savedAnchors: List<SavedAnchor> = emptyList()
    private var localizer: MapLocalizer? = null

    private var question = ""
    private var fullRoute = ""
    private var nextStep = ""
    private var destinationLabel = ""
    private var isGuiding = false
    private var arrived = false
    private var lostCount = 0
    private var guidanceJob: Job? = null
    private enum class Screen { MAPS, LOCALIZING, NAVIGATE }
    private var screen = Screen.MAPS
    private var loadedAnchors = 0
    private var navLog: NavigationLog? = null

    private lateinit var root: FrameLayout
    private var statusView: TextView? = null
    private var bannerView: TextView? = null
    private var poseView: TextView? = null
    private var stepView: TextView? = null
    private var routeView: TextView? = null
    private var questionField: EditText? = null
    private var liveBox: CheckBox? = null
    private var goButton: Button? = null

    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tracker.start() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tracker = HeadTracker(this, persistAnchors = AnchorSupport.PERSISTENCE_ENABLED)
        camera = CameraCapture(this)
        speaker = Speaker(this)
        listener = Listener(this)
        prompts = Prompts(this)
        client = OpenAIMappingClient(BuildConfig.OPENAI_API_KEY, prompts)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        showMapList()
        permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, "android.permission.HEAD_TRACKING", AnchorSupport.SCENE_PERMISSION))

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    tick()
                    delay(100)
                }
            }
        }
    }

    override fun onDestroy() {
        stopGuidance()
        localizer?.stop()
        camera.stop()
        speaker.release()
        listener.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ localization state

    private val alignment: MapAlignment? get() = localizer?.alignment?.value
    private val isLocalized get() = alignment != null

    /** Live pose in the saved map's frame (what the CSV coordinates mean). */
    private fun mapPose(): CameraPose? {
        val a = alignment ?: return null
        val s = tracker.latest.value ?: return null
        if (!s.tracking) return null
        return s.inMap(a).toCameraPose()
    }

    private fun tick() {
        val loc = localizer ?: return
        loc.update(tracker.latest.value?.position)
        if (screen == Screen.LOCALIZING) {
            if (isLocalized) {
                Log.i(TAG, "localized into ${map?.name}")
                screen = Screen.NAVIGATE
                showNavigate()
                camera.start(this, previewView!!)
                lifecycleScope.launch { speaker.speakAndWait("Localized. Where do you want to go?") }
            } else {
                bannerView?.text = when {
                    savedAnchors.isEmpty() -> "This map has no saved AR anchors, so it can't be localized. Remap it in Map mode."
                    loadedAnchors == 0 -> "Couldn't load this map's AR anchors. Remap it in Map mode."
                    else -> "Finding saved AR map… Walk where you mapped and look around until LOCALIZED (no time limit)."
                }
                poseView?.text = "${loc.status.value}\n$loadedAnchors of ${savedAnchors.size} anchors loaded"
            }
            return
        }
        if (screen != Screen.NAVIGATE) return
        val p = mapPose()
        bannerView?.text = "AR map localized — say or type where to go, then tap Get directions."
        bannerView?.setTextColor(Color.rgb(80, 220, 120))
        poseView?.text = if (p == null) loc.status.value else
            "%s\nx %.2f  z %.2f  up %.2f  yaw %.0f°".format(Locale.US, loc.status.value, p.eastM, -p.northM, p.upM, p.headingDeg)
        goButton?.isEnabled = isLocalized && !isGuiding
        goButton?.alpha = if (goButton?.isEnabled == true) 1f else 0.4f
    }

    // ------------------------------------------------------------------ screens

    private fun showMapList() {
        root.removeAllViews()
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(32), dp(24), dp(32), dp(24)) }
        list.addView(title("Navigate · choose a map"))
        val maps = MapStore.list(this)
        if (maps.isEmpty()) {
            list.addView(body("No saved maps yet. Record one in Map mode."))
        }
        for (m in maps) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(18), dp(24), dp(18))
                background = GradientDrawable().apply { setColor(Color.rgb(32, 32, 32)); cornerRadius = dp(18).toFloat() }
                isClickable = true
                setOnClickListener { openMap(m) }
            }
            card.addView(TextView(this).apply { text = m.name; textSize = 26f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
            card.addView(TextView(this).apply { text = m.subtitle(); textSize = 17f; setTextColor(Color.rgb(180, 180, 180)) })
            list.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })
        }
        list.addView(secondaryButton("Back") { finish() }, wide())
        root.addView(ScrollView(this).apply { addView(list) }, matchParent())
    }

    private fun openMap(m: SavedMap) {
        val session = tracker.ready.value
        if (session == null) { toastStatus("Head tracking not ready yet — try again"); return }
        map = m
        logCSV = m.csv.readText()
        samples = MapLogCSV.parse(logCSV)
        val a = m.readAnchors()
        mapStart = a?.first
        savedAnchors = a?.second ?: emptyList()
        localizer?.stop()
        localizer = MapLocalizer(session, lifecycleScope).also { loadedAnchors = it.start(savedAnchors) }
        Log.i(TAG, "opened map ${m.name}: ${samples.size} rows, ${savedAnchors.size} anchors, $loadedAnchors loaded")
        screen = Screen.LOCALIZING
        showLocalizing()
        camera.start(this, previewView!!)
    }

    /** Full-screen "Finding saved AR map…" — the destination screen only appears once localized. */
    private fun showLocalizing() {
        root.removeAllViews()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(16), dp(16), dp(16), dp(16)) }
        val pv = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
        previewView = pv
        row.addView(pv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(28), 0, dp(12), 0) }
        side.addView(title(map?.name ?: ""))
        side.addView(android.widget.ProgressBar(this).apply {
            isIndeterminate = true; indeterminateTintList = ColorStateList.valueOf(YELLOW)
        }, LinearLayout.LayoutParams(dp(110), dp(110)).apply { topMargin = dp(12) })
        side.addView(TextView(this).apply { text = "Localizing…"; textSize = 30f; setTextColor(YELLOW); typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(12), 0, dp(4)) })
        bannerView = body("Finding saved AR map…").apply { setTextColor(Color.WHITE) }
        side.addView(bannerView)
        poseView = mono("")
        side.addView(poseView)
        side.addView(secondaryButton("Back to maps") { leaveMap() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72)).apply { topMargin = dp(20) })
        row.addView(side, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(row, matchParent())
    }

    private fun leaveMap() {
        stopGuidance()
        localizer?.stop(); localizer = null
        camera.stop()
        screen = Screen.MAPS
        showMapList()
    }

    private var previewView: PreviewView? = null

    private fun showNavigate() {
        root.removeAllViews()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(16), dp(16), dp(16), dp(16)) }
        val pv = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
        previewView = pv
        row.addView(pv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, 0, 0) }
        side.addView(title(map?.name ?: "").apply { gravity = Gravity.START; textSize = 28f })
        bannerView = body("").apply { gravity = Gravity.START }
        side.addView(bannerView)
        poseView = mono("")
        side.addView(poseView)

        val qRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val field = EditText(this).apply {
            hint = "Where to? (e.g. the kitchen)"
            textSize = 22f; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            background = GradientDrawable().apply { setColor(Color.rgb(40, 40, 40)); cornerRadius = dp(14).toFloat() }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setText(question)
        }
        questionField = field
        qRow.addView(field, LinearLayout.LayoutParams(0, dp(72), 1f))
        qRow.addView(secondaryButton("🎤") {
            field.hint = "Listening…"
            listener.listen({ field.setText(it) }) { text -> field.hint = "Where to?"; if (text != null) field.setText(text) }
        }, LinearLayout.LayoutParams(dp(96), dp(72)).apply { leftMargin = dp(10) })
        side.addView(qRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })

        liveBox = CheckBox(this).apply {
            text = "Live steps (photo every 7 s, spoken)"; textSize = 18f; setTextColor(Color.WHITE)
            buttonTintList = ColorStateList.valueOf(YELLOW); isChecked = true
        }
        side.addView(liveBox)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        goButton = button("Get directions") { startGuidance() }
        buttons.addView(goButton, LinearLayout.LayoutParams(0, dp(72), 1f).apply { rightMargin = dp(10) })
        buttons.addView(stopButton("Stop") { stopGuidance(); statusView?.text = "Stopped" }, LinearLayout.LayoutParams(0, dp(72), 1f))
        side.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        side.addView(secondaryButton("Maps") { leaveMap() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)).apply { topMargin = dp(8) })

        stepView = TextView(this).apply { textSize = 30f; setTextColor(YELLOW); typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(10), 0, dp(4)) }
        side.addView(stepView)
        statusView = mono("Select a destination")
        side.addView(statusView)
        routeView = TextView(this).apply { textSize = 16f; setTextColor(Color.rgb(220, 220, 220)) }
        side.addView(ScrollView(this).apply { addView(routeView) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        row.addView(side, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(row, matchParent())
    }

    // ------------------------------------------------------------------ guidance (NavAgent NavigateModeViewModel)

    private fun startGuidance() {
        question = questionField?.text?.toString()?.trim().orEmpty()
        if (!isLocalized) { toastStatus("Wait until the map is LOCALIZED before asking for directions"); return }
        if (question.isEmpty()) { questionField?.error = "Where do you want to go?"; return }
        isGuiding = true
        arrived = false
        fullRoute = ""; nextStep = ""; destinationLabel = ""; lostCount = 0
        stepView?.text = ""; routeView?.text = ""
        val live = liveBox?.isChecked == true
        navLog = if (live) NavigationLog(this, map?.name ?: "map") else null
        statusView?.text = if (live) "Planning route… (Snap → 6.1 Terra)" else "Getting full route (no live steps)…"

        guidanceJob?.cancel()
        guidanceJob = lifecycleScope.launch {
            val pose = mapPose()
            if (pose == null) { statusView?.text = "Need a localized tracked frame before asking Terra"; isGuiding = false; return@launch }
            val planned = planRoute(pose)
            if (!planned || !isGuiding) return@launch
            if (!live) {
                isGuiding = false
                statusView?.text = "Full route ready"
                return@launch
            }
            statusView?.text = "Auto snap every ${AUTO_INTERVAL_MS / 1000}s — beep = hold still"
            runPhotoOnlyLoop()
        }
    }

    private fun stopGuidance() {
        guidanceJob?.cancel()
        guidanceJob = null
        speaker.stop()
        isGuiding = false
    }

    private suspend fun planRoute(pose: CameraPose): Boolean {
        val started = SystemClock.elapsedRealtime()
        return try {
            statusView?.text = "Resolving destination on the map…"
            val dest = resolveDestination(pose)
            destinationLabel = dest.place.ifEmpty { "destination" }

            statusView?.text = "Getting full route overview…"
            val image = camera.takePicture()
            val loc = prompts.locationBlockAR(pose)
            val r = client.fullNavigationDirections(logCSV, question, loc, image)
            val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
            fullRoute = r.reply.trim()
            if (destinationLabel.isNotEmpty()) fullRoute = "Destination: $destinationLabel\n\n$fullRoute"
            routeView?.text = fullRoute
            log("route_plan", "gpt-6.1-terra", pose, "", r.prompt + "\n\n[image attached: yes]", fullRoute, seconds, true)
            statusView?.text = "Route ready · ${fmt(seconds)}"
            true
        } catch (e: Exception) {
            Log.e(TAG, "route planning failed", e)
            statusView?.text = "Route planning failed: ${e.message}"
            isGuiding = false
            false
        }
    }

    private suspend fun resolveDestination(pose: CameraPose): MapLogSample {
        try {
            val resolved = client.resolveDestination(logCSV, question, prompts.locationBlockAR(pose))
            snapResolved(resolved, pose)?.let { return it }
        } catch (e: Exception) {
            Log.w(TAG, "Terra resolve failed, falling back to local match: ${e.message}")
        }
        return MapLogCSV.bestMatch(question, samples) ?: error("Could not resolve a destination on the map log.")
    }

    /** Snap LLM coords to the nearest logged sample, preferring an arrival row over wayfinding signs. */
    private fun snapResolved(r: ResolvedDestination, pose: CameraPose): MapLogSample? {
        if (samples.isEmpty()) return MapLogSample(r.eastM, r.northM, pose.headingDeg, r.label, "", "", "", "", "")
        val ranked = samples.map { it to hypot(it.eastM - r.eastM, it.northM - r.northM) }.sortedBy { it.second }
        val closest = ranked.first()
        val near = ranked.filter { it.second <= maxOf(2.5, closest.second + 1.0) }.map { it.first }
        fun wayfinding(b: String) = b.contains("directional") || b.contains("points left") || b.contains("points right") || b.contains("points toward")
        val preferred = near.firstOrNull { s ->
            val b = s.searchableBlob
            val arrival = b.contains("office door") || b.contains("nameplate") || b.contains("door@") || b.contains("entrance")
            arrival && !wayfinding(b)
        } ?: near.firstOrNull { s -> val b = s.searchableBlob; !(b.contains("directional") || b.contains("points left") || b.contains("points right")) }
            ?: closest.first
        return preferred.copy().also { if (it.place.isEmpty()) it.place = r.label }
    }

    /** One at a time: beep → snap → Terra → speak and wait → wait out 7 s since the send → next. */
    private suspend fun runPhotoOnlyLoop() {
        while (lifecycleScope.isActive && isGuiding && !arrived) {
            val cycleStart = SystemClock.elapsedRealtime()
            when (val outcome = photoOnlyAsk()) {
                Outcome.OK -> {
                    val remaining = AUTO_INTERVAL_MS - (SystemClock.elapsedRealtime() - cycleStart)
                    if (remaining > 50) { statusView?.text = "Next photo in ${(remaining + 500) / 1000}s"; delay(remaining) }
                }
                Outcome.REPLANNED -> Unit
                Outcome.ARRIVED -> return
                Outcome.SKIPPED -> { statusView?.text = "Waiting for AR tracking to auto-snap…"; delay(350) }
                is Outcome.Failed -> { statusView?.text = outcome.message; delay(1000) }
            }
        }
    }

    private sealed class Outcome {
        data object OK : Outcome()
        data object ARRIVED : Outcome()
        data object REPLANNED : Outcome()
        data object SKIPPED : Outcome()
        data class Failed(val message: String) : Outcome()
    }

    private suspend fun photoOnlyAsk(): Outcome {
        val pose = mapPose() ?: return Outcome.SKIPPED
        speaker.beep()
        statusView?.text = "Beep · 6.1 Terra looking… hold still"
        val previous = nextStep
        val started = SystemClock.elapsedRealtime()
        return try {
            val image = camera.takePicture()
            val r = client.nextPhotoOnlyNavigationStep(logCSV, question, prompts.locationBlockAR(pose), image, previous, fullRoute)
            if (!isGuiding) return Outcome.Failed("Stopped")
            val cleaned = r.reply.trim()
            val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
            nextStep = cleaned
            stepView?.text = cleaned
            log("photo_only_step", "terra", pose, previous, r.prompt, cleaned, seconds, true)

            val lower = cleaned.lowercase()
            when {
                lower.startsWith("arrived") || lower.contains("stop arrived") -> {
                    lostCount = 0
                    arrived = true
                    statusView?.text = "Arrived · $destinationLabel · ${fmt(seconds)}"
                    speaker.speakAndWait(cleaned)
                    stopGuidance()
                    Outcome.ARRIVED
                }
                isLost(cleaned) -> {
                    lostCount++
                    statusView?.text = "Terra · lost $lostCount/$LOST_REPLAN_THRESHOLD · speaking…"
                    speaker.speakAndWait(cleaned)
                    if (lostCount >= LOST_REPLAN_THRESHOLD) replan(pose) else Outcome.OK
                }
                else -> {
                    lostCount = 0
                    statusView?.text = "Terra · ${fmt(seconds)} · speaking…"
                    speaker.speakAndWait(cleaned)
                    Outcome.OK
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "photo-only step failed", e)
            log("photo_only_error", "terra", pose, previous, "", e.message ?: e.toString(), null, true)
            Outcome.Failed(e.message ?: "Step failed")
        }
    }

    /** After 3 lost replies, re-run the full route like a fresh Get Directions. */
    private suspend fun replan(pose: CameraPose): Outcome {
        statusView?.text = "Lost $lostCount× — replanning full route…"
        speaker.speakAndWait("Replanning route")
        if (!isGuiding) return Outcome.Failed("Stopped")
        val ok = planRoute(mapPose() ?: pose)
        if (!ok) return Outcome.Failed("Could not replan the route")
        lostCount = 0
        nextStep = ""
        log("lost_replan", "terra", pose, "", "(aura) lost count exceeded $LOST_REPLAN_THRESHOLD; re-ran full route overview", fullRoute, null, true)
        return Outcome.REPLANNED
    }

    private fun isLost(t: String): Boolean {
        val l = t.lowercase()
        return l.contains("look around") || l.contains("ask someone") || l.contains("ask for help") ||
            l.contains("stop look around") || l == "lost" || l.startsWith("lost ")
    }

    private fun log(event: String, backend: String, pose: CameraPose, previous: String, prompt: String, response: String, latency: Double?, image: Boolean) {
        navLog?.append(NavigationLogEntry(0, System.currentTimeMillis(), event, backend, pose, question, destinationLabel, map?.name ?: "", previous, prompt, response, latency, image))
    }

    // ------------------------------------------------------------------ helpers

    private fun fmt(s: Double) = if (s < 10) "%.1fs".format(Locale.US, s) else "%.0fs".format(Locale.US, s)
    private fun toastStatus(t: String) { statusView?.text = t; android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_SHORT).show() }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun matchParent() = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    private fun wide() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(80)).apply { topMargin = dp(18) }
    private fun title(t: String) = TextView(this).apply { text = t; textSize = 32f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(6), 0, dp(6)) }
    private fun body(t: String) = TextView(this).apply { text = t; textSize = 19f; setTextColor(Color.rgb(220, 220, 220)); setPadding(0, dp(4), 0, dp(4)) }
    private fun mono(t: String) = TextView(this).apply { text = t; textSize = 15f; setTextColor(Color.rgb(170, 170, 170)); typeface = Typeface.MONOSPACE; setPadding(0, dp(4), 0, dp(4)) }
    private fun styled(b: Button, bg: Int, fg: Int) = b.apply {
        textSize = 22f; isAllCaps = false; setTextColor(fg)
        background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(18).toFloat() }
    }
    private fun button(t: String, onClick: () -> Unit) = styled(Button(this), YELLOW, Color.BLACK).apply { text = t; setOnClickListener { onClick() } }
    private fun secondaryButton(t: String, onClick: () -> Unit) = styled(Button(this), Color.rgb(60, 60, 60), Color.WHITE).apply { text = t; setOnClickListener { onClick() } }
    private fun stopButton(t: String, onClick: () -> Unit) = styled(Button(this), Color.rgb(200, 40, 40), Color.WHITE).apply { text = t; setOnClickListener { onClick() } }

    companion object {
        const val TAG = "NavAgentAura"
        const val AUTO_INTERVAL_MS = 7_000L      // photoOnlyAutoIntervalSeconds
        const val LOST_REPLAN_THRESHOLD = 3      // photoOnlyLostReplanThreshold
        val YELLOW = Color.rgb(255, 214, 0)
    }
}
