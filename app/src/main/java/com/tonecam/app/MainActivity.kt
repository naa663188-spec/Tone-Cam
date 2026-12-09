package com.tonecam.app

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.core.Camera
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

/** Rasio foto: label, lebar, tinggi (potret). */
enum class Ratio(val label: String, val w: Int, val h: Int) {
    R34("3:4", 3, 4), R916("9:16", 9, 16), R11("1:1", 1, 1)
}

/**
 * Photographic Styles ala iPhone 15.
 * sat = saturasi, con = kontras (pivot 128), br = brightness,
 * r/g/b = pengali kanal (white balance hangat: R naik, B turun).
 */
enum class Style(
    val label: String, val sat: Float, val con: Float, val br: Float,
    val r: Float, val g: Float, val b: Float
) {
    STANDARD("Standard", 1.05f, 1.05f, -2f, 1.045f, 1.005f, 0.950f),
    RICH("Rich Contrast", 1.07f, 1.14f, -5f, 1.040f, 1.00f, 0.955f),
    VIBRANT("Vibrant", 1.22f, 1.07f, 0f, 1.035f, 1.00f, 0.965f),
    WARM("Warm", 1.05f, 1.05f, -2f, 1.080f, 1.00f, 0.900f),
    COOL("Cool", 1.00f, 1.05f, -2f, 0.965f, 1.00f, 1.040f)
    
}

class MainActivity : AppCompatActivity() {

    // Target ~24 MP (5712x4284). Kalau sensor/HP tidak menyediakan, CameraX
    // otomatis memilih resolusi terdekat yang tersedia.
    private val targetSize = Size(5712, 4284)

    private lateinit var root: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomPanel: LinearLayout
    private lateinit var flashBtn: TextView
    private lateinit var hdrBtn: TextView
    private lateinit var ratioBtn: TextView
    private lateinit var thumb: ImageView
    private lateinit var styleRow: LinearLayout

    private var provider: ProcessCameraProvider? = null
    private var extMgr: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null

    private var lensBack = true
    private var flashMode = ImageCapture.FLASH_MODE_AUTO
    private var hdrOn = true
    private var ratio = Ratio.R34
    private var style = Style.STANDARD
    private var topInset = 0
    private var lastUri: Uri? = null

