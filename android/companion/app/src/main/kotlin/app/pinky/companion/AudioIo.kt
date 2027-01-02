package app.pinky.companion

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Plays the realtime API's PCM16LE mono 24kHz audio stream. Chunks arrive on
 * the main thread; a dedicated thread feeds the AudioTrack so the UI stays
 * smooth. clear() drops queued audio for barge-in / hang-up.
 */
class PcmPlayer {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val lock = Object()
    @Volatile private var running = true
    private val track: AudioTrack? = try {
        val min = AudioTrack.getMinBufferSize(
            VoiceApi.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val size = maxOf(min, 9600)
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(VoiceApi.SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(size)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    } catch (e: Exception) {
        Log.w(TAG, "could not build AudioTrack", e)
        null
    }

    private val thread = Thread({
        try {
            track?.play()
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack.play failed", e)
        }
        while (running) {
            val first = try {
                queue.poll(80, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            synchronized(lock) {
                if (!running) break
                try {
                    track?.write(first, 0, first.size, AudioTrack.WRITE_BLOCKING)
                    var next = queue.poll()
                    while (next != null) {
                        track?.write(next, 0, next.size, AudioTrack.WRITE_BLOCKING)
                        next = queue.poll()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "AudioTrack.write failed", e)
                }
            }
        }
    }, "xiaoguai-audio-out").apply { isDaemon = true; start() }

    fun write(pcm: ByteArray) {
        if (running && pcm.isNotEmpty()) queue.offer(pcm)
    }

    fun clear() {
        queue.clear()
        synchronized(lock) {
            try {
                track?.pause()
                track?.flush()
                track?.play()
            } catch (_: Exception) {
            }
        }
    }

    fun release() {
        running = false
        queue.clear()
        thread.interrupt()
        synchronized(lock) {
            try {
                track?.stop()
            } catch (_: Exception) {
            }
            try {
                track?.release()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "XiaoguaiAudio"
    }
}
