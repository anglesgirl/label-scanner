package com.anglesgirl.labelscanner

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.anglesgirl.labelscanner.data.Barcode69Lookup
import com.anglesgirl.labelscanner.data.CountStore
import com.anglesgirl.labelscanner.data.DbExecutor
import com.anglesgirl.labelscanner.model.LabelParser
import com.anglesgirl.labelscanner.util.TrayPrefs

/**
 * 清点登记：托盘号固定后可连续加行，不必每行都重扫托盘。
 *
 * 每行：OCR/扫码识别物料编码和标签日期（识别错了可手动改），
 * 数量永远手动输入，不从 OCR 或扫码取。
 * 同一托盘可录多条不同物料，同一物料可录多条不同日期，
 * 行粒度是（托盘号，物料编码，标签日期）→ 数量。
 * 登记只写本地库，成功后后台把增量推到远程数据库；推失败留脏标记，清点页同步再推。
 * 不碰台账结存、不产生出入库流水。
 */
class CountRegisterActivity : AppCompatActivity() {

    private lateinit var etTray: EditText
    private lateinit var etMaterial: EditText
    private lateinit var etDate: EditText
    private lateinit var etQuantity: EditText
    private lateinit var tvStatus: TextView
    private lateinit var tvTrayRows: TextView

    /** 当前补扫目标字段：tray / material / date。 */
    private var scanTarget = ""

    /**
     * 字段补扫启动器：沿用台账登记的点选补扫（定格 + 点选填入）。
     * 点选模式一次回多个码时，让用户再点一个，避免静默丢弃其余码。
     */
    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data
            val codes = data?.getStringArrayListExtra(LiveScanActivity.EXTRA_RESULT_CODES)
                ?: data?.getStringExtra(LiveScanActivity.EXTRA_RESULT_CODE)?.let { arrayListOf(it) }
                ?: arrayListOf()
            when {
                codes.isEmpty() -> Unit
                codes.size == 1 -> applyScanned(codes[0])
                else -> {
                    AlertDialog.Builder(this)
                        .setTitle("扫到多个码，用哪一个")
                        .setItems(codes.toTypedArray()) { _, which -> applyScanned(codes[which]) }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
        }
    }

