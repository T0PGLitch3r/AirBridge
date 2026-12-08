package com.t0pglitch3r.airbridge.service

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import com.t0pglitch3r.airbridge.App
import com.t0pglitch3r.airbridge.airplay.AirPlayVideoClient
import com.t0pglitch3r.airbridge.airplay.NeedsPairingException
import com.t0pglitch3r.airbridge.airplay.PlaybackInfo
import com.t0pglitch3r.airbridge.discovery.AirPlayDevice
import com.t0pglitch3r.airbridge.net.ProtocolConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/** App-wide cast state shared by the screens and the foreground service. */
object CastController {
    enum class Mode { NONE, VIDEO, PHOTOS, MIRROR, SYSTEM_AUDIO, FILE_AUDIO, LEONIDA }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val status = MutableStateFlow("Idle")
    val mode = MutableStateFlow(Mode.NONE)
    val playback = MutableStateFlow<PlaybackInfo?>(null)
    val needsPairing = MutableStateFlow(false)

    var device: AirPlayDevice? = null
        private set
    var video: AirPlayVideoClient? = null
        private set
    var volume = 70
    var mutePhone = false

    /** LeonidaMenu's AirPlay receiver ("LeonidaVI …") if it's on the network: gets the phone's sound in Leonida mode. */
    @Volatile var leonidaSpeaker: AirPlayDevice? = null
    val leonidaStatus = MutableStateFlow("")

    private var pollJob: Job? = null
    private var photos: List<Uri> = emptyList()
    private var photoIndex = 0

    /** A file shared into the app from the gallery, cast as soon as a device is picked. */
    var pendingShare: Uri? = null

    fun select(d: AirPlayDevice) {
        if (device?.key == d.key) { device = d; return }
        if (mode.value != Mode.LEONIDA) stopAll() // keep streaming to the game while picking a device
        video?.close()
        device = d
        video = if (d.airplayPort != null) AirPlayVideoClient(d) else null
        needsPairing.value = false
        status.value = "Ready"
    }

    fun report(e: Throwable) {
        Log.w("Cast", "error", e)
        if (e is NeedsPairingException) needsPairing.value = true
        status.value = e.message ?: e.javaClass.simpleName
    }

    // ---------- video / audio by URL ----------

    fun castUri(uri: Uri) {
        val d = device ?: return
        val type = App.instance.contentResolver.getType(uri) ?: ""
        when {
            type.startsWith("image/") -> showPhotos(listOf(uri))
            d.airplayPort != null -> playUrl(App.mediaServer.publish(uri))
            type.startsWith("audio/") && d.raopPort != null -> CastService.startFileAudio(App.instance, uri)
            else -> status.value = "${d.name} can only play audio"
        }
    }

    fun playUrl(url: String) {
        val v = video ?: run { status.value = "This device can't play video"; return }
        scope.launch {
            try {
                stopService()
                status.value = "Starting on ${v.device.name}…"
                v.play(url)
                mode.value = Mode.VIDEO
                status.value = "Playing on ${v.device.name}"
                startPolling()
            } catch (e: Exception) { report(e) }
        }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var misses = 0
            while (isActive) {
                delay(1000)
                val info = runCatching { video?.playbackInfo() }.getOrNull()
                playback.value = info
                if (info == null || info.duration <= 0) {
                    if (++misses > 20 && mode.value == Mode.VIDEO) { status.value = "Playback ended"; break }
                } else misses = 0
            }
        }
    }

    fun togglePause() = scope.launch {
        val v = video ?: return@launch
        runCatching {
            if ((playback.value?.rate ?: 1.0) > 0) v.pause() else v.resume()
        }.onFailure { report(it) }
    }

    fun seek(seconds: Double) = scope.launch { runCatching { video?.seek(seconds) }.onFailure { report(it) } }

    // ---------- photos ----------

    fun showPhotos(list: List<Uri>) {
        if (list.isEmpty()) return
        photos = list; photoIndex = 0
        sendPhoto()
    }

    fun nextPhoto() { if (photos.isNotEmpty()) { photoIndex = (photoIndex + 1) % photos.size; sendPhoto() } }
    fun prevPhoto() { if (photos.isNotEmpty()) { photoIndex = (photoIndex - 1 + photos.size) % photos.size; sendPhoto() } }
    val photoCount get() = photos.size

    private fun sendPhoto() {
        val v = video ?: run { status.value = "This device can't show photos"; return }
        val uri = photos[photoIndex]
        scope.launch {
            try {
                stopService()
                status.value = "Sending photo ${photoIndex + 1} of ${photos.size}…"
                val src = ImageDecoder.createSource(App.instance.contentResolver, uri)
                val bmp = ImageDecoder.decodeBitmap(src) { dec, info, _ ->
                    val w = info.size.width; val h = info.size.height
                    val scale = minOf(1.0, 1920.0 / maxOf(w, h))
                    dec.setTargetSize(maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()))
                    dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                val jpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }.toByteArray()
                v.showPhoto(jpeg)
                mode.value = Mode.PHOTOS
                status.value = "Showing photo ${photoIndex + 1} of ${photos.size}"
            } catch (e: Exception) { report(e) }
        }
    }

    // ---------- pairing ----------

    fun beginPairing(onPinShown: (ProtocolConnection) -> Unit) {
        val d = device ?: return
        scope.launch {
            try {
                val client = video ?: AirPlayVideoClient(d)
                status.value = "Asking ${d.name} to show a PIN…"
                val c = client.beginPairing()
                status.value = "Enter the PIN shown on ${d.name}"
                onPinShown(c)
            } catch (e: Exception) { report(e) }
        }
    }

    fun finishPairing(c: ProtocolConnection, pin: String) {
        val d = device ?: return
        scope.launch {
            try {
                status.value = "Pairing…"
                (video ?: AirPlayVideoClient(d)).finishPairing(c, pin)
                needsPairing.value = false
                status.value = "Paired with ${d.name} ✓"
            } catch (e: Exception) { report(e) }
        }
    }

    // ---------- stop ----------

    private fun stopService() {
        if (mode.value == Mode.MIRROR || mode.value == Mode.SYSTEM_AUDIO || mode.value == Mode.FILE_AUDIO || mode.value == Mode.LEONIDA) {
            App.instance.startService(Intent(App.instance, CastService::class.java).setAction(CastService.ACTION_STOP))
        }
    }

    fun stopLeonida() {
        App.instance.startService(Intent(App.instance, CastService::class.java).setAction(CastService.ACTION_STOP))
    }

    fun stopAll() {
        pollJob?.cancel()
        playback.value = null
        stopService()
        val v = video
        scope.launch { runCatching { v?.stop() } }
        mode.value = Mode.NONE
        status.value = "Stopped"
    }
}
