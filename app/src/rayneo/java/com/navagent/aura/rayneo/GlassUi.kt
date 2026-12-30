package com.navagent.aura.rayneo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ffalcon.mercury.android.sdk.touch.TempleAction
import com.ffalcon.mercury.android.sdk.ui.activity.BaseEventActivity
import com.navagent.aura.feedback.Speaker
import kotlinx.coroutines.launch

/**
 * RayNeo X3 Pro display: one 1280x480 Android screen, the left half goes to the left eye and the
 * right half to the right eye (640x480 each, 1 dp = 1 px). The display is additive: black is
 * see-through, so screens are black with light text and thin outlines (no big bright fills).
 *
 * [StereoRoot] lays the UI out once in a 640-wide box and draws it into both halves, so the app
 * keeps a single view tree (the RayNeo SDK's BaseMirrorActivity instead inflates every layout
 * twice). Input comes from the temple touchpad via the RayNeo SDK's gesture detector.
 */
class StereoRoot(context: Context, private val content: View) : FrameLayout(context) {
    init {
        setBackgroundColor(Color.BLACK)
        addView(content)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        content.measure(MeasureSpec.makeMeasureSpec(w / 2, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        content.layout(0, 0, (r - l) / 2, b - t)
    }

    override fun dispatchDraw(canvas: Canvas) {
        val t = drawingTime
        canvas.save()
        canvas.clipRect(0, 0, width / 2, height)
        drawChild(canvas, content, t)
        canvas.restore()
        canvas.save()
        canvas.clipRect(width / 2, 0, width, height)
        canvas.translate(width / 2f, 0f)
        drawChild(canvas, content, t)
        canvas.restore()
    }

    // Anything that changes inside the left copy must also redraw the right copy.
    override fun onDescendantInvalidated(child: View, target: View) {
        super.onDescendantInvalidated(child, target)
        invalidate()
    }

    // Touches go to the activity (temple gestures), never to views.
    @SuppressLint("ClickableViewAccessibility")
    override fun onInterceptTouchEvent(ev: android.view.MotionEvent) = true
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: android.view.MotionEvent) = false
}

/** Temple touchpad gestures (also produced by D-pad/Enter/Back keys from rings or adb). */
enum class Gesture { NEXT, PREV, TAP, DOUBLE_TAP }

/** A selectable row; activated by a temple tap while it has focus. */
class GlassItem(val view: TextView, val speech: String, val onSelect: () -> Unit) {
    var enabled = true
}

/**
 * Base for every RayNeo screen. Temple touchpad:
 *   swipe forward / back  -> move focus (and speak the focused item)
 *   tap                   -> select (screens can override with [onTap])
 *   double tap            -> back (screens can override with [onDoubleTap])
 * Long press is reserved by the system (opens the assistant), so it's never used.
 */
abstract class GlassActivity : BaseEventActivity() {
    protected lateinit var speaker: Speaker
    protected lateinit var screen: FrameLayout
    private lateinit var netView: TextView
    /** Screens that need the 6DoF SLAM trail override this; [slam] is then set in onCreate. */
    protected open val useSlam: Boolean get() = false
    protected var slam: com.navagent.aura.xr.SlamTracker? = null
    private val items = ArrayList<GlassItem>()
    private var focus = 0
    /** Speak the focused item's label when focus moves (screen-reader style). */
    protected var announceFocus = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        speaker = Speaker(this)
        screen = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        // Network status strip under every screen: what each upload / model call is doing right now.
        netView = TextView(this).apply {
            textSize = 11f; setTextColor(NET); typeface = Typeface.MONOSPACE
            maxLines = 3; setPadding(PAD, 0, PAD, 6)
        }
        val root = FrameLayout(this).apply {
            addView(screen, FrameLayout.LayoutParams(-1, -1))
            addView(netView, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        }
        if (useSlam) {
            // SLAM session surface behind the UI (it only ever shows black = see-through).
            slam = com.navagent.aura.xr.SlamTracker(this)
            setContentView(FrameLayout(this).apply {
                addView(slam!!.surfaceView, FrameLayout.LayoutParams(-1, -1))
                addView(StereoRoot(this@GlassActivity, root), FrameLayout.LayoutParams(-1, -1))
            })
        } else setContentView(StereoRoot(this, root))
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val t = com.navagent.aura.core.NetTrace.lines().joinToString("\n")
                    if (t != netView.text.toString()) netView.text = t
                    kotlinx.coroutines.delay(250)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                templeActionViewModel.state.collect { onTemple(it) }
            }
        }
    }

    /** Leaving a screen silences it, so the next screen never talks over it. */
    override fun onResume() {
        super.onResume()
        slam?.onResume()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        slam?.onWindowFocusChanged(hasFocus)
    }

    override fun onPause() {
        slam?.onPause()
        speaker.stop()
        super.onPause()
    }

    override fun onDestroy() {
        speaker.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ input

    private fun onTemple(action: TempleAction) {
        if (action !is TempleAction.SlideContinuous) Log.i(TAG, "temple: ${action.javaClass.simpleName}")
        when (action) {
            is TempleAction.SlideForward, is TempleAction.SlideDownwards -> onGesture(Gesture.NEXT)
            is TempleAction.SlideBackward, is TempleAction.SlideUpwards -> onGesture(Gesture.PREV)
            is TempleAction.Click -> onGesture(Gesture.TAP)
            is TempleAction.DoubleClick -> onGesture(Gesture.DOUBLE_TAP)
            else -> Unit
        }
    }

    /** Default: focus ring navigation. Screens override for tap-to-snap, repeat, stop, paging. */
    open fun onGesture(g: Gesture) {
        when (g) {
            Gesture.NEXT -> moveFocus(+1)
            Gesture.PREV -> moveFocus(-1)
            Gesture.TAP -> onTap()
            Gesture.DOUBLE_TAP -> onDoubleTap()
        }
    }

    /** Bluetooth rings / keyboards / adb key events behave like the temple. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_UP) return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK -> true
            else -> super.dispatchKeyEvent(event)
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> onGesture(Gesture.NEXT)
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> onGesture(Gesture.PREV)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> onGesture(Gesture.TAP)
            KeyEvent.KEYCODE_BACK -> onGesture(Gesture.DOUBLE_TAP)
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    open fun onTap() {
        val it = items.getOrNull(focus) ?: return
        if (it.enabled) it.onSelect()
    }

    open fun onDoubleTap() = finish()

    protected fun moveFocus(delta: Int) {
        if (items.isEmpty()) return
        val n = items.size
        var i = focus
        repeat(n) {
            i = (i + delta + n) % n
            if (items[i].enabled) { setFocus(i); return }
        }
    }

    protected fun setFocus(i: Int, speak: Boolean = announceFocus) {
        focus = i.coerceIn(0, maxOf(0, items.size - 1))
        items.forEachIndexed { idx, item -> styleItem(item.view, idx == focus, item.enabled) }
        val item = items.getOrNull(focus) ?: return
        if (speak) speaker.say(item.speech)
    }

    protected fun focusedIndex() = focus

    // ------------------------------------------------------------------ building screens

    /** Replace the whole screen. Items added with [item] become the focus ring. */
    protected fun show(build: LinearLayout.() -> Unit, initialFocus: Int = 0, speakFocus: Boolean = false, rightInset: Int = 0) {
        items.clear()
        screen.removeAllViews()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(PAD, PAD, PAD + rightInset, PAD + NET_STRIP_H)
        }
        col.build()
        screen.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (items.isNotEmpty()) setFocus(initialFocus, speak = speakFocus)
    }

    /** A view pinned to the top-right corner, beside a screen built with show(rightInset = w + gap). */
    protected fun overlayTopRight(v: View, w: Int, h: Int) {
        (v.parent as? ViewGroup)?.removeView(v)
        screen.addView(v, FrameLayout.LayoutParams(w, h, Gravity.TOP or Gravity.END).apply { topMargin = PAD; rightMargin = PAD })
    }

    protected fun LinearLayout.title(text: String, color: Int = Color.WHITE): TextView = TextView(context).apply {
        this.text = text; textSize = 26f; setTextColor(color); typeface = Typeface.DEFAULT_BOLD
        maxLines = 2
    }.also { addView(it) }

    protected fun LinearLayout.body(text: String, size: Float = 18f, color: Int = SOFT): TextView = TextView(context).apply {
        this.text = text; textSize = size; setTextColor(color); setLineSpacing(0f, 1.05f)
        setPadding(0, 4, 0, 4)
    }.also { addView(it) }

    protected fun LinearLayout.mono(text: String = ""): TextView = TextView(context).apply {
        this.text = text; textSize = 14f; setTextColor(DIM); typeface = Typeface.MONOSPACE
    }.also { addView(it) }

    protected fun LinearLayout.item(label: String, speech: String = label, onSelect: () -> Unit): GlassItem {
        val tv = TextView(context).apply {
            text = label; textSize = 22f; gravity = Gravity.CENTER_VERTICAL
            setPadding(22, 0, 22, 0); maxLines = 1
        }
        addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ITEM_H).apply { topMargin = 10 })
        val gi = GlassItem(tv, speech, onSelect)
        items += gi
        styleItem(tv, false, true)
        return gi
    }

    protected fun LinearLayout.spinner(): ProgressBar = ProgressBar(context).apply {
        isIndeterminate = true; indeterminateTintList = android.content.res.ColorStateList.valueOf(YELLOW)
    }.also { addView(it, LinearLayout.LayoutParams(72, 72).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = 8 }) }

    protected fun LinearLayout.bar(max: Int): ProgressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        this.max = maxOf(1, max); progress = 0
        progressTintList = android.content.res.ColorStateList.valueOf(YELLOW)
    }.also { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 14).apply { topMargin = 10 }) }

    protected fun LinearLayout.image(bitmap: Bitmap?, w: Int, h: Int): ImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_START; setImageBitmap(bitmap)
    }.also { addView(it, LinearLayout.LayoutParams(w, h).apply { topMargin = 6 }) }

    protected fun LinearLayout.spacer(): View = View(context).also { addView(it, LinearLayout.LayoutParams(1, 0, 1f)) }

    protected fun LinearLayout.hint(text: String): TextView = TextView(context).apply {
        this.text = text; textSize = 14f; setTextColor(DIM); gravity = Gravity.CENTER
    }.also { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }

    private fun styleItem(tv: TextView, focused: Boolean, enabled: Boolean) {
        tv.setTextColor(when { !enabled -> DIM; focused -> YELLOW; else -> Color.WHITE })
        tv.typeface = if (focused) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        tv.background = GradientDrawable().apply {
            cornerRadius = 14f
            setColor(if (focused) Color.argb(255, 40, 34, 0) else Color.BLACK)
            setStroke(if (focused) 3 else 1, if (focused) YELLOW else Color.rgb(90, 90, 90))
        }
    }

    // ------------------------------------------------------------------ permissions

    protected fun ensurePermissions(vararg perms: String): Boolean {
        val missing = perms.filter { ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return true
        ActivityCompat.requestPermissions(this, missing.toTypedArray(), 7)
        return false
    }

    protected val basePermissions = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    companion object {
        const val TAG = "NavAgentAura"
        val YELLOW = Color.rgb(255, 214, 0)
        val SOFT = Color.rgb(210, 210, 210)
        val DIM = Color.rgb(140, 140, 140)
        val GREEN = Color.rgb(80, 220, 120)
        val RED = Color.rgb(255, 110, 90)
        const val PAD = 24
        const val ITEM_H = 56
        val NET = Color.rgb(110, 190, 255)
        /** Room kept free at the bottom for the network status strip (3 lines of 11sp). */
        const val NET_STRIP_H = 46
    }
}
