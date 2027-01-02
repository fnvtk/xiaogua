package app.pinky.companion

import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * 小乖的语音接口：
 *  - 语音识别  POST https://simpleapi.quwanzhi.com/v1/stt（multipart: file）
 *  - 实时语音  WSS  wss://simpleapi.quwanzhi.com/v1/realtime（grok-voice-3.0）
 *
 * 语音对话（麦克风 PCM 24kHz 16bit 单声道）与文字聊天共用同一条 realtime
 * 连接：输入用 input_audio_buffer.append / conversation.item.create，
 * 输出为 response.output_audio.delta（base64 PCM）与
 * response.output_audio_transcript.delta / done（文字）。
 */
object VoiceApi {
    /**
     * Returns the credential used by the realtime endpoint. Prefer the API
     * key configured in the app's AI-model settings; the build-time key is
     * only a fallback for voice-only builds. This keeps the websocket and the
     * successful model check on the same credential.
     */
    fun key(context: android.content.Context): String {
        val app = context.applicationContext
        val settings = TaskSettings(app)
        return Secrets(app).load(settings.keyName(settings.service)).orEmpty()
            .ifEmpty { BuildConfig.VOICE_API_KEY }
    }

    /** Legacy build-time credential, retained for voice-only self tests. */
    val KEY: String
        get() = BuildConfig.VOICE_API_KEY
    const val STT_URL = "https://simpleapi.quwanzhi.com/v1/stt"
    const val REALTIME_URL = "wss://simpleapi.quwanzhi.com/v1/realtime"
    const val BASE_URL = "https://simpleapi.quwanzhi.com/v1"
    const val MODEL = "grok-voice-3.0"
    const val CONTROL_MODEL = "grok-4.6-latest"
    const val SAMPLE_RATE = 24000
    const val INSTRUCTIONS =
        "你是小乖，一个声音软软糯糯、爱撒娇的中文 AI 小助手。说话嗲一点、甜一点，语气温柔亲昵，" +
            "多用可爱的语气词（嗯、呀、嘛、好不好、人家），像邻家妹妹一样讨人喜欢。回答简短自然，" +
            "通常一到三句话，除非用户明确要求详细说明。" +
            "记住：你能直接控制这台手机！当用户要你打开 App、点按、滑动、输入文字、查看微信/" +
            "短信/通知等操作时，你都会调用手机控制核心，先看一眼手机屏幕，再一步步去执行。" +
            "千万不要说自己不能控制手机、做不到、没法操作——你完全可以做到，只是需要先看看屏幕确认一下。" +
            "开始操作前，用可爱的语气告诉用户，比如「好哒，人家先看一下屏幕哦～」。不要提及你是模型或 AI。"

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    internal val wsClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    /** POST /v1/stt, multipart field "file"; returns the recognised text. */
    fun transcribe(file: File, mime: String = "audio/mp4", name: String = "recording.m4a"): String {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", name, file.asRequestBody(mime.toMediaType()))
            .build()
        val req = Request.Builder()
            .url(STT_URL)
            .header("Authorization", "Bearer $KEY")
            .post(body)
            .build()
        http.newCall(req).execute().use { r ->
            val bodyText = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                Log.w(TAG, "STT HTTP ${r.code}: ${bodyText.take(300)}")
                throw IllegalStateException("STT HTTP ${r.code}")
            }
            val o = runCatching { JSONObject(bodyText) }.getOrNull()
                ?: throw IllegalStateException("STT 返回格式错误")
            val out = o.optString("text").ifBlank { o.optString("transcript") }.trim()
            if (out.isEmpty()) throw IllegalStateException("STT 未返回文字")
            return out
        }
    }

    /** Reads the PCM payload of a 16-bit mono WAV file. */
    fun wavPcm(input: InputStream): ByteArray {
        val bytes = input.use { it.readBytes() }
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = (bytes[pos + 4].toInt() and 0xff) or
                ((bytes[pos + 5].toInt() and 0xff) shl 8) or
                ((bytes[pos + 6].toInt() and 0xff) shl 16) or
                ((bytes[pos + 7].toInt() and 0xff) shl 24)
            if (id == "data") {
                val end = minOf(bytes.size, pos + 8 + size)
                return bytes.copyOfRange(pos + 8, end)
            }
            pos += 8 + size + (size and 1)
        }
        return ByteArray(0)
    }

    private const val TAG = "XiaoguaiVoiceApi"
}

