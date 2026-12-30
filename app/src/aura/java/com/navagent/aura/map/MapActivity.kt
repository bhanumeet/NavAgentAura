package com.navagent.aura.map

import android.Manifest
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaActionSound
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.navagent.aura.BuildConfig
import com.navagent.aura.navagent.OpenAIMappingClient
import com.navagent.aura.navagent.Prompts
import com.navagent.aura.core.Vec3
import com.navagent.aura.feedback.Listener
import com.navagent.aura.navagent.MapStore
import com.navagent.aura.xr.AnchorRecorder
import com.navagent.aura.xr.AnchorSupport
import com.navagent.aura.xr.HeadSample
import com.navagent.aura.xr.HeadTracker
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * NavAgent "Map" mode on Aura (manual capture):
 *  Start -> camera preview + AR trail. Tap the puck (or the preview) to snap a photo with pose + IMU.
 *  Stop  -> every snap goes to Terra (classify once, then describe each) behind a loading screen,
 *  then the scene descriptions are shown and the NavAgent CSV is written.
 */
class MapActivity : ComponentActivity() {

    private enum class Phase { IDLE, MAPPING, PROCESSING, RESULTS }

    private lateinit var tracker: HeadTracker
    private lateinit var camera: CameraCapture
    private lateinit var imu: ImuRecorder
    private val shutter = MediaActionSound()

    private var phase = Phase.IDLE
    private var session: MapSession? = null
    private var capturing = false
    private var lastResult: MapResult? = null
    private var anchors: AnchorRecorder? = null
    private var lastAnchorAt: Vec3? = null
    private lateinit var listener: Listener
    private var nameField: EditText? = null

    private lateinit var root: FrameLayout

    // mapping-screen views
    private var preview: PreviewView? = null
    private var hud: TextView? = null
    private var statusLine: TextView? = null
    private var thumb: ImageView? = null
    private var flash: View? = null
    // processing-screen views
    private var progressText: TextView? = null
    private var progressBar: ProgressBar? = null

    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            Log.i(TAG, "permissions: $res")
            tracker.start()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tracker = HeadTracker(this, persistAnchors = AnchorSupport.PERSISTENCE_ENABLED)
        listener = Listener(this)
        camera = CameraCapture(this)
        imu = ImuRecorder(this)
        shutter.load(MediaActionSound.SHUTTER_CLICK)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        showIdle()

        permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, "android.permission.HEAD_TRACKING", AnchorSupport.SCENE_PERMISSION))

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val s = tracker.latest.value
                    if (phase == Phase.MAPPING && s != null) {
                        session?.noteTrail(s)
                        maybeDropTrailAnchor(s)
                    }
                    if (phase == Phase.MAPPING) renderHud()
                    delay(100)
                }
            }
        }
    }

    override fun onDestroy() {
        camera.stop()
        imu.stop()
        shutter.release()
        listener.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ actions

    private fun startMapping() {
        val raw = nameField?.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) { nameField?.error = "Name this map first"; return }
        val xr = tracker.ready.value
        if (xr == null) { nameField?.error = "Head tracking not ready yet"; return }
        val name = MapStore.uniqueName(this, raw)
        session = MapSession(this, name)
        anchors = if (AnchorSupport.PERSISTENCE_ENABLED) AnchorRecorder(xr, lifecycleScope) else null
        lastAnchorAt = null
        Log.i(TAG, "mapping '$name'")
        phase = Phase.MAPPING
        showMapping()
        imu.start()
        camera.onStatus = { msg -> runOnUiThread { statusLine?.text = msg } }
        camera.start(this, preview!!)
    }

    private fun snap() {
        if (phase != Phase.MAPPING || capturing) return
        val head = tracker.latest.value
        if (head == null || !head.tracking) { statusLine?.text = "Waiting for head tracking…"; return }
        val imuNow = imu.snapshot()            // stamp pose + IMU at the moment of the tap
        capturing = true
        shutter.play(MediaActionSound.SHUTTER_CLICK)
        flash?.apply { alpha = 0.8f; animate().alpha(0f).setDuration(250).start() }
        lifecycleScope.launch {
            try {
                val bmp = camera.takePicture()
                val s = session!!.addSnap(bmp, head, imuNow)
                anchors?.drop(head, "snap ${s.index}")
                thumb?.setImageBitmap(bmp)
                statusLine?.text = "Snap ${s.index} saved · ${"%.0f".format(Locale.US, s.pose.headingDeg)}°"
            } catch (e: Exception) {
                Log.e(TAG, "snap failed", e)
                statusLine?.text = "Snap failed: ${e.message}"
            } finally {
                capturing = false
            }
        }
    }

    private fun stopMapping() {
        val s = session ?: return
        if (phase == Phase.MAPPING) {
            camera.stop()
            imu.stop()
        }
        phase = Phase.PROCESSING
        showProcessing()
        val client = OpenAIMappingClient(BuildConfig.OPENAI_API_KEY, Prompts(this))
        lifecycleScope.launch {
            try {
                // Let in-flight anchor persists finish, then save them (NavAgent saves its AR map here).
                progressText?.text = "Saving AR anchors…"
                val rec = anchors
                if (rec != null) {
                    var waited = 0
                    while (rec.pending > 0 && waited < 15_000) { delay(250); waited += 250 }
                }
                // Always written: holds the start pose used for start-point localization.
                s.saveAnchors(rec?.anchors ?: emptyList())
                val result = s.process(client) { label, done, total ->
                    runOnUiThread {
                        progressText?.text = if (done == 0) label else "$label $done of $total"
                        progressBar?.max = total
                        progressBar?.progress = done
                    }
                }
                lastResult = result
                phase = Phase.RESULTS
                showResults(result)
            } catch (e: Exception) {
                Log.e(TAG, "processing failed", e)
                progressText?.text = "Failed: ${e.message}"
                root.addView(button("Retry") { stopMapping() }, FrameLayout.LayoutParams(dp(260), dp(72), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(32) })
            }
        }
    }

    // ------------------------------------------------------------------ input
    // The puck's touchpad and keys arrive as ordinary input events. Every one is logged so we
    // can see exactly what a puck tap produces on this build.

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        Log.i(TAG, "key: ${KeyEvent.keyCodeToString(event.keyCode)} action=${event.action} source=0x${Integer.toHexString(event.source)} dev=${event.device?.name}")
        if (phase == Phase.MAPPING && event.action == KeyEvent.ACTION_UP && event.keyCode in SNAP_KEYS) {
            snap(); return true
        }
        if (phase == Phase.MAPPING && event.keyCode in SNAP_KEYS) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked != MotionEvent.ACTION_HOVER_MOVE) {
            Log.i(TAG, "generic: ${MotionEvent.actionToString(ev.action)} buttons=${ev.buttonState} source=0x${Integer.toHexString(ev.source)} dev=${ev.device?.name}")
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_UP) {
            Log.i(TAG, "touch: ${MotionEvent.actionToString(ev.action)} source=0x${Integer.toHexString(ev.source)} tool=${ev.getToolType(0)} dev=${ev.device?.name}")
        }
        return super.dispatchTouchEvent(ev)
    }

    // ------------------------------------------------------------------ screens

    private fun showIdle() {
        root.removeAllViews()
        val col = column()
        col.addView(title("Map"))
        col.addView(body("Name the map, stand at your starting point and press Start.\nRemember this spot and the way you face — Navigate starts from here.\nWhile mapping, tap the puck to snap a photo.\nPress Stop when done — all photos are described by Terra and the map is saved."))
        val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val field = EditText(this).apply {
            hint = "Map name (e.g. 3rd floor lab)"
            textSize = 24f; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            background = GradientDrawable().apply { setColor(Color.rgb(40, 40, 40)); cornerRadius = dp(16).toFloat() }
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        nameField = field
        nameRow.addView(field, LinearLayout.LayoutParams(0, dp(80), 1f))
        nameRow.addView(secondaryButton("🎤 Say") {
            field.hint = "Listening…"
            listener.listen({ partial -> field.setText(partial) }) { text ->
                field.hint = "Map name (e.g. 3rd floor lab)"
                if (text != null) field.setText(text)
            }
        }, LinearLayout.LayoutParams(dp(160), dp(80)).apply { leftMargin = dp(12) })
        col.addView(nameRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        col.addView(button("Start mapping") { startMapping() }, wide())
        col.addView(secondaryButton("Back") { finish() }, wide())
        root.addView(col, matchParent())
    }

    private fun showMapping() {
        root.removeAllViews()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(16), dp(16), dp(16), dp(16)) }

        val previewFrame = FrameLayout(this)
        val pv = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
            setOnClickListener { snap() }
        }
        preview = pv
        previewFrame.addView(pv, matchParent())
        flash = View(this).apply { setBackgroundColor(Color.WHITE); alpha = 0f; isClickable = false }
        previewFrame.addView(flash, matchParent())
        row.addView(previewFrame, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3f))

        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, 0, 0) }
        side.addView(title("Mapping").apply { gravity = Gravity.START })
        statusLine = body("Tap the puck to snap").apply { gravity = Gravity.START; setTextColor(YELLOW) }
        side.addView(statusLine)
        hud = mono("")
        side.addView(hud)
        thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true }
        side.addView(thumb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        side.addView(button("Snap") { snap() }, wide())
        side.addView(stopButton("Stop mapping") { stopMapping() }, wide())
        row.addView(side, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2f))
        root.addView(row, matchParent())
    }

    private fun showProcessing() {
        root.removeAllViews()
        val col = column()
        col.addView(ProgressBar(this).apply { isIndeterminate = true; indeterminateTintList = android.content.res.ColorStateList.valueOf(YELLOW) },
            LinearLayout.LayoutParams(dp(120), dp(120)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        col.addView(title("Building your map…"))
        progressText = body("Sending ${session?.snaps?.size ?: 0} photos to Terra")
        col.addView(progressText)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = maxOf(1, session?.snaps?.size ?: 1); progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(YELLOW)
        }
        col.addView(progressBar, LinearLayout.LayoutParams(dp(520), dp(24)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(16) })
        root.addView(col, matchParent())
    }

    private fun showResults(r: MapResult) {
        root.removeAllViews()
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(20), dp(24), dp(20)) }
        val c = r.classification
        val savedName = session?.name ?: ""
        list.addView(title(if (r.snaps.isEmpty()) "“$savedName” saved · no photos" else "“$savedName” saved · ${r.environment.displayName}").apply { gravity = Gravity.START })
        if (c != null) {
            list.addView(body("Environment ${c.environment} · confidence ${"%.2f".format(Locale.US, c.confidence)}\nEvidence: ${c.evidence.joinToString(", ")}").apply { gravity = Gravity.START })
        }
        list.addView(mono("${r.entries.size} rows · ${session?.trail?.size ?: 0} trail points · ${anchors?.anchors?.size ?: 0} AR anchors\n${r.csvFile?.path ?: r.folder.path}"))

        for (s in r.snaps) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(16), dp(16), dp(16), dp(16))
                background = GradientDrawable().apply { setColor(Color.rgb(28, 28, 28)); cornerRadius = dp(16).toFloat() }
            }
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(BitmapFactory.decodeFile(s.imageFile.path, BitmapFactory.Options().apply { inSampleSize = 4 }))
            }
            card.addView(img, LinearLayout.LayoutParams(dp(260), dp(195)))
            val text = StringBuilder()
            text.append("Snap ${s.index} · x %.2f z %.2f · yaw %.0f° · pitch %.0f°\n".format(Locale.US, s.pose.eastM, -s.pose.northM, s.pose.headingDeg, s.pose.pitchDeg))
            val look = s.look
            if (look == null) {
                text.append("Error: ${s.error}")
            } else {
                val f = look.features
                if (f.place.isNotEmpty()) text.append("Place: ${f.place}\n")
                if (f.texts.isNotEmpty()) text.append("Texts: ${f.texts}\n")
                if (f.objects.isNotEmpty()) text.append("Objects: ${f.objects}\n")
                text.append("Decision: ${f.decision.ifEmpty { "—" }} · Hazard: ${f.hazard}\n")
                if (f.sceneNote.isNotEmpty()) text.append("\n${f.sceneNote}")
            }
            card.addView(TextView(this).apply {
                this.text = text.toString().trim(); textSize = 17f; setTextColor(Color.WHITE); setPadding(dp(20), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            list.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(button("New map") { phase = Phase.IDLE; session = null; showIdle() }, LinearLayout.LayoutParams(0, dp(80), 1f).apply { rightMargin = dp(12) })
        buttons.addView(secondaryButton("Home") { finish() }, LinearLayout.LayoutParams(0, dp(80), 1f))
        list.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })

        root.addView(ScrollView(this).apply { addView(list) }, matchParent())
    }

    /** Extra anchors every few meters so Navigate can relocalize anywhere along the route. */
    private fun maybeDropTrailAnchor(s: HeadSample) {
        val rec = anchors ?: return
        if (!s.tracking) return
        val last = lastAnchorAt
        if (last == null || (s.position - last).planar.length >= ANCHOR_SPACING_M) {
            lastAnchorAt = s.position
            rec.drop(s, if (last == null) "start" else "trail")
        }
    }

    private fun renderHud() {
        val s = tracker.latest.value
        val ses = session ?: return
        hud?.text = if (s == null) tracker.status.value else {
            val p = s.toCameraPose()
            "%s · %s\nx %.2f  z %.2f  up %.2f\nyaw %.0f°  pitch %.0f°  roll %.0f°\nsnaps %d · trail %d pts · anchors %d".format(
                Locale.US, ses.name, if (s.tracking) "TRACKING" else "NOT TRACKING",
                p.eastM, -p.northM, p.upM, p.headingDeg, p.pitchDeg, p.rollDeg, ses.snaps.size, ses.trail.size, anchors?.anchors?.size ?: 0
            )
        }
    }

    // ------------------------------------------------------------------ view helpers
    // Optical see-through: black renders as transparent, so use high-contrast light-on-dark.

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun matchParent() = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    private fun wide() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(80)).apply { topMargin = dp(14) }
    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(64), dp(32), dp(64), dp(32))
    }
    private fun title(t: String) = TextView(this).apply {
        text = t; textSize = 34f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        setPadding(0, dp(8), 0, dp(8))
    }
    private fun body(t: String) = TextView(this).apply {
        text = t; textSize = 20f; setTextColor(Color.rgb(220, 220, 220)); gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(6))
    }
    private fun mono(t: String) = TextView(this).apply {
        text = t; textSize = 16f; setTextColor(Color.rgb(170, 170, 170)); typeface = Typeface.MONOSPACE; setPadding(0, dp(8), 0, dp(8))
    }
    private fun styled(b: Button, bg: Int, fg: Int) = b.apply {
        textSize = 24f; isAllCaps = false; setTextColor(fg)
        background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(20).toFloat() }
    }
    private fun button(t: String, onClick: () -> Unit) = styled(Button(this), YELLOW, Color.BLACK).apply { text = t; setOnClickListener { onClick() } }
    private fun secondaryButton(t: String, onClick: () -> Unit) = styled(Button(this), Color.rgb(60, 60, 60), Color.WHITE).apply { text = t; setOnClickListener { onClick() } }
    private fun stopButton(t: String, onClick: () -> Unit) = styled(Button(this), Color.rgb(200, 40, 40), Color.WHITE).apply { text = t; setOnClickListener { onClick() } }

    companion object {
        const val TAG = "NavAgentAura"
        const val ANCHOR_SPACING_M = 4f
        val YELLOW = Color.rgb(255, 214, 0)
        val SNAP_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_CAMERA,
            KeyEvent.KEYCODE_VOLUME_UP,
        )
    }
}
