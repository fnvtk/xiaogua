package app.pinky.companion

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Checks both voice endpoints from inside the app:
 *  1. STT: uploads assets/voice_test.wav to POST /v1/stt.
 *  2. Realtime text: conversation.item.create(input_text) + response.create.
 *  3. Realtime audio: feeds assets/voice_test_24k.wav as PCM (same format as
 *     the microphone), waits for the server VAD transcription, the spoken
 *     reply transcript and its PCM audio.
 */
object VoiceSelfTest {
    fun run(context: Context, done: (String) -> Unit) {
        Thread({ done(runBlocking(context)) }, "xiaoguai-selftest").start()
    }

    private fun runBlocking(context: Context): String {
        val app = context.applicationContext
        val sb = StringBuilder()

        // 1. STT.
        try {
            val f = File(app.cacheDir, "xg-selftest.wav")
            app.assets.open("voice_test.wav").use { ins -> f.outputStream().use { ins.copyTo(it) } }
            val text = VoiceApi.transcribe(f, "audio/wav", "voice_test.wav")
            f.delete()
            sb.append("STT 语音识别：✅ ").append(text).append("\n")
        } catch (e: Exception) {
            Log.w(TAG, "STT self-test failed", e)
            sb.append("STT 语音识别：❌ ").append(e.message ?: e.javaClass.simpleName).append("\n")
        }

        // 2 + 3. Realtime (text then audio on the same connection).
        val ready = CountDownLatch(1)
        val phase = AtomicInteger(1)
        val textDone = CountDownLatch(1)
        val audioDone = CountDownLatch(1)
        val err = AtomicReference<String?>(null)
        val textReply = StringBuilder()
        val audioReply = StringBuilder()
        val audioUser = StringBuilder()
        val audioBytes = AtomicInteger(0)
        val lock = Any()

        val client = RealtimeClient(listener = object : RealtimeClient.Listener {
            override fun onReady() = ready.countDown()
            override fun onUserTranscript(text: String) {
                if (phase.get() == 2) synchronized(lock) { audioUser.setLength(0); audioUser.append(text) }
            }
            override fun onAssistantDelta(text: String) {
                synchronized(lock) {
                    if (phase.get() == 1) textReply.append(text) else audioReply.append(text)
                }
            }
            override fun onAssistantDone(text: String) {
                if (text.isBlank()) return
                synchronized(lock) {
                    if (phase.get() == 1) {
                        textReply.setLength(0); textReply.append(text)
                    } else {
                        audioReply.setLength(0); audioReply.append(text)
                    }
                }
            }
            override fun onAudio(pcm: ByteArray) {
                if (phase.get() == 2) audioBytes.addAndGet(pcm.size)
            }
            override fun onResponseDone() {
                if (phase.get() == 1) textDone.countDown() else audioDone.countDown()
            }
            override fun onError(message: String) {
                err.set(message)
                ready.countDown(); textDone.countDown(); audioDone.countDown()
            }
            override fun onClosed() {
                if (err.get() == null) err.set("连接已关闭")
                ready.countDown(); textDone.countDown(); audioDone.countDown()
            }
        })
        client.connect()
        try {
            if (!ready.await(25, TimeUnit.SECONDS)) {
                sb.append("Realtime 实时语音：❌ 连接超时\n")
                return sb.toString()
            }
            if (err.get() != null) {
                sb.append("Realtime 实时语音：❌ ").append(err.get()).append("\n")
                return sb.toString()
            }
            // Text round trip.
            client.sendText("你好，请用一句话介绍你自己。")
            val textOK = textDone.await(35, TimeUnit.SECONDS)
            val reply1 = synchronized(lock) { textReply.toString().trim() }
            if (textOK && err.get() == null && reply1.isNotEmpty()) {
                sb.append("Realtime 文字问答：✅ ").append(reply1).append("\n")
            } else {
                sb.append("Realtime 文字问答：❌ ").append(err.get() ?: if (textOK) "无回复" else "超时").append("\n")
            }

            // Audio round trip.
            phase.set(2)
            val pcm = app.assets.open("voice_test_24k.wav").use { VoiceApi.wavPcm(it) }
            var off = 0
            val chunk = 4800
            while (off < pcm.size) {
                val n = minOf(chunk, pcm.size - off)
                client.sendAudio(pcm, off, n)
                off += n
                Thread.sleep(100)
            }
            val audioOK = audioDone.await(45, TimeUnit.SECONDS)
            val u = synchronized(lock) { audioUser.toString().trim() }
            val a = synchronized(lock) { audioReply.toString().trim() }
            val bytes = audioBytes.get()
            if (audioOK && err.get() == null && u.isNotEmpty() && a.isNotEmpty() && bytes > 0) {
                sb.append("Realtime 语音识别：✅ ").append(u).append("\n")
                sb.append("Realtime 语音回复：✅ ").append(a).append("\n")
                sb.append("Realtime 语音音频：✅ ").append(bytes / 1024).append(" KB PCM\n")
            } else {
                sb.append("Realtime 语音问答：❌ ")
                    .append(err.get() ?: "audioOK=$audioOK user=$u reply=$a bytes=$bytes")
                    .append("\n")
            }
        } catch (e: Exception) {
            Log.w(TAG, "realtime self-test failed", e)
            sb.append("Realtime 实时语音：❌ ").append(e.message ?: e.javaClass.simpleName).append("\n")
        } finally {
            client.close()
        }
        return sb.toString().trim()
    }

    private const val TAG = "XgSelfTest"
}
