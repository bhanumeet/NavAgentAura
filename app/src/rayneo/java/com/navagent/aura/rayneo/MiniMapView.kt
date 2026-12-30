package com.navagent.aura.rayneo

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import com.navagent.aura.navagent.MapLogSample
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Small top-down map (like the iOS MapCanvasView), metres. North-up until localized; heading-up
 * (you in the centre, what's ahead at the top, like iOS's compact navigation map) once [me] is set.
 * Headings are NavAgent yaw (as in the CSV / iOS): forward = (sin yaw, cos yaw) in (east, SOUTH),
 * i.e. 180 = north, 90 = east, 0 = south; turning right decreases it.
 * grey line = recorded trail, cyan dots = map rows (photo spots), green ring = row we localized to,
 * red dot = destination, yellow arrow = you (position + heading in the map frame).
 * Additive display: everything bright on black, black = see-through.
 */
class MiniMapView(context: Context) : View(context) {
    /** Trail points (east, north). */
    var trail: List<Pair<Float, Float>> = emptyList(); set(v) { field = v; fitDirty = true; invalidate() }
    var rows: List<MapLogSample> = emptyList(); set(v) { field = v; fitDirty = true; invalidate() }
    /** 1-based row index, 0 = none. */
    var matchedRow = 0; set(v) { field = v; invalidate() }
    var destination: MapLogSample? = null; set(v) { field = v; fitDirty = true; invalidate() }
    /** east, north, NavAgent yaw (deg). Null = not localized. */
    var me: Triple<Float, Float, Float>? = null; set(v) { field = v; invalidate() }

    private var fitDirty = true
    private val bounds = RectF()

    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = Color.rgb(70, 70, 70) }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.rgb(120, 120, 120) }
    private val rowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 200, 255) }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2f; color = Color.rgb(0, 140, 190) }
    private val matchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = GlassActivity.GREEN }
    private val destPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GlassActivity.RED }
    private val mePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GlassActivity.YELLOW }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(160, 160, 160); textSize = 15f }

    private fun fit() {
        val xs = ArrayList<Float>(); val ys = ArrayList<Float>()
        trail.forEach { xs += it.first; ys += it.second }
        rows.forEach { xs += it.eastM.toFloat(); ys += it.northM.toFloat() }
        destination?.let { xs += it.eastM.toFloat(); ys += it.northM.toFloat() }
        if (xs.isEmpty()) { xs += 0f; ys += 0f }
        bounds.set(xs.min(), ys.min(), xs.max(), ys.max())
        // at least 6 m across, square, 1.5 m margin
        val cx = bounds.centerX(); val cy = bounds.centerY()
        val half = max(3f, max(bounds.width(), bounds.height()) / 2f) + 1.5f
        bounds.set(cx - half, cy - half, cx + half, cy + half)
        fitDirty = false
    }

    /** Unit forward in (east, north) for a NavAgent yaw. */
    private fun fwd(yawDeg: Double): Pair<Float, Float> {
        val a = Math.toRadians(yawDeg); return sin(a).toFloat() to (-cos(a)).toFloat()
    }

    override fun onDraw(c: Canvas) {
        if (fitDirty) fit()
        val w = width.toFloat(); val h = height.toFloat()
        c.drawRoundRect(1f, 1f, w - 1f, h - 1f, 10f, 10f, frame)
        val here = me
        // map (east, north) -> screen
        val project: (Float, Float) -> Pair<Float, Float>
        val scale: Float
        if (here == null) {
            scale = minOf(w, h) / bounds.width()
            project = { e, n -> ((e - bounds.centerX()) * scale + w / 2f) to (h / 2f - (n - bounds.centerY()) * scale) }
            c.drawText("N ↑", w - 36f, 18f, text)
        } else {
            // heading-up around me; scale so the whole map still fits when you're at its edge
            val (ue, un, uy) = here
            val far = maxOf(4f, maxOf(
                maxOf(kotlin.math.abs(bounds.left - ue), kotlin.math.abs(bounds.right - ue)),
                maxOf(kotlin.math.abs(bounds.top - un), kotlin.math.abs(bounds.bottom - un))) * 0.75f)
            scale = (minOf(w, h) / 2f - 10f) / far
            val (fe, fn) = fwd(uy.toDouble())
            val (re, rn) = fn to -fe // right = forward turned 90° clockwise (seen from above)
            project = { e, n ->
                val de = e - ue; val dn = n - un
                (w / 2f + (de * re + dn * rn) * scale) to (h / 2f - (de * fe + dn * fn) * scale)
            }
            c.drawText("ahead ↑", w - 64f, 18f, text)
        }
        val barM = listOf(1f, 2f, 5f, 10f, 20f).firstOrNull { it * scale >= 30f } ?: 50f
        c.drawLine(8f, h - 10f, 8f + barM * scale, h - 10f, trailPaint)
        c.drawText("${barM.toInt()} m", 12f + barM * scale, h - 5f, text)

        c.save(); c.clipRect(2f, 2f, w - 2f, h - 2f)
        if (trail.size >= 2) {
            val p = Path()
            trail.forEachIndexed { i, (e, n) -> val (x, y) = project(e, n); if (i == 0) p.moveTo(x, y) else p.lineTo(x, y) }
            c.drawPath(p, trailPaint)
        }
        rows.forEachIndexed { i, r ->
            val (x, y) = project(r.eastM.toFloat(), r.northM.toFloat())
            val (fe, fn) = fwd(r.headingDeg)
            val (tx, ty) = project(r.eastM.toFloat() + fe * 0.8f, r.northM.toFloat() + fn * 0.8f)
            c.drawLine(x, y, tx, ty, tickPaint)
            c.drawCircle(x, y, 4f, rowPaint)
            if (i + 1 == matchedRow) c.drawCircle(x, y, 11f, matchPaint)
        }
        destination?.let { val (x, y) = project(it.eastM.toFloat(), it.northM.toFloat()); c.drawCircle(x, y, 8f, destPaint) }
        here?.let { (e, n, _) ->
            val (x, y) = project(e, n) // centre
            val p = Path().apply { moveTo(x, y - 16f); lineTo(x - 9f, y + 9f); lineTo(x, y + 3f); lineTo(x + 9f, y + 9f); close() }
            c.drawPath(p, mePaint)
        }
        c.restore()
    }
}
