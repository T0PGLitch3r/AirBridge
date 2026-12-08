package com.t0pglitch3r.airbridge.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Display
import androidx.core.app.NotificationCompat
import com.t0pglitch3r.airbridge.App
import com.t0pglitch3r.airbridge.R
import com.t0pglitch3r.airbridge.discovery.AirPlayDevice
import com.t0pglitch3r.airbridge.leonida.LeonidaStreamer
import android.Manifest
import android.content.pm.PackageManager
import com.t0pglitch3r.airbridge.mirror.ScreenEncoder
import com.t0pglitch3r.airbridge.raop.FilePcmDecoder
import com.t0pglitch3r.airbridge.raop.RaopClient
import com.t0pglitch3r.airbridge.raop.RemoteControl
import com.t0pglitch3r.airbridge.raop.SystemAudioCapture
import com.t0pglitch3r.airbridge.server.HlsStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Foreground service that keeps long casts alive: screen mirroring and AirPlay audio streaming. */
class CastService : Service() {

    private var job: Job? = null
    private var projection: MediaProjection? = null
    private var encoder: ScreenEncoder? = null
    private var leonida: LeonidaStreamer? = null
    private var raop: RaopClient? = null
    private var capture: SystemAudioCapture? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { cleanup(); stopSelf(); return START_NOT_STICKY }
            ACTION_MIRROR, ACTION_SYSTEM_AUDIO, ACTION_LEONIDA -> try {
                goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val data = getParcelable(intent)
                val mpm = getSystemService(MediaProjectionManager::class.java)
                if (data == null) { stopSelf(); return START_NOT_STICKY }
                cleanup()
                projection = mpm.getMediaProjection(code, data)
                    ?: throw IllegalStateException("Android didn't hand over the screen capture")
                when (intent.action) {
                    ACTION_MIRROR -> startMirror()
                    ACTION_LEONIDA -> startLeonida()
                    else -> startSystemAudio()
                }
            } catch (e: Throwable) {
                com.t0pglitch3r.airbridge.CrashLog.save(this, e, "screen share start (${intent.action})")
                CastController.report(e)
                CastController.leonidaStatus.value = "Screen sharing failed: ${e.message}"
                cleanup(); stopSelf()
            }
            ACTION_FILE_AUDIO -> {
                goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                cleanup()
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(EXTRA_URI) ?: return START_NOT_STICKY
                startFileAudio(uri)
            }
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun getParcelable(intent: Intent): Intent? = intent.getParcelableExtra(EXTRA_DATA)

    private fun goForeground(type: Int) {
        val stop = PendingIntent.getService(this, 1,
            Intent(this, CastService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val name = CastController.device?.name ?: "AirPlay"
        val n: Notification = NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("Casting to $name")
            .setContentText("Tap Stop to end")
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, type) else startForeground(NOTIF_ID, n)
        if (wifiLock == null) {
            wifiLock = getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "airbridge").apply { acquire() }
        }
    }

    private fun startMirror() {
        val video = CastController.video ?: return fail("This device can't receive screen mirroring")
        val proj = projection ?: return
        @Suppress("DEPRECATION")
        val metrics = DisplayMetrics().also {
            getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it)
        }
        CastController.mode.value = CastController.Mode.MIRROR
        job = CastController.scope.launch {
            try {
                CastController.status.value = "Starting screen capture…"
                val enc = ScreenEncoder(proj, metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
                encoder = enc
                enc.start()
                val deadline = System.currentTimeMillis() + 15_000
                while (HlsStore.count < 3 && System.currentTimeMillis() < deadline && isActive) delay(200)
                if (HlsStore.count < 3) throw IllegalStateException("The screen encoder produced no video")
                CastController.status.value = "Connecting to ${video.device.name}…"
                video.play(App.mediaServer.liveUrl())
                CastController.status.value = "Mirroring to ${video.device.name} (a few seconds behind)"
            } catch (e: Exception) {
                CastController.report(e)
                cleanup(); stopSelf()
            }
        }
    }

