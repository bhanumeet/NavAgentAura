package com.navagent.aura.navagent

import com.navagent.aura.core.NetTrace
import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import com.navagent.aura.DeviceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MappingClientException(message: String) : Exception(message)

/** NavAgent's built-in prompts, copied verbatim from PromptSettings.swift into assets/prompts. */
class Prompts(context: Context) {
    private val assets = context.applicationContext.assets
    private fun load(name: String) = assets.open("prompts/$name.txt").bufferedReader().use { it.readText() }

    val classification: String by lazy { load("classification") }
    fun mapping(env: EnvironmentKind): String = load(env.promptAsset)

    private val locationAR by lazy { load("locationAR") }
    val locationUnavailable: String by lazy { load("locationUnavailable") }
    private val navigationOverview by lazy { load("navigationOverview") }
    private val navigationPhotoOnly by lazy { load("navigationPhotoOnly") }
    private val destinationResolve by lazy { load("destinationResolve") }
    private val unmappedNavigation by lazy { load("unmappedNavigationVI") } // blind-walker version (Aura)
    val unmappedMapping: String by lazy { load("unmappedMapping") }
    private val unmappedMemoryAddendum by lazy { load("unmappedMemoryAddendum") }
    private val localizeInMap by lazy { load("localizeInMap") }

    /** Numbered rows (1-based, in CSV order) for vision localization. */
    fun localizePrompt(samples: List<MapLogSample>): String {
        val rows = samples.mapIndexed { i, s ->
            val parts = listOf(s.place, s.texts, s.objects, s.sceneNote).filter { it.isNotBlank() }.joinToString(" | ")
            "row %d: east %.1f m, north %.1f m, heading %.0f°: %s".format(java.util.Locale.US, i + 1, s.eastM, s.northM, s.headingDeg, parts.take(400))
        }.joinToString("\n")
        return localizeInMap.replace("{{ROWS}}", rows).replace("{{HFOV}}", DeviceProfile.HFOV_DEG.toString())
    }

    /** PromptSettings.unmappedNavigationPrompt, plus the Aura memory block when logs exist. */
    fun unmappedNavigationPrompt(locationBlock: String, question: String, previousStep: String?, sessionLog: String?, pastLogs: String?, memoryLog: String? = null): String {
        val base = unmappedNavigation
            .replace("{{MEMORY_LOG}}", memoryLog?.trim()?.ifEmpty { null } ?: "none yet")
            .replace("{{LOCATION_BLOCK}}", locationBlock)
            .replace("{{QUESTION}}", question)
            .replace("{{PREVIOUS_STEP}}", previousStep?.trim()?.ifEmpty { null } ?: "none")
            .replace("{{HFOV}}", DeviceProfile.HFOV_DEG.toString())
            .replace("{{HALF_HFOV}}", (DeviceProfile.HFOV_DEG / 2).toString())
            .replace("{{VFOV}}", DeviceProfile.VFOV_DEG.toString())
        if (sessionLog.isNullOrBlank() && pastLogs.isNullOrBlank()) return base
        return base + "\n\n" + unmappedMemoryAddendum
            .replace("{{SESSION_LOG}}", sessionLog?.ifBlank { null } ?: "none yet")
            .replace("{{PAST_LOGS}}", pastLogs?.ifBlank { null } ?: "none")
    }

    /** PromptSettings.locationBlockAR (map-frame pose; Aura has no GPS). */
    fun locationBlockAR(p: CameraPose, gpsLine: String = ""): String = locationAR
        .replace("{{EAST_M}}", "%.3f".format(java.util.Locale.US, p.eastM))
        .replace("{{NORTH_M}}", "%.3f".format(java.util.Locale.US, p.northM))
        .replace("{{UP_M}}", "%.3f".format(java.util.Locale.US, p.upM))
        .replace("{{HEADING_DEG}}", "%.1f".format(java.util.Locale.US, p.headingDeg))
        .replace("{{PITCH_DEG}}", "%.1f".format(java.util.Locale.US, p.pitchDeg))
        .replace("{{GPS_LINE}}", gpsLine)
        .trim()

    fun navigationOverviewPrompt(locationBlock: String, logCSV: String, question: String) = navigationOverview
        .replace("{{LOCATION_BLOCK}}", locationBlock).replace("{{LOG}}", logCSV).replace("{{QUESTION}}", question)

    fun destinationResolvePrompt(locationBlock: String, logCSV: String, question: String) = destinationResolve
        .replace("{{LOCATION_BLOCK}}", locationBlock).replace("{{LOG}}", logCSV).replace("{{QUESTION}}", question)

