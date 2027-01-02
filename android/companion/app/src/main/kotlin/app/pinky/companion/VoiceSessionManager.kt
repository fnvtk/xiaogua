package app.pinky.companion

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * One realtime voice session shared by [VoiceActivity] and
 * [VoiceForegroundService] (both live in the :ui process). Moving ownership
 * here lets the microphone, WebSocket playback, phone-control dispatch and
 * transcript persistence keep running after the activity is backgrounded
 * or finished, and lets a reopened screen show the same conversation.
 */
object VoiceSessionManager {
    enum class State { IDLE, CONNECTING, LISTENING, THINKING, SPEAKING, ERROR }

    data class UiMessage(val user: Boolean, val text: String)

    interface Listener {
        fun onVoiceState(state: State, muted: Boolean) {}
        fun onMessagesChanged() {}
        fun onControlStatus(text: String, ok: Boolean) {}
    }

    private const val TAG = "XiaoguaiVoice"
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    val messages = ArrayList<UiMessage>()

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var muted: Boolean = false
        private set

    @Volatile
    var running: Boolean = false
        private set

    @Volatile
    var controlStatus: String = ""
        private set

    private var client: RealtimeClient? = null
    private var player: PcmPlayer? = null
    private var audioRecord: AudioRecord? = null
    private var micThread: Thread? = null
    @Volatile
    private var micRunning = false
    private var autotest = false
    private var appContext: Context? = null
    private var streamingIndex = -1
    private val streaming = StringBuilder()
    private var assistantCommitted = false
    private var retries = 0

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
        listener.onVoiceState(state, muted)
        listener.onMessagesChanged()
        if (controlStatus.isNotEmpty()) listener.onControlStatus(controlStatus, true)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun notifyState() {
        val s = state
        val m = muted
        for (l in listeners) l.onVoiceState(s, m)
    }

    private fun notifyMessages() {
        for (l in listeners) l.onMessagesChanged()
    }

    private fun notifyControl(text: String, ok: Boolean) {
        controlStatus = text
        for (l in listeners) l.onControlStatus(text, ok)
    }

    /** Starts a new session; no-op when a session is already active. */
    @Synchronized
    fun start(context: Context, autotest: Boolean = false) {
        if (running) return
        val app = context.applicationContext
        appContext = app
        this.autotest = autotest
        XgChatHistory.init(app)
        // The control core is ensured (in the accessibility service's
        // process) on a background thread; the first instruction re-checks.
        CoreClient.background { SystemSetup.ensureCore(app) }
        if (messages.isEmpty()) {
            for (m in XgChatHistory.recentMessages(12)) messages.add(UiMessage(m.user, m.text))
        }
        running = true
        retries = 0
        muted = false
        controlStatus = ""
        state = State.CONNECTING
        streamingIndex = -1
        streaming.setLength(0)
        assistantCommitted = false
        notifyState()
        notifyMessages()
        openSession()
    }

    /**
     * Reconnects the current session after an error without dropping the
     * background service or transcript.
     */
    @Synchronized
    fun retry() {
        if (!running) return
        retries = 0
        state = State.CONNECTING
        notifyState()
        openSession()
    }

    @Synchronized
    private fun openSession() {
        val app = appContext ?: return
        client?.close()
        client = null
        player?.release()
        player = PcmPlayer()
        state = State.CONNECTING
        notifyState()
        val c = RealtimeClient(context = app, listener = realtimeListener)
        client = c
        c.connect()
    }

