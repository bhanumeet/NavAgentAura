package com.navagent.aura.xr

import android.app.Activity
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import io.github.alexskuznetsov.xrspatial.PoseListener
import io.github.alexskuznetsov.xrspatial.PoseSample
import io.github.alexskuznetsov.xrspatial.SampleQuality
import io.github.alexskuznetsov.xrspatial.SpatialError
import io.github.alexskuznetsov.xrspatial.TrackingConfidence
import io.github.alexskuznetsov.xrspatial.TrackingState
import io.github.alexskuznetsov.xrspatial.XrSpatialSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 6DoF head pose from the X3 Pro's own SLAM (OpenXR runtime), for a normal Android-View screen.
 * The runtime needs an EGL window surface to present into; [surfaceView] goes BEHIND the UI and only
 * ever receives black (= see-through) frames, so the UI on top stays visible.
 *
 * Frame (OpenXR LOCAL): metres, +Y up, -Z = where the wearer looked when the session started.
 * A new session (after pause / focus loss) starts a new frame: [PoseSample.sessionEpoch] changes.
 */
class SlamTracker(private val activity: Activity) {
    val surfaceView = SurfaceView(activity)
    private val session = XrSpatialSession(activity, surfaceView, XrSpatialSession.Config(appName = "navagent", waitingHud = false))

    private val _latest = MutableStateFlow<PoseSample?>(null)
    /** Latest USABLE pose (render thread writes, ~60 Hz). */
    val latest: StateFlow<PoseSample?> = _latest
    private val _status = MutableStateFlow("starting")
    val status: StateFlow<String> = _status
    @Volatile var confidence: TrackingConfidence = TrackingConfidence.NONE; private set

    private var resumed = false
    private var surfaceReady = false
    private var running = false

    init {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { surfaceReady = true; maybeStart() }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceReady = false; session.stop() }
        })
    }

    fun onResume() { resumed = true; maybeStart() }
    fun onPause() { resumed = false; session.stop() }
    fun onWindowFocusChanged(hasFocus: Boolean) { session.onWindowFocusChanged(hasFocus); maybeStart() }

    private fun maybeStart() {
        if (running || !resumed || !surfaceReady || !activity.hasWindowFocus()) return
        running = true
        _status.value = "starting"
        session.start(listener).onFailure { e ->
            Log.e(TAG, "SLAM start failed: $e"); _status.value = "unavailable"; running = false
        }
    }

    private val listener = object : PoseListener {
        private var n = 0L
        override fun onSample(sample: PoseSample, quality: SampleQuality) {
            if (quality != SampleQuality.USABLE) return
            _latest.value = sample
            if (n++ % 30 == 0L) Log.i(TAG, "pose e%d #%d pos %.2f %.2f %.2f q %.2f %.2f %.2f %.2f %s".format(
                sample.sessionEpoch, sample.frameIndex, sample.px, sample.py, sample.pz, sample.qx, sample.qy, sample.qz, sample.qw, confidence))
        }
        override fun onConfidenceChanged(confidence: TrackingConfidence) {
            this@SlamTracker.confidence = confidence
            _status.value = if (confidence == TrackingConfidence.NONE) "starting" else "tracking (${confidence.name.lowercase()})"
        }
        override fun onStateChanged(state: TrackingState) { Log.i(TAG, "SLAM state $state"); if (state == TrackingState.PAUSED) _status.value = "paused" }
        override fun onError(error: SpatialError) { Log.e(TAG, "SLAM error ${error.message} op=${error.operation} r=${error.resultCode}"); _status.value = "error" }
        override fun onStopped(reason: String) { Log.i(TAG, "SLAM stopped: $reason"); running = false }
    }

    private companion object { const val TAG = "NavAgentSlam" }
}
