package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ProtocolTest {
    @Test fun rotationPreservesCaptureBudgetAndEvenDimensions() {
        assertEquals(768 to 1724, SkydiveVideo.captureSize(1080, 2426))
        assertEquals(1724 to 768, SkydiveVideo.captureSize(2426, 1080))
        assertEquals(768 to 768, SkydiveVideo.captureSize(1080, 1080))
    }

    @Test fun setupMessageDeclaresModelAudioAndAccessibilityTools() {
        val setup = JSONObject(
            GeminiLiveProtocol.setupMessage("models/gemini-2.5-flash-native-audio-preview-12-2025", true, 540, 1212)
        ).getJSONObject("setup")
        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", setup.getString("model"))
        val modalities = setup.getJSONObject("generationConfig").getJSONArray("responseModalities")
        assertEquals("AUDIO", modalities.getString(0))
        val declarations = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val names = (0 until declarations.length()).map { declarations.getJSONObject(it).getString("name") }.toSet()
        assertTrue(setOf("click", "drag", "scroll", "type_text", "press_key", "skydive_cursor", "skydive_label", "skydive_ink", "stop_session").all { it in names })
    }

    @Test fun realtimeInputUsesDedicatedAudioAndVideoFields() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val audio = JSONObject(GeminiLiveProtocol.audioInputMessage(pcm))
            .getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        assertArrayEquals(pcm, Base64.getDecoder().decode(audio.getString("data")))

        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())
        val video = JSONObject(GeminiLiveProtocol.videoInputMessage(jpeg))
            .getJSONObject("realtimeInput").getJSONObject("video")
        assertEquals("image/jpeg", video.getString("mimeType"))
        assertArrayEquals(jpeg, Base64.getDecoder().decode(video.getString("data")))
    }

    @Test fun parsesSetupAudioInterruptAndToolCalls() {
        assertEquals(
            listOf(GeminiLiveProtocol.ServerEvent.SetupComplete),
            GeminiLiveProtocol.parseServerMessage("""{"setupComplete":{}}""")
        )

        val pcm = byteArrayOf(10, 20, 30, 40)
        val encoded = Base64.getEncoder().encodeToString(pcm)
        val mediaEvents = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"interrupted":true,"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$encoded"}}]}}}"""
        )
        assertTrue(mediaEvents.any { it is GeminiLiveProtocol.ServerEvent.Interrupted })
        val audio = mediaEvents.filterIsInstance<GeminiLiveProtocol.ServerEvent.AudioChunk>().single()
        assertArrayEquals(pcm, audio.pcm24k)

        val toolEvents = GeminiLiveProtocol.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"call-1","name":"click","args":{"x":120,"y":340}}]}}"""
        )
        val calls = toolEvents.filterIsInstance<GeminiLiveProtocol.ServerEvent.ToolCalls>().single().calls
        assertEquals(1, calls.size)
        assertEquals("call-1", calls[0].id)
        assertEquals("click", calls[0].name)
        assertEquals(120, calls[0].args.getInt("x"))
    }

    @Test fun translatesToolCallsToAccessibilityDispatchFormat() {
        val click = GeminiLiveProtocol.translateToolCall(
            GeminiLiveProtocol.FunctionCall("c1", "click", JSONObject().put("x", 100.0).put("y", 200.0)),
            inputWindow = 7L, width = 540, height = 1212
        ) as GeminiLiveProtocol.ToolAction.Dispatch
        assertEquals("click", click.method)
        assertEquals(100, click.params.getInt("x"))
        assertEquals(200, click.params.getInt("y"))
        assertEquals("left", click.params.getString("mouse_button"))
        assertEquals(7L, click.params.getLong("input_window"))

        val scroll = GeminiLiveProtocol.translateToolCall(
            GeminiLiveProtocol.FunctionCall("c2", "scroll", JSONObject().put("dx", 0).put("dy", -300)),
            inputWindow = 7L, width = 540, height = 1212
        ) as GeminiLiveProtocol.ToolAction.Dispatch
        assertEquals("drag", scroll.method)
        assertEquals(scroll.params.getInt("from_y") - 300, scroll.params.getInt("to_y"))

        val ink = GeminiLiveProtocol.translateToolCall(
            GeminiLiveProtocol.FunctionCall(
                "c3",
                "skydive_ink",
                JSONObject().put("xy", JSONArray().put(10).put(20).put(50).put(60)).put("color", "red")
            ),
            inputWindow = 7L, width = 540, height = 1212
        ) as GeminiLiveProtocol.ToolAction.Dispatch
        assertEquals("skydive_ink", ink.method)
        assertEquals("red", ink.params.getString("color"))

        val outOfBounds = GeminiLiveProtocol.translateToolCall(
            GeminiLiveProtocol.FunctionCall("c4", "click", JSONObject().put("x", 999).put("y", 10)),
            inputWindow = 7L, width = 540, height = 1212
        )
        assertTrue(outOfBounds is GeminiLiveProtocol.ToolAction.Invalid)
    }

    @Test fun formatsToolResponseWithMatchingIdAndName() {
        val response = JSONObject(
            GeminiLiveProtocol.toolResponseMessage(
                listOf(GeminiLiveProtocol.ToolResult("call-9", "press_key", "succeeded"))
            )
        ).getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("call-9", response.getString("id"))
        assertEquals("press_key", response.getString("name"))
        assertEquals("succeeded", response.getJSONObject("response").getString("status"))
    }
}
