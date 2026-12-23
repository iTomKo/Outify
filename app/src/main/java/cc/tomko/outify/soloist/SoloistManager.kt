package cc.tomko.outify.soloist

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Runs Spotify Soloist, Spotify's official headless player, inside the app as
 * the phone's audio engine.
 *
 * Spotify refuses librespot the audio keys for many accounts ("audio key error
 * 0 1", librespot #1649). Soloist uses Spotify's own playback stack, so it can
 * play where librespot cannot. While it is enabled, Soloist *is* this phone's
 * Spotify Connect device (under Outify's device name) and librespot's own
 * device is hidden; Outify drives Soloist through Connect and its local
 * WebSocket API and plays its audio locally ([SoloistAudio]).
 *
 * Setup: the user's own Soloist API key (developer.spotify.com → Spotify Soloist
 * API Key), then pick the device once in the official Spotify app (Spotify
 * Connect sign-in); Soloist keeps that session in its data dir.
 */
object SoloistManager {
    private const val TAG = "Soloist"
    const val DEFAULT_DEVICE_NAME = "Outify"

    data class State(
        val supported: Boolean = false,
        val enabled: Boolean = false,
        val hasKey: Boolean = false,
        val downloading: Boolean = false,
        val downloadProgress: Float? = null,
        val running: Boolean = false,
        val loggedIn: Boolean = false,
        val active: Boolean = false,
        val deviceId: String? = null,
        val account: String? = null,
        val expiresInDays: Int? = null,
        val error: String? = null,
        /** The Connect name Soloist shows up under (Outify's Connect name setting). */
        val deviceName: String = DEFAULT_DEVICE_NAME,
        /** Spotify's `audio.play_bitrate_enumeration` (Outify's quality setting). */
        val streamLevel: Int = 4,
        /** Volume normalization (Outify's setting). */
        val normalize: Boolean = true,
    ) {
        /** Soloist can take playback right now. */
        val ready: Boolean get() = enabled && running && loggedIn && deviceId != null
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private lateinit var app: Context
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val audioManager by lazy { app.getSystemService(AudioManager::class.java) }

    @Volatile private var process: Process? = null
    /** Bumped by [stop]: a launch still running for an older generation gives up. */
    @Volatile private var generation = 0
    /** The generation a launch thread is running for, or -1. */
    @Volatile private var launchingGeneration = -1
    @Volatile private var socket: WebSocket? = null
    @Volatile private var socketPort = 0
    @Volatile private var failures = 0
    @Volatile private var deviceName = DEFAULT_DEVICE_NAME

    /** Called when enabling or disabling Soloist changes how the Connect runtime must be built. */
    @Volatile var onEnabledChanged: ((Boolean) -> Unit)? = null

    /** Playing, position and track as Soloist reports them over its socket. */
    @Volatile var onPlayback: ((playing: Boolean?, positionMs: Long?, uri: String?) -> Unit)? = null

    private val client = OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS).build()

    private fun prefs() = app.getSharedPreferences("soloist", Context.MODE_PRIVATE)

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        deviceName = prefs().getString("device_name", DEFAULT_DEVICE_NAME) ?: DEFAULT_DEVICE_NAME
        _state.update {
            it.copy(
                supported = SoloistRuntime.isSupported(app),
                enabled = prefs().getBoolean("enabled", false),
                hasKey = SoloistRuntime.key(app).isNotEmpty(),
                account = prefs().getString("account", null),
                deviceName = deviceName,
                streamLevel = prefs().getInt("stream_level", 4),
                normalize = prefs().getBoolean("normalize", true),
            )
        }
        watchNetwork()
        watchSystemVolume()
        if (_state.value.let { it.supported && it.enabled && it.hasKey }) start()
    }

    fun isEnabled(): Boolean = ::app.isInitialized && _state.value.enabled && _state.value.supported

    /** Whether [deviceId] is the Soloist player, i.e. this phone. */
    fun isSoloistDevice(deviceId: String?): Boolean =
        isEnabled() && deviceId != null && deviceId == _state.value.deviceId

    fun setKey(key: String) {
        SoloistRuntime.setKey(app, key)
        _state.update { it.copy(hasKey = key.isNotBlank(), error = null) }
        if (_state.value.enabled) restart()
    }

    fun key(): String = if (::app.isInitialized) SoloistRuntime.key(app) else ""

    fun setEnabled(enabled: Boolean) {
        prefs().edit().putBoolean("enabled", enabled).apply()
        _state.update { it.copy(enabled = enabled, error = null) }
        failures = 0
        if (enabled) start() else stop()
        onEnabledChanged?.invoke(enabled)
    }

    /** Soloist shows up under Outify's Connect device name. */
    fun setDeviceName(name: String) {
        val wanted = name.ifBlank { DEFAULT_DEVICE_NAME }
        if (!::app.isInitialized || wanted == deviceName) return
        deviceName = wanted
        prefs().edit().putString("device_name", wanted).apply()
        _state.update { it.copy(deviceName = wanted) }
        if (process?.isAlive == true) restart()
    }

    fun restart() {
        stop()
        start()
    }

    /**
     * Outify's quality and normalization settings, for Soloist. It reads them at
     * start, so a running one is restarted when they change.
     */
    fun setAudioSettings(level: Int, normalize: Boolean) {
        if (!::app.isInitialized) return
        val current = _state.value
        if (level == current.streamLevel && normalize == current.normalize) return
        prefs().edit().putInt("stream_level", level).putBoolean("normalize", normalize).apply()
        _state.update { it.copy(streamLevel = level, normalize = normalize) }
        if (process?.isAlive == true) restart()
    }

    /** Outify's crossfade: the audio shim reads this file again every second, no restart. */
    fun setCrossfade(millis: Int) {
        if (!::app.isInitialized) return
        runCatching {
            val file = SoloistRuntime.crossfadeFile(app)
            file.parentFile?.mkdirs()
            file.writeText("$millis $millis")
        }.onFailure { Log.w(TAG, "cannot set the crossfade: $it") }
    }

    /** Writes quality and normalization into Soloist's settings, before it starts. */
    private fun applyStreamQuality(dir: File) {
        val level = _state.value.streamLevel
        val normalize = _state.value.normalize
        File(dir, "data/settings/Users").listFiles()?.forEach { user ->
            val prefsFile = File(user, "prefs")
            val keep = if (prefsFile.exists()) prefsFile.readLines().filterNot {
                it.startsWith("audio.play_bitrate_enumeration=") ||
                    it.startsWith("audio.play_bitrate_non_metered_enumeration=") ||
                    it.startsWith("audio.normalize_v2=")
            } else emptyList()
            runCatching {
                prefsFile.writeText(
                    (keep + "audio.play_bitrate_enumeration=$level" +
                        "audio.play_bitrate_non_metered_enumeration=$level" +
                        "audio.normalize_v2=$normalize").joinToString("\n") + "\n"
                )
            }.onFailure { Log.w(TAG, "cannot set the streaming quality: $it") }
        }
    }

    @Synchronized
    fun start() {
        if (!::app.isInitialized) return
        val s = _state.value
        if (!s.supported || !s.enabled || !s.hasKey) return
        if (process?.isAlive == true || launchingGeneration == generation) return
        val gen = generation
        launchingGeneration = gen
        _state.update { it.copy(error = null) }
        ensureService()
        thread(name = "soloist-launch") {
            try {
                launch(gen)
            } catch (t: Throwable) {
                Log.e(TAG, "start failed", t)
                if (gen == generation) {
                    _state.update { it.copy(error = t.message ?: t.javaClass.simpleName) }
                    scheduleRestart()
                }
            } finally {
                synchronized(this) { if (launchingGeneration == gen) launchingGeneration = -1 }
            }
        }
    }

    @Synchronized
    fun stop() {
        generation++
        main.removeCallbacksAndMessages(null)
        socket?.close(1000, null)
        socket = null
        socketPort = 0
        val running = process
        process = null
        running?.let {
            it.destroy()
            // Not on the caller's (often the main) thread; a new launch kills what is left.
            thread(name = "soloist-stop") {
                runCatching { it.waitFor(3, TimeUnit.SECONDS) }
                if (it.isAlive) it.destroyForcibly()
            }
        }
        ZeroConf.withdraw(app)
        _state.update { it.copy(running = false, loggedIn = false, active = false, deviceId = null) }
        stopService()
    }

    /**
     * Soloist is [deviceId] and takes commands over its local socket right now, so a
     * command for it needs no round trip through Spotify's servers.
     */
    fun drivesLocally(deviceId: String?): Boolean =
        isSoloistDevice(deviceId) && _state.value.loggedIn && socket != null

    /**
     * A Connect transport [action] (as in `remote_playback.rs`) sent straight to Soloist
     * (WebSocket API: play, pause, skip_next, skip_prev, seek, set_volume).
     * False when it has no local counterpart or could not be sent: take Spotify's route then.
     */
    fun control(action: String, value: Long? = null): Boolean = when (action) {
        "resume" -> command("play")
        "pause" -> command("pause")
        "skip_next" -> command("skip_next")
        "skip_prev" -> command("skip_prev")
        "seek_to" -> value?.let { command("seek", "position_ms" to it) } ?: false
        // Connect's 0..65535; Soloist's volume follows the phone's media volume.
        "volume" -> value?.let {
            setVolumePercent((it * 100.0 / 65535).roundToInt())
            true
        } ?: false
        else -> false
    }

    /** Starts [uri] (a context or a track) on Soloist. */
    fun playUri(uri: String): Boolean = command("play", "uri" to uri)

    fun setShuffle(enabled: Boolean): Boolean = command("set_shuffle", "enabled" to enabled)

    /** Spotify's repeat as Soloist takes it: the two switches, the one turned off first. */
    fun setRepeat(context: Boolean, track: Boolean): Boolean = if (track) {
        command("set_repeat_context", "enabled" to false) && command("set_repeat_track", "enabled" to true)
    } else {
        command("set_repeat_track", "enabled" to false) && command("set_repeat_context", "enabled" to context)
    }

    fun addToQueue(uri: String): Boolean = command("add_to_queue", "uri" to uri)

    /** Sends a command to Soloist's local WebSocket API. */
    fun command(name: String, vararg fields: Pair<String, Any>): Boolean {
        val message = JSONObject().put("type", "command").put("command", name)
        fields.forEach { (k, v) -> message.put(k, v) }
        val sent = socket?.send(message.toString()) ?: false
        if (!sent) Log.w(TAG, "not sent, no socket: $name")
        return sent
    }

    // ---------------------------------------------------------------- volume
    //
    // Soloist's Connect volume and the phone's media volume are kept the same,
    // like librespot's local device does: the volume keys change the media
    // stream at once (no round trip through Spotify's servers), and Soloist is
    // told so Spotify's apps show the right level. A level set from another
    // Spotify app reaches us as 'V' from libpulse and moves the media volume.
    // The PCM itself is never scaled by Soloist's volume (see soloist/pulse).

    @Volatile private var lastSentPercent = -1
    /** When the phone's volume last changed here (keys, slider); Soloist's echoes are ignored meanwhile. */
    @Volatile private var lastLocalAt = 0L
    /** The media volume index we set from Soloist's 'V', so its broadcast is not sent back. */
    @Volatile private var appliedIndex = -1
    @Volatile private var appliedAt = 0L

    private fun maxIndex() = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    private fun systemPercent(): Int =
        (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100.0 / maxIndex()).roundToInt()

    /** The phone's media volume changed (keys, slider, other app). */
    fun onSystemVolumeChanged() {
        if (!::app.isInitialized || !_state.value.loggedIn) return
        val index = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val now = SystemClock.elapsedRealtime()
        if (index == appliedIndex && now - appliedAt < 1_000) return // our own, from Soloist
        val percent = (index * 100.0 / maxIndex()).roundToInt()
        lastLocalAt = now
        if (percent == lastSentPercent) return
        lastSentPercent = percent
        command("set_volume", "volume" to percent)
    }

    /** Sets the volume from Outify's own volume control, 0..100. */
    fun setVolumePercent(percent: Int) {
        val index = (percent.coerceIn(0, 100) * maxIndex() / 100.0).roundToInt()
        if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) != index) {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
        }
        onSystemVolumeChanged()
    }

    /** Soloist's volume as libpulse reports it ('V'), 0x10000 = 100 % (linear in Connect percent). */
    fun onSoloistVolume(raw: Long) {
        val percent = (raw * 100.0 / 0x10000).roundToInt().coerceIn(0, 100)
        val now = SystemClock.elapsedRealtime()
        // While the volume is being changed here, Soloist only echoes it back (and late, out of order).
        if (now - lastLocalAt < 3_000) return
        val index = (percent * maxIndex() / 100.0).roundToInt()
        if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == index) return
        Log.i(TAG, "volume from Spotify: $percent %")
        lastSentPercent = percent
        appliedIndex = index
        appliedAt = now
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
    }

    // VOLUME_CHANGED_ACTION is the only broadcast for this. Anyone could send it, but it
    // only makes us read the real media volume and pass that on, so a forged one is harmless.
    private fun watchSystemVolume() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                if (stream == AudioManager.STREAM_MUSIC) onSystemVolumeChanged()
            }
        }
        ContextCompat.registerReceiver(
            app, receiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    // ------------------------------------------------------------- lifecycle

    @Volatile private var serviceStarted = false

    /**
     * Keeps the process alive in the background. Android may refuse the start while
     * the app is in the background; it is tried again whenever playback is started.
     */
    fun ensureService() {
        if (!::app.isInitialized || serviceStarted || !_state.value.enabled) return
        runCatching {
            ContextCompat.startForegroundService(app, Intent(app, SoloistService::class.java))
            serviceStarted = true
        }.onFailure { Log.w(TAG, "cannot start the foreground service now: $it") }
    }

    private fun stopService() {
        serviceStarted = false
        runCatching { app.stopService(Intent(app, SoloistService::class.java)) }
    }

    /** Kills any Soloist of this app left running (it would hold the data dir). */
    private fun killStrays() {
        val marker = "/soloist/data"
        val found = File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            if (pid == android.os.Process.myPid()) return@mapNotNull null
            val cmdline = runCatching { File(dir, "cmdline").readBytes() }.getOrNull() ?: return@mapNotNull null
            val args = String(cmdline).split('\u0000')
            pid.takeIf { args.any { marker in it } }
        }
        found.forEach {
            Log.w(TAG, "killing a Soloist left running (pid $it)")
            android.os.Process.sendSignal(it, android.os.Process.SIGNAL_KILL)
        }
        if (found.isNotEmpty()) Thread.sleep(300)
    }

    /**
     * Hands the API key to Soloist's own key store ("setup-api-key", read from
     * stdin), so it never appears on a command line. Done again when the key changes.
     */
    private fun storeKey(dir: File, key: String) {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest((key + "|" + File(dir, "data").path).toByteArray())
            .joinToString("") { "%02x".format(it) }
        if (prefs().getString("stored_key", null) == digest) return
        val builder = ProcessBuilder(
            SoloistRuntime.command(app, dir) + listOf("setup-api-key", "--data-dir", File(dir, "data").path)
        ).directory(dir).redirectErrorStream(true)
        SoloistRuntime.environment(app, dir, builder.environment())
        val setup = builder.start()
        setup.outputStream.use { it.write((key + "\n").toByteArray()) }
        // readText() would block until EOF and defeat the timeout, so stdout is drained on its own thread.
        var output = ""
        val reader = thread(isDaemon = true, name = "soloist-setup-out") {
            output = runCatching { setup.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("")
        }
        val ok = try {
            setup.waitFor(20, TimeUnit.SECONDS) && setup.exitValue() == 0
        } finally {
            if (setup.isAlive) setup.destroyForcibly().waitFor()
            reader.join(2_000)
        }
        if (!ok) {
            throw IllegalStateException("Soloist did not accept the API key: " + output.lines().lastOrNull { it.isNotBlank() }.orEmpty())
        }
        prefs().edit().putString("stored_key", digest).apply()
        Log.i(TAG, "API key stored in Soloist's data dir")
    }

    /** After a crash: again, sooner at first, at most once a minute. */
    private fun scheduleRestart() {
        if (!_state.value.enabled) return
        failures++
        val delayMs = when (failures) {
            1 -> 2_000L
            2 -> 5_000L
            3 -> 15_000L
            else -> 60_000L
        }
        Log.w(TAG, "starting Soloist again in ${delayMs / 1000} s (failure $failures)")
        main.postDelayed({ if (_state.value.enabled && process == null) start() }, delayMs)
    }

    private fun launch(gen: Int) {
        killStrays()
        if (!SoloistRuntime.binary(app).exists()) {
            _state.update { it.copy(downloading = true, downloadProgress = null) }
            SoloistDownload.fetch(app) { p -> _state.update { it.copy(downloadProgress = p) } }
            _state.update { it.copy(downloading = false) }
        } else {
            // A newer build when Spotify has one (builds expire); taken at the next start.
            thread(name = "soloist-update") { SoloistDownload.fetch(app) }
        }
        if (!SoloistDownload.verifyInstalled(app)) {
            _state.update { it.copy(error = "Soloist could not be downloaded or did not match the download") }
            scheduleRestart()
            return
        }
        val dir = SoloistRuntime.install(app)
        SoloistRuntime.writeResolver(app, dir)
        val fifo = File(app.cacheDir, "soloist-pcm")
        SoloistAudio.open(app, fifo)

        val key = SoloistRuntime.key(app)
        if (key.isEmpty() || gen != generation) return
        storeKey(dir, key)
        applyStreamQuality(dir)
        val builder = ProcessBuilder(
            SoloistRuntime.command(app, dir) + listOf(
                "-n", deviceName,
                "-D", File(dir, "data").path,
                "-C", File(dir, "cache").path,
                "-z", "500",
                // Start in step with the phone's media volume.
                "-i", systemPercent().toString(),
                "-w", "127.0.0.1:0",
                "-v",
            ),
        ).directory(dir).redirectErrorStream(true)
        SoloistRuntime.environment(app, dir, builder.environment())
        builder.environment()["SQUARE_PCM_FIFO"] = fifo.path

        val started = synchronized(this) {
            // Stopped or restarted meanwhile: this launch is stale.
            if (gen != generation) return
            builder.start().also { process = it }
        }
        val startedAt = SystemClock.elapsedRealtime()
        _state.update { it.copy(running = true) }
        Log.i(TAG, "started")
        val recent = ArrayDeque<String>()
        runCatching {
            started.inputStream.bufferedReader().forEachLine { line ->
                recent.addLast(line)
                if (recent.size > 30) recent.removeFirst()
                readLog(line)
                // Running fine for a while: earlier failures no longer count.
                if (failures > 0 && SystemClock.elapsedRealtime() - startedAt > 120_000) failures = 0
            }
        }
        val code = runCatching { started.waitFor() }.getOrNull()
        Log.i(TAG, "exited $code")
        ZeroConf.withdraw(app)
        if (process !== started) return // stopped on purpose
        process = null
        socket = null
        socketPort = 0
        if (code != 0) recent.forEach { Log.w(TAG, "| ${it.replace(colour, "")}") }
        val said = recent.lastOrNull { " E [" in it || "rror" in it }?.replace(colour, "")?.substringAfter("] ")?.trim()
        _state.update {
            it.copy(
                running = false, loggedIn = false, active = false, deviceId = null,
                error = if (code != 0) said ?: "Soloist exited ($code)" else null
            )
        }
        if (code == 2) {
            // Build expired: fetch the current one before going again.
            SoloistDownload.fetch(app, force = true)
        }
        scheduleRestart()
    }

    private val colour = Regex("\u001B\\[[0-9;]*m")
    private val zeroconfLine = Regex("""ZeroConf service on port (\d+) path (\S+)""")
    private val expiresLine = Regex("""client expires in (-?\d+) days""")
    private val accountLine = Regex("""logged in as (\S+)""")
    private val deviceLine = Regex("""device_id=([0-9a-f-]{8,})""")
    private val socketLine = Regex("""websocket server listening on 127\.0\.0\.1:(\d+)""")

    private fun readLog(raw: String) {
        val line = raw.replace(colour, "")
        if (line.startsWith("SQ") || " W [" in line || "logged in" in line || "ZeroConf" in line ||
            "websocket server" in line || "expires" in line || "rror" in line && "TimeMeasurement" !in line
        ) Log.i(TAG, line)
        deviceLine.find(line)?.let { m -> _state.update { it.copy(deviceId = m.groupValues[1]) } }
        socketLine.find(line)?.let {
            socketPort = it.groupValues[1].toInt()
            connect()
        }
        zeroconfLine.find(line)?.let { ZeroConf.announce(app, deviceName, it.groupValues[1].toInt(), it.groupValues[2]) }
        expiresLine.find(line)?.let { m -> _state.update { it.copy(expiresInDays = m.groupValues[1].toInt()) } }
        accountLine.find(line)?.let { m ->
            prefs().edit().putString("account", m.groupValues[1]).apply()
            _state.update { it.copy(account = m.groupValues[1], loggedIn = true, error = null) }
        }
    }

    private fun JSONObject.position(): Long? =
        optJSONObject("position")?.optLong("position_ms", -1)?.takeIf { it >= 0 }

    private fun connect() {
        val port = socketPort
        if (port == 0 || process?.isAlive != true) return
        val request = Request.Builder().url("ws://127.0.0.1:$port").build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val event = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (event.optString("type")) {
                    "auth_state" -> {
                        val loggedIn = event.optBoolean("logged_in")
                        Log.i(TAG, "auth_state: logged_in=$loggedIn active=${event.optBoolean("is_active")}")
                        _state.update { it.copy(loggedIn = loggedIn, active = event.optBoolean("is_active")) }
                        if (loggedIn) onSystemVolumeChanged()
                    }
                    "device_changed" -> _state.update { it.copy(active = event.optBoolean("is_active")) }
                    "playback_state" -> {
                        _state.update { it.copy(active = event.optBoolean("is_active", it.active)) }
                        val status = event.optString("status")
                        onPlayback?.invoke(
                            if (status.isEmpty()) null else status == "playing" || status == "buffering",
                            event.position(),
                            event.optJSONObject("item")?.optString("uri")?.ifEmpty { null },
                        )
                    }
                    "position_sync" -> onPlayback?.invoke(
                        event.optJSONObject("position")?.let { it.optDouble("speed", 0.0) > 0 },
                        event.position(),
                        null,
                    )
                    "track_changed" -> onPlayback?.invoke(
                        null, null, event.optJSONObject("item")?.optString("uri")?.ifEmpty { null },
                    )
                    "error" -> Log.w(TAG, "ws error: $text")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "socket failed: $t")
                if (socket !== webSocket) return
                socket = null
                // Soloist still running: connect again.
                main.postDelayed({ if (socket == null) connect() }, 2_000)
            }
        })
    }

    /** New network: the resolver file is rewritten (glibc reads it again when it changes). */
    private fun watchNetwork() {
        val connectivity = app.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    if (process?.isAlive == true) {
                        runCatching { SoloistRuntime.writeResolver(app, SoloistRuntime.home(app)) }
                    }
                }

                override fun onAvailable(network: Network) {
                    // Signed out because the network was gone at start: try again.
                    if (_state.value.enabled && process?.isAlive == true && !_state.value.loggedIn &&
                        _state.value.error != null
                    ) main.postDelayed({ restart() }, 3_000)
                }
            })
        }.onFailure { Log.w(TAG, "network callback failed: $it") }
    }

    /** Spotify Connect announcement: Soloist's own mDNS finds no address in the app sandbox. */
    private object ZeroConf {
        private var listener: NsdManager.RegistrationListener? = null

        @Synchronized
        fun announce(context: Context, name: String, port: Int, path: String) {
            val nsd = context.getSystemService(NsdManager::class.java) ?: return
            withdraw(context)
            val info = NsdServiceInfo().apply {
                serviceName = name
                serviceType = "_spotify-connect._tcp"
                setPort(port)
                setAttribute("CPath", path)
                setAttribute("VERSION", "1.0")
                setAttribute("Stack", "SP")
            }
            val registration = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    Log.i(TAG, "announced ${info.serviceName} on port $port")
                }
                override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                    Log.w(TAG, "announcement failed: $code")
                }
                override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
            }
            runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration) }
                .onSuccess { listener = registration }
                .onFailure { Log.w(TAG, "announcement failed: $it") }
        }

        @Synchronized
        fun withdraw(context: Context) {
            val registration = listener ?: return
            listener = null
            val nsd = context.getSystemService(NsdManager::class.java) ?: return
            runCatching { nsd.unregisterService(registration) }
        }
    }
}
