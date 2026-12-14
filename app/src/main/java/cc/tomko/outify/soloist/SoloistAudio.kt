package cc.tomko.outify.soloist

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.system.Os
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Soloist's audio, played through an [AudioTrack] on the media stream, so the
 * phone's volume keys act on it directly, like on any local player.
 *
 * Soloist plays through our libpulse.so.0 (soloist/pulse/src/lib.rs), which writes
 * packets to a FIFO: "SQPC", a type byte, three bytes of padding, a little-endian
 * u32 length, then the payload.
 *   H  format: u32 rate, u32 channels, u32 encoding (1 = s16, 2 = float)
 *   A  interleaved PCM in that encoding
 *   V  volume: u32, 0x10000 = full (Soloist's Connect volume, see [SoloistManager])
 *   P  pause   R  resume   F  flush   (N and L are informational and ignored)
 * A blocking write paces the reader, and Soloist's writes stop behind it.
 *
 * Audio focus and "becoming noisy" (headphones unplugged) are handled here, as
 * for any local player: Soloist is paused through its local WebSocket API.
 */
object SoloistAudio {
    private const val TAG = "SoloistAudio"
    private const val DUCK_VOLUME = 0.2f

    @Volatile
    private var reader: Thread? = null

    private lateinit var app: Context
    private val audioManager by lazy { app.getSystemService(AudioManager::class.java) }

    private var track: AudioTrack? = null
    private var encoding = AudioFormat.ENCODING_PCM_16BIT
    private var rate = 0
    private var channels = 0

    @Volatile private var playing = false
    @Volatile private var hasFocus = false
    @Volatile private var pausedForFocus = false
    @Volatile private var ducked = false

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(::onFocusChange)
            .build()
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && playing) {
                Log.i(TAG, "audio becoming noisy: pausing")
                SoloistManager.command("pause")
            }
        }
    }

    /** Creates the FIFO and starts reading it (once per process). */
    @Synchronized
    fun open(context: Context, fifo: File) {
        app = context.applicationContext
        if (reader?.isAlive == true) return
        if (!fifo.exists()) {
            runCatching { Os.mkfifo(fifo.path, 0x180) } // 0600
                .onFailure { Log.e(TAG, "mkfifo failed: $it"); return }
        }
        ContextCompat.registerReceiver(
            app, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        reader = thread(name = "soloist-audio", isDaemon = true) {
            while (true) {
                try {
                    // Blocks until Soloist's libpulse opens the FIFO for writing.
                    DataInputStream(BufferedInputStream(FileInputStream(fifo), 1 shl 16)).use { read(it) }
                } catch (_: EOFException) {
                    Log.i(TAG, "Soloist closed the audio stream")
                } catch (t: Throwable) {
                    Log.w(TAG, "audio stream failed: $t")
                    Thread.sleep(500)
                }
                release()
                setPlaying(false)
                abandonFocus()
            }
        }
    }

    private fun read(input: DataInputStream) {
        val header = ByteArray(12)
        var payload = ByteArray(1 shl 16)
        while (true) {
            input.readFully(header)
            if (header[0] != 'S'.code.toByte() || header[1] != 'Q'.code.toByte() ||
                header[2] != 'P'.code.toByte() || header[3] != 'C'.code.toByte()
            ) throw IllegalStateException("bad packet header")
            val type = header[4].toInt().toChar()
            val length = ByteBuffer.wrap(header, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (length < 0 || length > (64 shl 20)) throw IllegalStateException("bad packet length $length")
            if (payload.size < length) payload = ByteArray(length)
            input.readFully(payload, 0, length)
            when (type) {
                'H' -> {
                    val b = ByteBuffer.wrap(payload, 0, length).order(ByteOrder.LITTLE_ENDIAN)
                    configure(b.int, b.int, b.int)
                }
                'A' -> write(payload, length)
                'V' -> if (length >= 4) {
                    val raw = ByteBuffer.wrap(payload, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
                    SoloistManager.onSoloistVolume(raw)
                }
                'P' -> {
                    track?.pause()
                    setPlaying(false)
                }
                'R' -> {
                    track?.play()
                    setPlaying(true)
                }
                'F' -> track?.let { it.pause(); it.flush(); it.play() }
                else -> Unit
            }
        }
    }

    private fun setPlaying(now: Boolean) {
        if (playing == now) return
        playing = now
        if (now) requestFocus()
    }

    private fun requestFocus() {
        if (hasFocus || !::app.isInitialized) return
        pausedForFocus = false
        hasFocus = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!hasFocus) Log.w(TAG, "audio focus not granted")
    }

    private fun abandonFocus() {
        if (!hasFocus || !::app.isInitialized) return
        hasFocus = false
        pausedForFocus = false
        audioManager.abandonAudioFocusRequest(focusRequest)
    }

    private fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                pausedForFocus = false
                audioManager.abandonAudioFocusRequest(focusRequest)
                if (playing) SoloistManager.command("pause")
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasFocus = false
                if (playing) {
                    pausedForFocus = true
                    SoloistManager.command("pause")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                ducked = true
                track?.setVolume(DUCK_VOLUME)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                if (ducked) {
                    ducked = false
                    track?.setVolume(1f)
                }
                if (pausedForFocus) {
                    pausedForFocus = false
                    SoloistManager.command("play")
                }
            }
        }
    }

    private fun configure(newRate: Int, newChannels: Int, newEncoding: Int) {
        val enc = if (newEncoding == 2) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT
        if (track != null && newRate == rate && newChannels == channels && enc == encoding) return
        release()
        rate = newRate
        channels = newChannels
        encoding = enc
        val mask = if (newChannels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(newRate, mask, enc).coerceAtLeast(4096)
        track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(newRate).setChannelMask(mask).setEncoding(enc).build()
            )
            // Small buffer: little latency between Soloist and what is heard.
            .setBufferSizeInBytes(min * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also {
                if (ducked) it.setVolume(DUCK_VOLUME)
                it.play()
            }
        Log.i(TAG, "audio $newRate Hz, $newChannels ch, ${if (enc == AudioFormat.ENCODING_PCM_FLOAT) "float" else "s16"}")
    }

    private fun write(data: ByteArray, length: Int) {
        val out = track ?: return
        // A paused track keeps its data and blocks the writer until 'R' resumes it.
        if (out.playState == AudioTrack.PLAYSTATE_STOPPED) out.play()
        if (out.playState == AudioTrack.PLAYSTATE_PLAYING) setPlaying(true)
        val buffer = ByteBuffer.wrap(data, 0, length).order(ByteOrder.nativeOrder())
        while (buffer.hasRemaining()) {
            val n = out.write(buffer, buffer.remaining(), AudioTrack.WRITE_BLOCKING)
            if (n < 0) {
                Log.w(TAG, "AudioTrack write failed: $n")
                return
            }
        }
    }

    private fun release() {
        track?.let { runCatching { it.stop() }; it.release() }
        track = null
    }
}
