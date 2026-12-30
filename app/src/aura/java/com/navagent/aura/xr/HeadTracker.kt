package com.navagent.aura.xr

import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.xr.arcore.ArDevice
import androidx.xr.arcore.TrackingState
import androidx.xr.runtime.AnchorPersistenceMode
import androidx.xr.runtime.Config
import androidx.xr.runtime.DeviceTrackingMode
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionConfigureSuccess
import androidx.xr.runtime.SessionCreateApkRequired
import androidx.xr.runtime.SessionCreateSuccess
import androidx.xr.runtime.SessionCreateUnsupportedDevice
import androidx.xr.runtime.math.Vector3
import com.navagent.aura.core.Vec3
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Replaces Clew's ARSessionManager: an ARCore for Jetpack XR session with 6DoF device tracking.
 * The Session follows the activity lifecycle by itself (it pauses when the activity pauses).
 */
class HeadTracker(
    private val activity: ComponentActivity,
    /** Needed to save/load map anchors (NavAgent's saved-AR-map equivalent). */
    private val persistAnchors: Boolean = false,
) {
    private val _latest = MutableStateFlow<HeadSample?>(null)
    val latest: StateFlow<HeadSample?> = _latest

    private val _status = MutableStateFlow("Starting head tracking…")
    val status: StateFlow<String> = _status

    var session: Session? = null
        private set

    /** Emits the session once it is configured. */
    private val _ready = MutableStateFlow<Session?>(null)
    val ready: StateFlow<Session?> = _ready

    fun start() {
        activity.lifecycleScope.launch {
            val result = try {
                Session.create(activity)
            } catch (e: Exception) {
                fail("Session.create threw: $e"); return@launch
            }
            val s = when (result) {
                is SessionCreateSuccess -> result.session
                is SessionCreateApkRequired -> { fail("Missing required APK: ${result.requiredApk}"); return@launch }
                is SessionCreateUnsupportedDevice -> { fail("Device not supported by ARCore for Jetpack XR"); return@launch }
                else -> { fail("Session create failed: $result"); return@launch }
            }
            session = s

            val builder = Config.Builder().setDeviceTracking(DeviceTrackingMode.SPATIAL)
            if (persistAnchors) builder.setAnchorPersistence(AnchorPersistenceMode.LOCAL)
            val config = builder.build()
            val cfg = try { s.configure(config) } catch (e: Exception) {
                fail("configure threw: $e"); return@launch
            }
            if (cfg !is SessionConfigureSuccess) { fail("configure failed: $cfg"); return@launch }

            _status.value = "Head tracking started"
            _ready.value = s
            Log.i(TAG, "XR session configured: SPATIAL tracking, anchor persistence=$persistAnchors")

            ArDevice.getInstance(s).state.collect { st ->
                val p = st.devicePose
                val f = p.rotation * Vector3.Forward
                val r = p.rotation * Vector3.Right
                val q = p.rotation
                _latest.value = HeadSample(
                    position = Vec3(p.translation.x, p.translation.y, p.translation.z),
                    forward = Vec3(f.x, f.y, f.z),
                    tracking = st.trackingState == TrackingState.TRACKING,
                    timeMs = android.os.SystemClock.elapsedRealtime(),
                    right = Vec3(r.x, r.y, r.z),
                    rotation = floatArrayOf(q.x, q.y, q.z, q.w),
                )
            }
        }
    }

    private fun fail(msg: String) {
        Log.e(TAG, msg)
        _status.value = msg
    }

    companion object { const val TAG = "AuraClew" }
}
