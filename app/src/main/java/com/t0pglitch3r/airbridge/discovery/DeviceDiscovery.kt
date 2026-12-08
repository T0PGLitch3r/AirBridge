package com.t0pglitch3r.airbridge.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.ArrayDeque

/**
 * Finds AirPlay receivers with Android's built-in mDNS (NSD).
 * Resolves are serialised because older NsdManager versions only allow one at a time.
 */
class DeviceDiscovery(context: Context, private val onChange: (List<AirPlayDevice>) -> Unit) {

    private val nsd = context.getSystemService(NsdManager::class.java)
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private var lock: WifiManager.MulticastLock? = null
    private val main = Handler(Looper.getMainLooper())

    private val devices = LinkedHashMap<String, AirPlayDevice>()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()

    fun start() {
        lock = wifi.createMulticastLock("airbridge-mdns").apply { setReferenceCounted(false); acquire() }
        for (type in listOf(AIRPLAY, RAOP)) {
            val l = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "discovery failed $serviceType $errorCode")
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onServiceFound(info: NsdServiceInfo) {
                    main.post { enqueue(info) }
                }
                override fun onServiceLost(info: NsdServiceInfo) {
                    main.post {
                        val name = displayName(info)
                        val d = devices[name] ?: return@post
                        val updated = if (info.serviceType.contains("raop")) d.copy(raopPort = null) else d.copy(airplayPort = null)
                        if (updated.airplayPort == null && updated.raopPort == null) devices.remove(name) else devices[name] = updated
                        publish()
                    }
                }
            }
            listeners += l
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l)
        }
    }

    fun stop() {
        listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        listeners.clear()
        lock?.let { if (it.isHeld) it.release() }
    }

    private fun enqueue(info: NsdServiceInfo) {
        resolveQueue.add(info)
        pump()
    }

    @Suppress("DEPRECATION")
    private fun pump() {
        if (resolving) return
        val next = resolveQueue.poll() ?: return
        resolving = true
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                main.post {
                    resolving = false
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) resolveQueue.add(info)
                    main.postDelayed({ pump() }, 150)
                }
            }
            override fun onServiceResolved(info: NsdServiceInfo) {
                main.post {
                    resolving = false
                    merge(info)
                    pump()
                }
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun merge(info: NsdServiceInfo) {
        val host = info.host ?: return
        val txt = info.attributes.mapValues { (_, v) -> v?.toString(Charsets.UTF_8) ?: "" }
        val name = displayName(info)
        val isRaop = info.serviceType.contains("raop")
        val old = devices[name] ?: AirPlayDevice(name = name, host = host)
        devices[name] = if (isRaop) old.copy(raopPort = info.port, raopTxt = txt, host = old.host)
        else old.copy(airplayPort = info.port, airplayTxt = txt, host = host)
        publish()
    }

    private fun publish() = onChange(devices.values.sortedBy { it.name.lowercase() })

    companion object {
        private const val TAG = "Discovery"
        const val AIRPLAY = "_airplay._tcp"
        const val RAOP = "_raop._tcp"

        /** RAOP names look like "A1B2C3D4E5F6@Living Room"; strip the MAC prefix. */
        fun displayName(info: NsdServiceInfo): String {
            val n = info.serviceName.replace("\\032", " ")
            return if (info.serviceType.contains("raop") && n.contains('@')) n.substringAfter('@') else n
        }
    }
}
