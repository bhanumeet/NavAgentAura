package com.navagent.aura.rayneo

import android.content.Intent
import android.os.Bundle
import com.navagent.aura.map.CameraCapture

/** NavAgent home on RayNeo X3: Map | Navigate with map | Navigate without map. */
class HomeActivity : GlassActivity() {
    // Temporary probe: adb shell am start -n com.navagent.aura/.rayneo.HomeActivity --ez slamProbe true
    override val useSlam get() = intent.getBooleanExtra("slamProbe", false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensurePermissions(*basePermissions)
        speaker.prefetch("Map", "Navigate with map", "Navigate without map", "Stop.")
        CameraCapture(this).logCameras()
    }

    override fun onResume() {
        super.onResume()
        show({
            title("NavAgent")
            body("Swipe the temple to choose, tap to open.", 17f)
            item("Map") { open(MapGlassActivity::class.java) }
            item("Navigate with map") { open(NavigateGlassActivity::class.java) }
            item("Navigate without map") { open(UnmappedGlassActivity::class.java) }
            spacer()
            hint("swipe · move    tap · select    double-tap · back")
        }, initialFocus = focusedIndex())
    }

    private fun open(c: Class<*>) {
        if (!ensurePermissions(*basePermissions)) { speaker.say("Allow camera and microphone first."); return }
        startActivity(Intent(this, c))
    }

    // Home is the root: double tap exits the app (as in the RayNeo samples).
}