    /** OCR 识码启动器：连续采样识物料编码（OcrPickActivity），回填物料框。 */
    private val ocrLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val code = result.data?.getStringExtra(LiveScanActivity.EXTRA_RESULT_CODE).orEmpty()
            if (code.isNotEmpty()) {
                CandidateNormalizer.applyWithCheck(this, code, "material") { v ->
                    etMaterial.setText(v)
                }
            }
        }
    }

    /**
     * 扫标签：走 App 已有的普通扫码（不用整箱模式），把扫到的码按特征分类，
     * 取出物料编码 + 标签日期填进框。数量永远手动输入。
     * 整箱模式要等 SN 够 QTY 才回，普通物料标签没有 SN/QTY，永远扫不完，
     * 所以清点这里不用它。
     * 扫完自动把焦点移到数量框，接着输数就行。
     */
    private val labelScanLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data
            val codes = data?.getStringArrayListExtra(LiveScanActivity.EXTRA_RESULT_CODES)
                ?: data?.getStringExtra(LiveScanActivity.EXTRA_RESULT_CODE)?.let { arrayListOf(it) }
                ?: arrayListOf()
            applyLabelCodes(codes)
        }
    }

    /** 把扫到的码分类成物料 + 日期：集成码先拆开再分类，物料/日期可能藏在里面。 */
    private fun applyLabelCodes(codes: List<String>) {
        val parts = codes.flatMap { code ->
            if (IntegratedCode.isPayload(code)) IntegratedCode.serialNumbers(code) else listOf(code)
        }
        var material: String? = null
        var date: String? = null
        var ean69: String? = null
        for (part in parts) {
            val (type, value) = LabelParser.classify(part) ?: continue
            when {
                type == "date" && date == null -> date = LabelParser.normalizeDate(value)
                type.startsWith("material") && material == null -> material = LabelParser.normalizeMaterial(value)
                type == "ean" && ean69 == null -> ean69 = value
            }
        }
        // 69 商品码 → 查本地对照表换物料编码；没建过对照的，物料留空手填。
        if (material == null && ean69 != null) {
            material = Barcode69Lookup(this).lookup(ean69)
            if (material == null) {
                tvStatus.text = "69 码 $ean69 未建物料对照，物料请手动填写（先在入库页扫一次可建对照）"
            }
        }
        if (material != null) etMaterial.setText(material)
        if (date != null && date != CountStore.DATE_UNKNOWN) etDate.setText(date)
        tvStatus.text = when {
            material != null && date != null -> "已填物料编码与标签日期，核对后输数量"
            material != null -> "已填物料编码，未识别到日期，可手动填写"
            date != null -> "只识别到日期，物料编码请手动填写"
            ean69 != null && material == null -> tvStatus.text.toString()
            else -> "未识别到物料编码与日期，请手动填写"
        }
        if (material != null || date != null) {
            etQuantity.requestFocus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_count_register)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        etTray = findViewById(R.id.etCountTray)
        etMaterial = findViewById(R.id.etCountMaterial)
        etDate = findViewById(R.id.etCountDate)
        etQuantity = findViewById(R.id.etCountQuantity)
        tvStatus = findViewById(R.id.tvCountRegStatus)
        tvTrayRows = findViewById(R.id.tvCountTrayRows)

        // 托盘号：采集开始时填一次，整批沿用（与单箱入库同款做法）。
        etTray.setText(TrayPrefs.get(this))
        etTray.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                TrayPrefs.set(this@CountRegisterActivity, s?.toString()?.trim().orEmpty())
                refreshTrayRows()
            }
        })

        findViewById<Button>(R.id.btnCountScanLabel).setOnClickListener {
            labelScanLauncher.launch(
                Intent(this, LiveScanActivity::class.java)
                    .putExtra(LiveScanActivity.EXTRA_TITLE, "扫标签"),
            )
        }
        findViewById<Button>(R.id.btnCountScanTray).setOnClickListener {
            scanTarget = "tray"
            scanLauncher.launch(
                Intent(this, LiveScanActivity::class.java)
                    .putExtra(LiveScanActivity.EXTRA_TITLE, "托盘号")
                    .putExtra(LiveScanActivity.EXTRA_WANT_FIELD, "tray")
                    .putExtra(LiveScanActivity.EXTRA_PICK_MODE, true),
            )
        }
        findViewById<Button>(R.id.btnCountScanMaterial).setOnClickListener {
            scanTarget = "material"
            scanLauncher.launch(
                Intent(this, LiveScanActivity::class.java)
                    .putExtra(LiveScanActivity.EXTRA_TITLE, "物料编码")
                    .putExtra(LiveScanActivity.EXTRA_WANT_FIELD, "material")
                    .putExtra(LiveScanActivity.EXTRA_PICK_MODE, true),
            )
        }
        findViewById<Button>(R.id.btnCountOcrMaterial).setOnClickListener {
            ocrLauncher.launch(Intent(this, OcrPickActivity::class.java))
        }
        findViewById<Button>(R.id.btnCountScanDate).setOnClickListener {
            scanTarget = "date"
            scanLauncher.launch(
                Intent(this, LiveScanActivity::class.java)
                    .putExtra(LiveScanActivity.EXTRA_TITLE, "标签日期")
                    .putExtra(LiveScanActivity.EXTRA_WANT_FIELD, "date")
                    .putExtra(LiveScanActivity.EXTRA_PICK_MODE, true),
            )
        }
        findViewById<Button>(R.id.btnCountAdd).setOnClickListener { addCount() }

        refreshTrayRows()
    }

    override fun onResume() {
        super.onResume()
        refreshTrayRows()
    }

    /** 把扫到的值填进当前目标字段：物料/日期走整理+校验（错了弹框改），托盘原样填。 */
    private fun applyScanned(code: String) {
        when (scanTarget) {
            "tray" -> etTray.setText(code)
            "material" -> CandidateNormalizer.applyWithCheck(this, code, "material") { v ->
                etMaterial.setText(v)
            }
            "date" -> {
                val normalized = LabelParser.normalizeDate(code)
                if (normalized.length == 8 && normalized.all { it.isDigit() }) {
                    etDate.setText(normalized)
                } else {
                    CandidateNormalizer.applyWithCheck(this, code, "date") { v ->
                        etDate.setText(LabelParser.normalizeDate(v))
                    }
                }
            }
        }
    }

    /** 加入一笔清点：只写本地库；托盘保留，物料/日期/数量清空，继续加下一行。 */
    private fun addCount() {
        val tray = etTray.text.toString().trim()
        val material = etMaterial.text.toString().trim()
        val date = etDate.text.toString().trim()
        val quantity = etQuantity.text.toString().trim().toIntOrNull()
        if (quantity == null || quantity <= 0) {
            Toast.makeText(this, "请填写大于 0 的数量", Toast.LENGTH_SHORT).show()
            return
        }
        tvStatus.text = "正在记数…"
        DbExecutor.run({
            CountStore.saveCount(this@CountRegisterActivity, tray, material, date, quantity)
        }) { result ->
            result.onSuccess { row ->
                val dateNote = if (date.isEmpty()) "（未识别到日期，记为无日期）" else ""
                tvStatus.text = "✅ 已记数：${row.materialCode} · ${formatDate(row.labelDate)} ×${row.quantity}$dateNote"
                etMaterial.setText("")
                etDate.setText("")
                etQuantity.setText("")
                etQuantity.requestFocus()
                refreshTrayRows()
                // 记完后台把增量推到远程；失败留脏标记，清点页同步再推。
                DbExecutor.run({ CountStore.pushDelta(this@CountRegisterActivity, row) }) { pushResult ->
                    pushResult.onSuccess { err ->
                        if (err != null) {
                            tvStatus.text = "${tvStatus.text}（远程同步失败，稍后点同步重试）"
                        }
                    }.onFailure {
                        tvStatus.text = "${tvStatus.text}（远程同步失败，稍后点同步重试）"
                    }
                }
            }.onFailure {
                tvStatus.text = "记数失败：${it.message}"
                Toast.makeText(this@CountRegisterActivity, it.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 当前托盘已记的行（最新在前），让连续加行时能随时核对。 */
    private fun refreshTrayRows() {
        val tray = etTray.text.toString().trim()
        if (tray.isEmpty()) {
            tvTrayRows.text = "先填托盘号"
            return
        }
        DbExecutor.run({ CountStore.listCountsByTray(this@CountRegisterActivity, tray) }) { result ->
            result.onSuccess { rows ->
                tvTrayRows.text = if (rows.isEmpty()) {
                    "托盘 $tray 暂无清点记录"
                } else {
                    rows.joinToString("\n") {
                        "${it.materialCode} · ${formatDate(it.labelDate)} · ×${it.quantity}"
                    }
                }
            }.onFailure {
                tvTrayRows.text = "加载失败：${it.message}"
            }
        }
    }

    /** yyyymmdd → yyyy-MM-dd；19000101 显示“无日期”。 */
    private fun formatDate(yyyymmdd: String): String {
        if (yyyymmdd == CountStore.DATE_UNKNOWN) return "无日期"
        if (yyyymmdd.length == 8 && yyyymmdd.all { it.isDigit() }) {
            return "${yyyymmdd.substring(0, 4)}-${yyyymmdd.substring(4, 6)}-${yyyymmdd.substring(6, 8)}"
        }
        return yyyymmdd
    }
}
