package ai.kompile.chat.local.android.harness

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import ai.kompile.graph.reasoning.unified.MiniJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Low-latency real-time PCM16LE audio player for Android backed by the embedded AOT Kompile
 * mobile harness (`audio.stream_start` / `audio.stream_poll` / `audio.stream_cancel`).
 *
 * Streams raw 16-bit signed little-endian mono PCM directly into [AudioTrack] as each chunk
 * arrives from Kompile Model Staging (`/v1/audio/speech`), with immediate cancellation on stop.
 */
class MobileAudioStreamPlayer(
    private val gateway: MobileHarnessGateway,
) {
    @Volatile
    private var activeStreamId: String? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

    suspend fun streamAndPlay(
        baseUrl: String,
        text: String,
        voice: String = "",
        language: String = "",
        speed: Double? = null,
        sampleRate: Int? = null,
        isPhonemes: Boolean? = null,
        bearerToken: String = "",
    ) = withContext(Dispatchers.IO) {
        stop()

        val params = LinkedHashMap<String, Any>()
        params["baseUrl"] = baseUrl.trim()
        params["text"] = text.trim()
        if (voice.isNotBlank()) params["voice"] = voice.trim()
        if (language.isNotBlank()) params["language"] = language.trim()
        if (speed != null) params["speed"] = speed
        if (sampleRate != null && sampleRate > 0) params["sampleRate"] = sampleRate
        if (isPhonemes != null) params["isPhonemes"] = isPhonemes
        if (bearerToken.isNotBlank()) params["bearerToken"] = bearerToken.trim()

        val startRaw = gateway.callJson("audio.stream_start", MiniJson.stringify(params))
        val startObj = HarnessJsonParser.parseObject(startRaw)
        if (!HarnessJsonParser.bool(startObj, "ok")) {
            throw IllegalStateException(
                HarnessJsonParser.str(startObj, "error", "Failed to start real-time audio stream")
            )
        }
        val streamId = HarnessJsonParser.str(startObj, "streamId", "")
        if (streamId.isBlank()) {
            throw IllegalStateException("Audio stream start returned no streamId")
        }
        activeStreamId = streamId

        var track: AudioTrack? = null
        try {
            var done = false
            while (!done && currentCoroutineContext().isActive && activeStreamId == streamId) {
                val pollParams = MiniJson.stringify(
                    mapOf("streamId" to streamId, "timeoutMs" to 150)
                )
                val pollRaw = gateway.callJson("audio.stream_poll", pollParams)
                val pollObj = HarnessJsonParser.parseObject(pollRaw)
                if (!HarnessJsonParser.bool(pollObj, "ok")) {
                    throw IllegalStateException(
                        HarnessJsonParser.str(pollObj, "error", "Audio stream poll failed")
                    )
                }

                val events = HarnessJsonParser.arr(pollObj, "events")
                for (item in events) {
                    val ev = item as? Map<*, *> ?: continue
                    when (HarnessJsonParser.str(ev, "type", "")) {
                        "audio.chunk" -> {
                            val sr = HarnessJsonParser.intVal(ev, "sampleRateHz", 24_000)
                                .coerceAtLeast(8_000)
                            val b64 = HarnessJsonParser.str(ev, "audio", "")
                            if (b64.isNotEmpty()) {
                                val pcm = Base64.decode(b64, Base64.DEFAULT)
                                if (pcm.isNotEmpty()) {
                                    val t = track ?: createTrack(sr).also {
                                        track = it
                                        activeTrack = it
                                        it.play()
                                    }
                                    writeAll(t, pcm)
                                }
                            }
                        }
                        "audio.error" -> {
                            throw IllegalStateException(
                                HarnessJsonParser.str(ev, "error", "Audio stream error")
                            )
                        }
                        "audio.done" -> {
                            done = true
                        }
                    }
                }
                if (HarnessJsonParser.bool(pollObj, "done")) {
                    done = true
                }
            }
        } catch (ce: CancellationException) {
            runCatching {
                gateway.callJson("audio.stream_cancel", MiniJson.stringify(mapOf("streamId" to streamId)))
            }
            throw ce
        } finally {
            if (activeStreamId == streamId) {
                activeStreamId = null
            }
            releaseTrack(track)
            if (activeTrack === track) {
                activeTrack = null
            }
        }
    }

    suspend fun stop() {
        val sid = activeStreamId
        activeStreamId = null
        val track = activeTrack
        activeTrack = null
        releaseTrack(track)
        if (!sid.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                runCatching {
                    gateway.callJson("audio.stream_cancel", MiniJson.stringify(mapOf("streamId" to sid)))
                }
            }
        }
    }

    fun stopImmediate() {
        activeStreamId = null
        val track = activeTrack
        activeTrack = null
        releaseTrack(track)
    }

    private fun createTrack(sampleRateHz: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun writeAll(track: AudioTrack, pcm: ByteArray) {
        var offset = 0
        while (offset < pcm.size && activeStreamId != null) {
            val written = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) {
                break
            }
            offset += written
        }
    }

    private fun releaseTrack(track: AudioTrack?) {
        if (track == null) return
        runCatching {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
                track.flush()
                track.stop()
            }
        }
        runCatching { track.release() }
    }
}
