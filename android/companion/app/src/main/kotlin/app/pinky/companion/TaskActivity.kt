package app.pinky.companion

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 小乖's home screen (the launcher entry): the hero illustration, the two
 * cards 语音对话 / 文字聊天, the recent chat topics and the bottom input bar.
 *
 * 语音对话 opens [VoiceActivity] (realtime WebSocket conversation, kept
 * alive in the background by [VoiceForegroundService]);
 * 文字聊天 and the bottom input open [ChatActivity] (text conversation over
 * the same realtime API). The mic in the input bar records and calls the
 * STT endpoint through [MicStt]. System configuration (accessibility,
 * notifications, hot update) lives in [SettingsActivity], which this screen
 * reaches through the settings gear.
 */
class TaskActivity : Activity() {

    private lateinit var look: Look
    private lateinit var input: XgUi.InputBar
    private lateinit var historyPanel: LinearLayout
    private var mic: MicStt? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        look = Look(this)
        XgChatHistory.init(this)
        SystemSetup.tryEnableAccessibility(this)
        CoreClient.background { SystemSetup.ensureCore(this@TaskActivity) }
        if (!SystemSetup.notificationsAllowed(this) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }
        build()
        // Hot update: roll the app forward by itself when a feed is configured.
        HotUpdate.autoCheck(this)
    }

    override fun onResume() {
        super.onResume()
        XgChatHistory.init(this)
        if (::historyPanel.isInitialized) renderHistory()
    }

    override fun onDestroy() {
        mic?.cancel()
        mic = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MicStt.REQ_MIC) mic?.onPermissionResult(requestCode, grantResults)
    }

    private fun build() {
        val density = resources.displayMetrics.density
        val root = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, XgUi.dp(this@TaskActivity, 118))
        }

        // Hero: mascot + 小乖 logo + subtitle, cropped from the approved design.
        val hero = ImageView(this).apply {
            setImageResource(R.drawable.xiaoguai_hero)
            scaleType = ImageView.ScaleType.FIT_XY
            adjustViewBounds = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        content.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // The two big cards.
        val cards = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(XgUi.dp(this@TaskActivity, 13), XgUi.dp(this@TaskActivity, 3), XgUi.dp(this@TaskActivity, 13), 0)
        }
        val voiceCard = makeCard(
            R.drawable.xiaoguai_card_voice_bg,
            R.drawable.xiaoguai_card_voice,
            getString(R.string.xg_home_voice),
            R.id.home_voice_card,
        ) {
            startActivity(Intent(this, VoiceActivity::class.java))
        }
        val textCard = makeCard(
            R.drawable.xiaoguai_card_text_bg,
            R.drawable.xiaoguai_card_text,
            getString(R.string.xg_home_text),
            R.id.home_text_card,
        ) {
            openChat(null)
        }
        val cardHeight = XgUi.dp(this, 188)
        val gap = XgUi.dp(this, 4)
        cards.addView(voiceCard, LinearLayout.LayoutParams(0, cardHeight, 1f).apply { marginEnd = gap })
        cards.addView(textCard, LinearLayout.LayoutParams(0, cardHeight, 1f).apply { marginStart = gap })
        content.addView(cards, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Keep custom schedules one tap away from the home screen. The schedules
        // screen owns the full add/edit/pause/delete flow and Android permissions.
        val schedulesButton = look.button(getString(R.string.xg_schedule_config_button), Look.Kind.SECONDARY) {
            startActivity(Intent(this@TaskActivity, SchedulesActivity::class.java))
        }
        content.addView(
            schedulesButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, XgUi.dp(this, 52)).apply {
                setMargins(XgUi.dp(this@TaskActivity, 16), XgUi.dp(this@TaskActivity, 14), XgUi.dp(this@TaskActivity, 16), 0)
            },
        )

        // Recent text conversations. Each row reopens the transcript and seeds the input.
        val historyTitle = TextView(this).apply {
            text = getString(R.string.xg_home_history_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(XgUi.PURPLE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(XgUi.dp(this@TaskActivity, 16), 0, XgUi.dp(this@TaskActivity, 16), XgUi.dp(this@TaskActivity, 8))
        }
        content.addView(historyTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = XgUi.dp(this@TaskActivity, 20)
        })
        historyPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(XgUi.dp(this@TaskActivity, 14), 0, XgUi.dp(this@TaskActivity, 14), 0)
        }
        content.addView(historyPanel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        renderHistory()

        scroll.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Bottom input bar.
        val bar = XgUi.InputBar(
            this,
            getString(R.string.xg_home_hint),
            onMic = { mic?.toggle() },
            onSend = { sendFromHome() },
        )
        input = bar
        bar.input.id = R.id.home_input
        bar.mic.id = R.id.home_mic
        bar.send.id = R.id.home_send
        val barLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            XgUi.dp(this, 56),
            Gravity.BOTTOM,
        ).apply {
            leftMargin = XgUi.dp(this@TaskActivity, 14)
            rightMargin = XgUi.dp(this@TaskActivity, 14)
            bottomMargin = XgUi.dp(this@TaskActivity, 16)
        }
        root.addView(bar.view, barLp)

        // Small settings gear over the hero's empty top-right corner.
        val gear = ImageView(this).apply {
            setImageResource(R.drawable.ic_settings)
            setColorFilter(0x996E6690.toInt())
            contentDescription = getString(R.string.phone_settings)
            setPadding(XgUi.dp(this@TaskActivity, 10), XgUi.dp(this@TaskActivity, 10), XgUi.dp(this@TaskActivity, 10), XgUi.dp(this@TaskActivity, 10))
            background = RippleDrawable(
                ColorStateList.valueOf(0x224B3B8F),
                null,
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener { startActivity(Intent(this@TaskActivity, SettingsActivity::class.java)) }
        }
        val gearLp = FrameLayout.LayoutParams(
            XgUi.dp(this, 44),
            XgUi.dp(this, 44),
            Gravity.TOP or Gravity.END,
        ).apply {
            rightMargin = XgUi.dp(this@TaskActivity, 6)
            topMargin = XgUi.dp(this@TaskActivity, 6)
        }
        root.addView(gear, gearLp)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { _, insets ->
                val i = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout(),
                )
                barLp.bottomMargin = XgUi.dp(this@TaskActivity, 16) + i.bottom
                gearLp.topMargin = XgUi.dp(this@TaskActivity, 6) + i.top
                bar.view.requestLayout()
                WindowInsets.CONSUMED
            }
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.WHITE

        setContentView(root)

        mic = MicStt(
            this,
            onState = { state ->
                bar.mic.alpha = if (state == MicStt.State.RECORDING) 0.55f else 1f
                // Recording/transcribing state is conveyed by the mic affordance;
                // avoid interruptive Toasts while the user is speaking.
            },
            onText = { text ->
                val before = bar.input.text.toString().trimEnd()
                bar.input.setText(if (before.isEmpty()) text else "$before $text")
                bar.input.setSelection(bar.input.length())
            },
            onError = { message -> Toast.makeText(this, message, Toast.LENGTH_SHORT).show() },
        )
        if (!SystemSetup.accessibilityEnabled(this)) {
            // Try once more after the activity is ready; if the phone needs
            // system confirmation the Settings screen shows the entry.
            SystemSetup.tryEnableAccessibility(this)
        }
    }

    private fun makeCard(bg: Int, art: Int, label: String, id: Int, onClick: () -> Unit): FrameLayout =
        FrameLayout(this).apply {
            this.id = id
            setBackgroundResource(bg)
            contentDescription = label
            isClickable = true
            isFocusable = true
            foreground = RippleDrawable(
                ColorStateList.valueOf(0x22000000),
                null,
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = XgUi.dp(this@TaskActivity, 26).toFloat()
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener { onClick() }
            val col = LinearLayout(this@TaskActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val iv = ImageView(this@TaskActivity).apply {
                setImageResource(art)
                scaleType = ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            col.addView(
                iv,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, XgUi.dp(this@TaskActivity, 82)).apply {
                    topMargin = XgUi.dp(this@TaskActivity, 20)
                },
            )
            val title = TextView(this@TaskActivity).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTextColor(XgUi.PURPLE)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                includeFontPadding = false
            }
            col.addView(
                title,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = XgUi.dp(this@TaskActivity, 14)
                },
            )
            addView(
                col,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                ),
            )
        }

    private fun renderHistory() {
        historyPanel.removeAllViews()
        val sessions = XgChatHistory.recentSessions()
        if (sessions.isEmpty()) {
            val empty = TextView(this).apply {
                text = getString(R.string.xg_home_history_empty)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(XgUi.INK2)
                setPadding(XgUi.dp(this@TaskActivity, 16), XgUi.dp(this@TaskActivity, 14), XgUi.dp(this@TaskActivity, 16), XgUi.dp(this@TaskActivity, 14))
                background = XgUi.round(0xFFF6F4FC.toInt(), XgUi.dp(this@TaskActivity, 18).toFloat())
            }
            historyPanel.addView(empty)
            return
        }
        sessions.forEach { session ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = XgUi.round(0xFFF6F4FC.toInt(), XgUi.dp(this@TaskActivity, 18).toFloat())
                setPadding(XgUi.dp(this@TaskActivity, 16), XgUi.dp(this@TaskActivity, 12), XgUi.dp(this@TaskActivity, 16), XgUi.dp(this@TaskActivity, 12))
                isClickable = true
                isFocusable = true
                setOnClickListener { openChat(session.question) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tag = TextView(this).apply {
                text = if (session.source == XgChatHistory.SOURCE_VOICE) "语音" else "文字"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(if (session.source == XgChatHistory.SOURCE_VOICE) XgUi.ACCENT else XgUi.INK2)
                background = XgUi.round(if (session.source == XgChatHistory.SOURCE_VOICE) 0xFFE9E2FF.toInt() else 0xFFEDEAF7.toInt(), XgUi.dp(this@TaskActivity, 8).toFloat())
                setPadding(XgUi.dp(this@TaskActivity, 7), XgUi.dp(this@TaskActivity, 2), XgUi.dp(this@TaskActivity, 7), XgUi.dp(this@TaskActivity, 2))
            }
            row.addView(tag, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = XgUi.dp(this@TaskActivity, 8)
            })
            row.addView(TextView(this).apply {
                text = session.question
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(XgUi.PURPLE)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(row)
            if (session.answer.isNotBlank()) card.addView(TextView(this).apply {
                text = session.answer
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(XgUi.INK2)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, XgUi.dp(this@TaskActivity, 4), 0, 0)
            })
            historyPanel.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = XgUi.dp(this@TaskActivity, 8)
            })
        }
    }

    private fun sendFromHome() {
        val text = input.input.text.toString().trim()
        input.input.setText("")
        openChat(text.ifEmpty { null })
    }

    private fun openChat(first: String?) {
        val i = Intent(this, ChatActivity::class.java)
        if (first != null) i.putExtra(ChatActivity.EXTRA_FIRST_MESSAGE, first)
        startActivity(i)
    }

    companion object {
        private const val REQ_NOTIFY = 9002
    }
}
