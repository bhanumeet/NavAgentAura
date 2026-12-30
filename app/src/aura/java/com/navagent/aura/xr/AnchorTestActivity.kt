package com.navagent.aura.xr

import android.os.Bundle
import android.util.Log
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.xr.arcore.Anchor
import androidx.xr.arcore.AnchorCreateSuccess
import androidx.xr.arcore.TrackingState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Debug self-test for anchor persistence (launch over adb):
 *   adb shell am start -n com.navagent.aura/.xr.AnchorTestActivity
 * Reloads anchors persisted by earlier runs (cross-session check), then persists one new anchor.
 */
class AnchorTestActivity : ComponentActivity() {
    private lateinit var tracker: HeadTracker
    private lateinit var out: TextView

    private fun say(t: String) { Log.i(TAG, "ANCHORTEST $t"); out.append(t + "\n") }

    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        say("permissions $r"); tracker.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        out = TextView(this).apply { textSize = 18f; setTextColor(android.graphics.Color.WHITE); setBackgroundColor(android.graphics.Color.BLACK) }
        setContentView(out)
        tracker = HeadTracker(this, persistAnchors = true)
        perms.launch(arrayOf("android.permission.HEAD_TRACKING", AnchorSupport.SCENE_PERMISSION))
        lifecycleScope.launch {
            val session = tracker.ready.first { it != null }!!
            val head = withTimeoutOrNull(20_000) { tracker.latest.first { it?.tracking == true } }
            if (head == null) { say("no head tracking"); return@launch }
            say("tracking at ${head.position}")

            val previous = try { Anchor.getPersistedAnchorUuids(session) } catch (e: Exception) { say("getPersistedAnchorUuids threw $e"); emptyList() }
            say("persisted uuids from earlier runs: ${previous.size} $previous")
            for (uuid in previous.takeLast(3)) {
                val r = try { Anchor.load(session, uuid) } catch (e: Exception) { say("load $uuid threw $e"); continue }
                if (r !is AnchorCreateSuccess) { say("load $uuid -> $r"); continue }
                val st = withTimeoutOrNull(15_000) { r.anchor.state.first { it.trackingState == TrackingState.TRACKING } }
                say("load $uuid -> ${if (st == null) "NOT tracked in 15s (state ${r.anchor.state.value.trackingState})" else "TRACKING at ${st.pose.translation}"}")
            }

            // 1) Does a freshly created anchor ever become TRACKING? (no persist yet)
            val h = tracker.latest.value!!
            val pose = androidx.xr.runtime.math.Pose(
                androidx.xr.runtime.math.Vector3(h.position.x, h.position.y, h.position.z - 1f),
                androidx.xr.runtime.math.Quaternion.Identity,
            )
            val created = Anchor.create(session, pose)
            say("create (1 m ahead) -> $created")
            val a = (created as? AnchorCreateSuccess)?.anchor ?: return@launch
            for (i in 1..10) {
                delay(1000)
                val st = a.state.value
                say("t=${i}s anchor tracking=${st.trackingState} pose=${st.pose.translation}")
            }
            // 2) Persist it and watch whether it ever completes.
            val job = launch {
                try { say("PERSIST OK uuid=${a.persist()}") } catch (e: Exception) { say("PERSIST threw $e") }
            }
            for (i in 1..20) {
                delay(1000)
                if (job.isCompleted) break
                say("t=${i}s persist pending, tracking=${a.state.value.trackingState}")
            }
            if (!job.isCompleted) say("PERSIST still pending after 20 s")
            say("done")
        }
    }

    companion object { const val TAG = "NavAgentAura" }
}
