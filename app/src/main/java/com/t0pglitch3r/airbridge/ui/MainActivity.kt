package com.t0pglitch3r.airbridge.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.t0pglitch3r.airbridge.R
import com.t0pglitch3r.airbridge.discovery.AirPlayDevice
import com.t0pglitch3r.airbridge.discovery.DeviceDiscovery
import com.t0pglitch3r.airbridge.service.CastController

class MainActivity : AppCompatActivity() {

    private lateinit var discovery: DeviceDiscovery
    private val adapter = DeviceAdapter { open(it) }

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val list = findViewById<RecyclerView>(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        val empty = findViewById<TextView>(R.id.empty)
        val subtitle = findViewById<TextView>(R.id.subtitle)
        val progress = findViewById<ProgressBar>(R.id.progress)

        discovery = DeviceDiscovery(this) { devices ->
            adapter.items = devices
            empty.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
            subtitle.text = if (devices.isEmpty()) "Looking for AirPlay devices on your Wi-Fi…"
            else "Pick a device to cast to"
        }
        list.postDelayed({
            if (adapter.items.isEmpty()) empty.visibility = View.VISIBLE
            progress.visibility = View.GONE
        }, 8000)

        if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        @Suppress("DEPRECATION")
        val uri = i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: return
        CastController.pendingShare = uri
        findViewById<TextView>(R.id.subtitle).text = "Pick a device to cast your shared file to"
    }

    override fun onStart() { super.onStart(); discovery.start() }
    override fun onStop() { discovery.stop(); super.onStop() }

    private fun open(d: AirPlayDevice) {
        CastController.select(d)
        startActivity(Intent(this, DeviceActivity::class.java))
    }
}
