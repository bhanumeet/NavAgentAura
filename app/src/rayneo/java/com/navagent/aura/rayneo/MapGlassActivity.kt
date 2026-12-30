package com.navagent.aura.rayneo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaActionSound
import android.os.Bundle
import android.util.Log
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.navagent.aura.BuildConfig
import com.navagent.aura.feedback.Listener
import com.navagent.aura.map.CameraCapture
import com.navagent.aura.map.ImuRecorder
import com.navagent.aura.map.MapResult
import com.navagent.aura.map.MapSession
import com.navagent.aura.map.toCameraPose
import com.navagent.aura.navagent.MapStore
import com.navagent.aura.navagent.OpenAIMappingClient
import com.navagent.aura.navagent.Prompts
import com.navagent.aura.xr.HeadTracker
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Map mode on the glasses (same flow as the Aura MapActivity):
 * name the map (spoken) -> walk; temple tap = photo with heading/IMU/position -> double tap =
 * finish -> all photos to Terra with a progress screen -> results, saved under the name.
 */
class MapGlassActivity : GlassActivity() {
    private enum class Phase { NAME, MAPPING, PROCESSING, RESULTS }
    private var phase = Phase.NAME

    private lateinit var tracker: HeadTracker
    private lateinit var camera: CameraCapture
    private lateinit var imu: ImuRecorder
    private lateinit var listener: Listener
    private val shutter = MediaActionSound()

    private var spokenName = ""
    private var session: MapSession? = null
    private var capturing = false
    private var result: MapResult? = null
    private var page = 0

