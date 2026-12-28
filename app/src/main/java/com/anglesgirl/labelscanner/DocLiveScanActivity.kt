package com.anglesgirl.labelscanner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.anglesgirl.labelscanner.camera.StaticRecognizer
import com.anglesgirl.labelscanner.model.ReconcileMatcher
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 动态多帧扫单（vc72）：无条码单据直播 OCR，重复一致才算正确。
 * 每帧解析成对单行后进共识池（[ReconcileMatcher.consensus]）：
 * 物料 ≥2 帧出现才收行，数量同一读数 ≥2 帧一致且严格最高才定，
 * 打平/单次留空。界面实时显示帧数与已定数量行数，用户点完成返回。
 */
class DocLiveScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_LINES = "extra_doc_lines" // 每行 物料\tdesc\tqty\t仓位
        const val EXTRA_FRAMES = "extra_doc_frames"
    }

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val ocrBusy = AtomicBoolean(false)
    @Volatile private var lastOcrAt = 0L
    @Volatile private var finished = false

    private val frames = mutableListOf<List<ReconcileMatcher.Line>>()
    private lateinit var tvStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val previewView = PreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
            )
        }
        root.addView(previewView)
        tvStatus = TextView(this).apply {
            text = "对准整张单据，保持稳定，正在多帧识别…"
            textSize = 16f
            setPadding(32, 24, 32, 8)
        }
        root.addView(tvStatus)
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(Button(this).apply {
            text = "完成，用共识结果"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { finishWithResult() }
        })
        btnRow.addView(Button(this).apply {
            text = "取消"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { finish() }
        })
        root.addView(btnRow)
        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera(previewView)
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            recreate()
        } else {
            Toast.makeText(this, "没有相机权限，改用拍照/相册导入", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun startCamera(previewView: PreviewView) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val selector = androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        androidx.camera.core.resolutionselector.ResolutionStrategy(
                            android.util.Size(2560, 1440),
                            androidx.camera.core.resolutionselector.ResolutionStrategy
                                .FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                        ),
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setResolutionSelector(selector)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { proxy -> analyze(proxy) }
                provider.unbindAll()
                provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis,
                )
            } catch (e: Exception) {
                Toast.makeText(this, "相机启动失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (finished || ocrBusy.get() || now - lastOcrAt < 700) {
            proxy.close()
            return
        }
        lastOcrAt = now
        ocrBusy.set(true)
        val bmp = try {
            val raw = proxy.toBitmap()
            val deg = proxy.imageInfo.rotationDegrees
            if (deg == 0) raw else Bitmap.createBitmap(
                raw, 0, 0, raw.width, raw.height,
                Matrix().apply { postRotate(deg.toFloat()) }, true,
            )
        } catch (_: Exception) {
            null
        } finally {
            proxy.close()
        }
        if (bmp == null) {
            ocrBusy.set(false)
            return
        }
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { t ->
                val text = StaticRecognizer.reconstructTableRows(t)
                val lines = runCatching { ReconcileMatcher.parseText(text) }
                    .getOrDefault(emptyList())
                if (lines.isNotEmpty() && !finished) {
                    synchronized(frames) {
                        frames += lines
                        if (frames.size > 15) frames.removeAt(0)
                    }
                    updateStatus()
                }
            }
            .addOnCompleteListener { ocrBusy.set(false) }
    }

    private fun consensusLines(): List<ReconcileMatcher.Line> =
        synchronized(frames) { ReconcileMatcher.consensus(frames.toList()) }

    private fun updateStatus() {
        val lines = consensusLines()
        val qtyDone = lines.count { it.expected > 0 }
        val frameCount = synchronized(frames) { frames.size }
        runOnUiThread {
            tvStatus.text = "已识别 $frameCount 帧 · 共识 ${lines.size} 行 · " +
                "数量已定 $qtyDone/${lines.size} 行" +
                if (lines.isNotEmpty() && qtyDone == lines.size && frameCount >= 3) {
                    "\n全部数量已多帧一致，可点完成"
                } else {
                    "\n保持单据在画面内，数量重复一致才定"
                }
        }
    }

    private fun finishWithResult() {
        val lines = consensusLines()
        if (lines.isEmpty()) {
            Toast.makeText(this, "还没读到物料行，对准单据再等几帧", Toast.LENGTH_SHORT).show()
            return
        }
        finished = true
        val data = Intent().apply {
            putStringArrayListExtra(
                EXTRA_LINES,
                ArrayList(lines.map {
                    "${it.materialCode}\t${it.description}\t${it.expected}\t${it.location}"
                }),
            )
            putExtra(EXTRA_FRAMES, synchronized(frames) { frames.size })
        }
        setResult(RESULT_OK, data)
        finish()
    }

    override fun onDestroy() {
        finished = true
        analysisExecutor.shutdown()
        recognizer.close()
        super.onDestroy()
    }
}
