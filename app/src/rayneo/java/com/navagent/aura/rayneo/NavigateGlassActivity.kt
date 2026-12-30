package com.navagent.aura.rayneo

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.navagent.aura.BuildConfig
import com.navagent.aura.core.MapAlignment
import com.navagent.aura.core.Vec3
import com.navagent.aura.core.YawPose
import com.navagent.aura.feedback.Listener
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
import com.navagent.aura.xr.HeadTracker
import com.navagent.aura.xr.inMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.hypot

/**
 * Navigate with map on the glasses (port of the Aura NavigateActivity):
 *  1. choose a saved map (swipe through the list, tap)
 *  2. localize: the X3 has no persistent anchors, so photos are matched against the map's rows by
 *     Terra until one matches with confidence; heading comes from the compass (RayNeo maps) or the
 *     matched view's facing offset (Aura maps). Only then is the destination asked.
 *  3. say where to go -> route overview -> photo-only steps every 7 s, spoken.
 */
class NavigateGlassActivity : GlassActivity() {
    private enum class Phase { MAPS, LOCALIZING, ASK, GUIDING }
    private var phase = Phase.MAPS

    private lateinit var tracker: HeadTracker
    private lateinit var camera: CameraCapture
    private lateinit var listener: Listener
    private lateinit var prompts: Prompts
    private lateinit var client: OpenAIMappingClient

    private var maps: List<SavedMap> = emptyList()
    private var mapIndex = 0
    private var map: SavedMap? = null
    private var logCSV = ""
    private var samples: List<MapLogSample> = emptyList()
    private var alignment: MapAlignment? = null
    private var fixPlace = ""
    private var localizeJob: Job? = null

    private var question = ""
    private var fullRoute = ""
    private var nextStep = ""
    private var destinationLabel = ""
    private var isGuiding = false
    private var arrived = false
    private var lostCount = 0
    private var guidanceJob: Job? = null
    private var navLog: NavigationLog? = null

    private lateinit var miniMap: MiniMapView
    private var matchedRow = 0
    /** Where the destination row was photographed from (stand here) and where the place itself is. */
    private var destRow: MapLogSample? = null
    private var destPlace: Pair<Double, Double>? = null
    private var relocJob: Job? = null

