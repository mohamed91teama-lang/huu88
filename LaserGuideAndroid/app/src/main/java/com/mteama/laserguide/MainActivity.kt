package com.mteama.laserguide

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.mteama.laserguide.databinding.ActivityMainBinding
import com.mteama.laserguide.databinding.DialogPasswordBinding
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: LaserSettings
    private lateinit var processor: LaserProcessor
    private var otgCamera: OtgCameraManager? = null

    private var settingsVisible = false
    private var settingsUnlocked = false
    private var toneGen: ToneGenerator? = null
    private val processing = AtomicBoolean(false)
    private var ignoreSpinnerSelect = false
    private var lastCamStatus = "Waiting for CAMERA permission..."

    private val sliderLabels = mutableListOf<Pair<TextView, String>>()

    companion object {
        private const val REQ_CAMERA = 1001
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep screen ALWAYS ON (prevent phone from sleeping / locking)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (!OpenCVLoader.initDebug()) {
            Toast.makeText(this, "OpenCV failed to initialize", Toast.LENGTH_LONG).show()
        }

        settings = LaserSettings.load(this)
        processor = LaserProcessor(settings)
        toneGen = try {
            ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
        } catch (_: Exception) {
            null
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupControls()
        retranslate()
        showNoCamera("no_cam", lastCamStatus)

        // Android 9+ requires runtime CAMERA permission to open USB OTG (UVC) cameras
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startOtgCamera()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                REQ_CAMERA
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startOtgCamera()
            } else {
                lastCamStatus = "CAMERA permission denied"
                showNoCamera("no_cam", lastCamStatus)
                Toast.makeText(this, "لازم توافق على صلاحية الكاميرا لتشغيل OTG", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun startOtgCamera() {
        if (otgCamera != null) {
            otgCamera?.refresh()
            return
        }
        lastCamStatus = "Searching for OTG camera..."
        showNoCamera("no_cam", lastCamStatus)

        otgCamera = OtgCameraManager(
            context = this,
            onDevicesChanged = { devices ->
                runOnUiThread { populateCameraSpinner(devices.size) }
            },
            onFrameBgr = { bgr ->
                if (processing.compareAndSet(false, true)) {
                    try {
                        handleFrame(bgr)
                    } finally {
                        processing.set(false)
                    }
                }
            },
            onDisconnected = {
                runOnUiThread { showNoCamera("cam_disconnected", lastCamStatus) }
            },
            onStatus = { status ->
                lastCamStatus = status
                runOnUiThread {
                    if (otgCamera?.connectedDevices.isNullOrEmpty() || status.contains("error", true) || status.contains("denied", true)) {
                        showNoCamera("no_cam", status)
                    }
                    binding.tvInfo.text = "${t("waiting_cam")}\n$status"
                }
            }
        )
        otgCamera?.start()
    }

    override fun onResume() {
        super.onResume()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        otgCamera?.release()
        toneGen?.release()
        super.onDestroy()
    }

    private fun t(key: String) = Translations.t(settings.lang, key)

    private fun setupControls() {
        binding.btnSettings.setOnClickListener { toggleSettings() }

        binding.chkEnlarge.isChecked = settings.enlargeCircle
        binding.chkEnlarge.setOnCheckedChangeListener { _, checked ->
            settings.enlargeCircle = checked
        }

        binding.btnSaveSettings.setOnClickListener {
            val ok = settings.save(this)
            if (ok) {
                binding.btnSaveSettings.text = t("settings_saved")
                binding.btnSaveSettings.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
            } else {
                binding.btnSaveSettings.text = t("settings_save_fail")
                binding.btnSaveSettings.setTextColor(ContextCompat.getColor(this, R.color.status_err))
            }
            binding.btnSaveSettings.postDelayed({
                binding.btnSaveSettings.text = t("save_settings")
                binding.btnSaveSettings.setTextColor(ContextCompat.getColor(this, R.color.accent))
            }, 1500)
        }

        binding.chkWhite.isChecked = settings.useWhiteCore
        binding.chkWhite.setOnCheckedChangeListener { _, checked ->
            settings.useWhiteCore = checked
        }

        if (settings.lang == "ar") binding.rbAr.isChecked = true else binding.rbEn.isChecked = true
        binding.rgLang.setOnCheckedChangeListener { _, checkedId ->
            settings.lang = if (checkedId == R.id.rbAr) "ar" else "en"
            retranslate()
        }

        binding.btnRefreshOtg.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            } else {
                startOtgCamera()
            }
        }

        binding.spCamera.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (ignoreSpinnerSelect) {
                    ignoreSpinnerSelect = false
                    return
                }
                val cam = otgCamera ?: return
                if (cam.connectedDevices.isNotEmpty()) {
                    settings.cameraIdx = pos
                    cam.selectDevice(pos)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Laser power slider
        addIntSlider(binding.containerLaserPower, "saturation", settings.sMin, 0, 255) { settings.sMin = it }

        // White tuning sliders
        addIntSlider(binding.containerWhite, "white_v", settings.whiteMin, 100, 255) { settings.whiteMin = it }
        addIntSlider(binding.containerWhite, "white_s", settings.whiteSMax, 0, 180) { settings.whiteSMax = it }
        addIntSlider(binding.containerWhite, "halo_r_min", settings.haloRMin, 2, 40) { settings.haloRMin = it }
        addIntSlider(binding.containerWhite, "halo_r_max", settings.haloRMax, 10, 80) { settings.haloRMax = it }
        addIntSlider(binding.containerWhite, "halo_coverage", settings.haloCoverage, 40, 100) { settings.haloCoverage = it }

        // Filter sliders
        addIntSlider(binding.containerFilter, "min_area", settings.minArea, 1, 200) { settings.minArea = it }
        addFloatSlider(binding.containerFilter, "roundness", settings.aspectMin, 0.0, 1.0, 0.05) { settings.aspectMin = it }

        binding.chkFilterShape.isChecked = settings.filterShape
        binding.chkFilterShape.setOnCheckedChangeListener { _, checked ->
            settings.filterShape = checked
        }

        // Centering sliders
        addIntSlider(binding.containerCentering, "center_x", settings.centerX, 0, LaserSettings.W) { settings.centerX = it }
        addIntSlider(binding.containerCentering, "center_y", settings.centerY, 0, LaserSettings.H) { settings.centerY = it }
        addIntSlider(binding.containerCentering, "roi_radius", settings.roiRadius, 30, 400) { settings.roiRadius = it }
        addIntSlider(binding.containerCentering, "deadband", settings.centerTol, 0, 100) { settings.centerTol = it }

        binding.btnResetCenter.setOnClickListener {
            settings.centerX = LaserSettings.W / 2
            settings.centerY = LaserSettings.H / 2
            rebuildCenterSliders()
        }

        binding.btnCalibrate.setOnClickListener {
            if (otgCamera?.connectedDevices.isNullOrEmpty()) {
                binding.btnCalibrate.text = t("calib_no_cam")
                binding.btnCalibrate.setTextColor(ContextCompat.getColor(this, R.color.status_err))
                binding.btnCalibrate.postDelayed({ restoreCalibBtn() }, 1800)
                return@setOnClickListener
            }
            processor.startCalibration()
            binding.btnCalibrate.text = t("calibrating")
            binding.btnCalibrate.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
        }
    }

    private fun rebuildCenterSliders() {
        binding.containerCentering.removeAllViews()
        addIntSlider(binding.containerCentering, "center_x", settings.centerX, 0, LaserSettings.W) { settings.centerX = it }
        addIntSlider(binding.containerCentering, "center_y", settings.centerY, 0, LaserSettings.H) { settings.centerY = it }
        addIntSlider(binding.containerCentering, "roi_radius", settings.roiRadius, 30, 400) { settings.roiRadius = it }
        addIntSlider(binding.containerCentering, "deadband", settings.centerTol, 0, 100) { settings.centerTol = it }
    }

    private fun addIntSlider(
        parent: LinearLayout,
        key: String,
        initial: Int,
        minVal: Int,
        maxVal: Int,
        onChange: (Int) -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 4, 0, 4)
        }
        val lbl = TextView(this).apply {
            text = t(key)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
            textSize = 10f
            layoutParams = LinearLayout.LayoutParams(90, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        sliderLabels.add(lbl to key)

        val valTxt = TextView(this).apply {
            text = initial.toString()
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
            textSize = 10f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(42, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val sb = SeekBar(this).apply {
            max = maxVal - minVal
            progress = (initial - minVal).coerceIn(0, max)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p + minVal
                    valTxt.text = v.toString()
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }

        row.addView(lbl)
        row.addView(sb)
        row.addView(valTxt)
        parent.addView(row)
    }

    private fun addFloatSlider(
        parent: LinearLayout,
        key: String,
        initial: Double,
        minVal: Double,
        maxVal: Double,
        step: Double,
        onChange: (Double) -> Unit
    ) {
        val steps = ((maxVal - minVal) / step).roundToInt()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 4, 0, 4)
        }
        val lbl = TextView(this).apply {
            text = t(key)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
            textSize = 10f
            layoutParams = LinearLayout.LayoutParams(90, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        sliderLabels.add(lbl to key)

        val valTxt = TextView(this).apply {
            text = "%.2f".format(initial)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
            textSize = 10f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(42, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val sb = SeekBar(this).apply {
            max = steps
            progress = ((initial - minVal) / step).roundToInt().coerceIn(0, steps)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = minVal + p * step
                    valTxt.text = "%.2f".format(v)
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }

        row.addView(lbl)
        row.addView(sb)
        row.addView(valTxt)
        parent.addView(row)
    }

    private fun populateCameraSpinner(count: Int) {
        val items = if (count > 0) {
            (0 until count).map { "OTG Camera $it" }
        } else {
            listOf("OTG Camera 0 (Waiting...)")
        }
        ignoreSpinnerSelect = true
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, items)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spCamera.adapter = adapter
    }

    private fun retranslate() {
        title = t("title")
        binding.lblHeader.text = t("header")
        binding.chkEnlarge.text = t("enlarge_circle")
        binding.lblModeSection.text = t("mode_section")
        binding.btnSaveSettings.text = t("save_settings")
        binding.chkWhite.text = t("enable_white_chk")
        binding.lblLangSection.text = t("language")
        binding.lblCamSection.text = t("camera")
        binding.btnRefreshOtg.text = t("refresh_otg")
        binding.lblMaskSection.text = t("mask_preview")
        binding.lblLaserPower.text = t("laser_power")
        binding.lblWhiteSection.text = t("white_sub_section")
        binding.lblFilterSection.text = t("filter_section")
        binding.chkFilterShape.text = t("filter_check")
        binding.lblCentering.text = t("centering")
        binding.btnResetCenter.text = t("reset_center")
        binding.lblCalibSection.text = t("calibration_section")
        binding.btnCalibrate.text = t("calibrate_btn")
        binding.lblLive.text = t("live_data")
        binding.lblCredit.text = t("credit")
        binding.lblPhone.text = t("phone")

        for ((tv, key) in sliderLabels) {
            tv.text = t(key)
        }

        if (settingsVisible) {
            binding.btnSettings.text = t("settings_close")
            binding.btnSettings.setTextColor(ContextCompat.getColor(this, R.color.accent))
        } else {
            binding.btnSettings.text = t("settings_btn")
            binding.btnSettings.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
        }
    }

    private fun toggleSettings() {
        if (settingsVisible) {
            binding.settingsPanel.visibility = View.GONE
            settingsVisible = false
            binding.btnSettings.text = t("settings_btn")
            binding.btnSettings.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
            return
        }
        if (!settingsUnlocked) {
            askPassword {
                settingsUnlocked = true
                showSettings()
            }
            return
        }
        showSettings()
    }

    private fun showSettings() {
        binding.settingsPanel.visibility = View.VISIBLE
        settingsVisible = true
        binding.btnSettings.text = t("settings_close")
        binding.btnSettings.setTextColor(ContextCompat.getColor(this, R.color.accent))
    }

    private fun askPassword(onUnlocked: () -> Unit) {
        val db = DialogPasswordBinding.inflate(layoutInflater)
        db.tvPwdTitle.text = t("pwd_title")
        db.tvPwdPrompt.text = t("pwd_prompt")
        db.btnPwdOpen.text = t("pwd_open")
        db.btnPwdCancel.text = t("pwd_cancel")

        val dlg = AlertDialog.Builder(this)
            .setView(db.root)
            .create()

        db.btnPwdOpen.setOnClickListener {
            val entered = db.etPwd.text.toString()
            if (SerialSystem.sha256Hex(entered) == LaserSettings.SETTINGS_PASSWORD_HASH) {
                dlg.dismiss()
                onUnlocked()
            } else {
                db.tvPwdError.text = t("pwd_wrong")
                db.etPwd.setText("")
            }
        }
        db.btnPwdCancel.setOnClickListener { dlg.dismiss() }
        dlg.show()
    }

    private fun restoreCalibBtn() {
        binding.btnCalibrate.text = t("calibrate_btn")
        binding.btnCalibrate.setTextColor(ContextCompat.getColor(this, R.color.accent))
    }

    private fun handleFrame(rawBgr: Mat) {
        val out = processor.process(rawBgr)

        if (out.justCentered) {
            toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
        }

        val rgba = Mat()
        Imgproc.cvtColor(out.frameBgr, rgba, Imgproc.COLOR_BGR2RGBA)
        val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, bmp)
        rgba.release()
        out.frameBgr.release()

        val maskRgba = Mat()
        Imgproc.cvtColor(out.maskSmall, maskRgba, Imgproc.COLOR_GRAY2RGBA)
        val maskBmp = Bitmap.createBitmap(maskRgba.cols(), maskRgba.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(maskRgba, maskBmp)
        maskRgba.release()
        out.maskSmall.release()

        runOnUiThread {
            binding.ivCanvas.setImageBitmap(bmp)
            binding.ivMask.setImageBitmap(maskBmp)
            binding.tvInfo.text = out.infoText

            out.calibFinished?.let { (ax, ay) ->
                rebuildCenterSliders()
                binding.btnCalibrate.text = "${t("calibrated")}  ($ax, $ay)"
                binding.btnCalibrate.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
                binding.btnCalibrate.postDelayed({ restoreCalibBtn() }, 2200)
            }
            if (out.calibFailedNoBeam) {
                binding.btnCalibrate.text = t("calib_no_beam")
                binding.btnCalibrate.setTextColor(ContextCompat.getColor(this, R.color.status_err))
                binding.btnCalibrate.postDelayed({ restoreCalibBtn() }, 1800)
            }
        }
    }

    private fun showNoCamera(key: String, detail: String = "") {
        val W = LaserSettings.W
        val H = LaserSettings.H
        val frame = Mat.zeros(H, W, CvType.CV_8UC3)
        val msg = Translations.t("en", key)
        Imgproc.putText(
            frame, msg, Point((W / 2 - 170).toDouble(), (H / 2).toDouble()),
            Imgproc.FONT_HERSHEY_SIMPLEX, 1.1, Scalar(60.0, 60.0, 220.0), 2, Imgproc.LINE_AA
        )
        if (detail.isNotEmpty()) {
            Imgproc.putText(
                frame, detail, Point((W / 2 - 220).toDouble(), (H / 2 + 45).toDouble()),
                Imgproc.FONT_HERSHEY_SIMPLEX, 0.65, Scalar(0.0, 217.0, 255.0), 1, Imgproc.LINE_AA
            )
        }
        val rgba = Mat()
        Imgproc.cvtColor(frame, rgba, Imgproc.COLOR_BGR2RGBA)
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, bmp)
        frame.release()
        rgba.release()
        binding.ivCanvas.setImageBitmap(bmp)
        binding.tvInfo.text = if (detail.isNotEmpty()) "${t("waiting_cam")}\n$detail" else t("waiting_cam")
    }
}
