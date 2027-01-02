package app.pinky.companion

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Shared look of 小乖's voice call and text chat screens. */
object XgUi {
    val PURPLE = 0xFF372263.toInt()
    val ACCENT = 0xFF7B57F5.toInt()
    val PAGE = 0xFFFCFBFF.toInt()
    val ASSIST_BG = 0xFFF1ECFF.toInt()
    val HINT = 0xFF807C8A.toInt()
    val INK2 = 0xFF6E6690.toInt()
    val GREEN = 0xFF51D31B.toInt()

    fun dp(a: Activity, v: Int): Int = (v * a.resources.displayMetrics.density + 0.5f).toInt()

    fun round(color: Int, radiusPx: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radiusPx
    }

    /** Rounded white input bar: mic | EditText | send. */
    class InputBar(
        private val a: Activity,
        hint: String,
        onMic: () -> Unit,
        onSend: () -> Unit,
    ) {
        val view: FrameLayout = FrameLayout(a)
        val input: EditText
        val mic: ImageView
        val send: ImageView

        init {
            val density = a.resources.displayMetrics.density
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = round(Color.WHITE, 28 * density)
                elevation = 6 * density
                clipToPadding = false
                setPadding(dp(a, 8), 0, dp(a, 8), 0)
            }
            mic = ImageView(a).apply {
                setImageResource(R.drawable.xiaoguai_btn_mic)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = a.getString(R.string.xg_voice_input)
                setOnClickListener { onMic() }
            }
            input = EditText(a).apply {
                this.hint = hint
                setBackgroundColor(Color.TRANSPARENT)
                setTextColor(0xFF3A3350.toInt())
                setHintTextColor(HINT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                imeOptions = EditorInfo.IME_ACTION_SEND
                setOnEditorActionListener { _, actionId, ev ->
                    val enter = ev != null && ev.keyCode == KeyEvent.KEYCODE_ENTER
                    if (actionId == EditorInfo.IME_ACTION_SEND || enter) {
                        if (enter && ev?.action == KeyEvent.ACTION_UP) return@setOnEditorActionListener true
                        onSend()
                        true
                    } else {
                        false
                    }
                }
                setPadding(dp(a, 8), 0, dp(a, 8), 0)
            }
            send = ImageView(a).apply {
                setImageResource(R.drawable.xiaoguai_btn_send)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = a.getString(R.string.xg_send)
                setOnClickListener { onSend() }
            }
            row.addView(mic, LinearLayout.LayoutParams(dp(a, 40), dp(a, 40)))
            row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            row.addView(send, LinearLayout.LayoutParams(dp(a, 42), dp(a, 42)))
            view.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 56)))
        }
    }

    /** Adds a chat bubble; returns its TextView so a streaming reply can update it. */
    fun addBubble(container: LinearLayout, message: String, user: Boolean, a: Activity): TextView {
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (user) Gravity.END else Gravity.START
            setPadding(0, dp(a, 5), 0, dp(a, 5))
        }
        if (!user) {
            val avatar = ImageView(a).apply {
                setImageResource(R.drawable.xiaoguai_avatar)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(avatar, LinearLayout.LayoutParams(dp(a, 30), dp(a, 30)).apply { marginEnd = dp(a, 8) })
        }
        val tv = TextView(a).apply {
            text = message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(if (user) Color.WHITE else PURPLE)
            background = round(if (user) ACCENT else ASSIST_BG, dp(a, 18).toFloat())
            setPadding(dp(a, 13), dp(a, 9), dp(a, 13), dp(a, 9))
            maxWidth = (a.resources.displayMetrics.widthPixels * 0.74f).toInt()
            setLineSpacing(0f, 1.15f)
        }
        row.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        container.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return tv
    }

    fun scrollToBottom(scroll: ScrollView) {
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** Top bar with a back arrow, avatar and title/subtitle. */
    fun topBar(a: Activity, title: String, subtitle: String, onBack: () -> Unit): LinearLayout {
        val bar = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(a, 8), dp(a, 10), dp(a, 14), dp(a, 8))
        }
        val back = ImageView(a).apply {
            setImageResource(R.drawable.ic_arrow_back)
            setColorFilter(PURPLE)
            contentDescription = a.getString(R.string.xg_back)
            setPadding(dp(a, 10), dp(a, 10), dp(a, 10), dp(a, 10))
            setOnClickListener { onBack() }
        }
        bar.addView(back, LinearLayout.LayoutParams(dp(a, 44), dp(a, 44)))
        val avatar = ImageView(a).apply {
            setImageResource(R.drawable.xiaoguai_avatar)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        bar.addView(avatar, LinearLayout.LayoutParams(dp(a, 34), dp(a, 34)).apply {
            marginStart = dp(a, 2)
            marginEnd = dp(a, 10)
        })
        val texts = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(a).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(PURPLE)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            includeFontPadding = false
        })
        if (subtitle.isNotEmpty()) {
            texts.addView(TextView(a).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(INK2)
                setPadding(0, dp(a, 3), 0, 0)
            })
        }
        bar.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return bar
    }
}
