package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-duplex PCM audio engine for Gemini Live API:
 * - Captures 16 kHz mono 16-bit PCM microphone audio with hardware AEC/NS.
 * - Plays back 24 kHz mono 16-bit PCM model audio with instant barge-in flush.
 */
internal class GeminiAudioEngine(
    private val onMicChunk: (ByteArray, Int) -> Unit,
    private val onFailure: (String) -> Unit
) : AutoCloseable {
    companion object {
        const val INPUT_SAMPLE_RATE = 16_000
        const val OUTPUT_SAMPLE_RATE = 24_000
        // 100 ms of 16 kHz mono 16-bit PCM = 3200 bytes
        private const val MIC_CHUNK_BYTES = 3_200
        private const val MAX_PLAYBACK_QUEUE = 128
    }

    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val playQueue = LinkedBlockingQueue<ByteArray>(MAX_PLAYBACK_QUEUE)
    private val trackLock = Any()

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var recordThread: Thread? = null
    private var playbackThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (closed.get() || !running.compareAndSet(false, true)) return
        try {
            val minRec = AudioRecord.getMinBufferSize(
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(MIC_CHUNK_BYTES)
            val recBuffer = maxOf(minRec * 2, MIC_CHUNK_BYTES * 2)
            val recorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(INPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(recBuffer)
                .build()
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord failed to initialize" }
            audioRecord = recorder

            val sessionId = recorder.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }

            val minPlay = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4_800)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minPlay * 2)
                .build()
            check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack failed to initialize" }
            audioTrack = track

            track.play()
            recorder.startRecording()

            recordThread = Thread({ captureLoop(recorder) }, "Gemini-Mic").apply {
                isDaemon = true
                start()
            }
            playbackThread = Thread({ playbackLoop(track) }, "Gemini-Speaker").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            Log.w("Joyride", "Audio engine start failed", e)
            close()
            onFailure("Microphone or audio playback failed")
        }
    }

    private fun captureLoop(recorder: AudioRecord) {
        val buffer = ByteArray(MIC_CHUNK_BYTES)
        while (running.get() && !closed.get()) {
            val read = try {
                recorder.read(buffer, 0, buffer.size)
            } catch (_: Exception) {
                break
            }
            if (read > 0) {
                onMicChunk(buffer, read)
            } else if (read < 0) {
                if (running.get() && !closed.get()) {
                    Log.w("Joyride", "AudioRecord read error: $read")
                }
                break
            }
        }
    }

    private fun playbackLoop(track: AudioTrack) {
        while (running.get() && !closed.get()) {
            val chunk = try {
                playQueue.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            synchronized(trackLock) {
                if (!running.get() || closed.get()) return
                runCatching {
                    track.write(chunk, 0, chunk.size)
                }
            }
        }
    }

    fun play(pcm24k: ByteArray) {
        if (!running.get() || closed.get() || pcm24k.isEmpty()) return
        if (!playQueue.offer(pcm24k)) {
            playQueue.poll()
            playQueue.offer(pcm24k)
        }
    }

    fun flush() {
        playQueue.clear()
        synchronized(trackLock) {
            val track = audioTrack ?: return
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                runCatching {
                    track.pause()
                    track.flush()
                    if (running.get() && !closed.get()) track.play()
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)
        playQueue.clear()
        recordThread?.interrupt()
        playbackThread?.interrupt()
        runCatching { audioRecord?.stop() }
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        runCatching { audioRecord?.release() }
        synchronized(trackLock) {
            runCatching { audioTrack?.pause() }
            runCatching { audioTrack?.flush() }
            runCatching { audioTrack?.release() }
            audioTrack = null
        }
        audioRecord = null
        aec = null
        ns = null
    }
}
