package app.pinky.companion

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 文字聊天: sends text over the same realtime WebSocket as the voice call
 * (conversation.item.create + response.create) and shows the streamed
 * transcript. The mic in the input bar uses /v1/stt to fill the box.
 */
class ChatActivity : Activity() {

    private lateinit var bar: XgUi.InputBar
    private lateinit var scroll: ScrollView
    private lateinit var messages: LinearLayout
    private lateinit var status: TextView
    private lateinit var controlStatus: TextView
    private var mic: MicStt? = null
    private var contextToSeed: String? = null

    private var client: RealtimeClient? = null
    private var connecting = false
    private var ready = false
    private var waiting = false
    private var queued: String? = null
    private var firstMessage: String? = null
    private var streamingBubble: TextView? = null
    private val streamingText = StringBuilder()
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        XgChatHistory.init(this)
        contextToSeed = XgChatHistory.contextTranscript(20)
        firstMessage = intent.getStringExtra(EXTRA_FIRST_MESSAGE)
        build()
        connect()
    }

    override fun onDestroy() {
        mic?.cancel()
        mic = null
        client?.close()
        client = null
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MicStt.REQ_MIC) mic?.onPermissionResult(requestCode, grantResults)
    }

    private fun build() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(XgUi.PAGE)
        }
        val top = XgUi.topBar(this, getString(R.string.xg_chat_title), getString(R.string.xg_chat_subtitle)) { finish() }
        status = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(XgUi.INK2)
            gravity = Gravity.END
        }
        top.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        controlStatus = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(XgUi.ACCENT)
            gravity = Gravity.CENTER
            setPadding(XgUi.dp(this@ChatActivity, 16), 0, XgUi.dp(this@ChatActivity, 16), XgUi.dp(this@ChatActivity, 4))
            visibility = View.GONE
        }
        root.addView(controlStatus, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        messages = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(XgUi.dp(this@ChatActivity, 14), XgUi.dp(this@ChatActivity, 6), XgUi.dp(this@ChatActivity, 14), XgUi.dp(this@ChatActivity, 12))
        }
        scroll.addView(messages, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        if (XgChatHistory.messages.isEmpty()) {
            XgUi.addBubble(messages, getString(R.string.xg_chat_welcome), false, this)
        } else {
            for (m in XgChatHistory.messages) XgUi.addBubble(messages, m.text, m.user, this)
        }
        XgUi.scrollToBottom(scroll)

        bar = XgUi.InputBar(
            this,
            getString(R.string.xg_home_hint),
            onMic = { mic?.toggle() },
            onSend = { sendFromInput() },
        )
        messages.id = R.id.chat_messages
        bar.input.id = R.id.chat_input
        bar.mic.id = R.id.chat_mic
        bar.send.id = R.id.chat_send
        val barHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(XgUi.dp(this@ChatActivity, 14), 0, XgUi.dp(this@ChatActivity, 14), XgUi.dp(this@ChatActivity, 12))
            addView(bar.view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, XgUi.dp(this@ChatActivity, 56)))
        }
        root.addView(barHolder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout(),
                )
                v.setPadding(0, i.top, 0, i.bottom)
                WindowInsets.CONSUMED
            }
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = XgUi.PAGE
        setContentView(root)

        mic = MicStt(
            this,
            onState = { state ->
                bar.mic.alpha = if (state == MicStt.State.RECORDING) 0.55f else 1f
                // The mic affordance already reflects recording state. Keep the
                // conversation quiet instead of showing interruptive Toasts.
            },
            onText = { text ->
                val before = bar.input.text.toString().trimEnd()
                bar.input.setText(if (before.isEmpty()) text else "$before $text")
                bar.input.setSelection(bar.input.length())
            },
            onError = { message -> Toast.makeText(this, message, Toast.LENGTH_SHORT).show() },
        )
        updateSend()
        setStatus(getString(R.string.xg_connecting_short), false)
    }

    private val listener = object : RealtimeClient.Listener {
        override fun onReady() {
            connecting = false
            ready = true
            setStatus(getString(R.string.xg_online), true)
            contextToSeed?.let { seed ->
                if (seed.isNotBlank()) client?.sendContext(seed)
                contextToSeed = null
            }
            val first = firstMessage
            firstMessage = null
            val next = first ?: queued
            queued = null
            if (!next.isNullOrBlank()) sendToServer(next)
        }

        override fun onAssistantDelta(text: String) {
            if (streamingBubble == null) {
                streamingBubble = XgUi.addBubble(messages, "", false, this@ChatActivity)
            }
            streamingText.append(text)
            streamingBubble?.text = streamingText.toString()
            XgUi.scrollToBottom(scroll)
        }

        override fun onAssistantDone(text: String) {
            val bubble = streamingBubble ?: return
            val full = text.ifBlank { streamingText.toString() }.trim()
            if (full.isNotEmpty()) {
                bubble.text = full
                XgChatHistory.append(this@ChatActivity, false, full, XgChatHistory.SOURCE_TEXT)
            }
            streamingBubble = null
            streamingText.setLength(0)
            XgUi.scrollToBottom(scroll)
        }

        override fun onResponseDone() {
            waiting = false
            streamingBubble = null
            streamingText.setLength(0)
            updateSend()
            val next = queued
            queued = null
            if (!next.isNullOrBlank() && ready) sendToServer(next)
        }

        override fun onError(message: String) {
            connecting = false
            ready = false
            waiting = false
            setStatus(getString(R.string.xg_offline), false)
            val bubble = streamingBubble
            if (bubble != null && streamingText.isBlank()) {
                bubble.text = "😕 $message"
            }
            streamingBubble = null
            streamingText.setLength(0)
            queued = null
            updateSend()
            Toast.makeText(this@ChatActivity, message, Toast.LENGTH_SHORT).show()
        }

        override fun onClosed() {
            connecting = false
            ready = false
            setStatus(getString(R.string.xg_offline), false)
            updateSend()
        }
    }

    private fun connect() {
        if (connecting || ready) return
        client?.close()
        connecting = true
        setStatus(getString(R.string.xg_connecting_short), false)
        val c = RealtimeClient(context = this@ChatActivity, listener = listener)
        client = c
        c.connect()
    }

    private fun sendFromInput() {
        if (waiting) return
        val text = bar.input.text.toString().trim()
        if (text.isEmpty()) return
        bar.input.setText("")
        XgChatHistory.append(this, true, text, XgChatHistory.SOURCE_TEXT)
        XgUi.addBubble(messages, text, true, this)
        XgUi.scrollToBottom(scroll)
        // Text drives the same on-device control core as voice, whether or
        // not the realtime WebSocket is connected.
        sendToCore(text)
        if (!ready) {
            queued = text
            connect()
            return
        }
        sendToServer(text)
    }

    /** Routes the message to the phone-control core independently of realtime. */
    private fun sendToCore(text: String) {
        CoreChatControl.submit(this, text) { result ->
            main.post {
                if (isDestroyed) return@post
                controlStatus.text = if (result.ok) "手机控制：${result.text}" else result.text
                controlStatus.setTextColor(if (result.ok) XgUi.ACCENT else 0xFFC04B4B.toInt())
                controlStatus.visibility = View.VISIBLE
            }
        }
    }

    private fun sendToServer(text: String) {
        if (waiting) {
            queued = text
            return
        }
        waiting = true
        streamingText.setLength(0)
        streamingBubble = XgUi.addBubble(messages, "…", false, this)
        XgUi.scrollToBottom(scroll)
        updateSend()
        client?.sendText(text)
    }

    private fun updateSend() {
        val on = !waiting
        bar.send.isEnabled = on
        bar.send.alpha = if (on) 1f else 0.4f
    }

    private fun setStatus(text: String, online: Boolean) {
        status.text = "● $text"
        status.setTextColor(if (online) XgUi.GREEN else XgUi.INK2)
    }

    companion object {
        const val EXTRA_FIRST_MESSAGE = "app.pinky.companion.extra.FIRST_MESSAGE"
    }
}
