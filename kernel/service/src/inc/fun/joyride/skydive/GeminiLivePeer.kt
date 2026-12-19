package inc.`fun`.joyride.skydive

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import inc.`fun`.joyride.GeminiConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streams live screen JPEG frames and 16 kHz PCM microphone audio to Google Gemini Live API
 * over WebSocket, plays back 24 kHz PCM model speech, and executes Gemini tool calls via
 * SkydiveForeground's Android Accessibility dispatcher.
 */
internal class GeminiLivePeer(
    private val owner: SkydiveForeground,
    private val task: String,
    private val permission: Intent,
    initialSize: Pair<Int, Int>
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val toolDispatcher = Executors.newSingleThreadExecutor { Thread(it, "Gemini-Tools") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(toolDispatcher + SupervisorJob())
    private val config = GeminiConfig(owner)
    private val voice = task.isEmpty()

    private val closed = AtomicBoolean(false)
    private val live = AtomicBoolean(false)
    private val cancelledCalls = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var size = initialSize
    @Volatile private var frameWidth = initialSize.first
    @Volatile private var frameHeight = initialSize.second
    @Volatile private var client: OkHttpClient? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var screen: ScreenStreamer? = null
    @Volatile private var audio: GeminiAudioEngine? = null

    private fun finish(reason: String?) {
        if (closed.get()) return
        main.post { if (!closed.get()) owner.end(reason) }
    }

    fun start() {
        val apiKey = config.apiKey()
        if (apiKey.isNullOrEmpty()) {
            finish("Gemini API key is missing. Set it in Gemini API settings.")
            return
        }
        val model = config.model()
        val http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
        client = http
        val request = Request.Builder()
            .url(GeminiLiveProtocol.websocketUrl(apiKey))
            .build()

        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) {
                    webSocket.close(1000, "Closed")
                    return
                }
                val setup = GeminiLiveProtocol.setupMessage(model, voice, size.first, size.second)
                if (!webSocket.send(setup)) {
                    finish("Failed to send Gemini setup")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (!closed.get()) {
                    finish(closeMessage(code, reason))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!closed.get()) {
                    finish(closeMessage(code, reason))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closed.get()) return
                val code = response?.code
                Log.w("Joyride", "Gemini WebSocket failure (HTTP $code): ${t.javaClass.simpleName}")
                val message = when (code) {
                    401, 403 -> "Invalid Gemini API key or access denied. Check Gemini API settings."
                    404 -> "Selected Gemini model was not found. Check Gemini API settings."
                    else -> "Gemini connection failed"
                }
                finish(message)
            }
        })
    }

    private fun closeMessage(code: Int, reason: String): String? {
        if (code == 1000 || code == 1001) return null
        val lower = reason.lowercase()
        if (code == 1008 || "api key" in lower || "permission" in lower || "not found" in lower) {
            return "Invalid Gemini API key or model. Check Gemini API settings."
        }
        return "Gemini session closed ($code)"
    }

    private fun handleServerMessage(raw: String) {
        if (closed.get()) return
        val events = try {
            GeminiLiveProtocol.parseServerMessage(raw)
        } catch (e: Exception) {
            Log.w("Joyride", "Malformed Gemini message: ${e.javaClass.simpleName}")
            return
        }
        for (event in events) {
            when (event) {
                GeminiLiveProtocol.ServerEvent.SetupComplete -> activate()
                is GeminiLiveProtocol.ServerEvent.AudioChunk -> audio?.play(event.pcm24k)
                GeminiLiveProtocol.ServerEvent.Interrupted -> audio?.flush()
                is GeminiLiveProtocol.ServerEvent.ToolCalls -> handleToolCalls(event.calls)
                is GeminiLiveProtocol.ServerEvent.ToolCallCancellation -> cancelledCalls.addAll(event.ids)
                is GeminiLiveProtocol.ServerEvent.GoAway -> Log.i("Joyride", "Gemini GoAway: ${event.timeLeft}")
                is GeminiLiveProtocol.ServerEvent.TextChunk,
                GeminiLiveProtocol.ServerEvent.TurnComplete -> Unit
            }
        }
    }

    private fun activate() {
        if (closed.get() || !live.compareAndSet(false, true)) return
        main.post {
            if (closed.get()) return@post
            try {
                val manager = owner.getSystemService(MediaProjectionManager::class.java)
                    ?: error("MediaProjectionManager unavailable")
                val projection = manager.getMediaProjection(Activity.RESULT_OK, permission)
                    ?: error("MediaProjection denied")

                val streamer = ScreenStreamer(
                    context = owner,
                    projection = projection,
                    initialSize = size,
                    onFrame = { jpeg, w, h, stampMs ->
                        if (!live.get() || closed.get()) return@ScreenStreamer
                        val epoch = owner.generation
                        if (epoch < 0L) return@ScreenStreamer
                        val payload = GeminiLiveProtocol.videoInputMessage(jpeg)
                        main.post {
                            if (!closed.get() && owner.frame(epoch, stampMs, w, h)) {
                                frameWidth = w
                                frameHeight = h
                                socket?.send(payload)
                            }
                        }
                    },
                    onResize = {
                        main.post { if (!closed.get()) owner.observe() }
                    },
                    onStop = {
                        finish(null)
                    }
                )
                screen = streamer
                streamer.start()

                if (voice) {
                    val engine = GeminiAudioEngine(
                        onMicChunk = { pcm, len ->
                            if (live.get() && !closed.get()) {
                                socket?.send(GeminiLiveProtocol.audioInputMessage(pcm, len))
                            }
                        },
                        onFailure = { reason -> finish(reason) }
                    )
                    audio = engine
                    engine.start()
                } else {
                    socket?.send(GeminiLiveProtocol.textTurnMessage(task))
                }

                owner.connected(voice)
            } catch (e: Exception) {
                Log.w("Joyride", "Session activation failed", e)
                finish("Screen capture failed")
            }
        }
    }

    private fun handleToolCalls(calls: List<GeminiLiveProtocol.FunctionCall>) {
        scope.launch {
            if (closed.get()) return@launch
            val results = mutableListOf<GeminiLiveProtocol.ToolResult>()
            var stopReason: String? = null
            var shouldStop = false

            for (call in calls) {
                if (closed.get()) return@launch
                if (cancelledCalls.remove(call.id)) {
                    results.add(GeminiLiveProtocol.ToolResult(call.id, call.name, "skipped", "Cancelled"))
                    continue
                }
                when (val action = GeminiLiveProtocol.translateToolCall(call, owner.generation, frameWidth, frameHeight)) {
                    is GeminiLiveProtocol.ToolAction.StopSession -> {
                        results.add(GeminiLiveProtocol.ToolResult(call.id, call.name, "succeeded"))
                        stopReason = action.reason
                        shouldStop = true
                        break
                    }

                    is GeminiLiveProtocol.ToolAction.Invalid -> {
                        results.add(GeminiLiveProtocol.ToolResult(call.id, call.name, "failed", action.reason))
                    }

                    is GeminiLiveProtocol.ToolAction.Dispatch -> {
                        val completed = CompletableDeferred<Boolean>()
                        main.post {
                            if (closed.get()) completed.complete(false)
                            else owner.dispatch(action.method, action.params) { ok -> completed.complete(ok) }
                        }
                        val ok = withTimeoutOrNull(12_000L) { completed.await() } == true
                        if (ok) {
                            screen?.requestFrame()
                            results.add(GeminiLiveProtocol.ToolResult(call.id, call.name, "succeeded"))
                        } else {
                            results.add(
                                GeminiLiveProtocol.ToolResult(
                                    call.id,
                                    call.name,
                                    "skipped",
                                    "Window changed or action could not be executed"
                                )
                            )
                        }
                    }
                }
            }

            if (!closed.get() && results.isNotEmpty()) {
                socket?.send(GeminiLiveProtocol.toolResponseMessage(results))
            }
            if (shouldStop && !closed.get()) {
                finish(stopReason)
            }
        }
    }

    fun resize(next: Pair<Int, Int>) {
        if (closed.get() || next == size) return
        size = next
        frameWidth = next.first
        frameHeight = next.second
        screen?.resize(next)
    }

    fun interrupt() {
        screen?.requestFrame()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        live.set(false)
        cancelledCalls.clear()
        runCatching { audio?.close() }
        audio = null
        runCatching { screen?.close() }
        screen = null
        runCatching { socket?.close(1000, "Session ended") }
        socket = null
        client?.let { http ->
            runCatching { http.dispatcher.executorService.shutdown() }
            runCatching { http.connectionPool.evictAll() }
        }
        client = null
        scope.cancel()
        toolDispatcher.close()
    }
}
