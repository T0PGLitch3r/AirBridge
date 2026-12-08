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
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.t0pglitch3r.airbridge.service.CastService
import com.t0pglitch3r.airbridge.leonida.LeonidaWebService
import com.t0pglitch3r.airbridge.leonida.Ps5Ftp
import com.t0pglitch3r.airbridge.leonida.PhoneControl
import kotlinx.coroutines.launch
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

    private val leonidaConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) CastService.startProjection(this, CastService.ACTION_LEONIDA, r.resultCode, data)
    }

    // Sound goes to LeonidaMenu's AirPlay receiver, which needs the record-audio permission; the picture works either way.
    private val micForLeonida = registerForActivityResult(ActivityResultContracts.RequestPermission()) { askLeonidaCapture() }

    private val saveCfg = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.openOutputStream(uri)?.use { it.write(LeonidaWebService.config(this).toByteArray()) }
        }.onSuccess { toast("Saved. Copy it to the PS5 as /data/leonida/webrender.cfg") }
            .onFailure { toast("Could not save: ${it.message}") }
    }

    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show()

    private fun sendCfgToPs5() {
        val prefs = getSharedPreferences("airbridge", MODE_PRIVATE)
        val box = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(48, 16, 48, 0) }
        val ip = android.widget.EditText(this).apply { hint = "PS5 IP address, e.g. 192.168.1.50"; setText(prefs.getString("ps5_ip", "")); inputType = android.text.InputType.TYPE_CLASS_PHONE }
        val port = android.widget.EditText(this).apply { hint = "FTP port"; setText(prefs.getInt("ps5_ftp_port", 2121).toString()); inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        box.addView(ip); box.addView(port)
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Send webrender.cfg to the PS5")
            .setMessage("Uses the PS5's FTP server (the one you copy MP3s with). The file goes to /data/leonida/webrender.cfg. Restart the game afterwards.")
            .setView(box)
            .setPositiveButton("Send") { _, _ ->
                val host = ip.text.toString().trim()
                val p = port.text.toString().toIntOrNull() ?: 2121
                prefs.edit().putString("ps5_ip", host).putInt("ps5_ftp_port", p).apply()
                val data = LeonidaWebService.config(this).toByteArray()
                CastController.scope.launch {
                    val r = runCatching { Ps5Ftp.put(host, p, "/data/leonida/webrender.cfg", data) }
                    runOnUiThread {
                        toast(r.fold({ "Sent. Restart the game and send the Leonida loader." }, { "Could not send: ${it.message}" }))
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askLeonidaCapture() {
        leonidaConsent.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }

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
            CastController.leonidaSpeaker = devices.firstOrNull { it.name.startsWith("LeonidaVI", ignoreCase = true) && it.raopPort != null }
            adapter.items = devices
            empty.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
            subtitle.text = if (devices.isEmpty()) "Looking for AirPlay devices on your Wi-Fi…"
            else "Pick a device to cast to"
        }
        list.postDelayed({
            if (adapter.items.isEmpty()) empty.visibility = View.VISIBLE
            progress.visibility = View.GONE
        }, 8000)

        val leonidaBtn = findViewById<MaterialButton>(R.id.btnLeonida)
        val leonidaStatus = findViewById<TextView>(R.id.leonidaStatus)
        val leonidaHint = leonidaStatus.text
        val muteSwitch = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchMuteLeonida)
        muteSwitch.isChecked = CastController.mutePhone
        muteSwitch.setOnCheckedChangeListener { _, on -> CastController.mutePhone = on }
        leonidaBtn.setOnClickListener {
            if (CastController.mode.value == CastController.Mode.LEONIDA) CastController.stopLeonida()
            else if (CastController.leonidaSpeaker != null &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) micForLeonida.launch(Manifest.permission.RECORD_AUDIO)
            else askLeonidaCapture()
        }
        getSharedPreferences("airbridge", MODE_PRIVATE).let { prefs ->
            // you asked for the whole in-game screen: start from Stretch once (you can still change it)
            if (!prefs.getBoolean("fit_reset_v2", false)) {
                PhoneControl.fit = PhoneControl.Fit.STRETCH
                prefs.edit().putBoolean("fit_reset_v2", true).apply()
            }
        }
        val fitBtn = findViewById<MaterialButton>(R.id.btnFit)
        fun showFit() { fitBtn.text = "Picture: ${PhoneControl.fit.label}" }
        showFit()
        fitBtn.setOnClickListener {
            val all = PhoneControl.Fit.values()
            PhoneControl.fit = all[(PhoneControl.fit.ordinal + 1) % all.size]
            showFit()
        }
        findViewById<MaterialButton>(R.id.btnControl).setOnClickListener {
            if (PhoneControl.available) toast("Game control is on. In the game: tap and drag on the picture, scroll with the stick, Back = phone back, Home = leave")
            else com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("Control this phone from the game")
                .setMessage("Android only lets an app tap and type on your phone through an accessibility service, so you switch it on once:\n\n" +
                        "1. Tap Open settings, find \"AirBridge game control\" (under Downloaded apps) and turn it on.\n" +
                        "2. If Android says it's a restricted setting: open AirBridge's App info, tap ⋮ (top right) > Allow restricted settings, then try again.\n\n" +
                        "It only acts on what you do in the game.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNeutralButton("App info") { _, _ ->
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", packageName, null)))
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchCompat).apply {
            isChecked = PhoneControl.compatPicture
            setOnCheckedChangeListener { _, on -> PhoneControl.compatPicture = on }
        }

        val serverBtn = findViewById<MaterialButton>(R.id.btnServer)
        val serverInfo = findViewById<TextView>(R.id.serverInfo)
        val serverHint = serverInfo.text
        serverBtn.setOnClickListener {
            if (LeonidaWebService.running.value) LeonidaWebService.stop(this) else LeonidaWebService.start(this)
        }
        findViewById<MaterialButton>(R.id.btnSendCfg).setOnClickListener { sendCfgToPs5() }
        findViewById<MaterialButton>(R.id.btnSaveCfg).setOnClickListener { saveCfg.launch("webrender.cfg") }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    LeonidaWebService.running.collect { on -> serverBtn.text = if (on) "Stop the web server" else "Start the web server" }
                }
                launch {
                    LeonidaWebService.status.collect { st ->
                        serverInfo.text = if (st.isEmpty()) serverHint
                        else "$st\nThis phone: ${com.t0pglitch3r.airbridge.App.localIpv4()}:${LeonidaWebService.PORT}"
                    }
                }
                launch {
                    CastController.mode.collect { m ->
                        leonidaBtn.text = if (m == CastController.Mode.LEONIDA) "Stop streaming to the game" else "Stream to the in-game phone"
                    }
                }
                launch {
                    CastController.leonidaStatus.collect { leonidaStatus.text = it.ifEmpty { leonidaHint } }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        handleShare(intent)
        showLastCrash()
    }

    private fun showLastCrash() {
        val report = com.t0pglitch3r.airbridge.CrashLog.take(this) ?: return
        val view = TextView(this).apply {
            text = report; textSize = 11f; setTextIsSelectable(true); setPadding(48, 24, 48, 0)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("AirBridge crashed last time")
            .setMessage("Copy this and send it to whoever is fixing the app:")
            .setView(android.widget.ScrollView(this).apply { addView(view) })
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("AirBridge crash", report))
                toast("Copied")
            }
            .setNegativeButton("Close", null)
            .show()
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

    override fun onResume() {
        super.onResume()
        findViewById<MaterialButton>(R.id.btnControl).text =
            if (PhoneControl.available) "Control the phone from the game: on ✓" else "Control the phone from the game: off (tap to set up)"
    }
    override fun onStop() { discovery.stop(); super.onStop() }

    private fun open(d: AirPlayDevice) {
        CastController.select(d)
        startActivity(Intent(this, DeviceActivity::class.java))
    }
}
