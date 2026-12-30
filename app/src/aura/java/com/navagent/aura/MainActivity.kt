package com.navagent.aura

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.navagent.aura.map.MapActivity

/** NavAgent home: Map | Navigate (port of NavAgentTester ContentView). */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun btn(label: String, bg: Int, fg: Int, onClick: () -> Unit) = Button(this).apply {
            text = label; textSize = 30f; isAllCaps = false; setTextColor(fg)
            background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(24).toFloat() }
            setOnClickListener { onClick() }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(96), dp(48), dp(96), dp(48))
        }
        col.addView(TextView(this).apply {
            text = "NavAgent"; textSize = 44f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        })
        col.addView(TextView(this).apply {
            text = "Choose a mode"; textSize = 22f; setTextColor(Color.rgb(190, 190, 190)); gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(24))
        })
        val lp = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(96)).apply { topMargin = dp(16) } }
        col.addView(btn("Map", Color.rgb(255, 214, 0), Color.BLACK) {
            startActivity(Intent(this, MapActivity::class.java))
        }, lp())
        col.addView(btn("Navigate with map", Color.rgb(60, 60, 60), Color.WHITE) {
            startActivity(Intent(this, com.navagent.aura.navigate.NavigateActivity::class.java))
        }, lp())
        col.addView(btn("Navigate without map", Color.rgb(60, 60, 60), Color.WHITE) {
            startActivity(Intent(this, com.navagent.aura.unmapped.UnmappedNavigateActivity::class.java))
        }, lp())
        setContentView(col)
        // Debug: log every camera's resolution, focal length and field of view.
        com.navagent.aura.map.CameraCapture(this).logCameras()
    }
}