    fun navigationPhotoOnlyPrompt(locationBlock: String, logCSV: String, question: String, previousStep: String?, routeOverview: String?) =
        navigationPhotoOnly
            .replace("{{LOCATION_BLOCK}}", locationBlock)
            .replace("{{LOG}}", logCSV)
            .replace("{{QUESTION}}", question)
            .replace("{{PREVIOUS_STEP}}", previousStep?.trim()?.ifEmpty { null } ?: "none")
            .replace("{{ROUTE_OVERVIEW}}", routeOverview?.trim()?.ifEmpty { null } ?: "none")
}

data class PromptedReply(val prompt: String, val reply: String)

/** Vision localization result: which saved map row the current photo was taken near. */
data class MapFix(val row: Int, val confidence: Double, val facingOffsetDeg: Double, val reason: String, val prompt: String, val raw: String)
data class ResolvedDestination(val eastM: Double, val northM: Double, val label: String)

/**
 * Port of NavAgentTester `OpenAIMappingClient` (map-mode calls only): same model, same request
 * body (chat completions, reasoning_effort none), same image size/quality and token limits.
 */
class OpenAIMappingClient(
    private val apiKey: String,
    private val prompts: Prompts,
    private val model: String = "gpt-6.1-terra",
) {
    /** Manual Map snap: Terra describes one still using the environment mapping prompt. */
    suspend fun describeMappingSnap(image: Bitmap, environment: EnvironmentKind, pose: CameraPose): Pair<MappingLook, String> {
        val prompt = """
${prompts.mapping(environment)}

--- CURRENT FRAME POSE ---
${pose.caption()}

Analyse this single still image now. Reply with exactly the required field lines (scene_note last). No markdown.
""".trim()
        val text = complete(image, prompt, jsonObject = false, detail = "high", maxTokens = 900, maxDimension = FULL_FRAME, quality = 82, tag = "map photo")
        return MappingLook.parse(stripCodeFences(text)) to text
    }

    /** One-shot environment pick. */
    suspend fun classifyEnvironment(image: Bitmap): EnvironmentClassification {
        val text = complete(image, prompts.classification, jsonObject = true, detail = "high", maxTokens = 300, maxDimension = FULL_FRAME, quality = 82, tag = "classify")
        try {
            val o = JSONObject(stripCodeFences(text))
            val ev = o.optJSONArray("evidence") ?: JSONArray()
            return EnvironmentClassification(
                environment = o.getString("environment"),
                confidence = o.getDouble("confidence"),
                evidence = (0 until ev.length()).map { ev.getString(it) },
                alternativeEnvironment = o.optString("alternative_environment").ifEmpty { null },
            )
        } catch (e: Exception) {
            throw MappingClientException("Could not read the model response: ${e.message}")
        }
    }

    /** One-shot full step-by-step route (shown in UI, not spoken). */
    suspend fun fullNavigationDirections(logCSV: String, question: String, locationBlock: String, image: Bitmap): PromptedReply {
        val prompt = prompts.navigationOverviewPrompt(locationBlock, logCSV, question)
        val reply = complete(image, prompt, jsonObject = false, detail = "high", maxTokens = 1200, maxDimension = FULL_FRAME, quality = 70, tag = "route")
        return PromptedReply(prompt, reply)
    }

    /** Live photo-only step: snapped still -> Terra next step (under 5 words). */
    suspend fun nextPhotoOnlyNavigationStep(
        logCSV: String, question: String, locationBlock: String, image: Bitmap, previousStep: String?, routeOverview: String?,
    ): PromptedReply {
        val prompt = prompts.navigationPhotoOnlyPrompt(locationBlock, logCSV, question, previousStep, routeOverview)
        val reply = complete(image, prompt, jsonObject = false, detail = "high", maxTokens = 40, maxDimension = FULL_FRAME, quality = 75, tag = "step")
        return PromptedReply(prompt, reply)
    }

    /**
     * Navigate without map, for blind walkers: photo + question (+ optional logs) -> a structured
     * step (turn degrees, metres, target, path cues, hazards). Falls back to the raw text as the step.
     */
    suspend fun nextUnmappedNavigationStep(
        question: String, locationBlock: String, image: Bitmap, previousStep: String?, sessionLog: String?, pastLogs: String?,
        memoryLog: String? = null,
        /** Called once, as soon as "direction" and "clue" have streamed in (before the rest of the reply). */
        onCue: ((String) -> Unit)? = null,
    ): Pair<PromptedReply, com.navagent.aura.core.BlindStep> {
        val prompt = prompts.unmappedNavigationPrompt(locationBlock, question, previousStep, sessionLog, pastLogs, memoryLog)
        val reply = complete(image, prompt, jsonObject = true, detail = "high", maxTokens = 450, maxDimension = FULL_FRAME, quality = 75, tag = "step",
            onPartial = onCue?.let { cb -> var fired = false; { text: String -> if (!fired) earlyCue(text)?.let { fired = true; cb(it) } } })
        return PromptedReply(prompt, reply) to parseBlindStep(reply)
    }

    /** The spoken cue, once the streamed JSON has a finished "direction" and a finished (or skipped) "clue". */
    private fun earlyCue(partial: String): String? {
        fun field(k: String) = Regex("\"$k\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(partial)?.groupValues?.get(1)
        val direction = field("direction")?.trim()?.ifEmpty { null } ?: return null
        val clue = field("clue") ?: if (Regex("\"(turn_deg|distance_m|target_status|observations)\"").containsMatchIn(partial)) "" else return null
        return com.navagent.aura.core.BlindStep("walk", 0f, 0f, "", "", "", "", direction = direction, clue = clue.trim()).spoken()
    }

    private fun parseBlindStep(reply: String): com.navagent.aura.core.BlindStep = try {
        val o = JSONObject(stripCodeFences(reply))
        val direction = o.optString("direction").trim()
        val confirmed = o.optString("target_status").contains("confirmed", ignoreCase = true)
        com.navagent.aura.core.BlindStep(
            action = if (direction.lowercase().contains("arrived")) "stop_arrived"
                else o.optString("action", if (confirmed && direction.isEmpty()) "stop_arrived" else "walk"),
            turnDeg = o.optDouble("turn_deg", 0.0).toFloat(),
            distanceM = o.optDouble("distance_m", 0.0).toFloat(),
            target = o.optString("target"),
            path = o.optString("path"),
            hazard = o.optString("hazard"),
            arrival = o.optString("arrival"),
            direction = direction,
            clue = o.optString("clue").trim(),
            memoryLog = o.optString("memory_log").trim(),
        )
    } catch (e: Exception) {
        val lower = reply.lowercase()
        com.navagent.aura.core.BlindStep(if (lower.contains("arrived")) "stop_arrived" else "walk", 0f, 0f, "", reply.trim(), "", "")
    }

    /** Which mapped row is the current photo closest to? (replaces anchor relocalization on RayNeo) */
    suspend fun localizeInMap(samples: List<MapLogSample>, image: Bitmap): MapFix {
        val prompt = prompts.localizePrompt(samples)
        val raw = complete(image, prompt, jsonObject = true, detail = "high", maxTokens = 200, maxDimension = FULL_FRAME, quality = 80, tag = "localize")
        return try {
            val o = JSONObject(stripCodeFences(raw))
            MapFix(o.optInt("row", 0), o.optDouble("confidence", 0.0), o.optDouble("facing_offset_deg", 0.0), o.optString("reason"), prompt, raw)
        } catch (e: Exception) {
            MapFix(0, 0.0, 0.0, "unreadable reply", prompt, raw)
        }
    }

    /** Same still, logged into the live map CSV. Does not steer. */
    suspend fun describeUnmappedMappingSnap(image: Bitmap, pose: CameraPose): Triple<MappingLook, String, String> {
        val prompt = """
${prompts.unmappedMapping}

--- CURRENT FRAME POSE ---
${pose.caption()}

Analyse this single still image now. Reply with exactly the required field lines (scene_note last). No markdown.
""".trim()
        val raw = complete(image, prompt, jsonObject = false, detail = "high", maxTokens = 900, maxDimension = FULL_FRAME, quality = 82, tag = "map photo")
        return Triple(MappingLook.parse(stripCodeFences(raw)), prompt, raw)
    }

    /** One-shot: map a destination question onto CSV coordinates (text only). */
    suspend fun resolveDestination(logCSV: String, question: String, locationBlock: String): ResolvedDestination {
        val prompt = prompts.destinationResolvePrompt(locationBlock, logCSV, question)
        val text = completeText(prompt, maxTokens = 120, tag = "destination")
        try {
            val o = JSONObject(stripCodeFences(text))
            val label = o.optString("label").trim()
            return ResolvedDestination(o.getDouble("east_m"), o.getDouble("north_m"), label.ifEmpty { "destination" })
        } catch (e: Exception) {
            throw MappingClientException("Could not read the model response: ${e.message}")
        }
    }

    private suspend fun completeText(prompt: String, maxTokens: Int, tag: String = "text"): String = withContext(Dispatchers.IO) {
        if (apiKey.isEmpty()) throw MappingClientException("Missing OpenAI API key.")
        val body = JSONObject()
            .put("model", model)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            .put("max_completion_tokens", maxTokens)
            .put("reasoning_effort", "none")
        traced(tag) { id -> postChat(body, id) }
    }

    private suspend fun complete(
        image: Bitmap,
        prompt: String,
        jsonObject: Boolean,
        detail: String,
        maxTokens: Int,
        maxDimension: Int,
        quality: Int,
        onPartial: ((String) -> Unit)? = null,
        tag: String = "vlm",
    ): String = withContext(Dispatchers.IO) {
        if (apiKey.isEmpty()) throw MappingClientException("Missing OpenAI API key.")
        traced(tag) { id ->
            NetTrace.stage(id, "preparing photo")
            val jpeg = jpegForUpload(image, maxDimension, quality)
            val dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP)
            val content = JSONArray()
                .put(JSONObject().put("type", "text").put("text", prompt))
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", dataUrl).put("detail", detail)))
            val body = JSONObject()
                .put("model", model)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
                .put("max_completion_tokens", maxTokens)
                .put("reasoning_effort", "none")
            if (jsonObject) body.put("response_format", JSONObject().put("type", "json_object"))
            if (onPartial != null) postChatStreaming(body, id, onPartial) else postChat(body, id)
        }
    }

    /** Runs one call under a [NetTrace] entry: ✓ with reply size, or ✗ with the reason. */
    private inline fun traced(tag: String, block: (Int) -> String): String {
        val id = NetTrace.begin(tag)
        try {
            val out = block(id)
            NetTrace.end(id, true, "received ${out.length} chars")
            return out
        } catch (e: java.net.UnknownHostException) {
            NetTrace.end(id, false, "no internet (DNS)"); throw e
        } catch (e: java.net.SocketTimeoutException) {
            NetTrace.end(id, false, "timed out"); throw e
        } catch (e: Throwable) {
            NetTrace.end(id, false, (e.message ?: e.javaClass.simpleName).replace(Regex("\\s+"), " ").take(70)); throw e
        }
    }

    /** Opens the request and uploads [body] in chunks so the glasses can show upload progress. */
    private fun send(body: JSONObject, id: Int): HttpURLConnection {
        val bytes = body.toString().toByteArray()
        val conn = URL("https://api.openai.com/v1/chat/completions").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 60_000
        conn.readTimeout = 60_000
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(bytes.size)
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $apiKey")
        NetTrace.stage(id, "connecting")
        val kb = (bytes.size + 1023) / 1024
        conn.outputStream.use { out ->
            NetTrace.stage(id, "sending $kb KB")
            var off = 0
            while (off < bytes.size) {
                val n = minOf(16 * 1024, bytes.size - off)
                out.write(bytes, off, n); off += n
                NetTrace.progress(id, "sending ${off / 1024}/$kb KB")
            }
        }
        NetTrace.stage(id, "sent $kb KB · waiting for reply")
        return conn
    }

    /** Same as [postChat] but streamed (SSE); [onPartial] gets the text so far after every chunk. */
    private fun postChatStreaming(body: JSONObject, id: Int, onPartial: (String) -> Unit): String {
        body.put("stream", true)
        val conn = send(body, id)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                throw MappingClientException("OpenAI error: ${err.ifEmpty { "status $code" }}")
            }
            NetTrace.stage(id, "reply started")
            val sb = StringBuilder()
            conn.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val choices = runCatching { JSONObject(data).optJSONArray("choices") }.getOrNull() ?: continue
                    if (choices.length() == 0) continue
                    val delta = choices.getJSONObject(0).optJSONObject("delta") ?: continue
                    if (delta.isNull("content")) continue
                    val piece = delta.optString("content")
                    if (piece.isEmpty()) continue
                    if (sb.isEmpty()) NetTrace.stage(id, "generating")
                    sb.append(piece)
                    NetTrace.progress(id, "generating ${sb.length} chars")
                    onPartial(sb.toString())
                }
            }
            val out = sb.toString().trim()
            if (out.isEmpty()) throw MappingClientException("Could not read the model response: Empty response content.")
            return out
        } finally {
            conn.disconnect()
        }
    }

    private fun postChat(body: JSONObject, id: Int): String {
        val conn = send(body, id)
        try {
            val code = conn.responseCode
            NetTrace.stage(id, if (code in 200..299) "reply arriving" else "error $code")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw MappingClientException("OpenAI error $code: ${text.ifEmpty { "status $code" }}")
            val msg = JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val out = if (msg.isNull("content")) "" else msg.getString("content").trim()
            if (out.isEmpty()) throw MappingClientException("Could not read the model response: Empty response content.")
            return out
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        /** Aura camera 0 is 1920x1080; send it uncropped and unscaled. */
        const val FULL_FRAME = 1920

        fun stripCodeFences(text: String): String {
            var v = text.trim()
            if (v.startsWith("```")) {
                v = v.replace(Regex("""^```(?:json)?\s*"""), "").replace(Regex("""\s*```$"""), "")
            }
            return v.trim()
        }

        fun jpegForUpload(image: Bitmap, maxDimension: Int, quality: Int): ByteArray {
            val longest = maxOf(image.width, image.height)
            val scaled = if (longest > maxDimension) {
                val s = maxDimension.toFloat() / longest
                Bitmap.createScaledBitmap(image, (image.width * s).toInt(), (image.height * s).toInt(), true)
            } else image
            return ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                out.toByteArray()
            }
        }
    }
}
