package cc.tomko.outify.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import cc.tomko.outify.playback.callbacks.PlayerEventCallback
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max

private const val TAG = "AudioEngine"

/** How often the hang monitor looks at the in-flight write. */
private const val HANG_CHECK_INTERVAL_MS = 1_000L

enum class PcmFormat {
    S16,
}

/**
 * Plays the received PCM audio using modern AudioAttributes/AudioFormat API.
 */
@UnstableApi
class AudioEngine(
    val context: Context,
    eventCallback: PlayerEventCallback,
    private val stateHolder: PlaybackStateHolder,
) {
    @Volatile
    private var audioTrack: AudioTrack? = null
    private var currentSampleRate = -1
    private var currentChannels = -1
    private var currentFormat: PcmFormat? = null

    @Volatile
    private var outputPaused = false

    private val pcmBuffer = ByteBuffer.allocateDirect(4 * 8192)

    private val sonic = SonicAudioProcessor()
    private var sonicSampleRate = -1
    private var sonicChannels = -1
    private var sonicCommittedSpeed = 1f

    private val writeLock = ReentrantLock()

    private val writeWatchdog = AudioWriteWatchdog<AudioTrack>(
        position = { track ->
            try {
                track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            } catch (ignored: Exception) {
                null
            }
        },
        // pause() wakes the native wait inside a blocking write, so the write returns short.
        interrupt = { track ->
            try {
                track.pause()
            } catch (ignored: Exception) {
                // released or never initialized: nothing is blocked on it
            }
        },
    )

    /**
     * Watches the blocking AudioTrack.write from its own thread. It must not take [writeLock]:
     * [onPcmReady] holds it across the hung write, which is exactly what it has to break.
     */
    private val hangMonitor = Thread({
        while (true) {
            try {
                Thread.sleep(HANG_CHECK_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            val stuckMs = writeWatchdog.check() ?: continue
            Log.w(
                TAG,
                "AudioTrack.write made no playback progress for $stuckMs ms, interrupting it"
            )
        }
    }, "AudioHangMonitor").apply { isDaemon = true }

    init {
        // Registers this class as the PCM callback.
        // Rust stores the GlobalRef and calls the onPcm method
        registerPcmCallback(this, pcmBuffer)

        // Registers callbacks to handle librespot events
        registerPlayerEventListener(eventCallback)

        hangMonitor.start()
    }

    private fun ensureAudioTrack(sampleRate: Int, channels: Int, format: PcmFormat): Boolean {
        writeLock.withLock {
            val existing = audioTrack
            if (existing != null
                && sampleRate == currentSampleRate
                && channels == currentChannels
                && format == currentFormat
                && existing.state == AudioTrack.STATE_INITIALIZED
            ) {
                if (existing.playState != AudioTrack.PLAYSTATE_PLAYING) existing.play()
                return true
            }

            // Otherwise recreate
            releaseAudioTrack()

            val channelMask = when (channels) {
                1 -> AudioFormat.CHANNEL_OUT_MONO
                2 -> AudioFormat.CHANNEL_OUT_STEREO
                else -> {
                    // fallback to stereo for unknown channel counts
                    Log.w(TAG, "Unsupported channel count $channels, falling back to stereo")
                    AudioFormat.CHANNEL_OUT_STEREO
                }
            }

            val encoding = when (format) {
                PcmFormat.S16 -> AudioFormat.ENCODING_PCM_16BIT
            }

            val minBufferSize = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
            if (minBufferSize <= 0) {
                Log.e(TAG, "Invalid min buffer size: $minBufferSize")
                return false
            }

            val bytesPerSample = when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_FLOAT -> 4
                else -> 2
            }
            val frameSize = bytesPerSample * max(1, channels)
            val bufferSize = max(minBufferSize, frameSize * 1024)

            try {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()

                val formatBuilder = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(encoding)
                    .setChannelMask(channelMask)
                    .build()

                val newTrack = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(formatBuilder)
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (newTrack.state != AudioTrack.STATE_INITIALIZED) {
                    Log.e(TAG, "Failed to initialize AudioTrack: state=${newTrack.state}")
                    newTrack.release()
                    return false
                }

                newTrack.play()

                audioTrack = newTrack
                currentSampleRate = sampleRate
                currentChannels = channels
                currentFormat = format

                Log.d(
                    TAG,
                    "AudioTrack created: sampleRate=$sampleRate, channels=$channels, encoding=$encoding, buffer=$bufferSize"
                )
                return true
            } catch (t: Throwable) {
                Log.e(TAG, "Exception while creating AudioTrack", t)
                return false
            }
        }
    }

    fun releaseAudioTrack() {
        writeLock.withLock {
            resetSonic()
            val t = audioTrack ?: return
            try {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    try {
                        t.stop()
                    } catch (ignored: IllegalStateException) {
                        // ignore - may happen if already stopped
                    }
                } else if (t.playState == AudioTrack.PLAYSTATE_PAUSED) {
                    try {
                        t.stop()
                    } catch (ignored: IllegalStateException) {
                    }
                }
            } catch (ignored: Exception) {
            } finally {
                try {
                    t.release()
                } catch (ignored: Exception) {
                }
                audioTrack = null
                currentSampleRate = -1
                currentChannels = -1
                currentFormat = null
            }
        }
    }

    /**
     * Releases native resources — frees JNI GlobalRefs for PCM callback
     * and player event listener.
     */
    fun releaseNative() {
        hangMonitor.interrupt()
        unregisterPcmCallback()
        unregisterPlayerEventListener()
    }

    fun pause() {
        outputPaused = true
        // Do not wait for writeLock before pausing: a blocking write may hold it.
        // AudioTrack.pause() interrupts that write so teardown cannot deadlock.
        try {
            audioTrack?.pause()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "pause() failed", e)
        }
        writeLock.withLock {
            resetSonic()
            audioTrack?.let {
                try {
                    it.pause()
                    it.flush()
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "pause() failed", e)
                }
            }
        }
    }

    fun resume() {
        // Start the track on the next PCM frame, never from a stale status alone.
        if (stateHolder.localPlaybackAllowed && stateHolder.playbackIntent.canPlay) outputPaused =
            false
    }

    private fun resetSonic() {
        sonic.reset()
        sonicSampleRate = -1
        sonicChannels = -1
        sonicCommittedSpeed = 1f
    }

    fun setVolume(volume: Float) {
        audioTrack?.setVolume(
            volume.coerceIn(0.0f, AudioTrack.getMaxVolume())
        )
    }

    fun flush() {
        writeLock.withLock {
            drainSonic()
            audioTrack?.let {
                try {
                    it.flush()
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "flush() failed", e)
                }
            }
        }
    }

    /**
     * Marks this class as the one to receive onPcm data
     */
    private external fun registerPcmCallback(callbackPtr: AudioEngine?, buffer: ByteBuffer)

    /**
     * Called from rust trampoline when the PCMBuffer is filled with PCM.
     */
    fun onPcmReady(size: Int, sampleRate: Int, channels: Int) {
        writeLock.withLock {
            if (outputPaused || !stateHolder.localPlaybackAllowed || !stateHolder.playbackIntent.canPlay) return
            pcmBuffer.order(ByteOrder.nativeOrder())

            if (!ensureAudioTrack(sampleRate, channels, PcmFormat.S16)) {
                Log.w(TAG, "ensureAudioTrack failed - dropping frame")
                return
            }

            val cap = pcmBuffer.capacity()
            if (size > cap) {
                Log.w(TAG, "pcm size $size > buffer capacity $cap; dropping frame")
                return
            }

            pcmBuffer.position(0)
            pcmBuffer.limit(size)

            try {
                val track = audioTrack ?: run {
                    Log.w(TAG, "audioTrack is null in onPcmReady")
                    return
                }

                val speed = stateHolder.state.value.playbackSpeed.coerceAtLeast(0.1f)
                if (speed == 1f) {
                    writeToTrack(pcmBuffer, size, track)
                } else {
                    prepareSonic(sampleRate, channels, speed)
                    sonic.queueInput(pcmBuffer)
                    drainSonicTo(track)
                }
            } catch (ise: IllegalStateException) {
                Log.e(TAG, "AudioTrack write failed", ise)
            } finally {
                pcmBuffer.position(0)
                pcmBuffer.limit(pcmBuffer.capacity())
            }
        }
    }

    private fun prepareSonic(sampleRate: Int, channels: Int, speed: Float) {
        val formatChanged = sampleRate != sonicSampleRate || channels != sonicChannels
        val speedChanged = speed != sonicCommittedSpeed
        if (!formatChanged && !speedChanged) return

        drainSonic()

        if (formatChanged) {
            try {
                sonic.reset()
                val inputFormat = AudioProcessor.AudioFormat(
                    sampleRate, channels, C.ENCODING_PCM_16BIT
                )
                sonic.configure(inputFormat)
                sonicSampleRate = sampleRate
                sonicChannels = channels
            } catch (e: AudioProcessor.UnhandledAudioFormatException) {
                Log.e(TAG, "Sonic configure failed", e)
                sonicSampleRate = -1
                sonicChannels = -1
                sonicCommittedSpeed = 1f
                return
            }
        }

        sonic.setSpeed(speed)
        sonicCommittedSpeed = speed
        sonic.flush(AudioProcessor.StreamMetadata.DEFAULT)
    }

    private fun drainSonicTo(track: AudioTrack) {
        var output = sonic.getOutput()
        while (output.hasRemaining()) {
            // A hung track was released, and Sonic reset with it.
            if (!writeToTrack(output, output.remaining(), track)) return
            output = sonic.getOutput()
        }
    }

    private fun drainSonic() {
        if (sonicSampleRate < 0) return
        sonic.queueEndOfStream()
        val track = audioTrack
        var output = sonic.getOutput()
        while (track != null && output.hasRemaining()) {
            // A hung track was released, and Sonic reset with it.
            if (!writeToTrack(output, output.remaining(), track)) return
            output = sonic.getOutput()
        }
        sonic.flush(AudioProcessor.StreamMetadata.DEFAULT)
        sonicCommittedSpeed = 1f
    }

    /**
     * Writes to [track] under [writeLock]. Returns false when the write hung and was interrupted
     * by the hang monitor: the track is then released (rest of this buffer dropped) and the next
     * PCM frame recreates it through [ensureAudioTrack].
     */
    private fun writeToTrack(buffer: ByteBuffer, size: Int, track: AudioTrack): Boolean {
        writeWatchdog.beginWrite(track)
        var hung = false
        val written = try {
            track.write(buffer, size, AudioTrack.WRITE_BLOCKING)
        } finally {
            hung = writeWatchdog.endWrite(track)
        }
        if (hung) {
            Log.w(
                TAG,
                "AudioTrack.write hung without playback progress ($written / $size bytes), rebuilding the track"
            )
            releaseAudioTrack()
            return false
        }
        if (written < 0) {
            Log.e(TAG, "AudioTrack.write returned error: $written")
        } else if (written < size) {
            Log.w(TAG, "AudioTrack wrote $written / $size bytes (partial write)")
        }
        return true
    }

    /**
     * Registers PlayerEvent listener to FFI.
     * FFI stores the GlobalRef of the callback
     */
    external fun registerPlayerEventListener(callback: PlayerEventCallback);

    external fun setPreferOfflinePlayback(enabled: Boolean)

    /**
     * Unregisters the PCM callback, freeing its JNI GlobalRef
     */
    private external fun unregisterPcmCallback()

    /**
     * Unregisters the player event listener, freeing its JNI GlobalRef
     */
    private external fun unregisterPlayerEventListener()
}
