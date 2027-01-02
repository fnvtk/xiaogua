package app.pinky.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local transcript shared by the home, voice and text screens. Messages from
 * both channels are kept together so that the model can continue a previous
 * conversation and the home screen can show the latest topics.
 */
object XgChatHistory {
    data class Message(
        val user: Boolean,
        val text: String,
        val source: String = SOURCE_TEXT,
        val time: Long = 0L,
    )

    data class Session(
        val question: String,
        val answer: String,
        val source: String,
        val time: Long,
    )

    private const val PREFS = "xiaoguai_chat_history"
    private const val KEY_MESSAGES = "messages"
    private const val MAX_MESSAGES = 200

    const val SOURCE_TEXT = "text"
    const val SOURCE_VOICE = "voice"

    val messages = ArrayList<Message>()
    private var loaded = false

    @Synchronized
    fun init(context: Context) {
        if (loaded) return
        loaded = true
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MESSAGES, null)
        if (raw.isNullOrBlank()) return
        runCatching {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val text = item.optString("text").trim()
                if (text.isEmpty()) continue
                messages.add(
                    Message(
                        user = item.optBoolean("user"),
                        text = text,
                        source = item.optString("source").ifEmpty { SOURCE_TEXT },
                        time = item.optLong("time", 0L),
                    ),
                )
            }
            trimToLimit()
        }
    }

    @Synchronized
    fun append(context: Context, user: Boolean, text: String, source: String = SOURCE_TEXT): Message? {
        val value = text.trim()
        if (value.isEmpty()) return null
        init(context)
        val message = Message(user, value, source, System.currentTimeMillis())
        messages.add(message)
        trimToLimit()
        persist(context)
        return message
    }

    /** Last complete exchanges, newest first, for the home screen. */
    @Synchronized
    fun recentSessions(limit: Int = 4): List<Session> {
        val result = ArrayList<Session>()
        var i = messages.size - 1
        while (i >= 0 && result.size < limit) {
            val m = messages[i]
            if (!m.user) {
                i--
                continue
            }
            val answer = if (i + 1 < messages.size && !messages[i + 1].user) messages[i + 1].text else ""
            result.add(Session(m.text, answer, m.source, m.time))
            i--
        }
        return result
    }

    /** Recent messages, oldest first, for replaying context to the model. */
    @Synchronized
    fun recentMessages(limit: Int = 20): List<Message> =
        if (messages.size <= limit) ArrayList(messages) else ArrayList(messages.subList(messages.size - limit, messages.size))

    /** A readable transcript of the previous conversation for a fresh realtime session. */
    @Synchronized
    fun contextTranscript(limit: Int = 20): String {
        val recent = recentMessages(limit)
        if (recent.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("以下是我们之前的对话记录，仅供延续上下文，不要逐条复述，也不要直接回复这段记录：\n")
        for (m in recent) {
            sb.append(if (m.user) "用户：" else "小乖：")
            sb.append(m.text.replace('\n', ' '))
            sb.append('\n')
        }
        return sb.toString().trim()
    }

    @Synchronized
    fun clear(context: Context) {
        init(context)
        messages.clear()
        prefs(context).edit().remove(KEY_MESSAGES).apply()
    }

    @Synchronized
    private fun persist(context: Context) {
        val array = JSONArray()
        for (m in messages) {
            array.put(
                JSONObject()
                    .put("user", m.user)
                    .put("text", m.text)
                    .put("source", m.source)
                    .put("time", m.time),
            )
        }
        prefs(context).edit().putString(KEY_MESSAGES, array.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun trimToLimit() {
        while (messages.size > MAX_MESSAGES) messages.removeAt(0)
    }
}
