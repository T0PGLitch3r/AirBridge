package com.t0pglitch3r.airbridge.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.t0pglitch3r.airbridge.R
import com.t0pglitch3r.airbridge.service.CastController
import com.t0pglitch3r.airbridge.service.CastController.Mode
import com.t0pglitch3r.airbridge.service.CastService
import kotlinx.coroutines.launch

class DeviceActivity : AppCompatActivity() {

    private var projectionAction = CastService.ACTION_MIRROR
    private var userSeeking = false

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::cast) }
    private val pickAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::cast) }
    private val pickPhotos = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach(::keepAccess)
            CastController.showPhotos(uris)
            findViewById<View>(R.id.photoNav).visibility = if (uris.size > 1) View.VISIBLE else View.GONE
        }
    }

    private val projectionConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            CastService.startProjection(this, projectionAction, r.resultCode, data)
        } else CastController.status.value = "Screen capture permission was declined"
    }

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestProjection(CastService.ACTION_SYSTEM_AUDIO)
        else CastController.status.value = "Audio capture needs the \"record audio\" permission"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_device)
        val d = CastController.device ?: return finish()

        findViewById<TextView>(R.id.deviceName).text = d.name
        findViewById<TextView>(R.id.deviceInfo).text = d.summary()

        val canVideo = d.airplayPort != null
        val canRaop = d.raopPort != null
        btn(R.id.btnMirror).apply { isEnabled = canVideo; setOnClickListener { requestProjection(CastService.ACTION_MIRROR) } }
        btn(R.id.btnVideo).apply { isEnabled = canVideo; setOnClickListener { pickVideo.launch(arrayOf("video/*")) } }
        btn(R.id.btnUrl).apply { isEnabled = canVideo; setOnClickListener { askForUrl() } }
        btn(R.id.btnAudio).setOnClickListener { pickAudio.launch(arrayOf("audio/*")) }
        btn(R.id.btnSystemAudio).apply {
            isEnabled = canRaop
            setOnClickListener {
                if (ContextCompat.checkSelfPermission(this@DeviceActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                    requestProjection(CastService.ACTION_SYSTEM_AUDIO)
                else micPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        btn(R.id.btnPhotos).apply { isEnabled = canVideo; setOnClickListener { pickPhotos.launch(arrayOf("image/*")) } }
        // Audio-only receivers (speakers, LeonidaVI): hide what they can't do instead of showing it greyed out
        if (!canVideo) for (id in listOf(R.id.btnMirror, R.id.btnVideo, R.id.btnUrl, R.id.btnPhotos, R.id.photoNav, R.id.playback))
            findViewById<View>(id).visibility = View.GONE
        if (!canRaop) btn(R.id.btnSystemAudio).visibility = View.GONE
        btn(R.id.btnPrevPhoto).setOnClickListener { CastController.prevPhoto() }
        btn(R.id.btnNextPhoto).setOnClickListener { CastController.nextPhoto() }
        btn(R.id.btnPlayPause).setOnClickListener { CastController.togglePause() }
        btn(R.id.btnStopPlayback).setOnClickListener { CastController.stopAll() }
        btn(R.id.btnStopAll).setOnClickListener {
            CastController.stopAll()
            findViewById<View>(R.id.photoNav).visibility = View.GONE
        }
        btn(R.id.btnPair).setOnClickListener { pair() }

        val seek = findViewById<SeekBar>(R.id.seek)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(s: SeekBar) { userSeeking = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                userSeeking = false
                CastController.seek(s.progress.toDouble())
            }
        })

        findViewById<SeekBar>(R.id.volume).apply {
            progress = CastController.volume
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {
                    CastController.volume = s.progress
                    CastController.scope.launch { CastService.current?.setVolume(s.progress) }
                }
            })
        }

        findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchMute).apply {
            isChecked = CastController.mutePhone
            isEnabled = canRaop
            if (!canRaop) visibility = View.GONE
            setOnCheckedChangeListener { _, on -> CastController.mutePhone = on }
        }

        observe()

        CastController.pendingShare?.let {
            CastController.pendingShare = null
            cast(it)
        }
    }

    private fun btn(id: Int) = findViewById<MaterialButton>(id)

    private fun observe() {
        val status = findViewById<TextView>(R.id.status)
        val playbackBox = findViewById<View>(R.id.playback)
        val volumeBox = findViewById<View>(R.id.volumeBox)
        val seek = findViewById<SeekBar>(R.id.seek)
        val time = findViewById<TextView>(R.id.time)
        val playPause = btn(R.id.btnPlayPause)
        val pairBtn = btn(R.id.btnPair)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { CastController.status.collect { status.text = it } }
                launch {
                    CastController.needsPairing.collect {
                        pairBtn.text = if (it) "⚠ Pair with this device (PIN required)" else "Pair with this device (PIN)"
                    }
                }
                launch {
                    CastController.mode.collect { m ->
                        playbackBox.visibility = if (m == Mode.VIDEO) View.VISIBLE else View.GONE
                        volumeBox.visibility = if (m == Mode.SYSTEM_AUDIO || m == Mode.FILE_AUDIO) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    CastController.playback.collect { p ->
                        if (p == null || p.duration <= 0) return@collect
                        if (!userSeeking) {
                            seek.max = p.duration.toInt()
                            seek.progress = p.position.toInt()
                        }
                        time.text = "${fmt(p.position)} / ${fmt(p.duration)}"
                        playPause.text = if (p.rate > 0) "Pause" else "Play"
                    }
                }
            }
        }
    }

    private fun fmt(s: Double): String {
        val t = s.toInt()
        return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
    }

    private fun keepAccess(uri: Uri) {
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private fun cast(uri: Uri) {
        keepAccess(uri)
        CastController.castUri(uri)
    }

    private fun requestProjection(action: String) {
        projectionAction = action
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projectionConsent.launch(mpm.createScreenCaptureIntent())
    }

    private fun askForUrl() {
        val input = EditText(this).apply {
            hint = "https://…/video.mp4 or .m3u8"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Cast a video link")
            .setMessage("Direct links to MP4, MOV or HLS (.m3u8) streams work best.")
            .setView(input)
            .setPositiveButton("Cast") { _, _ ->
                val url = input.text.toString().trim()
                if (url.startsWith("http")) CastController.playUrl(url)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pair() {
        CastController.beginPairing { conn ->
            runOnUiThread {
                val input = EditText(this).apply {
                    hint = "PIN"
                    inputType = InputType.TYPE_CLASS_NUMBER
                }
                MaterialAlertDialogBuilder(this)
                    .setTitle("Enter the PIN on your TV")
                    .setView(input)
                    .setCancelable(false)
                    .setPositiveButton("Pair") { _, _ -> CastController.finishPairing(conn, input.text.toString()) }
                    .setNegativeButton("Cancel") { _, _ -> conn.close(); CastController.status.value = "Pairing cancelled" }
                    .show()
            }
        }
    }
}
