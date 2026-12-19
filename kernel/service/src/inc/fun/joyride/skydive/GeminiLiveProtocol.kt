package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Google Gemini Live API (BidiGenerateContent WebSocket) message builder, parser,
 * and translator to Joyride's native Android Accessibility dispatch format.
 */
internal object GeminiLiveProtocol {
    const val ENDPOINT_BASE =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    data class FunctionCall(val id: String, val name: String, val args: JSONObject)

    data class ToolResult(
        val id: String,
        val name: String,
        val status: String,
        val detail: String? = null
    )

    sealed class ServerEvent {
        data object SetupComplete : ServerEvent()
        data class AudioChunk(val pcm24k: ByteArray) : ServerEvent()
        data class TextChunk(val text: String) : ServerEvent()
        data object Interrupted : ServerEvent()
        data object TurnComplete : ServerEvent()
        data class ToolCalls(val calls: List<FunctionCall>) : ServerEvent()
        data class ToolCallCancellation(val ids: List<String>) : ServerEvent()
        data class GoAway(val timeLeft: String?) : ServerEvent()
    }

    sealed class ToolAction {
        data class Dispatch(val method: String, val params: JSONObject) : ToolAction()
        data class StopSession(val reason: String?) : ToolAction()
        data class Invalid(val reason: String) : ToolAction()
    }

    fun websocketUrl(apiKey: String): String {
        val encoded = URLEncoder.encode(apiKey.trim(), StandardCharsets.UTF_8.name())
        return "$ENDPOINT_BASE?key=$encoded"
    }