    @Synchronized
    fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        stopInput()
        client?.close()
        client = null
        player?.release()
        player = null
        state = State.IDLE
        notifyState()
    }

    fun toggleMute(): Boolean {
        muted = !muted
        notifyState()
        return muted
    }

    private fun startInput() {
        if (micRunning) return
        micRunning = true
        if (autotest) startInjectedAudio() else startMic()
    }

    private fun stopInput() {
        micRunning = false
        val rec = audioRecord
        audioRecord = null
        try {
            rec?.stop()
        } catch (_: Exception) {
        }
        try {
            rec?.release()
        } catch (_: Exception) {
        }
        micThread?.interrupt()
        micThread = null
    }

    private fun startMic() {
        val min = AudioRecord.getMinBufferSize(
            VoiceApi.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufSize = maxOf(min * 2, 9600)
        var rec: AudioRecord? = null
        for (source in intArrayOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)) {
            val r = try {
                AudioRecord(
                    source,
                    VoiceApi.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize,
                )
            } catch (_: Exception) {
                null
            }
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) {
                rec = r
                break
            }
            r?.release()
        }
        if (rec == null) {
            setError("麦克风不可用")
            return
        }
        audioRecord = rec
        try {
            rec.startRecording()
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord.startRecording failed", e)
            setError("麦克风不可用")
            return
        }
        micThread = Thread({
            val buf = ShortArray(1920)
            val bytes = ByteArray(1920 * 2)
            while (micRunning && running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) {
                    if (n < 0) break
                    continue
                }
                if (muted || state == State.THINKING || state == State.SPEAKING) continue
                for (i in 0 until n) {
                    val s = buf[i].toInt()
                    bytes[i * 2] = (s and 0xff).toByte()
                    bytes[i * 2 + 1] = ((s shr 8) and 0xff).toByte()
                }
                client?.sendAudio(bytes, 0, n * 2)
            }
        }, "xiaoguai-mic").apply { start() }
    }

    private fun startInjectedAudio() {
        val app = appContext ?: return
        micThread = Thread({
            try {
                val pcm = VoiceApi.wavPcm(app.assets.open("voice_test_24k.wav"))
                val chunk = 4800
                var off = 0
                while (micRunning && running && off < pcm.size) {
                    val n = minOf(chunk, pcm.size - off)
                    if (!muted && state == State.LISTENING) client?.sendAudio(pcm, off, n)
                    off += n
                    TimeUnit.MILLISECONDS.sleep(100)
                }
            } catch (e: Exception) {
                Log.w(TAG, "injected audio failed", e)
            }
        }, "xiaoguai-test-audio").apply { start() }
    }

    private fun addOrUpdateUser(text: String) {
        messages.add(UiMessage(true, text))
        notifyMessages()
    }

    private fun ensureAssistantBubble(): Int {
        if (streamingIndex !in messages.indices || messages[streamingIndex].user) {
            messages.add(UiMessage(false, ""))
            streamingIndex = messages.lastIndex
        }
        return streamingIndex
    }

    private fun setError(message: String) {
        if (!running) return
        state = State.ERROR
        notifyState()
        Log.w(TAG, "voice error: $message")
        // Keep the foreground session alive and reconnect a few times.
        if (retries < 3) {
            retries++
            main.postDelayed({
                if (running && state == State.ERROR) openSession()
            }, 3000L * retries)
        }
    }

    private val realtimeListener = object : RealtimeClient.Listener {
        override fun onReady() {
            if (!running) return
            retries = 0
            state = State.LISTENING
            notifyState()
            val app = appContext
            if (app != null) {
                client?.sendContext(XgChatHistory.contextTranscript(20))
            }
            startInput()
        }

        override fun onSpeechStarted() {
            if (!running) return
            if (state == State.SPEAKING || state == State.THINKING) player?.clear()
            state = State.LISTENING
            notifyState()
        }

        override fun onSpeechStopped() {
            if (!running) return
            state = State.THINKING
            notifyState()
        }

        override fun onUserTranscript(text: String) {
            if (!running) return
            val value = text.trim()
            if (value.isEmpty()) return
            assistantCommitted = false
            streamingIndex = -1
            streaming.setLength(0)
            addOrUpdateUser(value)
            val app = appContext ?: return
            XgChatHistory.append(app, true, value, XgChatHistory.SOURCE_VOICE)
            // Voice input drives the same on-device control core as text.
            CoreChatControl.submit(app, value) { result ->
                main.post {
                    if (!running) return@post
                    notifyControl(result.text, result.ok)
                }
            }
        }

        override fun onAssistantDelta(text: String) {
            if (!running) return
            val idx = ensureAssistantBubble()
            streaming.append(text)
            messages[idx] = UiMessage(false, streaming.toString())
            state = State.SPEAKING
            notifyState()
            notifyMessages()
        }

        override fun onAssistantDone(text: String) {
            if (!running) return
            val full = text.ifBlank { streaming.toString() }.trim()
            if (full.isEmpty()) return
            val idx = if (streamingIndex in messages.indices && !messages[streamingIndex].user) {
                streamingIndex
            } else {
                ensureAssistantBubble()
            }
            messages[idx] = UiMessage(false, full)
            if (!assistantCommitted) {
                appContext?.let { XgChatHistory.append(it, false, full, XgChatHistory.SOURCE_VOICE) }
                assistantCommitted = true
            }
            streamingIndex = -1
            streaming.setLength(0)
            notifyMessages()
        }

        override fun onAudio(pcm: ByteArray) {
            if (!running) return
            if (state != State.SPEAKING) {
                state = State.SPEAKING
                notifyState()
            }
            player?.write(pcm)
        }

        override fun onResponseDone() {
            if (!running) return
            if (state == State.ERROR) return
            state = State.LISTENING
            streamingIndex = -1
            streaming.setLength(0)
            assistantCommitted = false
            notifyState()
        }

        override fun onError(message: String) {
            if (!running) return
            setError(message)
        }

        override fun onClosed() {
            if (!running) return
            if (state != State.ERROR && state != State.IDLE) setError("语音连接已断开")
        }
    }
}
