package com.navagent.aura.xr

import android.util.Log
import androidx.xr.arcore.Anchor
import androidx.xr.arcore.AnchorCreateSuccess
import androidx.xr.arcore.TrackingState
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import com.navagent.aura.core.MapAlignment
import com.navagent.aura.core.Vec3
import com.navagent.aura.core.YawPose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Anchor persistence on the Aura dev kit (build UKQ1.260402.002):
 * without SCENE_UNDERSTANDING_COARSE the first Anchor.persist() fails and the NEXT call SIGSEGVs
 * inside libopenxr_android.so (oxr_device_anchor_persist null deref), killing the app.
 * So: request the permission, persist strictly one at a time, and after any failure never call
 * persist() again in that session.
 *
 * Verified 2026-12-07 with the permission granted: anchors create and TRACK fine, but persist()
 * never completes — the perception service logs "[Persistence] No image embedding was obtained from
 * the query of localization manager" / "Save map failure due to no associated annotation attached"
 * (XRMapAnnotationProvider never starts). Persistence is unusable on this build, so it is off.
 */
object AnchorSupport {
    const val PERSISTENCE_ENABLED = false // system map-save fails on this dev kit; see note above
    const val SCENE_PERMISSION = "android.permission.SCENE_UNDERSTANDING_COARSE"
}

private fun yawPoseOf(p: Pose): YawPose {
    val f = p.rotation * Vector3.Forward
    return YawPose(Vec3(p.translation.x, p.translation.y, p.translation.z), YawPose.yawOfForward(Vec3(f.x, f.y, f.z)))
}

/**
 * Mapping side: drops gravity-aligned anchors at the head position (start, every snap, every few
 * meters) and persists them with ARCore for Jetpack XR's local anchor persistence.
 */
class AnchorRecorder(private val session: Session, private val scope: CoroutineScope) {
    private val saved = ArrayList<SavedAnchor>()
    val anchors: List<SavedAnchor> get() = synchronized(saved) { saved.toList() }
    private val queue = kotlinx.coroutines.sync.Mutex()
    private var queued = 0
    val pending get() = queued
    /** Set after the first persist failure; persist() is never called again (the next call crashes). */
    @Volatile var broken = false
        private set
    var lastError: String? = null
        private set

    fun drop(head: HeadSample, label: String) {
        if (!head.tracking || broken) return
        val yaw = YawPose.yawOfForward(head.forward.planar)
        val pose = Pose(
            Vector3(head.position.x, head.position.y, head.position.z),
            Quaternion.fromAxisAngle(Vector3.Up, Math.toDegrees(yaw.toDouble()).toFloat()),
        )
        val result = try { Anchor.create(session, pose) } catch (e: Exception) {
            Log.e(TAG, "anchor create failed", e); return
        }
        if (result !is AnchorCreateSuccess) { Log.w(TAG, "anchor create: $result"); return }
        val anchor = result.anchor
        queued++
        scope.launch {
            try {
                queue.withLock {
                    if (broken) { anchor.detach(); return@withLock }
                    // Use the anchor's own reported pose so map-frame values match what loads later.
                    val st = withTimeoutOrNull(5_000) { anchor.state.first { it.trackingState == TrackingState.TRACKING } }
                        ?: anchor.state.value
                    val inMap = yawPoseOf(st.pose)
                    try {
                        val uuid = anchor.persist()
                        synchronized(saved) { saved += SavedAnchor(uuid, inMap, label) }
                        Log.i(TAG, "anchor persisted $label uuid=$uuid anchorPose=${st.pose.translation} head=${head.position}")
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        broken = true
                        lastError = e.message ?: e.toString()
                        Log.e(TAG, "anchor persist failed ($label) — disabling persistence for this session", e)
                    }
                }
            } finally {
                queued--
            }
        }
    }

    companion object { const val TAG = "NavAgentAura" }
}

/**
 * Navigate side (NavAgent "Finding saved AR map…" → "LOCALIZED"): loads every saved anchor and,
 * as soon as one is tracked, solves the map↔current transform. Keeps using the tracked anchor
 * nearest to the user so drift stays small along long routes.
 */
class MapLocalizer(private val session: Session, private val scope: CoroutineScope) {
    private val _alignment = MutableStateFlow<MapAlignment?>(null)
    val alignment: StateFlow<MapAlignment?> = _alignment
    private val _status = MutableStateFlow("Finding saved map…")
    val status: StateFlow<String> = _status

    private val live = HashMap<UUID, YawPose>()
    private var saved: List<SavedAnchor> = emptyList()
    private val jobs = ArrayList<Job>()
    private val loaded = ArrayList<Anchor>()

    /** Loads the anchors; returns how many loaded. */
    fun start(anchors: List<SavedAnchor>): Int {
        saved = anchors
        var ok = 0
        for (a in anchors) {
            val res = try { Anchor.load(session, a.uuid) } catch (e: Exception) {
                Log.w(TAG, "anchor load ${a.uuid} failed: $e"); continue
            }
            if (res !is AnchorCreateSuccess) { Log.w(TAG, "anchor load ${a.uuid}: $res"); continue }
            ok++
            loaded += res.anchor
            jobs += scope.launch {
                res.anchor.state.collect { st ->
                    if (st.trackingState == TrackingState.TRACKING) {
                        val first = synchronized(live) { live.isEmpty() }
                        synchronized(live) { live[a.uuid] = yawPoseOf(st.pose) }
                        if (first) Log.i(TAG, "LOCALIZED via anchor ${a.label} ${a.uuid}")
                    } else {
                        synchronized(live) { live.remove(a.uuid) }
                    }
                }
            }
        }
        _status.value = if (ok == 0) "No saved anchors could be loaded" else "Finding saved map… ($ok anchors loaded)"
        Log.i(TAG, "loaded $ok/${anchors.size} anchors")
        return ok
    }

    /** Recompute alignment using the tracked anchor closest to the user (in current frame). */
    fun update(headNow: Vec3?) {
        val tracked = synchronized(live) { live.toMap() }
        if (tracked.isEmpty()) {
            if (_alignment.value == null) return
            return // keep the last good alignment while anchors are momentarily lost
        }
        val best = tracked.entries.minByOrNull { (_, p) -> if (headNow == null) 0f else (p.position - headNow).planar.length }!!
        val inMap = saved.first { it.uuid == best.key }.inMap
        _alignment.value = MapAlignment.fromAnchor(inMap, best.value)
        _status.value = "LOCALIZED · ${tracked.size} anchor${if (tracked.size == 1) "" else "s"} tracked"
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        loaded.forEach { runCatching { it.detach() } }
        jobs.clear(); loaded.clear()
    }

    companion object { const val TAG = "NavAgentAura" }
}

