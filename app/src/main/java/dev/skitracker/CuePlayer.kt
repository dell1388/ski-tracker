package dev.skitracker

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import dev.skitracker.core.Cue
import dev.skitracker.core.CueSynth
import java.util.Locale

enum class AudioMode { TONES, VOICE, OFF }

/**
 * Plays state cues as synthesized tones or spoken words. Uses the navigation-guidance audio
 * stream so it comes through headphones and briefly ducks music instead of stopping it.
 */
class CuePlayer(ctx: Context) {
    private val app = ctx.applicationContext
    private val am = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false

    fun prepareVoice() {
        if (tts != null) return
        main.post {
            if (tts != null) return@post
            tts = TextToSpeech(app) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.language = Locale.getDefault()
                    tts?.setAudioAttributes(attrs)
                }
            }
        }
    }

    /** Safe to call from any thread. */
    fun play(cues: List<Cue>, mode: AudioMode) {
        if (cues.isEmpty()) return
        when (mode) {
            AudioMode.OFF -> Unit
            AudioMode.VOICE -> if (ttsReady) speak(cues) else { prepareVoice(); playTones(cues) }
            AudioMode.TONES -> playTones(cues)
        }
    }

    private fun speak(cues: List<Cue>) {
        tts?.speak(cues.joinToString(". ") { it.spoken }, TextToSpeech.QUEUE_ADD, null, "cue-${System.nanoTime()}")
    }

    private fun playTones(cues: List<Cue>) {
        val pcm = CueSynth.render(cues, SAMPLE_RATE)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
        }.getOrNull() ?: return
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .build()
        runCatching {
            track.write(pcm, 0, pcm.size)
            am.requestAudioFocus(focus)
            track.play()
        }
        val ms = pcm.size * 1000L / SAMPLE_RATE + 250
        main.postDelayed({
            runCatching { track.stop() }
            track.release()
            am.abandonAudioFocusRequest(focus)
        }, ms)
    }

    fun release() {
        main.post {
            tts?.shutdown()
            tts = null
            ttsReady = false
        }
    }

    companion object {
        private const val SAMPLE_RATE = 44_100
    }
}
