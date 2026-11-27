package com.igorg.scanereyes

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
import android.util.Log
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.AspectRatio
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.igorg.scanereyes.camera.ScanCameraConfig
import com.igorg.scanereyes.databinding.ActivityMainBinding
import com.igorg.scanereyes.websocket.WebSocketManager
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: ScannerViewModel by viewModels()
    private val ws: WebSocketManager get() = viewModel.ws

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var lastFocusPoint: Pair<Float, Float>? = null
    private var isCapturing = false
    private var isLocking = false

    private var cameraCaps: ScanCameraConfig.Capabilities? = null
    private val captureStats = ScanCameraConfig.CaptureStats()

    private val isLocked: Boolean get() = viewModel.lockedSettings != null

    private val wsListener = object : WebSocketManager.Listener {
        override fun onTakePhoto() {
            runOnUiThread { takePhoto(fromServer = true) }
        }

        override fun onConnectionStatusChanged(isConnected: Boolean) {
            runOnUiThread { updateConnectionStatus(isConnected) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ws.listener = wsListener
        updateConnectionStatus(ws.isConnected)
        updatePhotoCounter()

        // Połączenie żyje w ViewModelu — przy obrocie ekranu connect() nic nie robi.
        if (!ws.connect(getSavedServerIp())) {
            Toast.makeText(this, R.string.ip_invalid_error, Toast.LENGTH_LONG).show()
        }

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            requestPermissions()
        }

        binding.imageCaptureButton.setOnClickListener {
            takePhoto(fromServer = false)
        }

        binding.settingsButton.setOnClickListener {
            showSettingsDialog()
        }

        binding.focusButton.setOnClickListener {
            if (rejectIfLocked()) return@setOnClickListener
            triggerFocus()
            Toast.makeText(this, R.string.focusing, Toast.LENGTH_SHORT).show()
        }

        binding.lockButton.setOnClickListener {
            if (isLocked) unlockCameraSettings() else lockCameraSettings()
        }
        updateLockButton()

        setupTouchGestures()
    }

    /** Gdy ustawienia są zablokowane, zmiana ostrości/zoomu zepsułaby spójność sesji. */
    private fun rejectIfLocked(): Boolean {
        if (!isLocked) return false
        Toast.makeText(this, R.string.settings_locked_hint, Toast.LENGTH_SHORT).show()
        return true
    }

    private fun updateLockButton() {
        binding.lockButton.setImageResource(
            if (isLocked) R.drawable.ic_lock else R.drawable.ic_lock_open
        )
        binding.lockButton.setBackgroundResource(
            if (isLocked) R.drawable.bg_connection_status_connected
            else R.drawable.bg_connection_status_disconnected
        )
        binding.lockButton.contentDescription = getString(
            if (isLocked) R.string.unlock_settings_desc else R.string.lock_settings_desc
        )
    }

    /**
     * Blokuje ostrość, ekspozycję i balans bieli na całą sesję skanowania.
     * Najpierw ostrzy w ostatnim wybranym punkcie, czeka na ustabilizowanie
     * ekspozycji, a potem zamraża bieżące parametry.
     */
    private fun lockCameraSettings() {
        val cam = camera ?: return
        val caps = cameraCaps ?: return
        if (isLocking) return
        isLocking = true
        Toast.makeText(this, R.string.locking_settings, Toast.LENGTH_SHORT).show()

        triggerFocus(lockFocus = true) {
            binding.root.postDelayed({
                isLocking = false
                if (camera !== cam) return@postDelayed
                val settings = ScanCameraConfig.computeLockedSettings(caps, captureStats)
                ScanCameraConfig.applyLock(cam, settings)
                viewModel.lockedSettings = settings
                updateLockButton()

                val details = settings.describe().ifEmpty { getString(R.string.lock_auto_only) }
                Toast.makeText(
                    this,
                    getString(R.string.settings_locked, details),
                    Toast.LENGTH_LONG
                ).show()
                Log.i(TAG, "Locked camera settings: $settings")
            }, AE_SETTLE_MS)
        }
    }

    private fun unlockCameraSettings() {
        camera?.let { ScanCameraConfig.clearLock(it) }
        viewModel.lockedSettings = null
        updateLockButton()
        Toast.makeText(this, R.string.settings_unlocked, Toast.LENGTH_SHORT).show()
    }

    private fun updateConnectionStatus(isConnected: Boolean) {
        if (isConnected) {
            binding.connectionStatus.setText(R.string.status_connected)
            binding.connectionStatus.setBackgroundResource(R.drawable.bg_connection_status_connected)
        } else {
            binding.connectionStatus.setText(R.string.status_disconnected)
            binding.connectionStatus.setBackgroundResource(R.drawable.bg_connection_status_disconnected)
        }
    }

    private fun updatePhotoCounter() {
        binding.photoCounter.text = getString(R.string.photo_counter, viewModel.photoCount)
    }

    /**
     * Obsługa dotyku na podglądzie:
     * - szczypanie — zoom,
     * - pojedyncze tapnięcie (bez szczypania) — ustawienie ostrości w danym punkcie.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchGestures() {
        var scaledDuringGesture = false

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    scaledDuringGesture = true
                    if (rejectIfLocked()) return false
                    return camera != null
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val current = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: return false
                    setZoomRatio(current * detector.scaleFactor)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    saveCurrentZoom()
                }
            }
        )

        binding.viewFinder.setOnTouchListener { view, event ->
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> scaledDuringGesture = false
                MotionEvent.ACTION_UP -> {
                    view.performClick()
                    if (!scaledDuringGesture && !rejectIfLocked()) {
                        triggerFocus(event.x, event.y)
                        Toast.makeText(this, R.string.focusing, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            true
        }

        binding.zoomLevel.setOnClickListener {
            if (rejectIfLocked()) return@setOnClickListener
            setZoomRatio(1f)
            saveCurrentZoom(1f)
        }
    }

    /** Ustawia zoom, przycinając go do zakresu obsługiwanego przez aparat. */
    private fun setZoomRatio(ratio: Float) {
        val cam = camera ?: return
        val state = cam.cameraInfo.zoomState.value
        val clamped = if (state != null) {
            ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        } else {
            ratio
        }
        cam.cameraControl.setZoomRatio(clamped)
    }

    private fun saveCurrentZoom(
        ratio: Float? = camera?.cameraInfo?.zoomState?.value?.zoomRatio
    ) {
        ratio ?: return
        prefs.edit { putFloat(KEY_ZOOM_RATIO, ratio) }
    }

    private fun updateZoomLabel(ratio: Float) {
        binding.zoomLevel.text = getString(R.string.zoom_level, ratio)
    }

    private fun triggerFocus(
        x: Float? = null,
        y: Float? = null,
        lockFocus: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        val cam = camera ?: run {
            onComplete?.invoke()
            return
        }

        val targetX = x ?: lastFocusPoint?.first ?: (binding.viewFinder.width / 2f)
        val targetY = y ?: lastFocusPoint?.second ?: (binding.viewFinder.height / 2f)

        if (x != null && y != null) {
            lastFocusPoint = Pair(x, y)
        }

        val factory = binding.viewFinder.meteringPointFactory
        val point = factory.createPoint(targetX, targetY)

        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        ).apply {
            // Przy blokowaniu ostrość ma zostać tam, gdzie ją ustawiono.
            if (lockFocus) disableAutoCancel() else setAutoCancelDuration(5, TimeUnit.SECONDS)
        }.build()

        val future = cam.cameraControl.startFocusAndMetering(action)
        future.addListener({
            try {
                val result = future.get()
                if (result.isFocusSuccessful) {
                    Log.d(TAG, "Autofocus succeeded")
                } else {
                    Log.w(TAG, "Autofocus failed")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error during focus", e)
            } finally {
                onComplete?.invoke()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun showSettingsDialog() {
        val currentIp = getSavedServerIp()
        val currentForceAf = getSavedForceAutofocus()

        val context = this
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val margin = (16 * resources.displayMetrics.density).toInt()
            setPadding(margin, margin / 2, margin, 0)
        }

        val ipInput = EditText(context).apply {
            setText(currentIp)
            setSelection(currentIp.length)
            hint = DEFAULT_SERVER_IP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }

        val afCheckBox = MaterialCheckBox(context).apply {
            text = getString(R.string.force_autofocus)
            isChecked = currentForceAf
            val topPadding = (8 * resources.displayMetrics.density).toInt()
            setPadding(0, topPadding, 0, 0)
        }

        layout.addView(ipInput)
        layout.addView(afCheckBox)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_dialog_title)
            .setMessage(R.string.settings_dialog_message)
            .setView(layout)
            .setPositiveButton(R.string.save) { _, _ ->
                saveForceAutofocus(afCheckBox.isChecked)

                val newIp = ipInput.text.toString().trim()
                when {
                    newIp.isEmpty() ->
                        Toast.makeText(this, R.string.ip_empty_error, Toast.LENGTH_SHORT).show()

                    WebSocketManager.buildUrl(newIp) == null ->
                        Toast.makeText(this, R.string.ip_invalid_error, Toast.LENGTH_LONG).show()

                    else -> {
                        saveServerIp(newIp)
                        ws.connect(newIp) // nie robi nic, jeśli adres się nie zmienił
                        Toast.makeText(this, R.string.ip_saved, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    private fun getSavedServerIp(): String =
        prefs.getString(KEY_SERVER_IP, DEFAULT_SERVER_IP) ?: DEFAULT_SERVER_IP

    private fun saveServerIp(ip: String) {
        prefs.edit { putString(KEY_SERVER_IP, ip) }
    }

    private fun getSavedForceAutofocus(): Boolean =
        prefs.getBoolean(KEY_FORCE_AUTOFOCUS, false)

    private fun saveForceAutofocus(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_FORCE_AUTOFOCUS, enabled) }
    }

    /**
     * @param fromServer true, gdy zdjęcie zlecił serwer — tylko wtedy odsyłamy
     * `photo_taken` / `photo_error`.
     */
    private fun takePhoto(fromServer: Boolean) {
        val imageCapture = imageCapture
        if (imageCapture == null) {
            Log.w(TAG, "Camera not ready, cannot take photo")
            if (fromServer) ws.notifyPhotoError()
            if (!allPermissionsGranted()) {
                requestPermissions()
            } else {
                Toast.makeText(this, R.string.camera_not_ready, Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (isCapturing) {
            Log.w(TAG, "Capture already in progress, ignoring request")
            if (fromServer) ws.notifyPhotoError()
            return
        }
        isCapturing = true

        if (getSavedForceAutofocus() && !isLocked) {
            var hasRun = false
            val runCaptureOnce = Runnable {
                if (!hasRun) {
                    hasRun = true
                    performCapture(imageCapture, fromServer)
                }
            }

            // Zabezpieczenie: jeśli autofocus nie odpowie w 2 s, robimy zdjęcie mimo to.
            binding.root.postDelayed(runCaptureOnce, FOCUS_TIMEOUT_MS)

            triggerFocus {
                binding.root.removeCallbacks(runCaptureOnce)
                runCaptureOnce.run()
            }
        } else {
            performCapture(imageCapture, fromServer)
        }
    }

    private fun performCapture(imageCapture: ImageCapture, fromServer: Boolean) {
        val name = SimpleDateFormat(
            FILENAME_FORMAT,
            Locale.US
        ).format(System.currentTimeMillis())

        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, PHOTOS_RELATIVE_PATH)
        }

        val outputOptions = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            contentValues
        ).build()

        imageCapture.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {

                override fun onError(exc: ImageCaptureException) {
                    isCapturing = false
                    Log.e(TAG, "Photo capture failed", exc)
                    if (fromServer) ws.notifyPhotoError()
                    Toast.makeText(
                        this@MainActivity,
                        R.string.photo_capture_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                }

                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    isCapturing = false
                    if (fromServer) ws.notifyPhotoTaken()

                    viewModel.photoCount++
                    updatePhotoCounter()

                    Log.d(TAG, "Photo capture succeeded: ${output.savedUri}")
                }
            }
        )
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            try {
                val cameraProvider = cameraProviderFuture.get()
                val selector = CameraSelector.DEFAULT_BACK_CAMERA
                val caps = ScanCameraConfig.capabilities(cameraProvider.getCameraInfo(selector))
                cameraCaps = caps

                // Pełne pole widzenia matrycy (4:3) zarówno w podglądzie, jak i na zdjęciu.
                val aspect4x3 = AspectRatioStrategy(
                    AspectRatio.RATIO_4_3,
                    AspectRatioStrategy.FALLBACK_RULE_AUTO
                )

                val preview = Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder().setAspectRatioStrategy(aspect4x3).build()
                    )
                    .apply { ScanCameraConfig.configurePreview(this, caps, captureStats) }
                    .build()
                    .also {
                        it.surfaceProvider = binding.viewFinder.surfaceProvider
                    }

                // Najwyższa dostępna rozdzielczość, JPEG 100, bez wyostrzania i z minimalnym
                // odszumianiem — szczegóły dla Metashape są ważniejsze niż szybkość migawki.
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setJpegQuality(100)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(aspect4x3)
                            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                            .build()
                    )
                    .apply { ScanCameraConfig.configureCapture(this, caps) }
                    .build()

                cameraProvider.unbindAll()

                val cam = cameraProvider.bindToLifecycle(
                    this,
                    selector,
                    preview,
                    capture
                )
                camera = cam
                imageCapture = capture

                cam.cameraInfo.zoomState.observe(this) { state ->
                    updateZoomLabel(state.zoomRatio)
                }
                // Przywrócenie zoomu z poprzedniej sesji — ten sam kadr między skanami.
                setZoomRatio(prefs.getFloat(KEY_ZOOM_RATIO, 1f))

                // Po odtworzeniu Activity przywracamy blokadę z bieżącej sesji.
                viewModel.lockedSettings?.let { ScanCameraConfig.applyLock(cam, it) }
                updateLockButton()
            } catch (exc: Exception) {
                Log.e(TAG, "Use case binding failed", exc)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun requestPermissions() {
        permissionLauncher.launch(REQUIRED_PERMISSIONS)
    }

    private fun allPermissionsGranted(): Boolean =
        REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { permissions ->
            if (permissions.all { it.value }) {
                startCamera()
            } else {
                Toast.makeText(this, R.string.camera_permission_denied, Toast.LENGTH_LONG).show()
            }
        }

    override fun onDestroy() {
        // Połączenie zamyka ViewModel.onCleared(); tu tylko odpinamy listener,
        // żeby nie trzymać referencji do niszczonej Activity.
        if (ws.listener === wsListener) ws.listener = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Scanereyes"
        private const val FILENAME_FORMAT = "yyyy-MM-dd-HH-mm-ss-SSS"
        private const val PHOTOS_RELATIVE_PATH = "Pictures/Scanereyes"
        private const val DEFAULT_SERVER_IP = "192.168.100.118"
        private const val PREFS_NAME = "scanereyes_prefs"
        private const val KEY_SERVER_IP = "server_ip"
        private const val KEY_FORCE_AUTOFOCUS = "force_autofocus"
        private const val KEY_ZOOM_RATIO = "zoom_ratio"
        private const val FOCUS_TIMEOUT_MS = 2000L
        private const val AE_SETTLE_MS = 800L

        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA
        )
    }
}