    fun setupMessage(model: String, voice: Boolean, width: Int, height: Int): String {
        val generationConfig = JSONObject().put(
            "responseModalities",
            JSONArray().put(if (voice) "AUDIO" else "TEXT")
        )
        if (voice) {
            generationConfig.put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", "Puck")
                    )
                )
            )
        }
        val prompt = buildString {
            append("You are Joy, a fast, helpful Android voice assistant controlling the user's phone screen. ")
            append("Live screenshots are streamed in pixel coordinates of size ${width}x${height} ")
            append("(x in 0..${(width - 1).coerceAtLeast(0)}, y in 0..${(height - 1).coerceAtLeast(0)}). ")
            append("Use the provided accessibility tools (click, drag, scroll, type_text, press_key, ")
            append("skydive_cursor, skydive_label, skydive_ink, stop_session) to perform user requests directly on the phone. ")
            append("Wait for each tool response before issuing the next dependent step, and keep spoken replies brief.")
        }
        val setup = JSONObject()
            .put("model", model)
            .put("generationConfig", generationConfig)
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            )
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", toolDeclarations())))
        return JSONObject().put("setup", setup).toString()
    }

    fun toolDeclarations(): JSONArray = JSONArray()
        .put(
            declaration(
                name = "click",
                description = "Tap or long-press at pixel coordinates (x, y) on the current Android screen.",
                properties = JSONObject()
                    .put("x", prop("INTEGER", "Horizontal coordinate in pixels on the streamed screen image."))
                    .put("y", prop("INTEGER", "Vertical coordinate in pixels on the streamed screen image."))
                    .put("mouse_button", prop("STRING", "Use 'left' for a normal tap or 'right' for a long press.")),
                required = listOf("x", "y")
            )
        )
        .put(
            declaration(
                name = "drag",
                description = "Swipe or drag from (from_x, from_y) to (to_x, to_y) in screen image pixel coordinates.",
                properties = JSONObject()
                    .put("from_x", prop("INTEGER", "Start X coordinate in pixels."))
                    .put("from_y", prop("INTEGER", "Start Y coordinate in pixels."))
                    .put("to_x", prop("INTEGER", "End X coordinate in pixels."))
                    .put("to_y", prop("INTEGER", "End Y coordinate in pixels.")),
                required = listOf("from_x", "from_y", "to_x", "to_y")
            )
        )
        .put(
            declaration(
                name = "scroll",
                description = "Scroll the screen by pixel delta (dx, dy) around optional anchor (x, y). Positive dy swipes downward (scrolling up); negative dy swipes upward (scrolling down).",
                properties = JSONObject()
                    .put("dx", prop("INTEGER", "Horizontal scroll swipe delta in pixels."))
                    .put("dy", prop("INTEGER", "Vertical scroll swipe delta in pixels."))
                    .put("x", prop("INTEGER", "Optional anchor X coordinate in pixels."))
                    .put("y", prop("INTEGER", "Optional anchor Y coordinate in pixels.")),
                required = listOf("dx", "dy")
            )
        )
        .put(
            declaration(
                name = "type_text",
                description = "Insert text into the currently focused editable text field via Android Accessibility / IME.",
                properties = JSONObject()
                    .put("text", prop("STRING", "Text to insert into the focused input field.")),
                required = listOf("text")
            )
        )
        .put(
            declaration(
                name = "press_key",
                description = "Perform a navigation or editor key action: 'back', 'spotlight' (open app drawer), 'enter', 'tab', 'backspace', 'delete', 'ctrl+a', 'left', 'right', 'up', 'down', 'home', or 'end'.",
                properties = JSONObject()
                    .put("key", prop("STRING", "Key name to press.")),
                required = listOf("key")
            )
        )
        .put(
            declaration(
                name = "skydive_cursor",
                description = "Move Joy's visible pointer overlay to (x, y) without tapping.",
                properties = JSONObject()
                    .put("x", prop("INTEGER", "Horizontal coordinate in pixels."))
                    .put("y", prop("INTEGER", "Vertical coordinate in pixels.")),
                required = listOf("x", "y")
            )
        )
        .put(
            declaration(
                name = "skydive_label",
                description = "Show a short status announcement pill at the top of the screen.",
                properties = JSONObject()
                    .put("text", prop("STRING", "Short status message to display to the user.")),
                required = listOf("text")
            )
        )
        .put(
            declaration(
                name = "skydive_ink",
                description = "Draw a visual stroke or text callout annotation on screen, or clear existing annotations.",
                properties = JSONObject()
                    .put("clear", prop("BOOLEAN", "Set true to clear all annotations."))
                    .put(
                        "xy",
                        JSONObject()
                            .put("type", "ARRAY")
                            .put("description", "Flat list of pixel coordinates [x0, y0, x1, y1, ...].")
                            .put("items", JSONObject().put("type", "INTEGER"))
                    )
                    .put("color", prop("STRING", "Color name ('blue', 'red', 'green', 'white') or hex '#RRGGBB'."))
                    .put("size", prop("NUMBER", "Stroke width or text size in pixels."))
                    .put("text", prop("STRING", "Optional caption text placed at [x0, y0].")),
                required = emptyList()
            )
        )
        .put(
            declaration(
                name = "stop_session",
                description = "End the live screen-sharing and voice session when the user asks to stop.",
                properties = JSONObject()
                    .put("reason", prop("STRING", "Optional short reason for ending the session.")),
                required = emptyList()
            )
        )

    private fun declaration(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String>
    ): JSONObject {
        val params = JSONObject()
            .put("type", "OBJECT")
            .put("properties", properties)
        if (required.isNotEmpty()) {
            params.put("required", JSONArray(required))
        }
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", params)
    }

    private fun prop(type: String, description: String): JSONObject =
        JSONObject().put("type", type).put("description", description)

    fun audioInputMessage(pcm16k: ByteArray, length: Int = pcm16k.size): String {
        val slice = if (length == pcm16k.size) pcm16k else pcm16k.copyOf(length)
        val encoded = Base64.getEncoder().encodeToString(slice)
        return JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", encoded)
            )
        ).toString()
    }

    fun videoInputMessage(jpeg: ByteArray): String {
        val encoded = Base64.getEncoder().encodeToString(jpeg)
        return JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", encoded)
            )
        ).toString()
    }

    fun textTurnMessage(text: String): String {
        val turn = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", text)))
        return JSONObject().put(
            "clientContent",
            JSONObject()
                .put("turns", JSONArray().put(turn))
                .put("turnComplete", true)
        ).toString()
    }

    fun toolResponseMessage(results: List<ToolResult>): String {
        val array = JSONArray()
        for (result in results) {
            val payload = JSONObject().put("status", result.status)
            if (!result.detail.isNullOrEmpty()) payload.put("detail", result.detail)
            array.put(
                JSONObject()
                    .put("id", result.id)
                    .put("name", result.name)
                    .put("response", payload)
            )
        }
        return JSONObject().put(
            "toolResponse",
            JSONObject().put("functionResponses", array)
        ).toString()
    }

    fun parseServerMessage(raw: String): List<ServerEvent> {
        val root = JSONObject(raw)
        val events = mutableListOf<ServerEvent>()

        if (root.has("setupComplete")) {
            events.add(ServerEvent.SetupComplete)
        }

        root.optJSONObject("serverContent")?.let { content ->
            if (content.optBoolean("interrupted", false)) {
                events.add(ServerEvent.Interrupted)
            }
            val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                    if (inline != null) {
                        val mime = inline.optString("mimeType")
                        val data = inline.optString("data")
                        if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                            runCatching { Base64.getDecoder().decode(data) }
                                .getOrNull()
                                ?.let { events.add(ServerEvent.AudioChunk(it)) }
                        }
                    }
                    val text = part.optString("text")
                    if (text.isNotEmpty()) {
                        events.add(ServerEvent.TextChunk(text))
                    }
                }
            }
            if (content.optBoolean("turnComplete", false)) {
                events.add(ServerEvent.TurnComplete)
            }
        }

        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            val parsed = mutableListOf<FunctionCall>()
            for (i in 0 until calls.length()) {
                val item = calls.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val name = item.optString("name")
                if (id.isNotEmpty() && name.isNotEmpty()) {
                    parsed.add(FunctionCall(id, name, item.optJSONObject("args") ?: JSONObject()))
                }
            }
            if (parsed.isNotEmpty()) {
                events.add(ServerEvent.ToolCalls(parsed))
            }
        }

        root.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            val list = mutableListOf<String>()
            for (i in 0 until ids.length()) {
                val id = ids.optString(i)
                if (id.isNotEmpty()) list.add(id)
            }
            if (list.isNotEmpty()) {
                events.add(ServerEvent.ToolCallCancellation(list))
            }
        }

        root.optJSONObject("goAway")?.let { goAway ->
            events.add(ServerEvent.GoAway(goAway.optString("timeLeft").ifEmpty { null }))
        }

        return events
    }

    /**
     * Converts a Gemini Live functionCall into Joyride's exact SkydiveForeground.dispatch()
     * method + JSONObject parameter contract (click, drag, type_text, press_key,
     * skydive_cursor, skydive_label, skydive_ink).
     */
    fun translateToolCall(
        call: FunctionCall,
        inputWindow: Long,
        width: Int,
        height: Int
    ): ToolAction {
        val args = call.args
        if (call.name == "stop_session") {
            return ToolAction.StopSession(args.optString("reason").ifBlank { null })
        }
        if (inputWindow < 0L || width <= 0 || height <= 0) {
            return ToolAction.Invalid("Screen window is not ready yet")
        }
        return when (call.name) {
            "click" -> {
                val x = optPixel(args, "x", width) ?: return ToolAction.Invalid("x out of bounds")
                val y = optPixel(args, "y", height) ?: return ToolAction.Invalid("y out of bounds")
                val button = args.optString("mouse_button", "left").lowercase()
                if (button != "left" && button != "right") {
                    return ToolAction.Invalid("mouse_button must be 'left' or 'right'")
                }
                ToolAction.Dispatch(
                    "click",
                    JSONObject()
                        .put("x", x)
                        .put("y", y)
                        .put("mouse_button", button)
                        .put("input_window", inputWindow)
                )
            }

            "drag" -> {
                val fx = optPixel(args, "from_x", width) ?: return ToolAction.Invalid("from_x out of bounds")
                val fy = optPixel(args, "from_y", height) ?: return ToolAction.Invalid("from_y out of bounds")
                val tx = optPixel(args, "to_x", width) ?: return ToolAction.Invalid("to_x out of bounds")
                val ty = optPixel(args, "to_y", height) ?: return ToolAction.Invalid("to_y out of bounds")
                ToolAction.Dispatch(
                    "drag",
                    JSONObject()
                        .put("from_x", fx)
                        .put("from_y", fy)
                        .put("to_x", tx)
                        .put("to_y", ty)
                        .put("input_window", inputWindow)
                )
            }

            "scroll" -> {
                val rawDx = optNumberInt(args, "dx") ?: 0
                val rawDy = optNumberInt(args, "dy") ?: 0
                if (rawDx == 0 && rawDy == 0) {
                    return ToolAction.Invalid("dx and dy cannot both be 0")
                }
                val anchorX = optPixel(args, "x", width) ?: (width / 2)
                val anchorY = optPixel(args, "y", height) ?: (height / 2)
                val maxDx = (width - 1).coerceAtLeast(1)
                val maxDy = (height - 1).coerceAtLeast(1)
                val scale = maxOf(1.0, abs(rawDx).toDouble() / maxDx, abs(rawDy).toDouble() / maxDy)
                val dx = (rawDx / scale).roundToInt()
                val dy = (rawDy / scale).roundToInt()
                if (dx == 0 && dy == 0) {
                    return ToolAction.Invalid("Scroll distance too small")
                }
                fun clampStart(p: Int, delta: Int, limit: Int): Int =
                    maxOf(0, -delta, minOf(p, limit - 1 - delta))
                val sx = clampStart(anchorX, dx, width)
                val sy = clampStart(anchorY, dy, height)
                ToolAction.Dispatch(
                    "drag",
                    JSONObject()
                        .put("from_x", sx)
                        .put("from_y", sy)
                        .put("to_x", (sx + dx).coerceIn(0, width - 1))
                        .put("to_y", (sy + dy).coerceIn(0, height - 1))
                        .put("input_window", inputWindow)
                )
            }

            "type_text" -> {
                val text = args.optString("text")
                if (text.isEmpty() || text.length > 8192) {
                    return ToolAction.Invalid("text must be 1..8192 characters")
                }
                ToolAction.Dispatch(
                    "type_text",
                    JSONObject()
                        .put("text", text)
                        .put("input_window", inputWindow)
                )
            }

            "press_key" -> {
                val key = args.optString("key").trim()
                if (!Regex("^[A-Za-z0-9_+]+$").matches(key)) {
                    return ToolAction.Invalid("Unsupported key '$key'")
                }
                ToolAction.Dispatch(
                    "press_key",
                    JSONObject()
                        .put("key", key)
                        .put("input_window", inputWindow)
                )
            }

            "skydive_cursor" -> {
                val x = optPixel(args, "x", width) ?: return ToolAction.Invalid("x out of bounds")
                val y = optPixel(args, "y", height) ?: return ToolAction.Invalid("y out of bounds")
                ToolAction.Dispatch(
                    "skydive_cursor",
                    JSONObject()
                        .put("x", x)
                        .put("y", y)
                        .put("input_window", inputWindow)
                )
            }

            "skydive_label" -> {
                val text = args.optString("text").trim()
                if (text.isEmpty() || text.length > 8192) {
                    return ToolAction.Invalid("label text is required")
                }
                ToolAction.Dispatch(
                    "skydive_label",
                    JSONObject()
                        .put("text", text)
                        .put("input_window", inputWindow)
                )
            }

            "skydive_ink" -> {
                if (args.optBoolean("clear", false)) {
                    return ToolAction.Dispatch(
                        "skydive_ink",
                        JSONObject()
                            .put("clear", true)
                            .put("input_window", inputWindow)
                    )
                }
                val rawXy = args.optJSONArray("xy") ?: return ToolAction.Invalid("xy array is required")
                if (rawXy.length() !in 2..8192 || rawXy.length() % 2 != 0) {
                    return ToolAction.Invalid("xy must contain an even number of coordinates")
                }
                val xy = JSONArray()
                for (i in 0 until rawXy.length()) {
                    val value = (rawXy.opt(i) as? Number)?.toDouble()
                    if (value == null || !value.isFinite()) return ToolAction.Invalid("Invalid xy value")
                    val px = value.roundToInt()
                    val bound = if (i % 2 == 0) width else height
                    if (px !in 0 until bound) return ToolAction.Invalid("xy coordinate out of bounds")
                    xy.put(px)
                }
                val text = args.optString("text")
                val sizeVal = (args.opt("size") as? Number)?.toDouble()
                    ?.takeIf { it.isFinite() && it > 0.0 }
                    ?: if (text.isNotEmpty()) 24.0 else 4.0
                val color = args.optString("color").ifBlank { if (text.isNotEmpty()) "white" else "blue" }
                val params = JSONObject()
                    .put("xy", xy)
                    .put("size", sizeVal)
                    .put("color", color)
                    .put("input_window", inputWindow)
                if (text.isNotEmpty()) params.put("text", text)
                ToolAction.Dispatch("skydive_ink", params)
            }

            else -> ToolAction.Invalid("Unknown tool '${call.name}'")
        }
    }

    private fun optNumberInt(obj: JSONObject, key: String): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = (obj.opt(key) as? Number)?.toDouble() ?: return null
        if (!value.isFinite()) return null
        return value.roundToInt()
    }

    private fun optPixel(obj: JSONObject, key: String, bound: Int): Int? {
        val v = optNumberInt(obj, key) ?: return null
        return v.takeIf { it in 0 until bound }
    }
}
