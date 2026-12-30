package com.navagent.aura.core

import android.os.SystemClock
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Live status of every network call (VLM, voice, transcription) so the glasses can show what is
 * happening: "step · uploading 180/420 KB 1.2s", "step · waiting for model 3.4s", "step ✓ 4.1s".
 * Thread-safe; the UI polls [lines].
 */
object NetTrace {
    private class Op(val id: Int, val tag: String, val startMs: Long) {
        @Volatile var stage = "starting"
        @Volatile var stageMs = startMs
        @Volatile var endMs = 0L
        @Volatile var ok = true
    }

    private val next = AtomicInteger(1)
    private val ops = LinkedHashMap<Int, Op>()
    private const val TAG = "NetTrace"
    /** Finished calls stay visible this long. */
    private const val KEEP_DONE_MS = 6_000L

    fun begin(tag: String): Int {
        val op = Op(next.getAndIncrement(), tag, SystemClock.elapsedRealtime())
        synchronized(ops) { ops[op.id] = op }
        Log.i(TAG, "#${op.id} $tag: start")
        return op.id
    }

    fun stage(id: Int, stage: String) {
        val op = synchronized(ops) { ops[id] } ?: return
        if (op.stage != stage) Log.i(TAG, "#$id ${op.tag}: $stage (+%.1fs)".format(Locale.US, secs(op)))
        op.stage = stage; op.stageMs = SystemClock.elapsedRealtime()
    }

    /** Upload progress without flooding the log. */
    fun progress(id: Int, stage: String) {
        val op = synchronized(ops) { ops[id] } ?: return
        op.stage = stage
    }

    fun end(id: Int, ok: Boolean, note: String) {
        val op = synchronized(ops) { ops[id] } ?: return
        op.ok = ok; op.stage = note; op.endMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "#$id ${op.tag}: ${if (ok) "done" else "FAILED"} $note (%.1fs)".format(Locale.US, secs(op)))
    }

    private fun secs(op: Op) = ((if (op.endMs > 0) op.endMs else SystemClock.elapsedRealtime()) - op.startMs) / 1000.0

    /** Newest last; active calls plus recently finished ones. */
    fun lines(max: Int = 3): List<String> {
        val now = SystemClock.elapsedRealtime()
        val list = synchronized(ops) {
            ops.values.removeAll { it.endMs > 0 && now - it.endMs > KEEP_DONE_MS }
            ops.values.toList()
        }
        return list.takeLast(max).map { op ->
            val t = "%.1fs".format(Locale.US, secs(op))
            when {
                op.endMs == 0L -> {
                    val inStage = (now - op.stageMs) / 1000.0
                    val stuck = if (inStage > 15) " ⚠ no progress %.0fs".format(Locale.US, inStage) else ""
                    "● ${op.tag} · ${op.stage} · $t$stuck"
                }
                op.ok -> "✓ ${op.tag} · ${op.stage} · $t"
                else -> "✗ ${op.tag} · ${op.stage} · $t"
            }
        }
    }
}
