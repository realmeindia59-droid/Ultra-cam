package com.example.bokehcamera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var glSurfaceView: GLSurfaceView
    private lateinit var previewView: PreviewView
    private lateinit var renderer: BokehRenderer

    private var cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
    private var isVideoMode = false
    private var isFlashOn = false
    private var camera: Camera? = null

    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var supportedQualities: List<Quality> = listOf(Quality.FHD)
    private var selectedQualityIndex = 0

    private val executor = Executors.newSingleThreadExecutor()
    private val segmenter = SubjectSegmentation.getClient(
        SubjectSegmenterOptions.Builder()
            .enableForegroundConfidenceMask()
            .build()
    )

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        if (perms.values.all { it }) startCamera()
        else Toast.makeText(this, "Camera & Audio permission required", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        glSurfaceView = findViewById(R.id.glSurfaceView)
        renderer = BokehRenderer()
        glSurfaceView.setEGLContextClientVersion(2)
        glSurfaceView.setRenderer(renderer)
        glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        setupControls()

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) {
            startCamera()
        } else {
            permLauncher.launch(needed)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        glSurfaceView.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                val factory = SurfaceOrientedMeteringPointFactory(v.width.toFloat(), v.height.toFloat())
                val point = factory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(
                    point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                ).build()
                camera?.cameraControl?.startFocusAndMetering(action)
            }
            true
        }

        findViewById<SeekBar>(R.id.seekBokeh).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                renderer.blurAmount = p / 100f
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        findViewById<Button>(R.id.btnBokehOff).setOnClickListener { renderer.bokehStyle = 0 }
        findViewById<Button>(R.id.btnBokehNatural).setOnClickListener { renderer.bokehStyle = 1 }
        findViewById<Button>(R.id.btnBokehCreamy).setOnClickListener { renderer.bokehStyle = 2 }
        findViewById<Button>(R.id.btnBokehSwirly).setOnClickListener { renderer.bokehStyle = 3 }

        findViewById<Button>(R.id.btnFilterNormal).setOnClickListener { renderer.filterType = 0 }
        findViewById<Button>(R.id.btnFilterBW).setOnClickListener { renderer.filterType = 1 }
        findViewById<Button>(R.id.btnFilterVintage).setOnClickListener { renderer.filterType = 2 }
        findViewById<Button>(R.id.btnFilterWarm).setOnClickListener { renderer.filterType = 3 }

        findViewById<Button>(R.id.btnSwitchCamera).setOnClickListener {
            cameraSelector = if (cameraSelector == CameraSelector.DEFAULT_BACK_CAMERA)
                CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            startCamera()
        }

        findViewById<Button>(R.id.btnFlash).setOnClickListener { btn ->
            isFlashOn = !isFlashOn
            camera?.cameraControl?.enableTorch(isFlashOn)
            (btn as Button).text = if (isFlashOn) "Flash: On" else "Flash: Off"
        }

        findViewById<Button>(R.id.btnResolution).setOnClickListener { btn ->
            if (supportedQualities.isNotEmpty()) {
                selectedQualityIndex = (selectedQualityIndex + 1) % supportedQualities.size
                (btn as Button).text = "Res: ${qualityName(supportedQualities[selectedQualityIndex])}"
                if (isVideoMode) startCamera()
            }
        }

        findViewById<Button>(R.id.btnModeToggle).setOnClickListener { btn ->
            isVideoMode = !isVideoMode
            (btn as Button).text = if (isVideoMode) "Mode: Video" else "Mode: Photo"
            findViewById<Button>(R.id.btnCapture).text = if (isVideoMode) "Record" else "Click Photo"
            glSurfaceView.visibility = if (isVideoMode) View.GONE else View.VISIBLE
            previewView.visibility = if (isVideoMode) View.VISIBLE else View.GONE
            startCamera()
        }

        findViewById<Button>(R.id.btnCapture).setOnClickListener {
            if (isVideoMode) toggleVideoRecording() else captureBokehPhoto()
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            provider.unbindAll()

            val camInfo = provider.availableCameraInfos.firstOrNull {
                (cameraSelector == CameraSelector.DEFAULT_BACK_CAMERA && it.lensFacing == CameraSelector.LENS_FACING_BACK) ||
                (cameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA && it.lensFacing == CameraSelector.LENS_FACING_FRONT)
            }
            if (camInfo != null) {
                val list = QualitySelector.getSupportedQualities(camInfo)
                if (list.isNotEmpty()) {
                    supportedQualities = list
                    if (selectedQualityIndex >= list.size) selectedQualityIndex = 0
                    findViewById<Button>(R.id.btnResolution).text = "Res: ${qualityName(list[selectedQualityIndex])}"
                }
            }

            if (isVideoMode) {
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val quality = supportedQualities[selectedQualityIndex]
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.from(quality, FallbackStrategy.higherQualityOrLowerThan(Quality.FHD)))
                    .build()
                videoCapture = VideoCapture.withOutput(recorder)
                camera = provider.bindToLifecycle(this, cameraSelector, preview, videoCapture)
            } else {
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(720, 1280))
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(executor) { proxy ->
                    processFrameForBokeh(proxy)
                }
                camera = provider.bindToLifecycle(this, cameraSelector, analysis)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processFrameForBokeh(proxy: ImageProxy) {
        val rawBmp = proxy.toBitmap()
        val rot = proxy.imageInfo.rotationDegrees.toFloat()
        val matrix = Matrix().apply {
            postRotate(rot)
            if (cameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA) postScale(-1f, 1f)
        }
        val camBmp = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
        rawBmp.recycle()

        val inputImage = InputImage.fromBitmap(camBmp, 0)
        segmenter.process(inputImage)
            .addOnSuccessListener { result ->
                val buf = result.foregroundConfidenceMask
                if (buf != null) {
                    val mw = camBmp.width
                    val mh = camBmp.height
                    val pixels = IntArray(mw * mh)
                    for (i in pixels.indices) {
                        val alpha = (buf.get() * 255).toInt().coerceIn(0, 255)
                        pixels[i] = Color.argb(alpha, 255, 255, 255)
                    }
                    val maskBmp = Bitmap.createBitmap(pixels, mw, mh, Bitmap.Config.ARGB_8888)
                    renderer.updateFrame(camBmp, maskBmp)
                } else {
                    camBmp.recycle()
                }
                proxy.close()
            }
            .addOnFailureListener {
                camBmp.recycle()
                proxy.close()
            }
    }

    private fun captureBokehPhoto() {
        renderer.captureNextFrame { bitmap ->
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "BOKEH_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            uri?.let {
                contentResolver.openOutputStream(it)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                runOnUiThread { Toast.makeText(this, "Photo Saved!", Toast.LENGTH_SHORT).show() }
            }
            bitmap.recycle()
        }
    }

    private fun toggleVideoRecording() {
        val vc = videoCapture ?: return
        val btn = findViewById<Button>(R.id.btnCapture)
        if (activeRecording != null) {
            activeRecording?.stop()
            activeRecording = null
            btn.text = "Record"
            return
        }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "VID_${System.currentTimeMillis()}.mp4")
        }
        val outputOptions = MediaStoreOutputOptions.Builder(
            contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()

        activeRecording = vc.output.prepareRecording(this, outputOptions)
            .withAudioEnabled()
            .start(ContextCompat.getMainExecutor(this)) { event ->
                if (event is VideoRecordEvent.Start) btn.text = "Stop"
                else if (event is VideoRecordEvent.Finalize) {
                    Toast.makeText(this, "Video Saved!", Toast.LENGTH_SHORT).show()
                }
            }
    }

    private fun qualityName(q: Quality): String = when (q) {
        Quality.UHD -> "4K"
        Quality.FHD -> "1080p"
        Quality.HD -> "720p"
        Quality.SD -> "480p"
        else -> "Auto"
    }
}
