package com.navagent.aura

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.navagent.aura.core.NavEvent
import com.navagent.aura.core.RouteFollower
import com.navagent.aura.core.Vec3
import com.navagent.aura.core.yawFromForward
import com.navagent.aura.feedback.Feedback
import com.navagent.aura.xr.HeadSample
import com.navagent.aura.xr.HeadTracker
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

/**
 * Clew's core flow on Aura: record a path by walking, then get guided back along it.
 *
 * States mirror the subset of Clew's AppState that matters for path retracing:
 * mainScreen -> recordingRoute -> readyToNavigateOrPause -> navigatingRoute -> mainScreen.
 */
class ClewActivity : ComponentActivity() {

    private enum class AppState { IDLE, RECORDING, READY_TO_NAVIGATE, NAVIGATING }

    private lateinit var tracker: HeadTracker
    private lateinit var feedback: Feedback

    private var state = AppState.IDLE
    private val crumbs = ArrayList<Vec3>()
    private val crumbLog = StringBuilder()
    private var lastCrumbMs = 0L
    private var follower: RouteFollower? = null
    private var lastDirectionText = ""
    private var trackingLostAnnounced = false

    private lateinit var title: TextView
    private lateinit var info: TextView
    private lateinit var debug: TextView
    private lateinit var primary: Button
    private lateinit var secondary: Button

    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            Log.i(TAG, "permissions: $res")
            tracker.start()
        }

    private val debugReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getStringExtra("cmd")) {
                "primary" -> onPrimary()
                "secondary" -> onSecondary()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        feedback = Feedback(this)
        tracker = HeadTracker(this)
        buildUi()
        render()

        permissionRequest.launch(arrayOf(HEAD_TRACKING_PERMISSION))

        // Development hook so the app can be driven over adb:
        //   adb shell am broadcast -a com.navagent.aura.CMD --es cmd primary
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            registerReceiver(debugReceiver, IntentFilter(ACTION_CMD), RECEIVER_EXPORTED)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    tick()
                    delay(LOOP_MS)
                }
            }
        }
    }

    override fun onDestroy() {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) unregisterReceiver(debugReceiver)
        feedback.release()
        super.onDestroy()
    }

    // ---- main loop (replaces Clew's dropCrumb / followCrumb / getHapticFeedback timers) ----

    private fun tick() {
        val s = tracker.latest.value
        val now = SystemClock.elapsedRealtime()
        if (s == null || !s.tracking) {
            if (state == AppState.RECORDING || state == AppState.NAVIGATING) {
                if (!trackingLostAnnounced) {
                    feedback.speak("Tracking lost. Look around slowly.")
                    trackingLostAnnounced = true
                }
            }
            renderDebug(s)
            return
        }
        trackingLostAnnounced = false
        val yaw = yawFromForward(s.forward)

        when (state) {
            AppState.RECORDING -> if (now - lastCrumbMs >= CRUMB_INTERVAL_MS) {
                lastCrumbMs = now
                crumbs += s.position
                crumbLog.append("${s.timeMs},${s.position.x},${s.position.y},${s.position.z},")
                    .append("${s.forward.x},${s.forward.y},${s.forward.z}\n")
            }
            AppState.NAVIGATING -> follower?.let { f ->
                for (e in f.update(s.position, yaw, now)) handle(e)
                f.directions(s.position, yaw)?.let { d ->
                    lastDirectionText = "Next: ${d.clockDirection} o'clock, ${"%.1f".format(d.distance)} m"
                }
            }
            else -> Unit
        }
        renderDebug(s)
        if (state == AppState.RECORDING || state == AppState.NAVIGATING) render()
    }

    private fun handle(e: NavEvent) {
        Log.i(TAG, "event: $e")
        when (e) {
            is NavEvent.Speak -> feedback.speak(e.text)
            NavEvent.OnTrackTick -> feedback.onTrackTick()
            is NavEvent.KeypointReached -> feedback.keypointReached()
            NavEvent.Arrived -> {
                feedback.arrived()
                state = AppState.IDLE
                follower = null
                render()
            }
        }
    }

    // ---- actions ----

    private fun onPrimary() {
        val s = tracker.latest.value
        when (state) {
            AppState.IDLE, AppState.READY_TO_NAVIGATE -> if (state == AppState.READY_TO_NAVIGATE) {
                startNavigation(s)
            } else {
                startRecording(s)
            }
            AppState.RECORDING -> stopRecording()
            AppState.NAVIGATING -> follower?.let { f ->
                if (s != null) f.repeatDirections(s.position, yawFromForward(s.forward), SystemClock.elapsedRealtime())
                    ?.let { feedback.speak(it.text) }
            }
        }
        render()
    }

    private fun onSecondary() {
        when (state) {
            AppState.READY_TO_NAVIGATE -> startRecording(tracker.latest.value)
            AppState.RECORDING, AppState.NAVIGATING -> {
                state = if (crumbs.size >= 2) AppState.READY_TO_NAVIGATE else AppState.IDLE
                follower = null
                feedback.speak("Stopped")
            }
            AppState.IDLE -> Unit
        }
        render()
    }

    private fun startRecording(s: HeadSample?) {
        if (s == null || !s.tracking) { feedback.speak("Waiting for head tracking"); return }
        crumbs.clear()
        crumbLog.setLength(0)
        crumbLog.append("t_ms,x,y,z,fx,fy,fz\n")
        lastCrumbMs = 0
        state = AppState.RECORDING
        feedback.speak("Recording. Walk your route, then press stop.")
    }

    private fun stopRecording() {
        if (crumbs.size < 2) {
            state = AppState.IDLE
            feedback.speak("Route too short")
            return
        }
        state = AppState.READY_TO_NAVIGATE
        saveCrumbs()
        feedback.speak("Route recorded. Press navigate to go back to the start.")
    }

    private fun startNavigation(s: HeadSample?) {
        if (s == null || !s.tracking) { feedback.speak("Waiting for head tracking"); return }
        val f = RouteFollower(crumbs.toList(), s.position)
        Log.i(TAG, "navigating ${crumbs.size} crumbs -> ${f.keypoints.size} keypoints: ${f.keypoints}")
        follower = f
        state = AppState.NAVIGATING
    }

    private fun saveCrumbs() {
        try {
            val dir = File(getExternalFilesDir(null), "routes").apply { mkdirs() }
            val file = File(dir, "route_${System.currentTimeMillis()}.csv")
            file.writeText(crumbLog.toString())
            Log.i(TAG, "saved ${crumbs.size} crumbs to $file")
        } catch (e: Exception) {
            Log.e(TAG, "could not save crumbs", e)
        }
    }

    // ---- input: puck / keyboard / volume buttons ----

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_SPACE -> { onPrimary(); true }
        KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_ESCAPE -> { onSecondary(); true }
        else -> super.onKeyDown(keyCode, event)
    }

    // ---- UI: optical see-through, so black = transparent. High contrast, big text. ----

    private fun buildUi() {
        val pad = (24 * resources.displayMetrics.density).toInt()
        fun text(sizeSp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            textSize = sizeSp
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, pad / 3, 0, pad / 3)
        }
        fun button() = Button(this).apply {
            textSize = 26f
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.rgb(255, 214, 0))
            isAllCaps = false
            minHeight = (88 * resources.displayMetrics.density).toInt()
        }
        title = text(30f, Color.WHITE, bold = true)
        info = text(22f, Color.rgb(255, 214, 0))
        debug = text(15f, Color.rgb(180, 180, 180)).apply { typeface = Typeface.MONOSPACE }
        primary = button().apply { setOnClickListener { onPrimary() } }
        secondary = button().apply {
            setBackgroundColor(Color.rgb(60, 60, 60)); setTextColor(Color.WHITE)
            setOnClickListener { onSecondary() }
        }
        val lp = { LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 } }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(pad, pad, pad, pad)
            addView(title, lp()); addView(info, lp())
            addView(primary, lp()); addView(secondary, lp()); addView(debug, lp())
        })
    }

    private fun render() {
        when (state) {
            AppState.IDLE -> {
                title.text = "Aura Clew"
                info.text = "Stand at your starting point, then start recording."
                primary.text = "Start recording"
                secondary.visibility = View.GONE
            }
            AppState.RECORDING -> {
                title.text = "Recording…"
                info.text = "${crumbs.size} crumbs · ${pathLength().roundToInt()} m walked"
                primary.text = "Stop recording"
                secondary.text = "Cancel"; secondary.visibility = View.VISIBLE
            }
            AppState.READY_TO_NAVIGATE -> {
                title.text = "Route recorded"
                info.text = "${crumbs.size} crumbs · ${pathLength().roundToInt()} m"
                primary.text = "Navigate back to start"
                secondary.text = "Record again"; secondary.visibility = View.VISIBLE
            }
            AppState.NAVIGATING -> {
                val f = follower
                title.text = "Navigating"
                info.text = if (f == null) "" else "Keypoint ${minOf(f.index + 1, f.keypoints.size)} of ${f.keypoints.size}\n$lastDirectionText"
                primary.text = "Repeat directions"
                secondary.text = "Stop navigation"; secondary.visibility = View.VISIBLE
            }
        }
    }

    private fun renderDebug(s: HeadSample?) {
        debug.text = if (s == null) tracker.status.value else {
            val yawDeg = Math.toDegrees(yawFromForward(s.forward).toDouble())
            "%s  pos %.2f %.2f %.2f  yaw %.0f°".format(
                if (s.tracking) "TRACKING" else "NOT TRACKING", s.position.x, s.position.y, s.position.z, yawDeg
            )
        }
    }

    private fun pathLength(): Float {
        var d = 0f
        for (i in 1 until crumbs.size) d += (crumbs[i] - crumbs[i - 1]).planar.length
        return d
    }

    companion object {
        const val TAG = "AuraClew"
        const val ACTION_CMD = "com.navagent.aura.CMD"
        const val HEAD_TRACKING_PERMISSION = "android.permission.HEAD_TRACKING"
        const val CRUMB_INTERVAL_MS = 300L  // Clew's dropCrumb timer
        const val LOOP_MS = 50L             // 20 Hz feedback loop (Clew: 100 Hz haptic timer)
    }
}
