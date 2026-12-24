package app.pinky.companion

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Debug-only screen (declared in src/debug/AndroidManifest.xml): runs
 * [VoiceSelfTest] on launch and prints the result, for adb-driven checks on a
 * real phone. Not part of release builds.
 */
class VoiceTestActivity : Activity() {
    private lateinit var log: TextView
    private lateinit var button: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(XgUi.PAGE)
            setPadding(XgUi.dp(this@VoiceTestActivity, 20), XgUi.dp(this@VoiceTestActivity, 40), XgUi.dp(this@VoiceTestActivity, 20), XgUi.dp(this@VoiceTestActivity, 20))
        }
        root.addView(TextView(this).apply {
            text = "语音接口自检"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(XgUi.PURPLE)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        log = TextView(this).apply {
            text = "正在测试…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(XgUi.PURPLE)
            setPadding(0, XgUi.dp(this@VoiceTestActivity, 20), 0, 0)
            gravity = Gravity.START
            setLineSpacing(0f, 1.3f)
        }
        val scroll = ScrollView(this).apply { addView(log) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        button = TextView(this).apply {
            text = "重新测试"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(android.graphics.Color.WHITE)
            background = XgUi.round(XgUi.ACCENT, XgUi.dp(this@VoiceTestActivity, 22).toFloat())
            setPadding(0, XgUi.dp(this@VoiceTestActivity, 12), 0, XgUi.dp(this@VoiceTestActivity, 12))
            setOnClickListener { run() }
        }
        root.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        run()
    }

    private fun run() {
        log.text = "正在测试…"
        button.isEnabled = false
        button.alpha = 0.5f
        VoiceSelfTest.run(this) { result ->
            runOnUiThread {
                log.text = result
                button.isEnabled = true
                button.alpha = 1f
                Log.i("XgVoiceTest", result)
            }
        }
    }
}