    private fun startSystemAudio(target: AirPlayDevice? = null) {
        val d = target ?: CastController.device ?: return
        val proj = projection ?: return
        if (target == null) CastController.mode.value = CastController.Mode.SYSTEM_AUDIO
        val say: (String) -> Unit = { msg ->
            if (target != null) CastController.leonidaStatus.value = msg else CastController.status.value = msg
        }
        val streaming = if (target != null) "Streaming the screen to the in-game phone, sound to ${d.name}"
        else "Streaming phone audio to ${d.name}"
        job = CastController.scope.launch {
            try {
                say("Connecting audio to ${d.name}…")
                val client = RaopClient(d).also { raop = it }
                client.onError = { say(it) }
                client.start(CastController.volume)
                say(streaming)
                if (CastController.mutePhone) mutePhone()
                val cap = SystemAudioCapture(proj).also { capture = it }
                var silentSince = 0L
                var warned = false
                cap.run { pcm ->
                    client.write(pcm)
                    if (pcm.any { it > 64 || it < -64 }) {
                        silentSince = 0
                        if (warned) {
                            warned = false
                            say(streaming)
                        }
                    } else {
                        val now = System.currentTimeMillis()
                        if (silentSince == 0L) silentSince = now
                        if (now - silentSince > 4000 && !warned) {
                            silentSince = 0
                            if (mutedByUs) {
                                // On this phone muting also silences the capture, so give up on muting.
                                unmutePhone()
                                CastController.mutePhone = false
                                say("This phone also silences the stream when its volume is 0, so its sound is back on. Use headphones or lower the volume a little.")
                            } else {
                                warned = true
                                say("No audio detected. Check phone media volume and playback. If Spotify adverts work but songs do not, Spotify may restrict capture. Try Spotify Connect or Bluetooth on a compatible receiver.")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (target != null) {
                    // Leonida mode: keep the picture going even if the sound can't connect.
                    CastController.leonidaStatus.value = "Screen is streaming, but sound to ${d.name} failed: ${e.message}"
                } else {
                    CastController.report(e)
                    cleanup(); stopSelf()
                }
            }
        }
    }

    /** Phone screen to LeonidaMenu's in-game phone (via the Leonida Web Server), sound to its AirPlay receiver. */
    private fun startLeonida() {
        val proj = projection ?: return
        @Suppress("DEPRECATION")
        val metrics = DisplayMetrics().also {
            getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it)
        }
        CastController.mode.value = CastController.Mode.LEONIDA
        try {
            val s = LeonidaStreamer(proj, metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
                App.mediaServer.port, Build.MODEL ?: "Phone")
            s.start()
            leonida = s
        } catch (e: Throwable) {
            com.t0pglitch3r.airbridge.CrashLog.save(this, e, "in-game phone stream start")
            CastController.leonidaStatus.value = "Screen sharing failed: ${e.message}"
            CastController.report(e); cleanup(); stopSelf(); return
        }
        val speaker = CastController.leonidaSpeaker
        val canRecord = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        CastController.leonidaStatus.value = when {
            speaker != null && canRecord -> "Streaming the screen to the in-game phone, sound to ${speaker.name}"
            speaker != null -> "Streaming the screen (allow \"record audio\" to send sound too)"
            else -> "Streaming the screen to the in-game phone. Sound: turn on AirPlay in LeonidaMenu's Radio Menu"
        }
        if (speaker != null && canRecord) startSystemAudio(speaker)
    }

    private fun startFileAudio(uri: Uri) {
        val d = CastController.device ?: return
        CastController.mode.value = CastController.Mode.FILE_AUDIO
        job = CastController.scope.launch {
            try {
                CastController.status.value = "Connecting to ${d.name}…"
                val client = RaopClient(d).also { raop = it }
                client.onError = { CastController.status.value = it }
                client.start(CastController.volume)
                CastController.status.value = "Playing on ${d.name}"
                RemoteControl.filePaused = false
                FilePcmDecoder.decode(this@CastService, uri, { !isActive }) { pcm ->
                    while (RemoteControl.filePaused && isActive) Thread.sleep(100) // paused from the speaker
                    client.write(pcm)
                }
                client.drain()
                delay(2000) // let the speaker's buffer play out
                CastController.status.value = "Finished"
            } catch (e: Exception) {
                CastController.report(e)
            } finally {
                cleanup(); stopSelf()
            }
        }
    }

    private val audio by lazy { getSystemService(AudioManager::class.java) }
    @Volatile private var mutedByUs = false

    @Volatile private var savedVolume = -1

    /**
     * Silences the phone's own speaker. Android's "mute" also silences the captured copy on many phones, but the
     * volume level is stored per output, so setting the speaker's media volume to 0 leaves the capture at full level.
     */
    private fun mutePhone() {
        runCatching {
            val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (cur == 0) return
            savedVolume = cur
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            mutedByUs = true
        }
    }

    private fun unmutePhone() {
        if (!mutedByUs) return
        mutedByUs = false
        runCatching {
            if (audio.isStreamMute(AudioManager.STREAM_MUSIC)) audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            if (savedVolume > 0 && audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0)
        }
    }

    private fun fail(msg: String) {
        CastController.status.value = msg
        cleanup(); stopSelf()
    }

    fun setVolume(v: Int) { raop?.setVolume(v) }

    private fun cleanup() {
        job?.cancel(); job = null
        capture?.stop(); capture = null
        unmutePhone()
        val r = raop; raop = null
        if (r != null) CastController.scope.launch { runCatching { r.close() } }
        if (encoder != null) {
            val v = CastController.video
            CastController.scope.launch { runCatching { v?.stop() } }
        }
        encoder?.stop(); encoder = null
        leonida?.stop(); leonida = null
        runCatching { projection?.stop() }; projection = null
        wifiLock?.let { if (it.isHeld) it.release() }; wifiLock = null
        val m = CastController.mode.value
        if (m == CastController.Mode.MIRROR || m == CastController.Mode.SYSTEM_AUDIO || m == CastController.Mode.FILE_AUDIO || m == CastController.Mode.LEONIDA) {
            CastController.leonidaStatus.value = ""
            CastController.mode.value = CastController.Mode.NONE
        }
    }

    override fun onDestroy() {
        cleanup()
        current = null
        super.onDestroy()
    }

    override fun onCreate() {
        super.onCreate()
        current = this
    }

    companion object {
        const val ACTION_STOP = "stop"
        const val ACTION_MIRROR = "mirror"
        const val ACTION_SYSTEM_AUDIO = "system_audio"
        const val ACTION_FILE_AUDIO = "file_audio"
        const val ACTION_LEONIDA = "leonida"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"
        private const val EXTRA_URI = "uri"
        private const val NOTIF_ID = 42

        @Volatile var current: CastService? = null
            private set

        fun startProjection(ctx: Context, action: String, resultCode: Int, data: Intent) {
            ctx.startForegroundService(Intent(ctx, CastService::class.java).setAction(action)
                .putExtra(EXTRA_CODE, resultCode).putExtra(EXTRA_DATA, data))
        }

        fun startFileAudio(ctx: Context, uri: Uri) {
            ctx.startForegroundService(Intent(ctx, CastService::class.java).setAction(ACTION_FILE_AUDIO)
                .putExtra(EXTRA_URI, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }
}
