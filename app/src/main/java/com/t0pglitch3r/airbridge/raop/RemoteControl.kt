package com.t0pglitch3r.airbridge.raop

import android.media.AudioManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.t0pglitch3r.airbridge.App

/**
 * The AirPlay "remote" (DACP) side of the phone: AirPlay speakers send play / pause / next back to the sender.
 * LeonidaMenu does this (Radio Menu > AirPlay: auto pause): switching away from the AirPlay station sends "pause",
 * coming back sends "play" / "playpause". The speaker finds us as iTunes_Ctrl_<DACP-ID>._dacp._tcp and calls
 * GET /ctrl-int/1/<command> on AirBridge's HTTP port with our Active-Remote value.
 */
object RemoteControl {
    val dacpId: String get() = App.deviceId.replace(":", "") + "0000"
    const val ACTIVE_REMOTE = "1234567890"

    @Volatile var pausedByRemote = false
        private set
    /** AirBridge's own file playback (RAOP) waits while this is true. */
    @Volatile var filePaused = false

    private var registered: NsdManager.RegistrationListener? = null

    /** Announce the remote-control service on the network (once; it stays while the app runs). */
    @Synchronized
    fun advertise() {
        if (registered != null) return
        val nsd = App.instance.getSystemService(NsdManager::class.java)
        val info = NsdServiceInfo().apply {
            serviceName = "iTunes_Ctrl_$dacpId"
            serviceType = "_dacp._tcp"
            port = App.mediaServer.port
            setAttribute("txtvers", "1")
            setAttribute("Ver", "131075")
            setAttribute("DbId", dacpId)
            setAttribute("OSsi", "0x1F5")
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) { Log.i(TAG, "remote control as ${i.serviceName}") }
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Log.w(TAG, "register failed $code"); registered = null }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        registered = l
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { registered = null }
    }

    /** @return false if the command isn't for us (wrong Active-Remote). */
    fun handle(command: String, activeRemote: String?): Boolean {
        if (activeRemote != null && activeRemote != ACTIVE_REMOTE) return false
        Log.i(TAG, "remote: $command")
        when (command) {
            "pause", "stop" -> pause()
            "play" -> play()
            "playpause" -> if (pausedByRemote || filePaused) play() else pause()
            "nextitem" -> key(KeyEvent.KEYCODE_MEDIA_NEXT)
            "previtem" -> key(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
        return true
    }

    private fun pause() {
        pausedByRemote = true
        filePaused = true
        key(KeyEvent.KEYCODE_MEDIA_PAUSE) // Spotify, YouTube, any app with a media session
    }

    private fun play() {
        pausedByRemote = false
        filePaused = false
        key(KeyEvent.KEYCODE_MEDIA_PLAY)
    }

    private fun key(code: Int) {
        val am = App.instance.getSystemService(AudioManager::class.java)
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }

    private const val TAG = "Remote"
}
