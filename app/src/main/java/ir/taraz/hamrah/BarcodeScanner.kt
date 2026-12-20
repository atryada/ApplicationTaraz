package ir.taraz.hamrah

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Camera
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Button
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer

@Suppress("DEPRECATION")
class BarcodeScannerActivity : Activity(), SurfaceHolder.Callback {
    private var camera: Camera? = null
    private lateinit var preview: SurfaceView
    private lateinit var hint: TextView
    private val reader = MultiFormatReader()
    private val decoder = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preview = SurfaceView(this)
        hint = TextView(this).apply { text = "بارکد کالا را در مقابل دوربین قرار دهید"; textSize = 18f; setPadding(16, 16, 16, 16) }
        val close = Button(this).apply { text = "انصراف"; setOnClickListener { finish() } }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hint)
            addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(close)
        })
        preview.holder.addCallback(this)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
        else hint.text = "اجازه دسترسی به دوربین داده نشده است."
    }

    override fun surfaceCreated(holder: SurfaceHolder) { startCamera() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { startCamera() }
    override fun surfaceDestroyed(holder: SurfaceHolder) { stopCamera() }
    override fun onResume() { super.onResume(); if (::preview.isInitialized) startCamera() }
    override fun onPause() { stopCamera(); super.onPause() }
    override fun onDestroy() { decoder.shutdownNow(); super.onDestroy() }

    private fun startCamera() {
        if (camera != null || finished || !preview.holder.surface.isValid ||
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            val opened = Camera.open()
            camera = opened
            opened.setDisplayOrientation(90)
            val params = opened.parameters
            if (Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE in params.supportedFocusModes)
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            opened.parameters = params
            opened.setPreviewDisplay(preview.holder)
            opened.startPreview()
            nextFrame(opened)
        } catch (_: Exception) {
            stopCamera()
            hint.text = "دوربین در دسترس نیست؛ بارکد را دستی وارد کنید."
        }
    }

    private fun nextFrame(opened: Camera) {
        opened.setOneShotPreviewCallback { data, source ->
            if (!finished && camera === source && data != null) {
                val size = source.parameters.previewSize
                decoder.execute {
                    val value = decodeBarcodeFrame(data, size.width, size.height, reader)
                    runOnUiThread {
                        if (!finished && camera === source) {
                            if (value != null) {
                                finished = true
                                setResult(RESULT_OK, Intent().putExtra("barcode", value))
                                finish()
                            } else nextFrame(source)
                        }
                    }
                }
            }
        }
    }

    private fun stopCamera() {
        camera?.let {
            runCatching { it.setPreviewCallback(null); it.stopPreview() }
            runCatching { it.release() }
        }
        camera = null
    }
}

internal fun decodeBarcodeFrame(data: ByteArray, width: Int, height: Int, reader: MultiFormatReader = MultiFormatReader()): String? {
    if (width <= 0 || height <= 0 || data.size < width * height) return null
    fun read(bytes: ByteArray, w: Int, h: Int): String? = try {
        val source = PlanarYUVLuminanceSource(bytes, w, h, 0, 0, w, h, false)
        reader.decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: Exception) { null } finally { reader.reset() }
    read(data, width, height)?.let { return it }
    val rotated = ByteArray(width * height)
    for (y in 0 until height) for (x in 0 until width)
        rotated[x * height + height - y - 1] = data[y * width + x]
    return read(rotated, height, width)
}

@Composable
internal fun BarcodeScanButton(onScan: (String) -> Unit) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) it.data?.getStringExtra("barcode")?.let(onScan)
    }
    TextButton(onClick = { launcher.launch(Intent(context, BarcodeScannerActivity::class.java)) }) { Text("اسکن بارکد") }
}
