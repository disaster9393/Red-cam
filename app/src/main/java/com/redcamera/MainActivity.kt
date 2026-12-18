package com.redcamera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var btnRed: Button
    private lateinit var btnFlash: Button
    private lateinit var btnFlip: Button
    private lateinit var btnShutter: View
    private lateinit var executor: ExecutorService

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var redOn = false
    private var flashOn = false

    private val redPaint = Paint().apply {
        colorFilter = ColorMatrixColorFilter(
            ColorMatrix(
                floatArrayOf(
                    0.85f, 0.15f, 0f, 0f, 0f,
                    0f, 0f, 0f, 0f, 0f,
                    0f, 0f, 0f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasAllPermissions()) {
                startCamera()
            } else {
                toast("Нужно разрешение на камеру")
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        btnRed = findViewById(R.id.btnRed)
        btnFlash = findViewById(R.id.btnFlash)
        btnFlip = findViewById(R.id.btnFlip)
        btnShutter = findViewById(R.id.btnShutter)
        executor = Executors.newSingleThreadExecutor()

        // Когда видео пошло в превью (в том числе после смены камеры) — заново применяем фильтр
        previewView.previewStreamState.observe(this) { state ->
            if (state == PreviewView.StreamState.STREAMING) applyPreviewFilter()
        }

        btnRed.setOnClickListener {
            redOn = !redOn
            btnRed.text = if (redOn) "🔴 Красный: ВКЛ" else "⚪ Красный: ВЫКЛ"
            applyPreviewFilter()
        }

        btnFlash.setOnClickListener {
            flashOn = !flashOn
            btnFlash.text = if (flashOn) "⚡ ВКЛ" else "⚡ ВЫКЛ"
            imageCapture?.flashMode =
                if (flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        }

        btnFlip.setOnClickListener {
            val old = lensFacing
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            if (!startCamera()) lensFacing = old
        }

        btnShutter.setOnClickListener { takePhoto() }

        setupTouch()

        if (hasAllPermissions()) startCamera() else permLauncher.launch(requiredPermissions())
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT < 29) list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return list.toTypedArray()
    }

    private fun hasAllPermissions() = requiredPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun startCamera(): Boolean {
        val provider = try {
            ProcessCameraProvider.getInstance(this).get()
        } catch (e: Exception) {
            toast("Не удалось запустить камеру")
            return false
        }
        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        if (!provider.hasCamera(selector)) {
            toast("Такой камеры нет")
            return false
        }
        val preview = Preview.Builder().build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setFlashMode(if (flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF)
            .build()
        return try {
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, selector, preview, capture)
            imageCapture = capture
            true
        } catch (e: Exception) {
            toast("Не удалось запустить камеру")
            false
        }
    }

    // ---------- Красный фильтр на превью ----------

    private fun applyPreviewFilter() {
        previewView.setLayerType(View.LAYER_TYPE_NONE, null)
        val texture = findTextureView(previewView)
        val target: View = texture ?: previewView
        if (redOn) {
            target.setLayerType(View.LAYER_TYPE_HARDWARE, redPaint)
        } else {
            target.setLayerType(View.LAYER_TYPE_NONE, null)
        }
    }

    private fun findTextureView(v: View): TextureView? {
        if (v is TextureView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findTextureView(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    // ---------- Зум щипком и фокус тапом ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouch() {
        var scaled = false
        val detector = ScaleGestureDetector(this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    val cam = camera ?: return true
                    val z = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
                    cam.cameraControl.setZoomRatio(z * d.scaleFactor)
                    scaled = true
                    return true
                }
            })
        previewView.setOnTouchListener { v, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) scaled = false
            detector.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP && !scaled) {
                val point = previewView.meteringPointFactory.createPoint(ev.x, ev.y)
                camera?.cameraControl?.startFocusAndMetering(
                    FocusMeteringAction.Builder(point).build()
                )
                v.performClick()
            }
            true
        }
    }

    // ---------- Фото ----------

    private fun takePhoto() {
        val capture = imageCapture ?: return
        val applyRed = redOn
        capture.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val rotation = image.imageInfo.rotationDegrees
                    val raw = image.toBitmap()
                    val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                    var out = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                    if (applyRed) {
                        val res = Bitmap.createBitmap(out.width, out.height, Bitmap.Config.ARGB_8888)
                        Canvas(res).drawBitmap(out, 0f, 0f, redPaint)
                        out = res
                    }
                    val ok = saveBitmap(out, applyRed)
                    runOnUiThread { toast(if (ok) "Фото сохранено" else "Ошибка сохранения") }
                } catch (e: Exception) {
                    runOnUiThread { toast("Ошибка: ${e.message}") }
                } finally {
                    image.close()
                }
            }

            override fun onError(exception: ImageCaptureException) {
                runOnUiThread { toast("Не удалось сделать фото") }
            }
        })
    }

    private fun saveBitmap(bmp: Bitmap, red: Boolean): Boolean {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = (if (red) "RED_" else "IMG_") + stamp + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/RedCamera")
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false
        contentResolver.openOutputStream(uri)?.use {
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, it)
        } ?: return false
        return true
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