    private val io = Executors.newSingleThreadExecutor()

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) startCamera() else {
                Toast.makeText(this, "Izin kamera diperlukan", Toast.LENGTH_LONG).show()
                finish()
            }
        }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false
        buildUi()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) startCamera() else permLauncher.launch(Manifest.permission.CAMERA)
    }

    // ───────────────────────── UI ─────────────────────────
    private fun label(text: String, size: Float = 15f, color: Int = Color.WHITE) =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE // TextureView -> filter live
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        root.addView(previewView)

        // Top bar: Flash | HDR | Rasio
        flashBtn = label("⚡ Auto").apply { setOnClickListener { cycleFlash() } }
        hdrBtn = label("HDR").apply { setOnClickListener { toggleHdr() } }
        ratioBtn = label(ratio.label).apply { setOnClickListener { cycleRatio() } }
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            addView(flashBtn, LinearLayout.LayoutParams(0, -2, 1f))
            addView(hdrBtn, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ratioBtn, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Bottom panel
        styleRow = LinearLayout(this).apply { gravity = Gravity.CENTER }
        Style.values().forEach { s ->
            styleRow.addView(label(s.label, 13f).apply {
                tag = s
                setOnClickListener { style = s; refreshStyleChips(); applyPreviewFilter() }
            })
        }
        val styleScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(styleRow)
        }

        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(0xFF2C2C2E.toInt())
            }
            clipToOutline = true
            setOnClickListener {
                lastUri?.let {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(it, "image/jpeg")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }
            }
        }

        val shutter = FrameLayout(this).apply {
            val ring = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(4), Color.WHITE)
                }
            }
            val inner = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                }
            }
            addView(ring, FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER))
            addView(inner, FrameLayout.LayoutParams(dp(62), dp(62), Gravity.CENTER))
            setOnClickListener { capture() }
        }

        val flip = label("⟲", 28f).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF2C2C2E.toInt())
            }
            setOnClickListener { lensBack = !lensBack; bindCamera() }
        }

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(FrameLayout(context).apply {
                addView(thumb, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER))
            }, LinearLayout.LayoutParams(0, dp(90), 1f))
            addView(shutter, LinearLayout.LayoutParams(0, dp(90), 1f))
            addView(FrameLayout(context).apply {
                addView(flip, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER))
            }, LinearLayout.LayoutParams(0, dp(90), 1f))
        }

        bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(styleScroll, LinearLayout.LayoutParams(-1, -2))
            addView(controls, LinearLayout.LayoutParams(-1, -2))
        }
        root.addView(bottomPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topInset = bars.top
            topBar.setPadding(0, bars.top + dp(4), 0, dp(4))
            bottomPanel.setPadding(0, dp(6), 0, bars.bottom + dp(12))
            applyRatioLayout()
            insets
        }

        // Tap untuk fokus + pinch untuk zoom
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return true
                val z = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
                cam.cameraControl.setZoomRatio(z * d.scaleFactor)
                return true
            }
        })
        previewView.setOnTouchListener { v, e ->
            scale.onTouchEvent(e)
            if (e.action == MotionEvent.ACTION_UP && !scale.isInProgress && e.pointerCount == 1) {
                val p = previewView.meteringPointFactory.createPoint(e.x, e.y)
                camera?.cameraControl?.startFocusAndMetering(
                    FocusMeteringAction.Builder(p).build()
                )
                v.performClick()
            }
            true
        }

        refreshStyleChips()
        refreshTopBar()
        applyRatioLayout()
    }

    private fun applyRatioLayout() {
        val w = resources.displayMetrics.widthPixels
        val h = w * ratio.h / ratio.w
        val lp = FrameLayout.LayoutParams(w, h, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        val full = ratio == Ratio.R916
        lp.topMargin = if (full) 0 else topInset + dp(52)
        previewView.layoutParams = lp
        topBar.setBackgroundColor(if (full) 0x66000000 else Color.BLACK)
        bottomPanel.setBackgroundColor(if (full) 0x66000000 else Color.BLACK)
    }

    private fun refreshStyleChips() {
        for (i in 0 until styleRow.childCount) {
            val t = styleRow.getChildAt(i) as TextView
            val sel = t.tag == style
            t.setTextColor(if (sel) 0xFFFFD60A.toInt() else 0xFFAAAAAA.toInt())
        }
    }

    private fun refreshTopBar() {
        flashBtn.text = when (flashMode) {
            ImageCapture.FLASH_MODE_ON -> "⚡ On"
            ImageCapture.FLASH_MODE_OFF -> "⚡̸ Off"
            else -> "⚡ Auto"
        }
        flashBtn.setTextColor(if (flashMode == ImageCapture.FLASH_MODE_OFF) 0xFFAAAAAA.toInt() else 0xFFFFD60A.toInt())
        hdrBtn.text = if (hdrOn) "HDR On" else "HDR Off"
        hdrBtn.setTextColor(if (hdrOn) 0xFFFFD60A.toInt() else Color.WHITE)
        ratioBtn.text = ratio.label
    }

    private fun cycleFlash() {
        flashMode = when (flashMode) {
            ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
            ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_OFF
            else -> ImageCapture.FLASH_MODE_AUTO
        }
        imageCapture?.flashMode = flashMode
        refreshTopBar()
    }

    private fun toggleHdr() { hdrOn = !hdrOn; refreshTopBar(); bindCamera() }

    private fun cycleRatio() {
        ratio = Ratio.values()[(ratio.ordinal + 1) % Ratio.values().size]
        refreshTopBar()
        applyRatioLayout()
    }

    // ───────────────────────── Kamera ─────────────────────────
    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            provider = f.get()
            val ef = ExtensionsManager.getInstanceAsync(this, provider!!)
            ef.addListener({
                extMgr = try { ef.get() } catch (e: Exception) { null }
                bindCamera()
            }, ContextCompat.getMainExecutor(this))
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val p = provider ?: return
        p.unbindAll()

        var selector = if (lensBack) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val em = extMgr
        // HDR hardware/vendor (kalau tersedia di HP). Kalau tidak, tone tetap diproses software.
        if (hdrOn && em != null && em.isExtensionAvailable(selector, ExtensionMode.HDR)) {
            selector = em.getExtensionEnabledCameraSelector(selector, ExtensionMode.HDR)
        }

        val preview = Preview.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()
            ).build().also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setFlashMode(flashMode)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            targetSize,
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    ).build()
            ).build()

        try {
            camera = p.bindToLifecycle(this, selector, preview, capture)
            imageCapture = capture
            applyPreviewFilter()
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal membuka kamera: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ───────────────────────── Tone warna ─────────────────────────
    private fun toneMatrix(s: Style, hdr: Boolean): ColorMatrix {
        val m = ColorMatrix().apply { setSaturation(s.sat) }
        // HDR software: kontras sedikit lebih lembut + shadow sedikit terangkat (highlight terjaga)
        val c = if (hdr) s.con * 0.97f else s.con
        val b = if (hdr) s.br + 4f else s.br
        val t = 128f * (1f - c) + b
        m.postConcat(ColorMatrix(floatArrayOf(
            c, 0f, 0f, 0f, t,
            0f, c, 0f, 0f, t,
            0f, 0f, c, 0f, t,
            0f, 0f, 0f, 1f, 0f
        )))
        m.postConcat(ColorMatrix(floatArrayOf(   // white balance hangat
            s.r, 0f, 0f, 0f, 0f,
            0f, s.g, 0f, 0f, 0f,
            0f, 0f, s.b, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        )))
        return m
    }

    /** Preview live ikut tone yang sama dengan hasil foto. */
    private fun applyPreviewFilter() {
        try {
            val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(toneMatrix(this@MainActivity.style, hdrOn)) }
            previewView.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
        } catch (_: Exception) { }
    }

    // ───────────────────────── Ambil & proses foto ─────────────────────────
    private fun capture() {
        val ic = imageCapture ?: return
        val st = style
        val hdr = hdrOn
        val rt = ratio
        val front = !lensBack
        ic.takePicture(io, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val rot = image.imageInfo.rotationDegrees
                    val raw = image.toBitmap()
                    image.close()
                    val out = process(raw, rot, front, rt, st, hdr)
                    val uri = save(out)
                    val th = Bitmap.createScaledBitmap(out, 160, 160 * out.height / out.width, true)
                    out.recycle()
                    runOnUiThread { lastUri = uri; thumb.setImageBitmap(th) }
                } catch (e: Exception) {
                    runOnUiThread { Toast.makeText(this@MainActivity, "Gagal: ${e.message}", Toast.LENGTH_LONG).show() }
                }
            }
            override fun onError(e: ImageCaptureException) {
                runOnUiThread { Toast.makeText(this@MainActivity, "Gagal: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        })
    }

    private fun process(src: Bitmap, rot: Int, front: Boolean, r: Ratio, s: Style, hdr: Boolean): Bitmap {
        // 1) rotasi + mirror kamera depan
        val m = Matrix().apply {
            postRotate(rot.toFloat())
            if (front) postScale(-1f, 1f)
        }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (rotated !== src) src.recycle()

        // 2) crop tengah ke rasio pilihan
        val w = rotated.width
        val h = rotated.height
        val target = r.w.toFloat() / r.h
        val cw: Int
        val ch: Int
        if (w.toFloat() / h > target) { ch = h; cw = (h * target).toInt() }
        else { cw = w; ch = (w / target).toInt() }
        val x = (w - cw) / 2
        val y = (h - ch) / 2

        // 3) terapkan tone (color matrix) sekaligus crop
        val out = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(toneMatrix(s, hdr))
        }
        Canvas(out).drawBitmap(rotated, Rect(x, y, x + cw, y + ch), Rect(0, 0, cw, ch), paint)      
        applyCurve(out)
        rotated.recycle()
        return out
    }

    private val curveLut = IntArray(256) { i ->
        val x = i / 255f
        var y = x + 1.2f * x * Math.pow((1f - x).toDouble(), 4.0).toFloat()
        if (y > 0.80f) y = 0.80f + (y - 0.80f) * 0.75f
        (y.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    }

    private fun applyCurve(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        val buf = IntArray(w * 256)
        var y = 0
        while (y < h) {
            val rows = minOf(256, h - y)
            bmp.getPixels(buf, 0, w, 0, y, w, rows)
            for (i in 0 until w * rows) {
                val p = buf[i]
                buf[i] = (p and 0xFF000000.toInt()) or
                    (curveLut[(p shr 16) and 255] shl 16) or
                    (curveLut[(p shr 8) and 255] shl 8) or
                    curveLut[p and 255]
            }
            bmp.setPixels(buf, 0, w, 0, y, w, rows)
            y += rows
        }
    }   
    
    private fun save(bmp: Bitmap): Uri {
        val name = "TONECAM_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ToneCam")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            ?: throw IllegalStateException("MediaStore gagal")
        contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 96, it) }
        cv.clear()
        cv.put(MediaStore.Images.Media.IS_PENDING, 0)
        contentResolver.update(uri, cv, null, null)
        return uri
    }
}