    private var statusView: TextView? = null
    private var hudView: TextView? = null
    private var thumb: android.widget.ImageView? = null
    private var progressText: TextView? = null
    private var progressBar: ProgressBar? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tracker = HeadTracker(this).also { it.start() }
        camera = CameraCapture(this)
        imu = ImuRecorder(this)
        listener = Listener(this)
        shutter.load(MediaActionSound.SHUTTER_CLICK)
        showName()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val s = tracker.latest.value
                    if (phase == Phase.MAPPING && s != null) {
                        session?.noteTrail(s)
                        val p = s.toCameraPose()
                        hudView?.text = "photos %d · steps %d\nx %.1f  z %.1f  heading %.0f°".format(
                            Locale.US, session?.snaps?.size ?: 0, tracker.steps, p.eastM, -p.northM, p.headingDeg)
                    }
                    delay(150)
                }
            }
        }
    }

    override fun onDestroy() {
        camera.stop(); imu.stop(); shutter.release(); listener.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ input

    override fun onGesture(g: Gesture) {
        when (phase) {
            Phase.MAPPING -> when (g) {
                Gesture.TAP -> snap()
                Gesture.DOUBLE_TAP -> finishMapping()
                else -> Unit
            }
            Phase.PROCESSING -> Unit // keep the user here until the map is saved
            Phase.RESULTS -> when (g) {
                Gesture.NEXT -> showResultPage(page + 1)
                Gesture.PREV -> showResultPage(page - 1)
                Gesture.TAP, Gesture.DOUBLE_TAP -> finish()
                else -> Unit
            }
            Phase.NAME -> super.onGesture(g)
        }
    }

    // ------------------------------------------------------------------ name

    private fun defaultName() = "Map " + SimpleDateFormat("MMM d HH-mm", Locale.US).format(Date())

    private fun showName() {
        phase = Phase.NAME
        show({
            title("New map")
            body(if (spokenName.isEmpty()) "Name: (say one, or use the date)" else "Name: “$spokenName”", 20f, YELLOW)
                .also { statusView = it }
            item("Say the map name") { askName() }
            item(if (spokenName.isEmpty()) "Start mapping" else "Start mapping “$spokenName”",
                speech = "Start mapping") { startMapping() }
            item("Back") { finish() }
            spacer()
            hint("While mapping: tap = photo · double-tap = finish")
        }, initialFocus = if (spokenName.isEmpty()) 0 else 1)
        speaker.say(if (spokenName.isEmpty()) "New map. Say the map name, or start mapping." else "Name: $spokenName. Tap to start mapping.")
    }

    private fun askName() {
        statusView?.text = "Listening… say the map name"
        lifecycleScope.launch {
            speaker.speakAndWait("Say the map name.")
            listener.listen({}, Listener.NAME_HINT) { text ->
                if (text.isNullOrBlank()) {
                    statusView?.text = "Didn't catch that — tap to try again"
                    speaker.say("I didn't catch that.")
                } else {
                    spokenName = text.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().take(40)
                    showName()
                }
            }
        }
    }

    // ------------------------------------------------------------------ mapping

    private fun startMapping() {
        val name = MapStore.uniqueName(this, spokenName.ifEmpty { defaultName() })
        session = MapSession(this, name)
        tracker.resetPosition()
        phase = Phase.MAPPING
        imu.start()
        camera.onStatus = { msg -> runOnUiThread { statusView?.text = msg } }
        camera.start(this, null)
        show({
            title("Mapping · $name")
            body("Tap = photo    Double-tap = finish", 20f, YELLOW).also { statusView = it }
            mono().also { hudView = it }
            thumb = image(null, 240, 180)
        })
        Log.i(TAG, "mapping '$name'")
        lifecycleScope.launch { speaker.speakAndWait("Mapping. Tap the temple to take a photo. Double tap to finish.") }
    }

    private fun snap() {
        if (capturing) return
        val head = tracker.latest.value
        if (head == null) { statusView?.text = "Waiting for head tracking…"; return }
        val imuNow = imu.snapshot()
        capturing = true
        shutter.play(MediaActionSound.SHUTTER_CLICK)
        lifecycleScope.launch {
            try {
                // Never let one stuck capture block every later tap.
                val bmp = kotlinx.coroutines.withTimeout(8_000) { camera.takePicture() }
                val s = session!!.addSnap(bmp, head, imuNow)
                thumb?.setImageBitmap(Bitmap.createScaledBitmap(bmp, 240, 240 * bmp.height / bmp.width, true))
                statusView?.text = "Photo ${s.index} saved · ${"%.0f".format(Locale.US, s.pose.headingDeg)}°"
            } catch (e: Exception) {
                Log.e(TAG, "snap failed", e)
                statusView?.text = "Photo failed: ${e.message}"
                speaker.say("Photo failed.")
            } finally {
                capturing = false
            }
        }
    }

    private fun finishMapping() {
        val s = session ?: return
        camera.stop(); imu.stop()
        phase = Phase.PROCESSING
        show({
            title("Building your map…")
            spinner()
            progressText = body("Sending ${s.snaps.size} photos to Terra", 20f)
            progressBar = bar(s.snaps.size)
        })
        lifecycleScope.launch { speaker.speakAndWait("Building your map. ${s.snaps.size} photos.") }
        val client = OpenAIMappingClient(BuildConfig.OPENAI_API_KEY, Prompts(this))
        lifecycleScope.launch {
            try {
                s.saveAnchors(emptyList()) // start pose + compass frame marker
                val r = s.process(client) { label, done, total ->
                    runOnUiThread {
                        progressText?.text = if (done == 0) label else "$label $done of $total"
                        progressBar?.max = maxOf(1, total); progressBar?.progress = done
                    }
                }
                result = r
                phase = Phase.RESULTS
                showResultPage(0)
                speaker.say("Map ${s.name} saved. ${r.entries.size} places.")
            } catch (e: Exception) {
                Log.e(TAG, "processing failed", e)
                progressText?.text = "Failed: ${e.message}\nTap to retry"
                phase = Phase.MAPPING // tap = snap is harmless; double-tap retries
                speaker.say("Building the map failed. Double tap to retry.")
            }
        }
    }

    // ------------------------------------------------------------------ results (one page per photo)

    private fun showResultPage(p: Int) {
        val r = result ?: return
        val pages = 1 + r.snaps.size
        page = p.coerceIn(0, pages - 1)
        show({
            if (page == 0) {
                title("“${session?.name}” saved", GREEN)
                val c = r.classification
                body("${r.environment.displayName}" + (if (c != null) " · confidence %.2f".format(Locale.US, c.confidence) else ""), 20f, YELLOW)
                body("${r.snaps.size} photos · ${r.entries.size} map rows · ${session?.trail?.size ?: 0} trail points")
                if (c != null && c.evidence.isNotEmpty()) body("Evidence: " + c.evidence.joinToString(", "), 16f)
            } else {
                val s = r.snaps[page - 1]
                title("Photo ${s.index} · %.0f°".format(Locale.US, s.pose.headingDeg))
                image(BitmapFactory.decodeFile(s.imageFile.path, BitmapFactory.Options().apply { inSampleSize = 8 }), 200, 150)
                val look = s.look
                if (look == null) body("Error: ${s.error}", 16f, RED) else {
                    val f = look.features
                    val sb = StringBuilder()
                    if (f.place.isNotEmpty()) sb.append("Place: ${f.place}\n")
                    if (f.texts.isNotEmpty()) sb.append("Text: ${f.texts}\n")
                    if (f.objects.isNotEmpty()) sb.append("Objects: ${f.objects}\n")
                    if (f.hazard.isNotEmpty()) sb.append("Hazard: ${f.hazard}\n")
                    if (f.sceneNote.isNotEmpty()) sb.append(f.sceneNote)
                    body(sb.toString().trim(), 15f).maxLines = 9
                }
            }
            spacer()
            hint("page ${page + 1} of $pages · swipe = next · tap = done")
        })
    }
}