    private var statusView: TextView? = null
    private var stepView: TextView? = null
    private var hudView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tracker = HeadTracker(this).also { it.start() }
        camera = CameraCapture(this)
        listener = Listener(this)
        prompts = Prompts(this)
        client = OpenAIMappingClient(BuildConfig.OPENAI_API_KEY, prompts)
        maps = MapStore.list(this)
        miniMap = MiniMapView(this)
        showMaps(speakFirst = true)
        // Live "you are here" on the minimap once localized.
        lifecycleScope.launch {
            while (true) {
                val pose = if (phase != Phase.MAPS) mapPose() else null
                miniMap.me = pose?.let { Triple(it.eastM.toFloat(), it.northM.toFloat(), it.headingDeg.toFloat()) }
                if (pose != null && phase == Phase.GUIDING && isGuiding && !arrived) checkProximityArrival(pose)
                delay(200)
            }
        }
    }

    private fun showMiniMap() = overlayTopRight(miniMap, MAP_PX, MAP_PX)

    /** `<map>.trail.json` [{"x","z"}] (x = east, z = -north) -> (east, north). */
    private fun loadTrail(m: SavedMap): List<Pair<Float, Float>> = try {
        val arr = org.json.JSONArray(m.trailFile.readText())
        (0 until arr.length()).map { i -> arr.getJSONObject(i).let { it.getDouble("x").toFloat() to -it.getDouble("z").toFloat() } }
    } catch (e: Exception) { emptyList() }

    override fun onDestroy() {
        stopGuidance(); localizeJob?.cancel()
        camera.stop(); listener.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ input

    override fun onGesture(g: Gesture) {
        when (phase) {
            Phase.MAPS -> when (g) {
                Gesture.NEXT -> { mapIndex = (mapIndex + 1) % (maps.size + 1); showMaps() }
                Gesture.PREV -> { mapIndex = (mapIndex + maps.size) % (maps.size + 1); showMaps() }
                Gesture.TAP -> if (mapIndex < maps.size) openMap(maps[mapIndex]) else finish()
                Gesture.DOUBLE_TAP -> finish()
                else -> Unit
            }
            Phase.LOCALIZING -> when (g) {
                Gesture.DOUBLE_TAP -> leaveMap()
                else -> Unit
            }
            Phase.GUIDING -> when (g) {
                Gesture.TAP -> if (nextStep.isNotEmpty()) speaker.say(nextStep)
                Gesture.DOUBLE_TAP -> { stopGuidance(); speaker.say("Stopped."); showAsk() }
                else -> Unit
            }
            Phase.ASK -> super.onGesture(g)
        }
    }

    override fun onDoubleTap() { if (phase == Phase.ASK) leaveMap() else finish() }

    // ------------------------------------------------------------------ map list

    private fun showMaps(speakFirst: Boolean = false) {
        phase = Phase.MAPS
        val entries = maps.map { it.name } + "Back"
        val window = 4
        val start = (mapIndex - window + 1).coerceAtLeast(0).coerceAtMost(maxOf(0, entries.size - window))
        show({
            title("Choose a map")
            if (maps.isEmpty()) body("No saved maps yet. Record one in Map mode.", 18f, YELLOW)
            else body("${mapIndex.coerceAtMost(maps.size - 1) + 1} of ${maps.size}" +
                (maps.getOrNull(mapIndex)?.let { " · " + it.subtitle() } ?: ""), 14f, DIM)
            for (i in start until minOf(entries.size, start + window)) item(entries[i]) {}
            if (start + window < entries.size) hint("more ↓")
        }, initialFocus = mapIndex - start, speakFocus = false)
        val label = entries[mapIndex]
        speaker.say(if (speakFirst) (if (maps.isEmpty()) "No saved maps." else "Choose a map. $label") else label)
    }

    private fun openMap(m: SavedMap) {
        map = m
        logCSV = m.csv.readText()
        samples = MapLogCSV.parse(logCSV)
        alignment = null
        matchedRow = 0
        miniMap.rows = samples; miniMap.trail = loadTrail(m); miniMap.matchedRow = 0; miniMap.destination = null; miniMap.me = null
        Log.i(TAG, "opened map ${m.name}: ${samples.size} rows, frame=${m.poseFrame}")
        camera.start(this, null)
        phase = Phase.LOCALIZING
        show({
            title(m.name)
            spinner()
            body("Localizing…", 24f, YELLOW)
            statusView = body("Stand where you mapped and slowly look around.", 17f)
            hudView = mono()
            spacer()
            hint("double-tap = back to maps")
        }, rightInset = MAP_PX + 16)
        showMiniMap()
        localizeJob?.cancel()
        localizeJob = lifecycleScope.launch {
            speaker.speakAndWait("Localizing in ${m.name}. Slowly look around where you mapped.")
            localizeLoop()
        }
    }

    /** Repeats photo -> Terra match until one row matches confidently. No time limit (as on Aura). */
    private suspend fun localizeLoop() {
        if (samples.isEmpty()) { statusView?.text = "This map has no rows to match. Remap it."; return }
        var attempt = 0
        while (lifecycleScope.isActive && phase == Phase.LOCALIZING) {
            attempt++
            val head = tracker.latest.value
            if (head == null) { delay(300); continue }
            try {
                val image = camera.takePicture()
                val fix = client.localizeInMap(samples, image)
                Log.i(TAG, "localize attempt $attempt: row=${fix.row} conf=${fix.confidence} offset=${fix.facingOffsetDeg} ${fix.reason}")
                hudView?.text = "attempt $attempt · row ${fix.row} · confidence %.2f\n%s".format(Locale.US, fix.confidence, fix.reason.take(120))
                val s = samples.getOrNull(fix.row - 1)
                if (s != null) miniMap.matchedRow = fix.row // candidate, shown even before it's confident
                if (s != null && fix.confidence >= MIN_CONFIDENCE) {
                    matchedRow = fix.row
                    val rowPos = Vec3(s.eastM.toFloat(), head.position.y, (-s.northM).toFloat())
                    val nowYaw = YawPose.yawOfForward(head.forward.planar)
                    val mapYaw = if (map?.poseFrame == "compass") nowYaw else
                        (Math.toRadians(s.headingDeg) - Math.PI - Math.toRadians(fix.facingOffsetDeg)).toFloat()
                    alignment = MapAlignment.fromAnchor(YawPose(rowPos, mapYaw), YawPose(head.position, nowYaw))
                    fixPlace = s.place.ifEmpty { s.objects.take(40) }
                    onLocalized()
                    return
                }
                statusView?.text = if (fix.row == 0) "No match yet — keep looking around slowly." else "Maybe row ${fix.row}… keep looking."
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "localize failed", e)
                statusView?.text = "Localize error: ${e.message}"
                delay(1500)
            }
            delay(800)
        }
    }

    private fun onLocalized() {
        Log.i(TAG, "localized into ${map?.name} near '$fixPlace'")
        showAsk()
        lifecycleScope.launch {
            speaker.speakAndWait("Localized" + (if (fixPlace.isNotEmpty()) " near $fixPlace" else "") + ". Where do you want to go?")
            askDestination()
        }
    }

    private fun leaveMap() {
        stopGuidance(); localizeJob?.cancel()
        camera.stop()
        alignment = null
        showMaps(speakFirst = true)
    }

    // ------------------------------------------------------------------ destination

    private fun mapPose(): CameraPose? {
        val a = alignment ?: return null
        val s = tracker.latest.value ?: return null
        return s.inMap(a).toCameraPose()
    }

    private fun showAsk() {
        phase = Phase.ASK
        show({
            title(map?.name ?: "", GREEN)
            body("Localized" + (if (fixPlace.isNotEmpty()) " near $fixPlace" else ""), 16f, GREEN)
            statusView = body(if (question.isEmpty()) "Where to? (not set)" else "Going to: “$question”", 20f, YELLOW)
            item("Say where to go") { askDestination() }
            item("Get directions") { startGuidance() }.enabled = question.isNotEmpty()
            item("Localize again") { map?.let { openMap(it) } }
            item("Back to maps") { leaveMap() }
        }, initialFocus = if (question.isEmpty()) 0 else 1, rightInset = MAP_PX + 16)
        showMiniMap()
    }

    private fun askDestination() {
        statusView?.text = "Listening… say where to go"
        lifecycleScope.launch {
            speaker.speakAndWait("Say where to go.")
            val places = samples.map { it.place.trim() }.filter { it.isNotEmpty() }.distinct().take(40)
            val hint = if (places.isEmpty()) Listener.DEFAULT_HINT
                else Listener.DEFAULT_HINT + " Places in this map: " + places.joinToString(", ") + "."
            listener.listen({}, hint) { text ->
                if (text.isNullOrBlank()) {
                    statusView?.text = "Didn't catch that — tap to try again"
                    speaker.say("I didn't catch that.")
                } else {
                    question = text
                    showAsk()
                    speaker.say("Going to $text. Tap to get directions.")
                }
            }
        }
    }

    // ------------------------------------------------------------------ guidance (NavAgent NavigateModeViewModel)

    private fun startGuidance() {
        if (alignment == null || question.isEmpty()) return
        phase = Phase.GUIDING
        isGuiding = true; arrived = false
        fullRoute = ""; nextStep = ""; destinationLabel = ""; lostCount = 0
        destRow = null; destPlace = null; miniMap.destination = null
        navLog = NavigationLog(this, map?.name ?: "map")
        show({
            title("To: $question")
            stepView = body("", 22f, YELLOW).apply { maxLines = 6 }
            statusView = body("Planning route…", 16f)
            hudView = mono()
            spacer()
            hint("tap = repeat · double-tap = stop")
        }, rightInset = MAP_PX + 16)
        showMiniMap()
        guidanceJob?.cancel()
        guidanceJob = lifecycleScope.launch {
            val pose = mapPose() ?: return@launch
            speaker.say("Planning the route.")
            if (!planRoute(pose) || !isGuiding) return@launch
            speaker.speakAndWait("Route ready" + (if (destinationLabel.isNotEmpty()) " to $destinationLabel" else "") + ". Beep means stop and hold still.")
            runPhotoOnlyLoop()
        }
    }

    private fun stopGuidance() {
        guidanceJob?.cancel(); guidanceJob = null
        relocJob?.cancel()
        speaker.stop()
        isGuiding = false
    }

    private suspend fun planRoute(pose: CameraPose): Boolean {
        val started = SystemClock.elapsedRealtime()
        return try {
            statusView?.text = "Resolving destination on the map…"
            val dest = resolveDestination(pose)
            destinationLabel = dest.place.ifEmpty { "destination" }
            miniMap.destination = dest
            destRow = dest
            statusView?.text = "Getting route overview…"
            val image = camera.takePicture()
            val r = client.fullNavigationDirections(logCSV, question, prompts.locationBlockAR(pose), image)
            val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
            fullRoute = r.reply.trim()
            if (destinationLabel.isNotEmpty()) fullRoute = "Destination: $destinationLabel\n\n$fullRoute"
            log("route_plan", pose, "", r.prompt + "\n\n[image attached: yes]", fullRoute, seconds)
            statusView?.text = "Route ready · %.0fs".format(Locale.US, seconds)
            true
        } catch (e: Exception) {
            Log.e(TAG, "route planning failed", e)
            statusView?.text = "Route planning failed: ${e.message}"
            speaker.say("Route planning failed.")
            isGuiding = false
            false
        }
    }

    private suspend fun resolveDestination(pose: CameraPose): MapLogSample {
        try {
            val resolved = client.resolveDestination(logCSV, question, prompts.locationBlockAR(pose))
            destPlace = resolved.eastM to resolved.northM
            snapResolved(resolved, pose)?.let { return it }
        } catch (e: Exception) {
            Log.w(TAG, "Terra resolve failed, falling back to local match: ${e.message}")
        }
        return MapLogCSV.bestMatch(question, samples) ?: error("Could not find that place in the map.")
    }

    /** Same as Aura: snap to the nearest logged row, preferring arrival rows over wayfinding signs. */
    private fun snapResolved(r: ResolvedDestination, pose: CameraPose): MapLogSample? {
        if (samples.isEmpty()) return MapLogSample(r.eastM, r.northM, pose.headingDeg, r.label, "", "", "", "", "")
        val ranked = samples.map { it to hypot(it.eastM - r.eastM, it.northM - r.northM) }.sortedBy { it.second }
        val closest = ranked.first()
        val near = ranked.filter { it.second <= maxOf(2.5, closest.second + 1.0) }.map { it.first }
        fun wayfinding(b: String) = b.contains("directional") || b.contains("points left") || b.contains("points right") || b.contains("points toward")
        val preferred = near.firstOrNull { s ->
            val b = s.searchableBlob
            (b.contains("office door") || b.contains("nameplate") || b.contains("door@") || b.contains("entrance")) && !wayfinding(b)
        } ?: near.firstOrNull { s -> !wayfinding(s.searchableBlob) } ?: closest.first
        return preferred.copy().also { if (it.place.isEmpty()) it.place = r.label }
    }

    private suspend fun runPhotoOnlyLoop() {
        while (lifecycleScope.isActive && isGuiding && !arrived) {
            val cycleStart = SystemClock.elapsedRealtime()
            val outcome = photoOnlyAsk()
            when (outcome) {
                "ok" -> {
                    val remaining = INTERVAL_MS - (SystemClock.elapsedRealtime() - cycleStart)
                    if (remaining > 50) { statusView?.text = "Next photo in ${(remaining + 500) / 1000}s"; delay(remaining) }
                }
                "replanned" -> Unit
                "arrived" -> return
                else -> { statusView?.text = outcome; delay(1000) }
            }
        }
    }

    private suspend fun photoOnlyAsk(): String {
        val pose = mapPose() ?: return "Not localized"
        speaker.beep()
        statusView?.text = "Beep · looking… hold still"
        hudView?.text = "map x %.1f z %.1f · heading %.0f°".format(Locale.US, pose.eastM, -pose.northM, pose.headingDeg)
        val previous = nextStep
        val started = SystemClock.elapsedRealtime()
        return try {
            val image = camera.takePicture()
            relocalize(image)
            val r = client.nextPhotoOnlyNavigationStep(logCSV, question, prompts.locationBlockAR(pose), image, previous, fullRoute)
            if (!isGuiding) return "Stopped"
            val cleaned = r.reply.trim()
            val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
            nextStep = cleaned
            stepView?.text = cleaned
            log("photo_only_step", pose, previous, r.prompt, cleaned, seconds)
            val lower = cleaned.lowercase()
            when {
                lower.startsWith("arrived") || lower.contains("stop arrived") -> {
                    announceArrival(mapPose() ?: pose, "vision")
                    "arrived"
                }
                isLost(cleaned) -> {
                    lostCount++
                    speaker.speakAndWait(cleaned)
                    if (lostCount >= LOST_REPLAN_THRESHOLD) replan(pose) else "ok"
                }
                else -> {
                    lostCount = 0
                    statusView?.text = "Terra %.1fs · speaking…".format(Locale.US, seconds)
                    speaker.speakAndWait(cleaned)
                    "ok"
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "photo-only step failed", e)
            log("photo_only_error", pose, previous, "", e.message ?: e.toString(), null)
            e.message ?: "Step failed"
        }
    }

    // ------------------------------------------------------------------ arrival + drift correction

    /** Like iOS: arrive when you're within [ARRIVAL_M] of where the destination was photographed (or of the place itself). */
    private fun checkProximityArrival(pose: CameraPose) {
        val row = destRow ?: return
        val dRow = hypot(row.eastM - pose.eastM, row.northM - pose.northM)
        val dPlace = destPlace?.let { hypot(it.first - pose.eastM, it.second - pose.northM) } ?: Double.MAX_VALUE
        if (minOf(dRow, dPlace) <= ARRIVAL_M) {
            Log.i(TAG, "proximity arrival: %.1f m from row, %.1f m from place".format(Locale.US, dRow, dPlace))
            lifecycleScope.launch { announceArrival(pose, "proximity") }
        }
    }

    /** "Arrived. Common room is to your right." The side comes from where the place is relative to your current heading. */
    private suspend fun announceArrival(pose: CameraPose, why: String) {
        if (arrived) return
        arrived = true
        val (pe, pn) = placePoint() ?: (pose.eastM to pose.northM)
        val de = pe - pose.eastM; val dn = pn - pose.northM
        val side = if (hypot(de, dn) < 0.3) "right here" else {
            // NavAgent yaw: forward = (sin, cos) in (east, south); turning right DEcreases yaw.
            val targetYaw = Math.toDegrees(kotlin.math.atan2(de, -dn))
            val rel = ((targetYaw - pose.headingDeg + 540.0) % 360.0) - 180.0 // + = left, - = right
            when {
                kotlin.math.abs(rel) <= 45 -> "ahead of you"
                rel < -135 || rel > 135 -> "behind you"
                rel < 0 -> "to your right"
                else -> "to your left"
            }
        }
        val name = destinationLabel.ifEmpty { "Your destination" }
        val msg = "Arrived. ${name.replaceFirstChar { it.uppercase() }} is $side."
        Log.i(TAG, "arrival ($why): $msg")
        // From the proximity watcher: stop the photo loop. From the loop itself (vision): it ends on its own.
        if (why != "vision") { guidanceJob?.cancel(); guidanceJob = null }
        relocJob?.cancel()
        isGuiding = false
        speaker.stop()
        stepView?.text = msg
        statusView?.text = "Arrived · $destinationLabel"
        log("arrived_$why", pose, nextStep, "", msg, null)
        speaker.speakAndWait(msg)
    }

    /** The place itself: Terra's estimate if it's distinct from the row, else ~1 m in front of the row's photo. */
    private fun placePoint(): Pair<Double, Double>? {
        val row = destRow ?: return destPlace
        destPlace?.let { if (hypot(it.first - row.eastM, it.second - row.northM) > 0.5) return it }
        val a = Math.toRadians(row.headingDeg)
        return (row.eastM + kotlin.math.sin(a)) to (row.northM - kotlin.math.cos(a))
    }

    /**
     * Step counting drifts, so every guidance photo is also matched against the map (in parallel, no
     * extra wait). A confident match that disagrees with the tracked position by more than
     * [RELOC_MIN_M] moves "you" back onto that row (heading stays from the compass).
     */
    private fun relocalize(image: android.graphics.Bitmap) {
        if (relocJob?.isActive == true || map?.poseFrame != "compass") return
        relocJob = lifecycleScope.launch {
            try {
                val fix = client.localizeInMap(samples, image)
                val row = samples.getOrNull(fix.row - 1) ?: return@launch
                val head = tracker.latest.value ?: return@launch
                val now = mapPose() ?: return@launch
                val err = hypot(row.eastM - now.eastM, row.northM - now.northM)
                Log.i(TAG, "reloc: row=${fix.row} conf=${fix.confidence} err=%.1f m".format(Locale.US, err))
                if (fix.confidence < RELOC_CONFIDENCE || err < RELOC_MIN_M || err > RELOC_MAX_M || !isGuiding) return@launch
                val nowYaw = YawPose.yawOfForward(head.forward.planar)
                alignment = MapAlignment.fromAnchor(YawPose(Vec3(row.eastM.toFloat(), head.position.y, (-row.northM).toFloat()), nowYaw), YawPose(head.position, nowYaw))
                matchedRow = fix.row; miniMap.matchedRow = fix.row
                log("relocalized", mapPose() ?: now, "", "row ${fix.row} conf ${fix.confidence}", "moved %.1f m".format(Locale.US, err), null)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "reloc failed: ${e.message}")
            }
        }
    }

    private suspend fun replan(pose: CameraPose): String {
        statusView?.text = "Lost $lostCount× — replanning…"
        speaker.speakAndWait("Replanning route")
        if (!isGuiding) return "Stopped"
        if (!planRoute(mapPose() ?: pose)) return "Could not replan the route"
        lostCount = 0; nextStep = ""
        log("lost_replan", pose, "", "(rayneo) lost count exceeded $LOST_REPLAN_THRESHOLD; re-ran full route overview", fullRoute, null)
        return "replanned"
    }

    private fun isLost(t: String): Boolean {
        val l = t.lowercase()
        return l.contains("look around") || l.contains("ask someone") || l.contains("ask for help") || l == "lost" || l.startsWith("lost ")
    }

    private fun log(event: String, pose: CameraPose, previous: String, prompt: String, response: String, latency: Double?) {
        navLog?.append(NavigationLogEntry(0, System.currentTimeMillis(), event, "terra", pose, question, destinationLabel, map?.name ?: "", previous, prompt, response, latency, true))
    }

    companion object {
        const val INTERVAL_MS = 7_000L
        const val LOST_REPLAN_THRESHOLD = 3
        const val MIN_CONFIDENCE = 0.6
        const val MAP_PX = 230
        /** Arrive within this distance of the destination (m); step counting is coarse, so not tighter. */
        const val ARRIVAL_M = 1.5
        const val RELOC_CONFIDENCE = 0.8
        const val RELOC_MIN_M = 1.5
        const val RELOC_MAX_M = 10.0
    }
}
