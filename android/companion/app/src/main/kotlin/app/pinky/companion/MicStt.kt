package app.pinky.companion

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File

/**
 * 输入框的语音输入：MediaRecorder 录成 m4a，松手后上传到 VoiceApi /v1/stt，
 * 把识别出的文字交回输入框。录制中再点一次结束。
 *
 * The activity forwards onRequestPermissionsResult to [onPermissionResult].
 */
class MicStt(
    private val activity: Activity,
    private val main: Handler = Handler(Looper.getMainLooper()),
    private val onState: (State) -> Unit,
    private val onText: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    enum class State { IDLE, RECORDING, TRANSCRIBING }

    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var state = State.IDLE

    val isRecording: Boolean get() = state == State.RECORDING

    fun toggle() {
        when (state) {
            State.IDLE -> start()
            State.RECORDING -> stop()
            State.TRANSCRIBING -> {}
        }
    }

    fun cancel() {
        val r = recorder
        recorder = null
        try {
            r?.stop()
        } catch (_: Exception) {
        }
        try {
            r?.release()
        } catch (_: Exception) {
        }
        file?.delete()
        file = null
        if (state != State.IDLE) {
            state = State.IDLE
            onState(state)
        }
    }

    private fun start() {
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        startRecord()
    }

    fun onPermissionResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode != REQ_MIC) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startRecord()
        } else {
            onError(activity.getString(R.string.xg_stt_failed))
        }
    }

    private fun startRecord() {
        var r: MediaRecorder? = null
        try {
            val f = File.createTempFile("xiaoguai-stt-", ".m4a", activity.cacheDir)
            r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(activity) else @Suppress("DEPRECATION") MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(128_000)
            r.setAudioSamplingRate(44_100)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            file = f
            state = State.RECORDING
            onState(state)
        } catch (e: Exception) {
            Log.w(TAG, "could not start MediaRecorder", e)
            runCatching { r?.release() }
            onError(activity.getString(R.string.xg_stt_failed))
        }
    }

    private fun stop() {
        val r = recorder ?: return
        val f = file ?: return
        recorder = null
        file = null
        try {
            r.stop()
        } catch (e: RuntimeException) {
            Log.w(TAG, "MediaRecorder.stop failed", e)
            runCatching { r.release() }
            f.delete()
            state = State.IDLE
            onState(state)
            onError(activity.getString(R.string.xg_stt_failed))
            return
        }
        runCatching { r.release() }
        state = State.TRANSCRIBING
        onState(state)
        Thread({
            val text = try {
                VoiceApi.transcribe(f, "audio/mp4", "recording.m4a")
            } catch (e: Exception) {
                Log.w(TAG, "STT failed", e)
                null
            } finally {
                f.delete()
            }
            main.post {
                state = State.IDLE
                onState(state)
                if (text.isNullOrBlank()) {
                    onError(activity.getString(R.string.xg_stt_failed))
                } else {
                    onText(text)
                }
            }
        }, "xiaoguai-stt").start()
    }

    companion object {
        const val REQ_MIC = 4101
        private const val TAG = "XiaoguaiMic"
    }
}
