package com.ahugovelez.grabarvideo15s

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val permRequestCode = 2001

    private lateinit var tvIpUrl: TextView
    private lateinit var tvStatus: TextView
    private lateinit var spResolution: Spinner
    private lateinit var spFps: Spinner
    private lateinit var spIso: Spinner

    private lateinit var cbManualIso: CheckBox
    private lateinit var tvManualIsoLabel: TextView
    private lateinit var sbManualIso: SeekBar

    private lateinit var cbManualExposure: CheckBox
    private lateinit var tvManualExposureLabel: TextView
    private lateinit var sbManualExposure: SeekBar

    private lateinit var cbManualFrameDuration: CheckBox
    private lateinit var tvManualFrameDurationLabel: TextView
    private lateinit var sbManualFrameDuration: SeekBar

    private lateinit var tvExposureLabel: TextView
    private lateinit var sbExposure: SeekBar
    private lateinit var tvQualityLabel: TextView
    private lateinit var sbQuality: SeekBar

    private val uiHandler = Handler(Looper.getMainLooper())
    private var resolutionOptions = listOf(
        Pair(1280, 720),
        Pair(854, 480),
        Pair(640, 480),
        Pair(1920, 1080)
    )
    private val fpsOptions = listOf(15, 24, 30)
    private var isoOptions = listOf("auto", "100", "200", "400", "800", "1600")

    private var minIso = 100
    private var maxIso = 1600
    private var minExpMs = 0.1f
    private var maxExpMs = 200.0f
    private var minFdMs = 16.6f
    private var maxFdMs = 500.0f

    private var minExp = -12
    private var maxExp = 12

    private val statusRefresher = object : Runnable {
        override fun run() {
            tvIpUrl.text = "Stream JPG: ${CameraRecorderService.currentIpUrl.get()}"
            tvStatus.text = "Estado: ${CameraRecorderService.currentStatusText.get()}"
            uiHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvIpUrl = findViewById(R.id.tvIpUrl)
        tvStatus = findViewById(R.id.tvStatus)
        spResolution = findViewById(R.id.spResolution)
        spFps = findViewById(R.id.spFps)
        spIso = findViewById(R.id.spIso)

        cbManualIso = findViewById(R.id.cbManualIso)
        tvManualIsoLabel = findViewById(R.id.tvManualIsoLabel)
        sbManualIso = findViewById(R.id.sbManualIso)

        cbManualExposure = findViewById(R.id.cbManualExposure)
        tvManualExposureLabel = findViewById(R.id.tvManualExposureLabel)
        sbManualExposure = findViewById(R.id.sbManualExposure)

        cbManualFrameDuration = findViewById(R.id.cbManualFrameDuration)
        tvManualFrameDurationLabel = findViewById(R.id.tvManualFrameDurationLabel)
        sbManualFrameDuration = findViewById(R.id.sbManualFrameDuration)

        tvExposureLabel = findViewById(R.id.tvExposureLabel)
        sbExposure = findViewById(R.id.sbExposure)
        tvQualityLabel = findViewById(R.id.tvQualityLabel)
        sbQuality = findViewById(R.id.sbQuality)

        val btnStart: Button = findViewById(R.id.btnStart)
        val btnStop: Button = findViewById(R.id.btnStop)
        val btnApply: Button = findViewById(R.id.btnApply)
        val btnBattery: Button = findViewById(R.id.btnBattery)

        setupControls()

        btnStart.setOnClickListener {
            if (hasAllPermissions()) {
                CameraRecorderService.startService(this)
                uiHandler.postDelayed({ refreshHardwareLists() }, 1200)
            } else {
                requestAllPermissions()
            }
        }

        btnStop.setOnClickListener {
            CameraRecorderService.stopService(this)
        }

        btnApply.setOnClickListener {
            saveCurrentControls()
            CameraRecorderService.restartCameraPipeline(this)
            Toast.makeText(this, "Parámetros guardados y aplicados", Toast.LENGTH_SHORT).show()
        }

        btnBattery.setOnClickListener {
            requestBatteryOptimizationExemption()
        }

        requestBatteryOptimizationExemption()
        if (hasAllPermissions()) {
            if (PrefsManager.isServiceEnabled(this)) {
                CameraRecorderService.startService(this)
                uiHandler.postDelayed({ refreshHardwareLists() }, 1200)
            }
        } else {
            requestAllPermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshHardwareLists()
        uiHandler.post(statusRefresher)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(statusRefresher)
    }

    private fun setupControls() {
        val resLabels = resolutionOptions.map { "${it.first}x${it.second}" }
        spResolution.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, resLabels)
        val savedW = PrefsManager.getWidth(this)
        val savedH = PrefsManager.getHeight(this)
        val resIdx = resolutionOptions.indexOfFirst { it.first == savedW && it.second == savedH }.coerceAtLeast(0)
        spResolution.setSelection(resIdx)

        val fpsLabels = fpsOptions.map { "$it FPS" }
        spFps.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, fpsLabels)
        val savedFps = PrefsManager.getFps(this)
        val fpsIdx = fpsOptions.indexOf(savedFps).coerceAtLeast(0)
        spFps.setSelection(fpsIdx)

        spIso.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, isoOptions)
        val savedIso = PrefsManager.getIso(this)
        val isoIdx = isoOptions.indexOf(savedIso).coerceAtLeast(0)
        spIso.setSelection(isoIdx)

        // 1. ISO Manual
        cbManualIso.isChecked = PrefsManager.isManualIsoEnabled(this)
        val savedIsoVal = PrefsManager.getManualIsoValue(this).coerceIn(minIso, maxIso)
        sbManualIso.max = (maxIso - minIso).coerceAtLeast(1)
        sbManualIso.progress = savedIsoVal - minIso
        tvManualIsoLabel.text = "ISO Manual: $savedIsoVal (Rango $minIso-$maxIso)"

        sbManualIso.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val isoVal = minIso + progress
                tvManualIsoLabel.text = "ISO Manual: $isoVal (Rango $minIso-$maxIso)"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // 2. Exposición Manual (ms)
        cbManualExposure.isChecked = PrefsManager.isManualExposureEnabled(this)
        val savedExpMs = PrefsManager.getManualExposureMs(this).coerceIn(minExpMs, maxExpMs)
        sbManualExposure.max = 2000
        sbManualExposure.progress = msToProgress(savedExpMs, minExpMs, maxExpMs, 2000)
        tvManualExposureLabel.text = "Exposición: ${String.format("%.2f", savedExpMs)} ms"

        sbManualExposure.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val expMs = progressToMs(progress, minExpMs, maxExpMs, 2000)
                tvManualExposureLabel.text = "Exposición: ${String.format("%.2f", expMs)} ms"
                enforceFrameDurationConstraintUi()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // 3. Frame Duration Manual (ms)
        cbManualFrameDuration.isChecked = PrefsManager.isManualFrameDurationEnabled(this)
        val savedFdMs = PrefsManager.getManualFrameDurationMs(this).coerceIn(minFdMs, maxFdMs)
        sbManualFrameDuration.max = 5000
        sbManualFrameDuration.progress = msToProgress(savedFdMs, minFdMs, maxFdMs, 5000)
        updateFrameDurationLabel(savedFdMs)

        sbManualFrameDuration.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val fdMs = progressToMs(progress, minFdMs, maxFdMs, 5000)
                updateFrameDurationLabel(fdMs)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val savedExp = PrefsManager.getExposureStep(this)
        sbExposure.max = maxExp - minExp
        sbExposure.progress = (savedExp - minExp).coerceIn(0, sbExposure.max)
        tvExposureLabel.text = "Apertura / Compensación EV: $savedExp"

        sbExposure.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val ev = minExp + progress
                tvExposureLabel.text = "Apertura / Compensación EV: $ev"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val savedQual = PrefsManager.getQualityPercent(this)
        sbQuality.progress = savedQual
        updateQualityLabel(savedQual)

        sbQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val p = progress.coerceAtLeast(1)
                updateQualityLabel(p)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun enforceFrameDurationConstraintUi() {
        if (!cbManualExposure.isChecked || !cbManualFrameDuration.isChecked) return
        val expMs = progressToMs(sbManualExposure.progress, minExpMs, maxExpMs, 2000)
        val fdMs = progressToMs(sbManualFrameDuration.progress, minFdMs, maxFdMs, 5000)
        if (fdMs < expMs + 0.5f) {
            val adjustedFd = (expMs + 0.5f).coerceIn(minFdMs, maxFdMs)
            sbManualFrameDuration.progress = msToProgress(adjustedFd, minFdMs, maxFdMs, 5000)
            updateFrameDurationLabel(adjustedFd)
        }
    }

    private fun updateFrameDurationLabel(fdMs: Float) {
        val safeFd = fdMs.coerceAtLeast(0.5f)
        val maxFps = (1000.0 / safeFd).coerceAtLeast(0.1)
        tvManualFrameDurationLabel.text =
            "Frame Duration: ${String.format("%.1f", safeFd)} ms (~${String.format("%.1f", maxFps)} FPS máx)"
    }

    private fun progressToMs(progress: Int, minMs: Float, maxMs: Float, maxSteps: Int): Float {
        if (maxSteps <= 0 || maxMs <= minMs) return minMs
        val ratio = (progress.toFloat() / maxSteps.toFloat()).coerceIn(0f, 1f)
        return minMs + (maxMs - minMs) * ratio
    }

    private fun msToProgress(ms: Float, minMs: Float, maxMs: Float, maxSteps: Int): Int {
        if (maxSteps <= 0 || maxMs <= minMs) return 0
        val ratio = ((ms - minMs) / (maxMs - minMs)).coerceIn(0f, 1f)
        return (ratio * maxSteps).toInt().coerceIn(0, maxSteps)
    }

    private fun refreshHardwareLists() {
        val hwSizes = CameraRecorderService.supportedSizesCache.get()
        if (!hwSizes.isNullOrEmpty()) {
            val filtered = hwSizes.filter { it.first >= 320 }.distinct()
            if (filtered.isNotEmpty()) {
                resolutionOptions = filtered
                val labels = resolutionOptions.map { "${it.first}x${it.second}" }
                spResolution.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
                val savedW = PrefsManager.getWidth(this)
                val savedH = PrefsManager.getHeight(this)
                val idx = resolutionOptions.indexOfFirst { it.first == savedW && it.second == savedH }.coerceAtLeast(0)
                spResolution.setSelection(idx)
            }
        }

        val hwIso = CameraRecorderService.supportedIsoCache.get()
        if (!hwIso.isNullOrEmpty()) {
            isoOptions = hwIso
            spIso.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, isoOptions)
            val savedIso = PrefsManager.getIso(this)
            val idx = isoOptions.indexOf(savedIso).coerceAtLeast(0)
            spIso.setSelection(idx)
        }

        val isoRange = CameraRecorderService.isoRangeCache.get()
        if (isoRange != null && isoRange.second > isoRange.first) {
            minIso = isoRange.first
            maxIso = isoRange.second
            val savedIsoVal = PrefsManager.getManualIsoValue(this).coerceIn(minIso, maxIso)
            sbManualIso.max = (maxIso - minIso).coerceAtLeast(1)
            sbManualIso.progress = savedIsoVal - minIso
            tvManualIsoLabel.text = "ISO Manual: $savedIsoVal (Rango $minIso-$maxIso)"
        }

        val expMsRange = CameraRecorderService.exposureMsRangeCache.get()
        if (expMsRange != null && expMsRange.second > expMsRange.first) {
            minExpMs = expMsRange.first
            maxExpMs = expMsRange.second
            val savedExpMs = PrefsManager.getManualExposureMs(this).coerceIn(minExpMs, maxExpMs)
            sbManualExposure.progress = msToProgress(savedExpMs, minExpMs, maxExpMs, 2000)
            tvManualExposureLabel.text = "Exposición: ${String.format("%.2f", savedExpMs)} ms"
        }

        val fdMsRange = CameraRecorderService.frameDurationMsRangeCache.get()
        if (fdMsRange != null && fdMsRange.second > fdMsRange.first) {
            minFdMs = fdMsRange.first
            maxFdMs = fdMsRange.second
            val savedFdMs = PrefsManager.getManualFrameDurationMs(this).coerceIn(minFdMs, maxFdMs)
            sbManualFrameDuration.progress = msToProgress(savedFdMs, minFdMs, maxFdMs, 5000)
            updateFrameDurationLabel(savedFdMs)
        }

        val expRange = CameraRecorderService.exposureRangeCache.get()
        if (expRange != null && expRange.second > expRange.first) {
            minExp = expRange.first
            maxExp = expRange.second
            val savedExp = PrefsManager.getExposureStep(this).coerceIn(minExp, maxExp)
            sbExposure.max = maxExp - minExp
            sbExposure.progress = savedExp - minExp
            tvExposureLabel.text = "Apertura / Compensación EV: $savedExp"
        }
    }

    private fun updateQualityLabel(percent: Int) {
        val bps = PrefsManager.computeSafeVideoBitrate(percent)
        val mbps = String.format("%.1f", bps / 1_000_000.0)
        val approxMb15s = String.format("%.1f", (bps * 15.0) / (8.0 * 1024.0 * 1024.0))
        tvQualityLabel.text = "Calidad: $percent% ($mbps Mbps -> ~$approxMb15s MB/15s, objetivo <= 5 MB)"
    }

    private fun saveCurrentControls() {
        val chosenRes = resolutionOptions.getOrElse(spResolution.selectedItemPosition) { Pair(1280, 720) }
        val chosenFps = fpsOptions.getOrElse(spFps.selectedItemPosition) { 24 }
        val chosenIso = isoOptions.getOrElse(spIso.selectedItemPosition) { "auto" }

        val manualIsoOn = cbManualIso.isChecked
        val manualIsoVal = (minIso + sbManualIso.progress).coerceIn(minIso, maxIso)

        val manualExpOn = cbManualExposure.isChecked
        var manualExpMs = progressToMs(sbManualExposure.progress, minExpMs, maxExpMs, 2000)

        val manualFdOn = cbManualFrameDuration.isChecked
        var manualFdMs = progressToMs(sbManualFrameDuration.progress, minFdMs, maxFdMs, 5000)

        if (manualExpOn && manualFdOn && manualFdMs < manualExpMs + 0.5f) {
            manualFdMs = (manualExpMs + 0.5f).coerceIn(minFdMs, maxFdMs)
            if (manualExpMs > manualFdMs) {
                manualExpMs = manualFdMs
            }
        }

        val chosenEv = minExp + sbExposure.progress
        val chosenQuality = sbQuality.progress.coerceAtLeast(1)

        PrefsManager.saveSettings(
            this,
            chosenRes.first,
            chosenRes.second,
            chosenFps,
            chosenIso,
            chosenEv,
            chosenQuality,
            manualIsoOn,
            manualIsoVal,
            manualExpOn,
            manualExpMs,
            manualFdOn,
            manualFdMs
        )
    }

    private fun hasAllPermissions(): Boolean {
        val perms = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
        return perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestAllPermissions() {
        val perms = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
        ActivityCompat.requestPermissions(this, perms, permRequestCode)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permRequestCode) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                CameraRecorderService.startService(this)
                uiHandler.postDelayed({ refreshHardwareLists() }, 1200)
            } else {
                Toast.makeText(this, "Se requieren permisos de cámara, audio y almacenamiento", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                }
            }
        }
    }
}
