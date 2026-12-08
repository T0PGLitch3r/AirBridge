package com.t0pglitch3r.airbridge

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.t0pglitch3r.airbridge.server.MediaServer
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        CrashLog.install(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Casting", NotificationManager.IMPORTANCE_LOW)
        )
    }

    companion object {
        const val CHANNEL_ID = "casting"
        lateinit var instance: App
            private set

        /** Small built-in web server the Apple TV pulls media / live streams from. */
        val mediaServer: MediaServer by lazy { MediaServer().also { it.start() } }

        /** A stable, random "device id" AirPlay receivers use to tell senders apart. */
        val deviceId: String by lazy {
            val prefs = instance.getSharedPreferences("airbridge", Context.MODE_PRIVATE)
            prefs.getString("device_id", null) ?: run {
                val b = ByteArray(6).also { SecureRandom().nextBytes(it) }
                b[0] = ((b[0].toInt() and 0xFE) or 0x02).toByte() // locally administered MAC
                val id = b.joinToString(":") { "%02X".format(it) }
                prefs.edit().putString("device_id", id).apply()
                id
            }
        }

        /** The phone's IPv4 address on the Wi-Fi network. */
        fun localIpv4(): String? {
            val cm = instance.getSystemService(ConnectivityManager::class.java)
            val net = cm.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            if (net != null && caps != null &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            ) {
                cm.getLinkProperties(net)?.linkAddresses
                    ?.map { it.address }
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                    ?.let { return it.hostAddress }
            }
            return NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        }
    }
}
