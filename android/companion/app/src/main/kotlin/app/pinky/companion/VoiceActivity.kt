package app.pinky.companion

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 语音对话: interactive screen for the realtime voice session owned by
 * [VoiceSessionManager]. The session keeps running in
 * [VoiceForegroundService] after this screen is backgrounded or closed;
 * reopening attaches to the same transcript and state.
 */
class VoiceActivity : Activity(), VoiceSessionManager.Listener {

    private lateinit var status: TextView
    private lateinit var controlStatus: TextView
    private lateinit var scroll: ScrollView
    private lateinit var messages: LinearLayout
    private lateinit var micBtn: ImageView
    private lateinit var pulse: PulseView
    private var autotest = false
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        autotest = intent.getBooleanExtra(EXTRA_AUTOTEST_AUDIO, false)
        build()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        XgChatHistory.init(this)
        SystemSetup.tryEnableAccessibility(this)
        CoreClient.background { SystemSetup.ensureCore(this@VoiceActivity) }
        VoiceSessionManager.addListener(this)
        if (!autotest && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MicStt.REQ_MIC)
        } else {
            ensureSession()
        }
    }

    override fun onStart() {
        super.onStart()
        VoiceSessionManager.addListener(this)
    }

    override fun onResume() {
        super.onResume()
        if (!VoiceSessionManager.running &&
            (autotest || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        ) {
            ensureSession()
        }
    }

    override fun onStop() {
        // Keep the realtime session (mic, playback, control core) running in
        // the foreground service when the app goes to the background or UI is
        // swiped away. Only hang-up explicitly ends the session.
        if (VoiceSessionManager.running) VoiceForegroundService.start(this, autotest)
        super.onStop()
    }

    override fun onDestroy() {
        VoiceSessionManager.removeListener(this)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != MicStt.REQ_MIC) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            ensureSession()
        } else {
            Toast.makeText(this, R.string.xg_voice_need_mic, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun ensureSession() {
        if (!SystemSetup.notificationsAllowed(this) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Ask once; the foreground service still runs if the user declines.
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }
        if (!VoiceSessionManager.running) {
            VoiceForegroundService.start(this, autotest)
            // Start immediately for responsiveness; the service start is
            // idempotent and adopts this running session.
            VoiceSessionManager.start(this, autotest)
        } else {
            VoiceForegroundService.start(this, autotest)
        }
    }

    private fun build() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(XgUi.PAGE)
        }
        root.addView(
            XgUi.topBar(this, getString(R.string.xg_voice_title), getString(R.string.xg_chat_subtitle)) {
                // Leaving the screen must not end the voice call.
                finish()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val orb = FrameLayout(this)
        pulse = PulseView(this)
        orb.addView(pulse, FrameLayout.LayoutParams(XgUi.dp(this@VoiceActivity, 230), XgUi.dp(this@VoiceActivity, 230), Gravity.CENTER))
        val avatar = ImageView(this).apply {
            setImageResource(R.drawable.xiaoguai_avatar)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        orb.addView(avatar, FrameLayout.LayoutParams(XgUi.dp(this@VoiceActivity, 132), XgUi.dp(this@VoiceActivity, 132), Gravity.CENTER))
        root.addView(
            orb,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, XgUi.dp(this@VoiceActivity, 220)).apply {
                topMargin = XgUi.dp(this@VoiceActivity, 6)
            },
        )

        status = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(XgUi.INK2)
            gravity = Gravity.CENTER
            setPadding(XgUi.dp(this@VoiceActivity, 16), XgUi.dp(this@VoiceActivity, 4), XgUi.dp(this@VoiceActivity, 16), 0)
            setOnClickListener {
                if (VoiceSessionManager.state == VoiceSessionManager.State.ERROR) VoiceSessionManager.retry() else ensureSession()
            }
        }
        root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        controlStatus = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(XgUi.ACCENT)
            gravity = Gravity.CENTER
            setPadding(XgUi.dp(this@VoiceActivity, 16), XgUi.dp(this@VoiceActivity, 4), XgUi.dp(this@VoiceActivity, 16), 0)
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
            setPadding(XgUi.dp(this@VoiceActivity, 16), XgUi.dp(this@VoiceActivity, 8), XgUi.dp(this@VoiceActivity, 16), XgUi.dp(this@VoiceActivity, 8))
        }
        scroll.addView(messages, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        messages.id = R.id.voice_messages
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, XgUi.dp(this@VoiceActivity, 10), 0, XgUi.dp(this@VoiceActivity, 22))
        }
        micBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(XgUi.ACCENT)
            setPadding(XgUi.dp(this@VoiceActivity, 17), XgUi.dp(this@VoiceActivity, 17), XgUi.dp(this@VoiceActivity, 17), XgUi.dp(this@VoiceActivity, 17))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFEFE9FF.toInt())
            }
            contentDescription = getString(R.string.xg_voice_mute)
            setOnClickListener { VoiceSessionManager.toggleMute() }
        }
        val hangup = ImageView(this).apply {
            setImageResource(R.drawable.ic_call_end)
            setPadding(XgUi.dp(this@VoiceActivity, 18), XgUi.dp(this@VoiceActivity, 18), XgUi.dp(this@VoiceActivity, 18), XgUi.dp(this@VoiceActivity, 18))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFF05A5F.toInt())
            }
            contentDescription = getString(R.string.xg_voice_hangup)
            setOnClickListener {
                VoiceSessionManager.stop()
                VoiceForegroundService.stop(this@VoiceActivity)
                finish()
            }
        }
        status.id = R.id.voice_status
        micBtn.id = R.id.voice_mute
        hangup.id = R.id.voice_hangup
        controls.addView(micBtn, LinearLayout.LayoutParams(XgUi.dp(this@VoiceActivity, 64), XgUi.dp(this@VoiceActivity, 64)).apply { marginEnd = XgUi.dp(this@VoiceActivity, 36) })
        controls.addView(hangup, LinearLayout.LayoutParams(XgUi.dp(this@VoiceActivity, 64), XgUi.dp(this@VoiceActivity, 64)))
        root.addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                v.setPadding(0, i.top, 0, i.bottom)
                WindowInsets.CONSUMED
            }
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = XgUi.PAGE
        setContentView(root)
    }

    override fun onVoiceState(state: VoiceSessionManager.State, muted: Boolean) {
        val label = when (state) {
            VoiceSessionManager.State.CONNECTING -> getString(R.string.xg_voice_connecting)
            VoiceSessionManager.State.LISTENING -> getString(if (muted) R.string.xg_voice_muted else R.string.xg_voice_listening)
            VoiceSessionManager.State.THINKING -> getString(R.string.xg_voice_thinking)
            VoiceSessionManager.State.SPEAKING -> getString(R.string.xg_voice_speaking)
            VoiceSessionManager.State.ERROR -> getString(R.string.xg_voice_retry)
            VoiceSessionManager.State.IDLE -> getString(R.string.xg_voice_ended)
        }
        status.text = label
        pulse.active = state != VoiceSessionManager.State.ERROR && state != VoiceSessionManager.State.IDLE
        micBtn.setImageResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        micBtn.setColorFilter(XgUi.ACCENT)
        micBtn.alpha = if (muted) 0.55f else 1f
        micBtn.contentDescription = getString(if (muted) R.string.xg_voice_unmute else R.string.xg_voice_mute)
    }

    override fun onControlStatus(text: String, ok: Boolean) {
        controlStatus.text = if (ok) "手机控制：$text" else text
        controlStatus.setTextColor(if (ok) XgUi.ACCENT else 0xFFC04B4B.toInt())
        controlStatus.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    override fun onMessagesChanged() {
        messages.removeAllViews()
        for (m in VoiceSessionManager.messages) {
            XgUi.addBubble(messages, m.text, m.user, this)
        }
        XgUi.scrollToBottom(scroll)
    }

    companion object {
        const val EXTRA_AUTOTEST_AUDIO = "app.pinky.companion.extra.AUTOTEST_AUDIO"
        private const val REQ_NOTIFY = 9003
    }
}

/** Soft breathing rings behind the mascot. */
class PulseView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var phase = 0f
    var active = true
        set(value) {
            field = value
            invalidate()
        }
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1800
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            if (active) invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val base = minOf(width, height) * 0.34f
        val extra = minOf(width, height) * 0.14f
        ring.strokeWidth = 2f * density
        for (i in 0 until 3) {
            val t = (phase + i / 3f) % 1f
            val alpha = if (active) ((1f - t) * 90f).toInt().coerceIn(0, 255) else 18
            ring.color = Color.argb(alpha, 123, 87, 245)
            canvas.drawCircle(cx, cy, base + t * extra, ring)
        }
    }
}