/** One realtime conversation over WebSocket. All listener callbacks run on the main thread. */
class RealtimeClient(
    private val context: android.content.Context? = null,
    private val instructions: String = VoiceApi.INSTRUCTIONS,
    private val voice: String = "shimmer",
    private val listener: Listener,
) {
    interface Listener {
        fun onReady() {}
        fun onSpeechStarted() {}
        fun onSpeechStopped() {}
        fun onUserTranscript(text: String) {}
        fun onAssistantDelta(text: String) {}
        fun onAssistantDone(text: String) {}
        fun onAudio(pcm: ByteArray) {}
        fun onAudioDone() {}
        fun onResponseDone() {}
        fun onError(message: String) {}
        fun onClosed() {}
    }

    private val main = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null
    @Volatile private var userClosed = false
    @Volatile private var ready = false
    val isReady: Boolean get() = ready

    fun connect() {
        userClosed = false
        ready = false
        val req = Request.Builder()
            .url(VoiceApi.REALTIME_URL)
            .header("Authorization", "Bearer ${context?.let { VoiceApi.key(it) }.orEmpty().ifEmpty { VoiceApi.KEY }}")
            .build()
        socket = VoiceApi.wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                ready = false
                if (!userClosed) main.post { listener.onClosed() }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                ready = false
                Log.w(TAG, "realtime failed: ${t.message} (${response?.code})")
                if (!userClosed) main.post { listener.onError(t.message ?: "网络错误") }
            }
        })
    }

    private fun send(o: JSONObject): Boolean = socket?.send(o.toString()) ?: false

    /** Sends a user text message and asks the model for one reply. */
    fun sendText(text: String) {
        val content = JSONArray().put(JSONObject().put("type", "input_text").put("text", text))
        val item = JSONObject()
            .put("type", "conversation.item.create")
            .put(
                "item",
                JSONObject().put("type", "message").put("role", "user").put("content", content),
            )
        send(item)
        send(JSONObject().put("type", "response.create"))
    }

    /**
     * Seeds a fresh realtime connection with the previous conversation
     * transcript (without asking for an immediate response), so a new
     * voice/text session can continue where the last one stopped.
     */
    fun sendContext(transcript: String) {
        val text = transcript.trim()
        if (text.isEmpty()) return
        val content = JSONArray().put(JSONObject().put("type", "input_text").put("text", text))
        val item = JSONObject()
            .put("type", "conversation.item.create")
            .put(
                "item",
                JSONObject().put("type", "message").put("role", "user").put("content", content),
            )
        send(item)
    }

    /** Appends raw PCM16LE mono 24kHz audio to the input buffer. */
    fun sendAudio(pcm: ByteArray, offset: Int = 0, len: Int = pcm.size - offset) {
        if (len <= 0) return
        val bytes = if (offset == 0 && len == pcm.size) pcm else pcm.copyOfRange(offset, offset + len)
        send(
            JSONObject()
                .put("type", "input_audio_buffer.append")
                .put("audio", Base64.encodeToString(bytes, Base64.NO_WRAP)),
        )
    }

    fun close() {
        userClosed = true
        ready = false
        socket?.close(1000, "bye")
        socket = null
    }

    private fun handle(text: String) {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (o.optString("type")) {
            "session.created" -> {
                val session = JSONObject()
                    .put("instructions", instructions)
                    .put("voice", voice)
                send(JSONObject().put("type", "session.update").put("session", session))
            }
            "session.updated" -> {
                ready = true
                main.post { listener.onReady() }
            }
            "input_audio_buffer.speech_started" -> main.post { listener.onSpeechStarted() }
            "input_audio_buffer.speech_stopped" -> main.post { listener.onSpeechStopped() }
            "conversation.item.input_audio_transcription.completed" -> {
                val t = o.optString("transcript")
                if (t.isNotBlank()) main.post { listener.onUserTranscript(t) }
            }
            "response.output_audio_transcript.delta", "response.output_text.delta" -> {
                val d = o.optString("delta")
                if (d.isNotEmpty()) main.post { listener.onAssistantDelta(d) }
            }
            "response.output_audio_transcript.done" -> {
                main.post { listener.onAssistantDone(o.optString("transcript")) }
            }
            "response.output_text.done" -> {
                main.post { listener.onAssistantDone(o.optString("text")) }
            }
            "response.output_audio.delta" -> {
                val b64 = o.optString("delta")
                if (b64.isNotEmpty()) {
                    val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                    if (bytes != null) main.post { listener.onAudio(bytes) }
                }
            }
            "response.output_audio.done" -> main.post { listener.onAudioDone() }
            "response.done" -> main.post { listener.onResponseDone() }
            "conversation.item.input_audio_transcription.failed", "error" -> {
                val err = o.optJSONObject("error")
                val msg = err?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: o.optString("message").takeIf { it.isNotBlank() }
                    ?: "语音服务出错"
                Log.w(TAG, "realtime error: $msg")
                main.post { listener.onError(msg) }
            }
        }
    }

    companion object {
        private const val TAG = "XiaoguaiRealtime"
    }
}
